package io.nekohasekai.sagernet.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sagernet.GroupOrder
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.beanForType
import io.nekohasekai.sagernet.fmt.displayType
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.moveUserOrder
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * 配置页里一个分组页（[ProfileListFragment]）的页面级状态，旋转时留存、页面真正关闭时随 [onCleared] 清掉：
 * - 节点列表的全部数据：可见列表 [items]（differ 持有的那个工作副本）、缓存 [configurationList]、分组内的完整顺序、搜索词，
 *   以及「首次载入已做过」「载入完成」等标志。旋转后新的适配器直接用现成的列表，不重读库，
 *   RecyclerView 的布局状态（滚动位置）也就能恢复；只有进程重建（ViewModel 是新的）才重新读库；
 * - 对 [ProfileRepository] / [GroupRepository] 的监听器订阅：ViewModel 创建时订阅、清除时摘掉，
 *   旋转期间到达的通知也落在列表上，不会像「适配器随视图销毁而摘监听」那样漏掉；
 * - 分组 id 与排序方式来自 Fragment arguments（SavedStateHandle 以 arguments 为初值，进程重建后由系统带回）；
 *   「首次载入已定位过」在 SavedStateHandle 里，进程重建后不再把用户拽回选中节点，免得盖掉恢复出来的滚动位置。
 *
 * 列表与状态只在主线程读写。监听回调跑在调用方线程，读库在那里做，改列表一律切回主线程。
 * 界面刷新由当前的 [Host]（页面里的适配器）完成；没有 [Host]（旋转的空档）时只改列表，
 * 新适配器建好时直接取现成的列表。ViewModel 不碰 Activity 与 View。
 *
 * 搜索键：缓存里每一项是 [CachedProfile]，节点实例与它的搜索键（[searchKey]：名称、类型、地址三段逐字符折叠后拼起来）
 * 放在同一个对象里，一起放进、一起替换、一起删掉，不会出现「实例换了、键还是旧的」。键在节点进缓存时算一次
 * （整组重读、新增、单行更新在回调线程算好再回主线程，撤销插回复用缓存），之后每次按键只是每个节点一次
 * `contains`、不再分配。实时流量只改实例上的 tx/rx，与搜索无关，键不用跟着变。取不到 bean 的坏行不缓存键，
 * 匹配时照旧现算（与原先一样在 displayName 处抛）。
 */
