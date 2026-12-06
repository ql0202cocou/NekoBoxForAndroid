package io.nekohasekai.sagernet.group

import android.annotation.SuppressLint
import androidx.core.net.toUri
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.ClashImportException
import io.nekohasekai.sagernet.fmt.ClashImportSummary
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import io.nekohasekai.sagernet.ktx.*
import libcore.Libcore
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.utils.Util
import java.util.concurrent.Callable
import org.json.JSONTokener
import org.yaml.snakeyaml.error.YAMLException

private fun AbstractBean.isUnauthHttp() = this is HttpBean && username.isNullOrBlank()

// 分享链接兜底解析出的全是无认证 HTTP 节点，且分组里已有其它类型的节点时拒绝，
// 保住原有节点；新分组或本来就只有无认证 HTTP 节点的分组放行。Clash 订阅不受此约束
internal fun shouldRejectUnauthHttpOnly(
    proxies: List<AbstractBean>,
    existing: List<AbstractBean>,
    isClash: Boolean,
): Boolean {
    if (isClash) return false
    if (!proxies.all { it.isUnauthHttp() }) return false
    return existing.any { !it.isUnauthHttp() }
}

// 比较订阅变化与事务内写入都保留本地覆写，避免仅策略不同的节点被反复报告为更新。
internal fun AbstractBean.preserveSubscriptionOverridesFrom(previous: AbstractBean) {
    customOutboundJson = previous.customOutboundJson
    customConfigJson = previous.customConfigJson
    if (this is AnyTLSBean && previous is AnyTLSBean) {
        localSocksOutboundJson = previous.localSocksOutboundJson
        when (previous.certificatePolicySource) {
            AnyTLSBean.POLICY_DEFAULT, AnyTLSBean.POLICY_PUBLISHED -> return
            AnyTLSBean.POLICY_MIGRATED -> if (certificatePolicySource == AnyTLSBean.POLICY_PUBLISHED) return
            AnyTLSBean.POLICY_LOCAL -> Unit
            else -> require(certificatePolicySource != AnyTLSBean.POLICY_PUBLISHED || certificatePolicy == previous.certificatePolicy) {
                "AnyTLS certificate policy changed and its previous source is unknown. Review the policy in the profile editor or import the subscription again."
            }
        }
        certificatePolicy = previous.certificatePolicy
        certificatePolicySource = previous.certificatePolicySource
    }
}

// 订阅更新按名字匹配到旧节点后换上新解析的 bean（putBean 按 bean 的类改 type）。协议类型变了时 core 改回自动：
// 手动选核是针对旧协议做的。协议类型相同时保留（VMess 与 VLESS 同属 TYPE_VMESS，互换也保留）
internal fun ProxyEntity.replaceSubscriptionBean(bean: AbstractBean) {
    val oldType = type
    bean.preserveSubscriptionOverridesFrom(requireBean())
    putBean(bean)
    if (type != oldType) core = ProxyEntity.CORE_AUTO
}

@Suppress("EXPERIMENTAL_API_USAGE")
object RawUpdater : GroupUpdater() {

