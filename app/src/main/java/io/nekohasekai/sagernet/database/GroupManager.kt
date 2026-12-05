package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import kotlinx.coroutines.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

data class GroupEditorDefaults(val name: String, val nameserver: String)

object GroupManager {

    interface Listener {
        suspend fun groupAdd(group: ProxyGroup)
        suspend fun groupUpdated(group: ProxyGroup)

        suspend fun groupRemoved(groupId: Long)
        suspend fun groupUpdated(groupId: Long)

        // 订阅更新进度变化（GroupUpdater.progress），只有分组卡片关心；
        // 节点还没落库，不必整组重读
        suspend fun groupProgress(groupId: Long) = Unit
    }

    interface Interface {
        suspend fun confirm(message: String): Boolean
        suspend fun alert(message: String)
        suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean,
        )

        suspend fun onUpdateFailure(group: ProxyGroup, message: String)

        // 下载期间订阅被改（链接 / 类型等），这次结果已整体放弃；不是失败，也不是取消
        suspend fun onUpdateSuperseded(group: ProxyGroup)
    }

    // copy-on-write: iteration walks a snapshot, so a listener may add or
    // remove listeners while being notified
    private val listeners = CopyOnWriteArrayList<Listener>()
    var userInterface: Interface? = null

    private suspend fun iterator(what: suspend Listener.() -> Unit) = listeners.notifyEach(what)

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    // Same SQLException handling as ProfileManager.getProfile.
    fun getGroup(groupId: Long): ProxyGroup? = guardedRead(null) {
        SagerDatabase.groupDao.getById(groupId)
    }

    suspend fun clearGroup(groupId: Long) {
        // 删除与悬挂前置 / 落地引用的修正一个事务：中途进程死亡不留悬挂引用
        SagerDatabase.instance.runInTransaction {
            SagerDatabase.proxyDao.deleteAll(groupId)
            resetDanglingGroupProxies()
        }
        // DataStore 写的是 PublicDatabase，放在 SagerDatabase 事务外
        ProfileManager.clearSelectedProxyIfGone()
        iterator { groupUpdated(groupId) }
    }

    fun rearrange(groupId: Long) {
        // userOrder only: a full-row @Update would roll back status/ping/tx/rx that
        // TrafficLooper and URL tests persist between the read and the write
        SagerDatabase.instance.runInTransaction {
            SagerDatabase.proxyDao.getByGroup(groupId).forEachIndexed { index, entity ->
                SagerDatabase.proxyDao.updateOrder(entity.id, (index + 1).toLong())
            }
        }
    }

    // Same column-only, single-transaction write as rearrange, for orders the
    // user dragged into place rather than ones derived from the row order.
    fun updateUserOrders(groups: Collection<ProxyGroup>) {
        SagerDatabase.instance.runInTransaction {
            for (group in groups) {
                SagerDatabase.groupDao.updateUserOrder(group.id, group.userOrder)
            }
        }
    }

    suspend fun postUpdate(group: ProxyGroup) {
        iterator { groupUpdated(group) }
    }

    suspend fun postUpdate(groupId: Long) {
        postUpdate(SagerDatabase.groupDao.getById(groupId) ?: return)
    }

    suspend fun postReload(groupId: Long) {
        iterator { groupUpdated(groupId) }
    }

    suspend fun postProgress(groupId: Long) {
        iterator { groupProgress(groupId) }
    }

    suspend fun createGroup(group: ProxyGroup): ProxyGroup {
        SagerDatabase.instance.runInTransaction {
            group.userOrder = SagerDatabase.groupDao.nextOrder() ?: 1
            dropMissingGroupProxies(group)
            group.id = SagerDatabase.groupDao.createGroup(group.applyDefaultValues())
        }
        iterator { groupAdd(group) }
        return group
    }

    suspend fun updateGroup(
        group: ProxyGroup, preserveSubscriptionRuntime: Boolean = false, editorDefaults: GroupEditorDefaults? = null,
    ) {
        var updated: ProxyGroup? = null
        SagerDatabase.instance.runInTransaction {
            val current = SagerDatabase.groupDao.getById(group.id) ?: return@runInTransaction
            // The editor does not own list position or the ungrouped marker.
            group.userOrder = current.userOrder
            group.ungrouped = current.ungrouped
            if (preserveSubscriptionRuntime) {
                if (editorDefaults != null) {
                    if (group.name == editorDefaults.name) group.name = current.name
                    if (group.proxyServerNameserver == editorDefaults.nameserver) {
                        group.proxyServerNameserver = current.proxyServerNameserver
                        group.subscription?.nameserverFromSubscription = current.subscription?.nameserverFromSubscription == true
                    }
                }
                val currentSubscription = current.subscription
                group.subscription?.apply {
                    lastUpdated = currentSubscription?.lastUpdated ?: lastUpdated
                    subscriptionUserinfo =
                        currentSubscription?.subscriptionUserinfo ?: subscriptionUserinfo
                    bytesUsed = currentSubscription?.bytesUsed ?: bytesUsed
                    bytesRemaining = currentSubscription?.bytesRemaining ?: bytesRemaining
                    expiryDate = currentSubscription?.expiryDate ?: expiryDate
                }
            }
            dropMissingGroupProxies(group)
            SagerDatabase.groupDao.updateGroup(group)
            updated = group
        }
        val current = updated ?: return
        iterator { groupUpdated(current) }
    }

    suspend fun updateSortOrder(groupId: Long, order: Int) {
        if (SagerDatabase.groupDao.updateSortOrder(groupId, order) == 0) return
        postUpdate(groupId)
    }

    suspend fun deleteGroup(groupId: Long) = deleteGroups(listOf(groupId)) {
        SagerDatabase.groupDao.deleteById(groupId)
    }

    suspend fun deleteGroup(group: List<ProxyGroup>) = deleteGroups(group.map { it.id }) {
        SagerDatabase.groupDao.deleteGroup(group)
    }

    // deleteRows removes the group rows themselves inside the transaction.
    private suspend fun deleteGroups(groupIds: List<Long>, deleteRows: () -> Unit) {
        SagerDatabase.instance.runInTransaction {
            deleteRows()
            SagerDatabase.proxyDao.deleteByGroup(groupIds.toLongArray())
            resetDanglingGroupProxies()
        }
        // DataStore 写的是 PublicDatabase，不参与上面的 SagerDatabase 事务；
        // 事务成功后再清选择，避免回滚留下「选择已清、行未删」的中间态
        ProfileManager.clearSelectedProxyIfGone()
        resetSelectedGroupIfGone()
        for (groupId in groupIds) iterator { groupRemoved(groupId) }
    }

    // 编辑页打开期间，选中的前置 / 落地节点可能已被删除（订阅更新淘汰、别处删节点），删除时的清理
    // 管不到编辑页手里的旧值；写库前在同一事务里核对，原样写回会留下悬空引用，导出的备份因此恢复不了
    private fun dropMissingGroupProxies(group: ProxyGroup) {
        if (group.frontProxy > 0 && !SagerDatabase.proxyDao.exists(group.frontProxy)) group.frontProxy = -1
        if (group.landingProxy > 0 && !SagerDatabase.proxyDao.exists(group.landingProxy)) group.landingProxy = -1
    }

    // 随分组一起删掉的节点可能仍是别的分组的前置 / 落地：构建展开链时（resolveChain，ChainPlan.kt）
    // 查不到它，只记一条日志就忽略，流量会绕过用户设的前置 / 落地
    fun resetDanglingGroupProxies() {
        // SQL-only column updates avoid writing stale subscription fields from
        // group snapshots while the :bg updater is persisting fresh metadata.
        SagerDatabase.groupDao.resetDanglingFrontProxies()
        SagerDatabase.groupDao.resetDanglingLandingProxies()
    }

    // 选中的分组 id，缺值为 -1；与 DataStore.selectedGroup 相同（那个属性的默认值不再回调这里查库），
    // 只读设置、不建分组，在 completePending 持锁重放或 PublicDatabase 事务内调用也安全
    private fun rawSelectedGroup() = DataStore.configurationStore.getLong(Key.PROFILE_GROUP, -1)

    // Trusts any positive selection without a lookup (callers that need the
    // row use currentGroup()); otherwise falls back like currentGroup().
    @Synchronized
    fun currentGroupId(): Long {
        val currentSelected = rawSelectedGroup()
        if (currentSelected > 0L) return currentSelected
        return currentGroup().id
    }

    // The selected group, or the first existing one, or a fresh ungrouped
    // group; the fallback is written back as the selection.
    @Synchronized
    fun currentGroup(): ProxyGroup {
        val currentSelected = rawSelectedGroup()
        if (currentSelected > 0L) {
            SagerDatabase.groupDao.getById(currentSelected)?.let { return it }
        }
        val group = SagerDatabase.groupDao.allGroups().firstOrNull()
            ?: createInitialGroup()
        DataStore.selectedGroup = group.id
        return group
    }

    // 全新安装时 main 与 :bg 可能同时走到创建分支，@Synchronized 只挡得住进程内；
    // 与恢复日志/安装标记共用同一把跨进程文件锁，锁内按同一查询复查是否已被
    // 对方进程创建（双检），避免落出两个 ungrouped 分组
    private fun createInitialGroup(): ProxyGroup = RestoreJournal.default.withLock {
        SagerDatabase.groupDao.allGroups().firstOrNull() ?: ProxyGroup(ungrouped = true).apply {
            id = SagerDatabase.groupDao.createGroup(this)
        }
    }

    fun selectedGroupForImport(): Long {
        val current = currentGroup()
        if (current.type == GroupType.BASIC) return current.id
        val groups = SagerDatabase.groupDao.allGroups()
        // no BASIC group yet (e.g. fresh install importing a subscription first):
        // fall back to the current group, which currentGroup() creates if needed
        return groups.find { it.type == GroupType.BASIC }?.id ?: current.id
    }

    // Mirrors the fallback in currentGroup(): fall back to the first remaining
    // group, or -1 so currentGroup() recreates the ungrouped group.
    fun resetSelectedGroup() {
        DataStore.selectedGroup = SagerDatabase.groupDao.allGroups().firstOrNull()?.id ?: -1L
    }

    // 选中分组指向的行已不存在时按 resetSelectedGroup 回退
    fun resetSelectedGroupIfGone() {
        val selected = rawSelectedGroup()
        if (selected > 0L && SagerDatabase.groupDao.getById(selected) == null) {
            resetSelectedGroup()
        }
    }

}

// 单个 listener 失败只记日志：异常会顺着通知传回 UI 调用方造成崩溃，而节点 /
// 分组 / 规则变更此时已经落库，也不该中断其余 listener 的通知
internal suspend fun <L> Iterable<L>.notifyEach(what: suspend L.() -> Unit) {
    for (listener in this) {
        try {
            what(listener)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
        }
    }
}