class ProfileListViewModel(private val handle: SavedStateHandle) : ListViewModel<ProfileListViewModel.Host>(),
    ProfileManager.Listener,
    GroupManager.Listener {

    /** 页面里的适配器：ViewModel 把「改列表」的通知交给它，由它转成 RecyclerView 的变更事件 */
    interface Host : ListHost {
        /** 整表换成 [list]（就是 [items] 本身），由 DiffUtil 发通知 */
        fun submit(list: ArrayList<ProxyEntity>)

        /** 从 [position] 起插入 / 删除了连续的 [count] 行 */
        fun notifyInserted(position: Int, count: Int = 1)
        fun notifyRemoved(position: Int, count: Int = 1)
        fun notifyMoved(from: Int, to: Int)

        /** 第 [position] 行的内容变了但差量看不出，就地通知 */
        fun notifyChanged(position: Int, payload: Any?)

        /** 实时流量只重画流量段，不重绑整行 */
        fun bindTraffic(data: TrafficData)

        /** 整表提交或搜索过滤之后：可能一条通知也不发，载入完成与空状态仍要确认 */
        fun onListSubmitted()

        /** 首次载入后的定位：滚到 [index] 行 */
        fun scrollTo(index: Int)
    }

    val groupId: Long = handle[ARG_GROUP_ID] ?: NO_GROUP

    /** 分组的排序方式，来自 arguments，之后随监听器通知更新 */
    @Volatile
    var order: Int = handle[ARG_ORDER] ?: GroupOrder.ORIGIN
        private set

    /** 用户在菜单里改了排序方式：先记下新值（再点同一项不重复写），落库后监听器通知会触发整组重读 */
    fun changeOrder(newOrder: Int) {
        if (order == newOrder) return
        order = newOrder
        // 进程级：分组排序方式的落库，页面随后离开也要写完
        runOnDefaultDispatcher { GroupRepository.updateSortOrder(groupId, newOrder) }
    }

    // 这一页是否是「选中分组」所在页：首次载入后要定位到选中节点。选择模式下选中项来自配置页的 arguments
    private val selected: Boolean = handle[ARG_SELECTED] ?: false
    private var selectedItemId: Long? = null

    // 可见列表的可变工作副本，同时就是 differ 持有的那一个实例。
    // 整组重读经 submitItems 提交一份新副本，由 DiffUtil 发通知；
    // 其余路径都在主线程就地改它并紧跟精确的 notify：搜索过滤（applyFilter，沿完整顺序走一遍，不做 Myers 差量）、
    // 拖动换位、删除、撤销插回、新增、单行更新（ItemTouchHelper 要求当场可见）。
    // 主线程之外不碰
    var items = ArrayList<ProxyEntity>()
        private set

    // 缓存里每个节点的当前实例与搜索键（含被搜索过滤掉的，见类注释）；items 里的项一定取自这里，两者始终在主线程
    // 同一个 post 里成对更新。取不到说明是陈旧回调（latestEntity 返回 null），而不是在主线程同步读库兜底
    private val configurationList = HashMap<Long, CachedProfile>()

    // every id in group order, unaffected by filter(): the HashMap's key
    // order used to scramble search results
    private val allProfileIds = mutableListOf<Long>()

    // Derived, not tracked: the visible list is always a subsequence of
    // allProfileIds, so a shorter one means a filter is hiding rows and its
    // positions no longer map to the search source. Dragging is disabled while
    // that holds (getDragDirs), which keeps move() in a single index space.
    val isFiltered get() = items.size != allProfileIds.size

    /** 当前搜索词（小写），只在主线程读写。整组重读回到主线程时按它重新过滤 */
    var query = ""
        private set(value) {
            field = value
            queryKey = searchFold(value)
        }

    // query 按 searchFold 折叠后的样子，与缓存里的搜索键直接比较
    private var queryKey = ""

    /**
     * 列表是否已经载入过（含空分组）。为假时页面不显示空状态占位，免得刚建好的分组页闪一下；
     * 旋转后保持为真，新页面一开始就按真实内容显示
     */
    var listLoaded = false

    private var started = false
    private val reloadGen = AtomicLong()
    // 新排序的整组结果提交之前，增量通知按当前列表的顺序插入。
    private var listOrder = order
    // 组内原始次序只表示相对位置。删行后 DAO 会压紧 userOrder，不能把新读出的值与旧实体的值混排。
    private var nextSourceOrder = 0

    private val updated = HashSet<ProxyEntity>()

    // 拖动进行中（已有换位、尚未落下）；这期间不应用整组重读：库里还是拖动前的顺序，
    // 会把正在拖的列表拽回去。落下后补读一次
    private var dragging = false
    private var reloadAfterDrag = false

    // 首次载入定位只做一次：页面（每个分组一个）第一次载入，也就是冷启动与切到某个分组页；
    // 之后的整组重读（测速结果、订阅更新、改排序）是差量更新，不能再把用户拽回选中项。
    // 存在 SavedStateHandle 里：进程重建后 RecyclerView 恢复了滚动位置，不能再被盖掉
    private var initialScrollPending: Boolean
        get() = handle.get<Boolean>(KEY_INITIAL_SCROLL_DONE) != true
        set(value) {
            handle[KEY_INITIAL_SCROLL_DONE] = !value
        }

    init {
        ProfileRepository.addListener(this)
        GroupRepository.addListener(this)
    }

    override fun onCleared() {
        ProfileRepository.removeListener(this)
        GroupRepository.removeListener(this)
    }

    /** 页面配置：选中分组页要定位的选中项（选择模式下来自 arguments，否则为空，读库时取 DataStore.selectedProxy） */
    fun configure(selectedItemId: Long?) {
        this.selectedItemId = selectedItemId
    }

    override fun onAttached(host: Host) {
        // 载入已完成但这一页还没有机会定位（载入时没有页面）：补上
        if (listLoaded) scrollToInitialIfPending()
    }

    /**
     * 视图销毁、宿主已摘掉。拖动中途销毁的话 ItemTouchHelper 不会再回调 clearView，换位只存在于内存里：
     * 放弃这次拖动并按库重读，免得列表顺序与库不一致
     */
    override fun onDetached() {
        if (dragging) {
            dragging = false
            reloadAfterDrag = false
            updated.clear()
            reloadAsync()
        }
    }

    /**
     * 页面第一次可见时调用：还没读过库才读，旋转后的新页面不会再读。
     * [searchQuery] 是配置页搜索框里此刻的字（进程重建后搜索框已恢复、这一页的 ViewModel 是新的），读库前先带上
     */
    fun start(searchQuery: String) {
        if (started) return
        started = true
        query = searchQuery.lowercase()
        reloadAsync()
    }

    private fun reloadAsync() {
        viewModelScope.launch(Dispatchers.IO) { reloadProfiles() }
    }


    /**
     * 提交一份新的可见列表：传副本，differ 对同一实例直接返回、不做比对；此后的就地改动落在这份副本上。
     * 同步比对，返回时 RecyclerView 已收到全部通知
     */
    private fun submitItems(list: List<ProxyEntity>) {
        val next = ArrayList(list)
        items = next
        host?.submit(next)
    }

    /** 行位置；找不到返回 -1 */
    fun indexOfId(profileId: Long) = items.indexOfFirst { it.id == profileId }

    /** 缓存里某节点的最新实例：holder 的动作（分享、编辑、删除）取它，不用绑定那一刻的旧实例 */
    fun latestEntity(profileId: Long): ProxyEntity? = configurationList[profileId]?.entity

    private fun getItemAt(index: Int) = items.getOrNull(index)

    private fun visibleItems(): List<ProxyEntity> =
        allProfileIds.mapNotNull { id -> configurationList[id]?.takeIf { matchesQuery(it) }?.entity }

    // 与原先对名称、类型、地址三者各做一次 contains(query, ignoreCase = true) 结果相同（见 searchFold）
    private fun matchesQuery(cached: CachedProfile) = query.isEmpty() ||
            (cached.searchKey ?: cached.entity.searchKey()).contains(queryKey)

    // ------------------------------------------------------------- 搜索

    /** 主线程调用 */
    fun filter(name: String) {
        // 本来就没在搜索：清空会广播到所有分组页，不必每页都整组重读
        if (name.isEmpty() && query.isEmpty()) return
        query = name.lowercase()
        if (name.isEmpty()) {
            // 清空搜索时的整组重读带读库，放到 IO 线程；页面真正关闭时随作用域取消
            reloadAsync()
            return
        }
        // 过滤与其它列表变动经过同一撤销窗口。
        mutateList {
            applyFilter()
        }
        // 前后两次结果一样时不发任何通知，空状态（「没有匹配的节点」）仍要按新搜索词刷新
        host?.onListSubmitted()
    }

    /**
     * 按当前搜索词把 [items] 就地改成 [allProfileIds] 的新子序列：沿完整顺序走一遍（O(n)，不做 Myers 差量），
     * 只对离开 / 进入可见列表的行发通知，相邻的合并成一个范围；留下的行一条通知也没有。
     * 与 DiffUtil 一样先把列表改成最终结果再发通知，通知的位置按「前面已处理、后面未处理」的中间状态逐条给出。
     * 可见列表若不是 allProfileIds 的子序列（不变式被破坏，按说不会发生）就退回整表差量
     */
    private fun applyFilter() {
        val old = items
        // 每个 id 一格：SHOWN_BEFORE / SHOWN_AFTER 两位，都不在的是 0
        val marks = ByteArray(allProfileIds.size)
        val next = ArrayList<ProxyEntity>(allProfileIds.size)
        var oldPos = 0
        for (i in allProfileIds.indices) {
            val id = allProfileIds[i]
            val cached = configurationList[id] ?: continue
            var mark = 0
            if (oldPos < old.size && old[oldPos].id == id) {
                oldPos++
                mark = SHOWN_BEFORE
            }
            if (matchesQuery(cached)) {
                next.add(cached.entity)
                mark = mark or SHOWN_AFTER
            }
            marks[i] = mark.toByte()
        }
        if (oldPos != old.size) {
            submitItems(next)
            return
        }
        old.clear()
        old.addAll(next)
        val host = host ?: return
        // pos：下一行在中间状态列表里的位置。删除不推进它，插入与留下推进
        var pos = 0
        var runMark = 0
        var runStart = 0
        var runCount = 0
        for (b in marks) {
            val mark = b.toInt()
            if (mark == 0) continue
            if (runCount > 0 && mark != runMark) {
                notifyRun(host, runMark, runStart, runCount)
                runCount = 0
            }
            if (mark == SHOWN_BEFORE or SHOWN_AFTER) {
                pos++
                continue
            }
            if (runCount == 0) {
                runMark = mark
                runStart = pos
            }
            runCount++
            if (mark == SHOWN_AFTER) pos++
        }
        if (runCount > 0) notifyRun(host, runMark, runStart, runCount)
    }

    private fun notifyRun(host: Host, mark: Int, start: Int, count: Int) {
        if (mark == SHOWN_AFTER) host.notifyInserted(start, count) else host.notifyRemoved(start, count)
    }

    // ------------------------------------------------------------- 拖动排序

    // dragging is disabled while filtering, so the visible list and the search
    // source share indices here and both can be permuted in one pass
    fun move(from: Int, to: Int): Boolean {
        val moved = moveUserOrder(from, to, ProxyEntity::userOrder, ::getItemAt) { i, profile ->
            items[i] = profile
            allProfileIds[i] = profile.id
            updated.add(profile)
        }
        if (moved) {
            dragging = true
            host?.notifyMoved(from, to)
        }
        return moved
    }

    fun commitMove() {
        // swap out the pending moves on the main thread: move() adds
        // to `updated` there while the write below iterates it
        val updated = HashSet(updated)
        this.updated.clear()
        dragging = false
        // 拖动期间按屏幕顺序工作。落库后若启用了名称或延迟排序，再按该排序载入。
        if (updated.isNotEmpty()) {
            allProfileIds.forEachIndexed { index, id -> configurationList.getValue(id).sourceOrder = index }
            nextSourceOrder = allProfileIds.size
            listOrder = GroupOrder.ORIGIN
        }
        val deferredReload = reloadAfterDrag || (updated.isNotEmpty() && order != GroupOrder.ORIGIN)
        reloadAfterDrag = false
        // 进程级：拖动排序的落库，页面随后离开也要写完
        runOnDefaultDispatcher {
            ProfileRepository.updateUserOrders(updated)
            // 拖动期间被挡下的重读，要等新顺序落库后再读
            if (deferredReload) reloadProfiles()
        }
    }

    // ------------------------------------------------------------- 删除与撤销

    // 删除：就地改（见 items 的说明）
    fun remove(pos: Int) {
        if (pos < 0) return
        // drop it from the search source as well: until the undo snackbar
        // commits the deletion, filter() would still surface the removed profile
        allProfileIds.remove(items[pos].id)
        items.removeAt(pos)
        host?.notifyRemoved(pos)
    }

    // 按当前排序和过滤插回。整组重读可能已恢复该行，外部删除也可能已清掉缓存。
    fun undo(actions: List<Pair<Int, ProxyEntity>>) {
        for ((_, item) in actions) {
            postToMain {
                if (item.id in allProfileIds) return@postToMain
                val cached = configurationList[item.id] ?: return@postToMain
                insertProfile(cached, -1)
            }
        }
    }

    fun commit(actions: List<Pair<Int, ProxyEntity>>) {
        val profiles = actions.map { it.second }
        // 同一分组的批量删除：一个事务，整组 rearrange 只做一次
        // 进程级：撤销窗口到期的批量删除落库，页面已关闭也要删完
        runOnDefaultDispatcher { ProfileRepository.deleteProfiles(profiles) }
    }


    // ------------------------------------------------------------- 仓库通知

    // 同名或同延迟时按库中的原始顺序。整组重读和增量插入共用同一比较规则。
    private fun profileOrder(order: Int): Comparator<CachedProfile> = when (order) {
        GroupOrder.BY_NAME -> compareBy<CachedProfile> { it.entity.displayName() }.then(sourceOrder)
        GroupOrder.BY_DELAY -> compareBy<CachedProfile> { if (it.entity.status == 1) it.entity.ping else 114514 }
            .then(sourceOrder)
        else -> sourceOrder
    }

    // 更新后的节点仍排在完整列表 index 处的前后两个邻居之间。比较规则以原始顺序收尾、没有并列，
    // items 是完整列表按搜索过滤的子序列，在完整列表里不动，在 items 里也不动
    private fun staysInPlace(index: Int, cached: CachedProfile): Boolean {
        val comparator = profileOrder(listOrder)
        val before = allProfileIds.getOrNull(index - 1)?.let(configurationList::getValue)
        val after = allProfileIds.getOrNull(index + 1)?.let(configurationList::getValue)
        return (before == null || comparator.compare(before, cached) < 0) &&
            (after == null || comparator.compare(cached, after) < 0)
    }

    private fun insertProfile(cached: CachedProfile, previous: Int) {
        val profile = cached.entity
        configurationList[profile.id] = cached
        val comparator = profileOrder(listOrder)
        val fullIndex = allProfileIds.binarySearch { comparator.compare(configurationList.getValue(it), cached) }.inv()
        allProfileIds.add(fullIndex, profile.id)
        if (previous >= 0) items.removeAt(previous)
        if (!matchesQuery(cached)) {
            if (previous >= 0) host?.notifyRemoved(previous)
            return
        }
        val pos = if (items.size == allProfileIds.size - 1) fullIndex
            else items.binarySearch { comparator.compare(configurationList.getValue(it.id), cached) }.inv()
        items.add(pos, profile)
        if (previous < 0) {
            host?.notifyInserted(pos)
        } else {
            if (previous != pos) host?.notifyMoved(previous, pos)
            host?.notifyChanged(pos, PAYLOAD_UPDATED)
        }
    }

    override suspend fun onAdd(profile: ProxyEntity) {
        if (profile.groupId != groupId) return
        val cached = CachedProfile.of(profile)
        postToMain {
            mutateList {
                if (dragging) {
                    reloadAfterDrag = true
                } else if (profile.id !in configurationList) {
                    cached.sourceOrder = nextSourceOrder++
                    insertProfile(cached, -1)
                }
            }
        }
    }

    override suspend fun onUpdated(profile: ProxyEntity) {
        if (profile.groupId != groupId) return
        val cached = CachedProfile.of(profile)
        postToMain {
            // 包含搜索时隐藏的行，但不能把正等待撤销或已删除的行插回来。
            val index = allProfileIds.indexOf(profile.id)
            if (index < 0) return@postToMain
            if (dragging) {
                reloadAfterDrag = true
                return@postToMain
            }
            mutateList {
                cached.sourceOrder = configurationList.getValue(profile.id).sourceOrder
                // 没有被搜索滤掉的行时 items 与 allProfileIds 同序，不必再扫一遍（insertProfile 同理）
                val visible = if (items.size == allProfileIds.size) index else indexOfId(profile.id)
                // 排序位置与搜索可见性都没变（只改流量、测速等）时原地替换；清零整组会逐行发更新，
                // 每行都摘下再二分插回是整组平方级的主线程开销
                if (staysInPlace(index, cached) && (visible >= 0) == matchesQuery(cached)) {
                    configurationList[profile.id] = cached
                    if (visible >= 0) {
                        items[visible] = profile
                        host?.notifyChanged(visible, PAYLOAD_UPDATED)
                    }
                    return@mutateList
                }
                allProfileIds.removeAt(index)
                insertProfile(cached, visible)
            }
        }
    }

    override suspend fun onUpdated(data: TrafficData) {
        postToMain {
            try {
                // 缓存的实体跟着实时流量走：停止时 liveTraffic 被清空，之后重绑的行
                // 回落到实体上的值，不能是列表加载时的旧值。在主线程改：后台回调期间
                // 主线程也在改这张表
                configurationList[data.id]?.entity?.apply {
                    rx = data.rx
                    tx = data.tx
                } ?: return@postToMain
                host?.bindTraffic(data)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    override suspend fun onRemoved(groupId: Long, profileId: Long) {
        if (groupId != this.groupId) return

        postToMain {
            // 别处删节点时先提交撤销窗口，同时清掉可见和隐藏行的缓存。
            mutateList {
                allProfileIds.remove(profileId)
                configurationList.remove(profileId)
                val index = indexOfId(profileId)
                if (index < 0) return@mutateList
                items.removeAt(index)
                host?.notifyRemoved(index)
            }
        }
    }

    override suspend fun groupAdd(group: ProxyGroup) = Unit
    override suspend fun groupRemoved(groupId: Long) = Unit

    override suspend fun groupUpdated(group: ProxyGroup) {
        if (group.id != groupId) return
        reloadProfiles()
    }

    override suspend fun groupUpdated(groupId: Long) {
        if (groupId != this.groupId) return
        reloadProfiles()
    }

    // ------------------------------------------------------------- 整组重读

    /**
     * 阻塞读库，调用方在后台线程（页面首次可见 / 清空搜索走 IO，监听回调跑在调用方线程）；
     * 列表刷新回到主线程，随 ViewModel 清除而取消。
     * 刷新是差量：测速结果、订阅更新、改排序方式只动变化的行（变化的行带 payload 就地重绑）；
     * 只有首次载入才定位到选中节点
     */
    fun reloadProfiles() {
        val gen = reloadGen.incrementAndGet()
        // 读取同一轮的排序方式。旧的分组通知或清空搜索都不能带回已过时的排序。
        val requestedOrder = GroupRepository.getGroup(groupId)?.order ?: order
        val newCached = ProfileRepository.getProfilesByGroup(groupId).mapIndexed { index, profile ->
            CachedProfile.of(profile, index)
        }.let { if (requestedOrder == GroupOrder.ORIGIN) it else it.sortedWith(profileOrder(requestedOrder)) }
        val newProfileIds = newCached.map { it.entity.id }
        val selectedProxy = if (selected) {
            selectedItemId ?: DataStore.selectedProxy
        } else null

        viewModelScope.launch(Dispatchers.Main) {
            if (gen != reloadGen.get()) return@launch
            order = requestedOrder
            // 拖动中不应用：库里还是拖动前的顺序。落下后 commitMove 会补读
            if (dragging) {
                reloadAfterDrag = true
                return@launch
            }
            // 整组重读会把撤销窗口里待删的行重新放回列表，先把它提交掉。
            // mutate the lists on the main thread: this runs on a
            // background dispatcher while the main thread reads them
            mutateList {
                listOrder = requestedOrder
                nextSourceOrder = newCached.size
                configurationList.clear()
                newCached.associateByTo(configurationList) { it.entity.id }
                allProfileIds.clear()
                allProfileIds.addAll(newProfileIds)
                submitItems(visibleItems())
            }
            listLoaded = true
            // 差量可能一条通知也不发（空分组载入空列表、内容没变）：载入完成与空状态仍要在这里确认
            host?.onListSubmitted()

            scrollToInitialIfPending(selectedProxy, newCached.isNotEmpty())
        }
    }

    private fun scrollToInitialIfPending(selectedProxy: Long? = null, hasProfiles: Boolean = items.isNotEmpty()) {
        val host = host ?: return
        if (!initialScrollPending) return
        initialScrollPending = false
        // 在过滤后的可见列表里找选中行，列表位置才对得上
        val selectedProfileIndex = (selectedProxy ?: pendingSelectedProxy())?.let { indexOfId(it) } ?: -1
        if (selectedProfileIndex != -1) {
            host.scrollTo(selectedProfileIndex)
        } else if (hasProfiles) {
            host.scrollTo(0)
        }
    }

    // 载入时没有页面、之后才接上页面时用：选中节点此刻再取一次（主线程读 DataStore 与载入时在 IO 线程读同一个值）
    private fun pendingSelectedProxy(): Long? = if (selected) selectedItemId ?: DataStore.selectedProxy else null

    companion object {
        const val ARG_GROUP_ID = "groupId"
        const val ARG_ORDER = "order"
        const val ARG_SELECTED = "selected"
        const val NO_GROUP = -1L

        private val sourceOrder = compareBy<CachedProfile>({ it.sourceOrder }, { it.entity.id })

        private const val KEY_INITIAL_SCROLL_DONE = "initialScrollDone"

        // 节点被更新（测试结果、编辑等）：就地重绑，不触发整卡的变更动画
        const val PAYLOAD_UPDATED = "updated"

        // applyFilter 里每个 id 的标记位：过滤前可见、过滤后可见
        private const val SHOWN_BEFORE = 1
        private const val SHOWN_AFTER = 2
    }

    /** 缓存的一项：节点实例与按它算出的搜索键，成对放进、成对替换（见类注释） */
    private class CachedProfile(val entity: ProxyEntity, val searchKey: String?, var sourceOrder: Int) {
        companion object {
            // 取不到 bean 的坏行不缓存键（null），匹配时照旧现算
            fun of(profile: ProxyEntity, sourceOrder: Int = 0) =
                CachedProfile(profile, if (profile.beanForType() == null) null else profile.searchKey(), sourceOrder)
        }
    }
}

// 折叠后的字符串里不会出现大写的 A（它自己折成 a，也没有别的字符折成它），搜索词同样折叠过、也不含它：
// 用它把三段隔开，命中不会跨段
private const val SEARCH_KEY_SEPARATOR = 'A'

/**
 * 逐字符折叠成 toLowerCase(toUpperCase(c))。String.regionMatches(ignoreCase = true) 判两个字符相等的条件
 * 就是折叠后相等，所以「折叠后的文本 contains 折叠后的搜索词」与「文本 contains(搜索词, ignoreCase = true)」结果相同；
 * 直接用 lowercase() 则不同（如 ſ 与 s、词尾的 ς 与 σ 原先算相等）。长度不变，逐字符对应
 */
internal fun searchFold(text: String): String {
    val out = CharArray(text.length)
    for (i in text.indices) out[i] = text[i].uppercaseChar().lowercaseChar()
    return String(out)
}

/** 名称、类型、地址三段的搜索键；分开成一个函数是为了让测试能对照原先的三次 contains */
internal fun searchKey(name: String, type: String, address: String): String =
    searchFold(name) + SEARCH_KEY_SEPARATOR + searchFold(type) + SEARCH_KEY_SEPARATOR + searchFold(address)

// 取不到 bean 时与原先一样在 displayName 处抛
private fun ProxyEntity.searchKey(): String = searchKey(displayName(), displayType(), displayAddress())