    @SuppressLint("Recycle")
    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean,
        startedGeneration: Long,
    ) {

        // 下载开始时的订阅身份：写库事务开头与分组当前行比对，期间被改成别的订阅就放弃整次结果。
        // 必须在下面对 proxyGroup 的任何改写之前取
        val startedIdentity = proxyGroup.subscriptionIdentity()
        val startedName = proxyGroup.name
        val startedNameserver = proxyGroup.proxyServerNameserver
        val startedNameserverFromSubscription = subscription.nameserverFromSubscription == true
        val link = subscription.link.trim()
        var proxies: List<AbstractBean>
        var isClash = false
        var parsedNameserver: String? = null
        fun readClashDns(root: Map<*, *>) {
            isClash = true
            parsedNameserver = parseProxyServerNameserver(root)
        }
        var remoteGroupName: String? = null
        if (link.startsWith("content://")) {
            val contentText = app.contentResolver.openInputStream(link.toUri())
                ?.use { it.readBytesLimited().toString(Charsets.UTF_8) }
                ?: error(app.getString(R.string.no_proxies_found_in_subscription))

            proxies = parseRaw(contentText, onClashYaml = ::readClashDns)
                ?: error(app.getString(R.string.no_proxies_found_in_subscription))

            // 本地文件没有 Subscription-Userinfo 响应头：订阅从 http(s) 改成
            // content:// 后显式清掉残留，下面的解析块会把流量字段一并归零
            subscription.subscriptionUserinfo = ""
        } else {

            val response = Libcore.newHttpClient().apply {
                useLocalProxy()
                if (requiresProxyOnlyDownload(subscription, byUser)) strictSocks5()
                tryH3Direct()
                when (DataStore.appTLSVersion) {
                    "1.3" -> restrictedTLS()
                }
            }.newRequest().apply {
                if (DataStore.allowInsecureOnRequest) {
                    allowInsecure()
                }
                setURL(link)
                setUserAgent(subscription.customUserAgent.takeIf { it.isNotBlank() } ?: USER_AGENT)
            }.execute()
            try {
                val responseText = Util.getStringBox(response.contentString)
                proxies = parseRaw(responseText, onClashYaml = ::readClashDns)
                    ?: error(app.getString(R.string.no_proxies_found))

                subscription.subscriptionUserinfo =
                    Util.getStringBox(response.getHeader("Subscription-Userinfo"))

                // 修改默认名字
                if (proxyGroup.name?.startsWith("Subscription #") == true) {
                    var remoteName = Util.getStringBox(response.getHeader("content-disposition"))
                    if (remoteName.isNotBlank()) {
                        remoteName = Util.decodeFilename(remoteName)
                        if (remoteName.isNotBlank()) {
                            proxyGroup.name = remoteName
                            remoteGroupName = remoteName
                        }
                    }
                }
            } finally {
                response.close()
            }
        }

        // 非 YAML 订阅走到分享链接兜底时，纯文本里只到域名的 URL（如到期提示页里的
        // "renew at https://example.com"）会被当成无认证的 HTTP 代理，整组节点随即
        // 被这个假节点替换。分组里已有其它类型的节点时，只有这种解析结果按没找到
        // 处理，保住原有节点；新分组或本来就只有无认证 HTTP 节点的分组放行
        val exists = SagerDatabase.proxyDao.getByGroup(proxyGroup.id)
        if (shouldRejectUnauthHttpOnly(proxies, exists.map { it.requireBean() }, isClash)) {
            error(app.getString(R.string.no_proxies_found_in_subscription))
        }

        // SIP008 / Open Online Config traffic fields shown by GroupFragment,
        // parsed from the Subscription-Userinfo header (blank when absent):
        // upload=…; download=…; total=…; expire=…
        run {
            val userinfo = subscription.subscriptionUserinfo ?: ""
            fun value(name: String): Long =
                "$name=([0-9]+)".toRegex().find(userinfo)?.groupValues?.get(1)?.toLongOrNull()
                    ?: 0L
            val used = value("upload") + value("download")
            subscription.bytesUsed = used
            subscription.bytesRemaining = value("total") - used
            subscription.expiryDate = value("expire")
        }

        // 订阅下发的节点解析 DNS，自动写入分组设置（在 forceResolve 之前生效）。
        // clash/YAML 订阅撤下该键时同步清空残留值；分享链接等非 YAML 订阅本就
        // 没有此键，不能误清。按是否真的载入了 YAML 根节点判断，而不是看原文：
        // 整段 base64 编码的 YAML 原文里没有 "proxies:"，按原文判断永远清不掉。
        // 只清订阅自己写入的值（nameserverFromSubscription），用户手填的保留
        val subscriptionNameserver = parsedNameserver
        val clearSubscriptionNameserver = subscriptionNameserver == null && isClash
        if (subscriptionNameserver != null) {
            proxyGroup.proxyServerNameserver = subscriptionNameserver
        } else if (clearSubscriptionNameserver && subscription.nameserverFromSubscription == true) {
            proxyGroup.proxyServerNameserver = ""
        }

        // nameMap 以 displayName 为键，先保证唯一；forceResolve 把无名节点的
        // 地址改写成 IP 后 displayName 可能再次撞名，resolve 后还要再跑一遍。
        // 原地改名：首个同名节点名字不变，后续追加 " (1)"/" (2)" 后缀
        fun uniquifyNames(list: List<AbstractBean>) {
            // 输入是不可信的订阅内容，同名节点逐个扫表查重是 O(n²)，几十万个
            // 同名节点会卡死更新任务（期间一直持有跨进程文件锁），这里用哈希表
            // 做到 O(n)。只对改名后的新名字查重：节点本名里带 " (1)" 这类串时
            // （"HK (1) Premium"）不会被当成序号剥掉
            val taken = HashSet<String>()
            val next = HashMap<String, Int>() // 基础名 -> 下一个要试的序号
            for (proxy in list) {
                val base = proxy.displayName()
                if (taken.add(base)) continue
                var index = next[base] ?: 1
                var name = "$base ($index)"
                while (!taken.add(name)) name = "$base (${++index})"
                next[base] = index + 1
                proxy.name = name
            }
        }
        uniquifyNames(proxies)

        val duplicate = ArrayList<String>()
        if (subscription.deduplication) {
            Logs.d("Before deduplication: ${proxies.size}")
            // 去掉名字后整份配置相同才算重复（AbstractBean.comparisonKey）：只比服务器、端口与协议时，
            // 同一 CDN 入口后 uuid / path / host 不同的节点会被当成重复删掉。保留每组的第一个
            val seen = HashSet<Any>()
            val droppedCounts = HashMap<Any, Int>()
            proxies = proxies.filter { proxy ->
                val key = proxy.comparisonKey()
                seen.add(key).also { kept ->
                    if (!kept) {
                        // 只报告真正被删的节点；序号是该节点被删掉的第几份副本
                        val index = (droppedCounts[key] ?: 0) + 1
                        droppedCounts[key] = index
                        duplicate.add(proxy.displayName() + " ($index)")
                    }
                }
            }
        }

        // 解析在去重/改名之后、nameMap 构建之前执行：解析到同一 IP 的节点
        // 不该被去重误删，resolve 改写 displayName 后的名字才是 nameMap 的键
        if (subscription.forceResolve) {
            forceResolve(proxies, proxyGroup.id, proxyGroup.proxyServerNameserver)
            // resolve 把无名节点的 displayName 改写成了 IP:port，撞名的要重新
            // 编号，否则下面 associateBy 会静默丢节点
            uniquifyNames(proxies)
        }

        Logs.d("New profiles: ${proxies.size}")

        val nameMap = proxies.associateBy { bean ->
            bean.displayName()
        }

        Logs.d("Unique profiles: ${nameMap.size}")

        val toDelete = ArrayList<ProxyEntity>()
        val toReplace = LinkedHashMap<String, ProxyEntity>()
        val renamedFrom = mutableMapOf<Long, String>()
        for (entity in exists) {
            val name = entity.displayName()
            // toMap() would silently drop same-name duplicates; delete them so
            // the group ends up with exactly one entity per name
            if (nameMap.contains(name) && !toReplace.containsKey(name)) {
                toReplace[name] = entity
            } else {
                toDelete.add(entity)
            }
        }

        // 名字优先。仅当完整配置（AbstractBean 的比较忽略名字）在新旧两组都唯一时，
        // 才能把消失的名字认成改名。别名、凭据不同或本地覆写无法核实的节点不猜。
        if (toDelete.isNotEmpty() && toReplace.size < nameMap.size) {
            // 比较键每个节点只算一次（AbstractBean 的比较要整份序列化）
            val oldKeys = exists.associate { it.id to it.requireBean().comparisonKey() }
            val newKeys = proxies.map { it.comparisonKey() }
            val oldCounts = oldKeys.values.groupingBy { it }.eachCount()
            val newCounts = newKeys.groupingBy { it }.eachCount()
            val renamed = HashMap<Any, AbstractBean>()
            for ((i, bean) in proxies.withIndex()) {
                if (bean.displayName() !in toReplace && newCounts[newKeys[i]] == 1) renamed[newKeys[i]] = bean
            }
            toDelete.removeAll { old ->
                val oldKey = oldKeys.getValue(old.id)
                val replacement = renamed[oldKey]
                if (oldCounts[oldKey] != 1 || replacement == null) return@removeAll false
                renamedFrom[old.id] = old.displayName()
                toReplace[replacement.displayName()] = old
                true
            }
        }

        Logs.d("toDelete profiles: ${toDelete.size}")
        Logs.d("toReplace profiles: ${toReplace.size}")

        // 分组删除的检查移入下面的事务里，与写入保持原子
        val toInsert = ArrayList<ProxyEntity>()
        val toUpdate = ArrayList<ProxyEntity>()
        // reorder-only rows: applied as a userOrder column update below, so
        // status/ping/error/tx/rx written during the download are not rolled back
        val toReorder = ArrayList<ProxyEntity>()
        val added = mutableListOf<String>()
        val updated = mutableMapOf<String, String>()
        // 节点 id → 它在 updated 里的条目（旧名 to 新名）：事务里跳过的更新要从报告里撤掉
        val updatedFrom = HashMap<Long, Pair<String, String>>()
        // 事务里会去掉期间已不在本组的节点，报告以那时为准
        var deleted = toDelete.map { it.displayName() }

        var userOrder = 1L
        var changed = toDelete.size
        for ((name, bean) in nameMap.entries) {
            if (toReplace.contains(name)) {
                val entity = toReplace[name]!!
                val existsBean = entity.requireBean()
                // 比较用副本；事务内要将原始订阅值与当时的本地设置重新合并。
                val merged = if (bean is AnyTLSBean) bean.clone() else bean
                merged.preserveSubscriptionOverridesFrom(existsBean)
                // Apply the subscription order even when the content also changed,
                // otherwise a reordered+edited node stays at its old position.
                val reordered = entity.userOrder != userOrder
                entity.userOrder = userOrder
                when {
                    entity.displayName() != name || existsBean != merged -> {
                        changed++
                        // putBean 之前取旧名：改名节点在报告里显示 旧名 => 新名
                        val oldName = entity.displayName()
                        entity.putBean(bean)
                        toUpdate.add(entity)
                        updated[oldName] = name
                        updatedFrom[entity.id] = oldName to name

                        Logs.d("Updated profile #$userOrder")
                    }

                    reordered -> {
                        // 纯重排也是变化，否则 changed==0 时误报“没有差异”
                        changed++
                        toReorder.add(entity)

                        Logs.d("Reordered profile #$userOrder")
                    }

                    else -> {
                        Logs.d("Ignored profile #$userOrder")
                    }
                }
            } else {
                changed++
                toInsert.add(ProxyEntity(
                    groupId = proxyGroup.id, userOrder = userOrder
                ).apply {
                    putBean(bean)
                })
                added.add(name)
                Logs.d("Inserted profile #$userOrder")
            }
            userOrder++
        }

        // 写入整体放在一个事务里：进程在写入中途死亡不会留下新旧两套节点并存。
        // 通知 UI 的回调（finishUpdate / onUpdateSuccess）必须留在事务外
        val updatedGroup = SagerDatabase.instance.runInTransaction(Callable {
            // 期间恢复过备份就整次放弃（回滚，不写节点也不写 lastUpdated）：恢复按备份原 id 插回，下面按 id 的
            // 删除 / 覆写 / 改序号会落到恢复出的行上。先于分组存在与订阅身份的检查：恢复后这两项的结果都不再有意义
            if (isDataRestoredSince(startedGeneration, SagerDatabase.dataGeneration())) {
                throw DataRestoredDuringUpdateException(proxyGroup.id)
            }
            // 下载期间分组可能已被删除，继续写入会留下指向不存在分组的孤儿节点
            val checkedGroup = SagerDatabase.groupDao.getById(proxyGroup.id)
                ?: error("Group ${proxyGroup.id} was deleted during the update")
            // 编辑器保存不拿更新锁，自动更新又在另一个进程里跑：只能在事务里比对。
            // 订阅被改过就整次放弃（回滚，不写节点也不写 lastUpdated），否则旧订阅的
            // 节点会写进已改成新订阅的分组，旧的 lastUpdated 还会推迟新订阅的首次自动更新
            val dnsSourceChanged = (checkedGroup.subscription?.nameserverFromSubscription == true) != startedNameserverFromSubscription
            if (isSubscriptionSuperseded(startedIdentity, checkedGroup) ||
                (clearSubscriptionNameserver && startedIdentity.forceResolve == true && dnsSourceChanged)) {
                throw SubscriptionSupersededException(proxyGroup.id)
            }
            // toDelete / toUpdate / toReorder 按更新开始时的快照算出，提交时只处理此刻仍在本组的节点。
            // 界面不提供把订阅组节点移出的入口，这里是兜底：期间被删的节点不再报成本次删除；
            // 恢复备份后同一 id 落到别组的行，不会被按 id 删除、覆写或改序号
            val inGroup = SagerDatabase.proxyDao.getIdsByGroup(proxyGroup.id).toHashSet()
            val deletable = toDelete.filter { it.id in inGroup }
            deleted = deletable.map { it.displayName() }
            changed -= toDelete.size - deletable.size

            SagerDatabase.proxyDao.insert(toInsert)

            // toUpdate 是下载 / 解析之前读的快照，整行写回会把这期间落库的 status / ping / error / tx / rx
            //（测速、流量落库）回滚掉。所以在事务里逐行重读，只写回订阅更新负责的列：配置列（type / core /
            // 各 bean）与 userOrder
            var updatedCount = 0
            for (entity in toUpdate) {
                val current = if (entity.id in inGroup) SagerDatabase.proxyDao.getById(entity.id) else null
                val updatedBean = entity.requireBean()
                // 改名依赖旧行的身份。期间若有人移动、编辑或删除该节点，回滚本轮更新。
                val oldName = renamedFrom[entity.id]
                if (oldName != null && (current == null || current.displayName() != oldName || current.requireBean() != updatedBean)) {
                    throw SubscriptionSupersededException(proxyGroup.id)
                }
                if (current == null) {
                    // 期间已不在本组，没有更新：与删除一样不计入变化，也不出现在报告里
                    changed--
                    updatedFrom[entity.id]?.let { (oldName, name) -> if (updated[oldName] == name) updated.remove(oldName) }
                    continue
                }
                val before = ProxyConfigSnapshot(current)
                // 下载期间用户可能改过覆写与证书策略，合并时再从事务内的新鲜行读取。
                current.replaceSubscriptionBean(updatedBean)
                // 合并了自定义覆写之后配置仍不同才清测速状态：旧结果对不上新配置，没变的节点保留
                updatedCount += SagerDatabase.proxyDao.updateConfigResettingStatus(before, current)
                SagerDatabase.proxyDao.updateOrder(current.id, entity.userOrder)
            }
            Logs.d("Updated profiles: $updatedCount")

            for (entity in toReorder) {
                if (entity.id in inGroup) SagerDatabase.proxyDao.updateOrder(entity.id, entity.userOrder) else changed--
            }

            SagerDatabase.proxyDao.deleteProxy(deletable).also {
                Logs.d("Deleted profiles: $it")
            }
            // 本组可能引用刚删除的节点，也可能留有旧版写回的悬空引用。以清理后的行完成更新。
            val hasGroupProxy = checkedGroup.frontProxy > 0 || checkedGroup.landingProxy > 0
            val currentGroup = if (deletable.isNotEmpty() || hasGroupProxy) {
                GroupManager.resetDanglingGroupProxies()
                checkNotNull(SagerDatabase.groupDao.getById(proxyGroup.id))
            } else checkedGroup

            val existCount = SagerDatabase.proxyDao.countByGroup(proxyGroup.id).toInt()

            if (existCount != proxies.size) {
                Logs.e("Exist profiles: $existCount, new profiles: ${proxies.size}")
            }

            subscription.lastUpdated = System.currentTimeMillis() / 1000
            // 写回以事务内的分组为准，下载期间用户手改的名字、DNS 及其来源优先。
            if (remoteGroupName != null && currentGroup.name == startedName) currentGroup.name = remoteGroupName
            val currentSubscription = checkNotNull(currentGroup.subscription)
            if (currentGroup.proxyServerNameserver == startedNameserver && !dnsSourceChanged) {
                if (subscriptionNameserver != null) {
                    currentGroup.proxyServerNameserver = subscriptionNameserver
                    currentSubscription.nameserverFromSubscription = true
                } else if (clearSubscriptionNameserver && startedNameserverFromSubscription) {
                    currentGroup.proxyServerNameserver = ""
                    currentSubscription.nameserverFromSubscription = false
                }
            }
            currentSubscription.lastUpdated = subscription.lastUpdated
            currentSubscription.subscriptionUserinfo = subscription.subscriptionUserinfo
            currentSubscription.bytesUsed = subscription.bytesUsed
            currentSubscription.bytesRemaining = subscription.bytesRemaining
            currentSubscription.expiryDate = subscription.expiryDate
            SagerDatabase.groupDao.updateGroup(currentGroup)
            currentGroup
        })
        // DataStore 写的是 PublicDatabase（独立库文件），不加入上面的
        // SagerDatabase 事务；挪到事务成功后执行，避免回滚留下「选择已清、
        // 节点未删」的中间态
        ProfileManager.clearSelectedProxyIfGone()
        userInterface?.onUpdateSuccess(
            updatedGroup, changed, added, updated, deleted, duplicate, byUser
        )
    }

    // onClashYaml：clash YAML 根节点载入成功时回调（无论节点解析成败），
    // doUpdate 借它读 dns 段，免得把整份订阅再解析一遍。
    // base64Depth 是内部递归深度：base64 整段编码的订阅解开后重跑一次本函数，
    // 只此一层，防无限递归
    suspend fun parseRaw(
        text: String,
        fileName: String = "",
        base64Depth: Int = 0,
        onClashYaml: (Map<*, *>) -> Unit = {},
    ): List<AbstractBean>? {

        require(text.length <= MAX_IMPORT_BYTES) { "Import exceeds size limit" }

        // 原文含 "proxies:" 只说明可能是 Clash：YAML 载入成功且有顶层 proxies 列表才按 Clash 处理。
        // 载入失败或没有 proxies 列表（WireGuard 配置的注释、链接备注、JSON 正文里恰好有这段字）时接着试其他格式
        var yamlWithoutProxies = false
        if (text.contains("proxies:")) {
            // clash & meta
            try {
                val yaml = loadClashYaml(text)
                val result = try {
                    parseClash(yaml)
                } catch (e: ClashNoProxiesException) {
                    yamlWithoutProxies = true
                    null
                }
                if (result != null) {
                    // 确认是 Clash 才交出根节点（订阅更新据此读 dns 段、判断是否清掉订阅写入的节点 DNS）
                    onClashYaml(yaml)
                    val summary = ClashImportSummary.of(result.nodes)
                    // 所有入口（订阅更新、剪贴板 / 文件 / ZIP、扫码）都经这里写一次日志
                    summary.logText().takeIf { it.isNotEmpty() }?.let { Logs.i(it) }
                    // 一个节点都没导入：抛给调用方（订阅更新的失败提示、ZIP 导入的 ImportBatch）
                    return result.beans.takeIf { it.isNotEmpty() } ?: throw ClashImportException(summary)
                }
            } catch (e: YAMLException) {
                Logs.w("Subscription parsing failed: ${e.javaClass.simpleName}")
            }
        }
        if (text.contains("[Interface]") && text.lineSequence().any { it.trim() == "[Interface]" }) {
            return parseWireGuard(text).also { beans ->
                if (fileName.isBlank()) return@also
                // 每个 peer 是一个节点，用序号区分同一个隧道文件的多个 peer。
                val tunnel = fileName.removeSuffix(".conf")
                beans.forEachIndexed { index, bean ->
                    bean.name = if (beans.size == 1) tunnel else "$tunnel (${index + 1})"
                }
            }
        }

        try {
            val json = JSONTokener(text.checkJsonNesting()).nextValue()
            // An unrecognized JSON object (an API error body served with 200, an
            // unsupported schema) must fall through like every other path, not
            // come back as "0 nodes": doUpdate would delete the whole group.
            parseJSON(json).takeIf { it.isNotEmpty() }?.let { return it }
        } catch (ignored: Exception) {
        }

        try {
            val decoded = text.decodeBase64UrlSafe()
            // 整段 base64 编码的订阅（Clash YAML 常被整体编码）：解码文本重跑
            // 一次原始解析（含 Clash 判定），限一层
            if (base64Depth == 0) {
                parseRaw(decoded, fileName, base64Depth = 1, onClashYaml = onClashYaml)?.let { return it }
            }
            return parseProxies(decoded).takeIf { it.isNotEmpty() }
                ?: error("Not found")
        } catch (e: ClashImportException) {
            // 解码后认准了格式、却一个节点都没导入：把原因报给用户，而不是笼统的「没找到节点」
            throw e
        } catch (e: UnsupportedTransportException) {
            throw e
        } catch (e: Exception) {
            Logs.w("Subscription parsing failed: ${e.javaClass.simpleName}")
        }

        try {
            return parseProxies(text).takeIf { it.isNotEmpty() } ?: error("Not found")
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (e: UnsupportedTransportException) {
            // 分享链接全因传输方式不支持被拒：把原因报给用户，而不是笼统的「没找到节点」
            throw e
        } catch (e: ClashImportException) {
            throw e
        } catch (ignored: Exception) {
        }

        // 其他格式也没认出来：原文是带 proxies 键、却没有节点列表的 YAML，报得具体些
        if (yamlWithoutProxies) error(app.getString(R.string.no_proxies_found_in_file))
        return null
    }

    // mihomo/clash 订阅里 dns.proxy-server-nameserver（或顶层同名字段）的地址列表，
    // 每行一个；缺省时按 mihomo 语义回退 dns.nameserver（节点域名用它解析）。
    // mihomo 特有的 system 值对 sing-box 无意义，直接丢弃；回环/未指定地址
    // （如指向 mihomo 自身 dns.listen 的 127.0.0.1:7874）出了原核心就是死地址，同样丢弃；
    // #h3 之类 mihomo 私有后缀也一并剥掉，否则会漏进 sing-box 的 DoH path。
    // 候选键按优先级逐个尝试：proxy-server-nameserver 存在但过滤后为空时
    // 同样回退 nameserver —— mihomo 语义里前者的上游就是后者。
    // 入参是 parseRaw 载入的 clash YAML 根节点，没有（非 clash 订阅或 YAML 无效）时返回 null
    fun parseProxyServerNameserver(yaml: Map<*, *>?): String? {
        if (yaml == null) return null
        return try {
            val dns = yaml["dns"] as? Map<*, *>
            listOfNotNull(
                dns?.get("proxy-server-nameserver"),
                yaml["proxy-server-nameserver"],
                dns?.get("nameserver")
            ).firstNotNullOfOrNull { candidate ->
                val entries = when (candidate) {
                    is List<*> -> candidate.mapNotNull { it?.toString() }
                    is String -> listOf(candidate)
                    else -> emptyList()
                }
                entries.joinToString("\n").usableNameservers()
                    .joinToString("\n")
                    .takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Logs.w("Subscription DNS parsing failed: ${e.javaClass.simpleName}")
            null
        }
    }
}
