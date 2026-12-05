package io.nekohasekai.sagernet.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.TrafficIncrement
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.Callable
import android.database.SQLException
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

// A database that cannot be opened is an I/O failure for the caller; any
// other SQL failure is logged and reads as "no such row".
internal inline fun <T> guardedRead(fallback: T, read: () -> T): T = try {
    read()
} catch (ex: SQLiteCantOpenDatabaseException) {
    throw IOException(ex)
} catch (ex: SQLException) {
    Logs.w(ex)
    fallback
}

// 流量和订阅只关心节点世代；启动登记与选择回调还要识别规则或设置的替换。
data class RunGeneration(val profiles: Long, val config: Long)

object ProfileManager {

    interface Listener {
        suspend fun onAdd(profile: ProxyEntity)
        suspend fun onUpdated(data: TrafficData)
        suspend fun onUpdated(profile: ProxyEntity)
        suspend fun onRemoved(groupId: Long, profileId: Long)
    }

    interface RuleListener {
        suspend fun onAdd(rule: RuleEntity)
        suspend fun onUpdated(rule: RuleEntity)
        suspend fun onRemoved(ruleId: Long)
        suspend fun onCleared()
    }

    // copy-on-write: iteration walks a snapshot, so a listener may add or
    // remove listeners while being notified
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val ruleListeners = CopyOnWriteArrayList<RuleListener>()

    private suspend fun iterator(what: suspend Listener.() -> Unit) = listeners.notifyEach(what)

    private suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) = ruleListeners.notifyEach(what)

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun addListener(listener: RuleListener) {
        ruleListeners.add(listener)
    }

    fun removeListener(listener: RuleListener) {
        ruleListeners.remove(listener)
    }

    suspend fun createProfile(groupId: Long, bean: AbstractBean, core: Int = 0): ProxyEntity =
        createProfiles(groupId, listOf(bean), core).single()

    // 批量导入：整批一个事务、只查一次 nextOrder，userOrder 依次递增；
    // 写完后逐个发 onAdd，与单个创建的通知相同
    suspend fun createProfiles(
        groupId: Long, beans: List<AbstractBean>, core: Int = 0,
    ): List<ProxyEntity> {
        // 默认值与实体构造不必占着事务。Kryo 序列化仍在事务内：它发生在
        // addProxy 插入时的 Room TypeConverter 里，putBean 只是赋值
        val profiles = beans.map { bean ->
            bean.applyDefaultValues()
            ProxyEntity(groupId = groupId).apply {
                id = 0
                this.core = core
                putBean(bean)
            }
        }
        SagerDatabase.instance.runInTransaction {
            var order = SagerDatabase.proxyDao.nextOrder(groupId) ?: 1
            for (profile in profiles) {
                profile.userOrder = order++
                profile.id = SagerDatabase.proxyDao.addProxy(profile)
            }
        }
        for (profile in profiles) iterator { onAdd(profile) }
        return profiles
    }

    // 返回 false：这一行已不在库里（例如编辑期间被订阅更新删掉），什么都没写。
    // 配置（type / core / bean 内容，见 ProxyConfigSnapshot）真的变了才把测速状态清零：旧的「可用 xx ms」
    // 对不上新配置；没变（只改了名字等）不动。读旧行、写配置、清状态在同一个事务里，写的仍是按列的部分更新
    suspend fun updateProfile(profile: ProxyEntity): Boolean {
        val written = SagerDatabase.instance.runInTransaction(Callable {
            val old = SagerDatabase.proxyDao.getById(profile.id) ?: return@Callable false
            SagerDatabase.proxyDao.updateConfigResettingStatus(ProxyConfigSnapshot(old), profile) > 0
        })
        if (!written) return false
        val current = SagerDatabase.proxyDao.getById(profile.id) ?: return true
        iterator { onUpdated(current) }
        return true
    }

    suspend fun moveProfile(profileId: Long, groupId: Long): ProxyEntity? {
        val current = SagerDatabase.instance.runInTransaction(Callable {
            val old = SagerDatabase.proxyDao.getById(profileId) ?: return@Callable null
            if (old.groupId == groupId) return@Callable old
            // 分配末尾序号与移动在同一事务内，避免和其它移动或新增取到相同序号。
            // 只写归属与排序列，不覆盖编辑、流量或测速结果。
            val order = SagerDatabase.proxyDao.nextOrder(groupId) ?: 1
            if (SagerDatabase.proxyDao.updateGroupAndOrder(profileId, groupId, order) == 0) return@Callable null
            SagerDatabase.proxyDao.getById(profileId)
        }) ?: return null
        iterator { onUpdated(current) }
        return current
    }

    // Snapshot-safe partial writes: the entity may have been read at VPN/test
    // start, so only the columns this caller owns go back to the DB.

    private fun readTrafficEpochs(ids: Collection<Long>): Map<Long, Long> =
        SagerDatabase.proxyDao.getTrafficEpochs(ids.toList()).associate { it.id to it.trafficEpoch }

    // 广播只提示哪些节点需要同步。延迟、重复或恢复前发出的广播都以当前库为准。
    fun trafficClearEpochs(ids: LongArray, generation: Long): Map<Long, Long> =
        SagerDatabase.instance.runInTransaction(Callable {
            if (SagerDatabase.dataGeneration() == generation) readTrafficEpochs(ids.asList()) else emptyMap()
        })

    // 对整批增量只开一个事务。返回已清零节点的最新版本，即使广播丢失也能恢复后续记账。
    fun persistTrafficIncrements(increments: Collection<TrafficIncrement>, generation: Long): Map<Long, Long> {
        if (increments.isEmpty()) return emptyMap()
        return SagerDatabase.instance.runInTransaction(Callable {
            if (SagerDatabase.dataGeneration() != generation) return@Callable emptyMap()
            val stale = ArrayList<Long>()
            for (t in increments) {
                if (SagerDatabase.proxyDao.addTraffic(t.id, t.tx, t.rx, t.epoch) == 0) stale += t.id
            }
            readTrafficEpochs(stale)
        })
    }

    // 节点与世代号在同一事务里读取，不能把恢复前的节点配上恢复后的世代号。
    fun getProfileForRun(id: Long): Pair<ProxyEntity, Long>? = guardedRead(null) {
        SagerDatabase.instance.runInTransaction(Callable {
            SagerDatabase.proxyDao.getById(id)?.let { it to SagerDatabase.dataGeneration() }
        })
    }

    fun selectedProfileForRun(): Pair<ProxyEntity, RunGeneration>? = RestoreJournal.default.withLock {
        getProfileForRun(DataStore.selectedProxy)?.let { (profile, generation) ->
            profile to RunGeneration(generation, DataStore.configRestoreGeneration)
        }
    }

    // 恢复会在两库之间复用节点 id。与暂存、提交和重放共用锁，在写入前复核实例和世代。
    internal fun recordRunningProfile(
        id: Long, generation: RunGeneration, selectorChange: Boolean, isCurrent: () -> Boolean,
    ): Pair<ProxyEntity, Long>? {
        val journal = RestoreJournal.default
        return journal.withLock {
            if (journal.isPending()) return@withLock null
            val (profile, currentGeneration) = getProfileForRun(id) ?: return@withLock null
            val storedGeneration = RunGeneration(currentGeneration, DataStore.configRestoreGeneration)
            if (generation != storedGeneration || !isCurrent()) return@withLock null
            val previous = PublicDatabase.instance.runInTransaction(Callable {
                val previousId = DataStore.currentProfile
                if (selectorChange) DataStore.selectedProxy = id
                DataStore.currentProfile = id
                previousId
            })
            profile to previous
        }
    }

    // 测速结果落库：逐行核对配置仍是被测时的才写（见 updateTestResult），整批一个事务。
    // 不发逐行更新：调用方测完整组后自己整组刷新一次
    suspend fun updateTestResults(results: List<ProxyEntity>) {
        if (results.isEmpty()) return
        SagerDatabase.instance.runInTransaction {
            for (result in results) SagerDatabase.proxyDao.updateTestResult(result)
        }
    }

    // 只写测试状态列，不核对配置，整批一个事务。现在只有界面清除测速结果（ProfileRepository.clearTestResults）调用；
    // 测速结果走 updateTestResults。不发逐行更新：调用方自己刷新
    suspend fun updateStatus(profiles: List<ProxyEntity>) {
        if (profiles.isEmpty()) return
        SagerDatabase.instance.runInTransaction {
            for (profile in profiles) {
                SagerDatabase.proxyDao.updateStatus(
                    profile.id, profile.status, profile.ping, profile.error
                )
            }
        }
    }

    // 拖拽排好的 userOrder 落库：只写这一列，整批一个事务（同
    // GroupManager.updateUserOrders），逐行独立提交会产生 N 次 commit
    fun updateUserOrders(profiles: Collection<ProxyEntity>) {
        if (profiles.isEmpty()) return
        SagerDatabase.instance.runInTransaction {
            for (profile in profiles) {
                SagerDatabase.proxyDao.updateOrder(profile.id, profile.userOrder)
            }
        }
    }

    // 选中节点指向的行已不存在时清掉选择；在删除行之后调用，调用处不必各自
    // 匹配删除列表。不清的话下次 reload 时 getProfile(selectedProxy) 返回
    // null，VPN 静默停止。后台订阅更新删旧节点时，前台可能已改选别的节点：
    // 只在设置仍是读到的那个 id 时清零，不覆盖期间的新选择
    fun clearSelectedProxyIfGone() {
        val stored = DataStore.configurationStore.getPair(Key.PROFILE_ID) ?: return
        val selected = stored.long ?: return
        if (selected > 0L && SagerDatabase.proxyDao.getById(selected) == null) {
            DataStore.configurationStore.replaceLongIf(Key.PROFILE_ID, stored, 0L)
        }
    }

    // 整批删除与修正包在一个事务里，每个实际受影响的组只整理一次：逐行自动提交
    // 在进程中途死亡时留下删了一半的批次，且 fixups 不会执行，其他分组的
    // front/landingProxy 悬挂残留。监听器通知留在事务提交后
    suspend fun deleteProfiles(profileIds: Collection<Long>) {
        if (profileIds.isEmpty()) return
        val removed = ArrayList<ProxyGroupRef>(profileIds.size)
        SagerDatabase.instance.runInTransaction {
            // 确认框、撤销窗口里的快照可能已过期，按事务内的当前分组整理和通知；
            // 已不存在的行跳过，通知沿用调用方的顺序。
            val current = SagerDatabase.proxyDao.getGroupRefs(profileIds.toList()).associateBy { it.id }
            profileIds.distinct().mapNotNullTo(removed) { current[it] }
            SagerDatabase.proxyDao.deleteByIds(removed.map { it.id })
            GroupManager.resetDanglingGroupProxies()
            for (groupId in removed.map { it.groupId }.distinct()) {
                if (SagerDatabase.proxyDao.countByGroup(groupId) > 1) {
                    GroupManager.rearrange(groupId)
                }
            }
        }
        // DataStore 写的是 PublicDatabase，放在 SagerDatabase 事务外
        clearSelectedProxyIfGone()
        for (profile in removed) iterator { onRemoved(profile.groupId, profile.id) }
    }

    fun getProfile(profileId: Long): ProxyEntity? {
        if (profileId == 0L) return null
        return guardedRead(null) { SagerDatabase.proxyDao.getById(profileId) }
    }

    fun getProfiles(profileIds: List<Long>): List<ProxyEntity> {
        if (profileIds.isEmpty()) return listOf()
        return guardedRead(listOf()) { SagerDatabase.proxyDao.getEntities(profileIds) }
    }

    // postUpdate: post to listeners, don't change the DB

    // 只发通知，重读失败不该让调用方崩溃：库打不开时 getProfile 抛 IOException（guardedRead 契约），
    // 记日志后放弃这次通知，与「这一行已不在」同样处理
    suspend fun postUpdate(profileId: Long) {
        val profile = try {
            getProfile(profileId)
        } catch (e: IOException) {
            Logs.w(e)
            null
        }
        postUpdate(profile ?: return)
    }

    suspend fun postUpdate(profile: ProxyEntity) {
        iterator { onUpdated(profile) }
    }

    // 主进程收到的最近一次实时流量。TrafficLooper 只推变化项，列表整组重读或
    // 新建页面时，没变化的行要从这里取值，否则会退回库里的旧值
    val liveTraffic = ConcurrentHashMap<Long, TrafficData>()

    suspend fun postUpdate(data: TrafficData) {
        liveTraffic[data.id] = data
        iterator { onUpdated(data) }
    }

    suspend fun createRule(rule: RuleEntity, post: Boolean = true): RuleEntity {
        SagerDatabase.instance.runInTransaction {
            rule.userOrder = SagerDatabase.rulesDao.nextOrder() ?: 1
            rule.id = SagerDatabase.rulesDao.createRule(rule)
        }
        if (post) {
            ruleIterator { onAdd(rule) }
        }
        return rule
    }

    suspend fun updateRule(rule: RuleEntity) {
        val updated = SagerDatabase.instance.runInTransaction(Callable {
            val current = SagerDatabase.rulesDao.getById(rule.id) ?: return@Callable false
            rule.userOrder = current.userOrder
            SagerDatabase.rulesDao.updateRule(rule)
            true
        })
        if (updated) ruleIterator { onUpdated(rule) }
    }

    // 规则版的 updateUserOrders；与下面的开关写入一样不通知 RuleListener
    fun updateRuleOrders(rules: Collection<RuleEntity>) {
        if (rules.isEmpty()) return
        SagerDatabase.instance.runInTransaction {
            for (rule in rules) {
                SagerDatabase.rulesDao.updateOrder(rule.id, rule.userOrder)
            }
        }
    }

    fun updateRuleEnabled(ruleId: Long, enabled: Boolean) {
        SagerDatabase.rulesDao.updateEnabled(ruleId, enabled)
    }

    suspend fun deleteRule(ruleId: Long) {
        SagerDatabase.rulesDao.deleteById(ruleId)
        ruleIterator { onRemoved(ruleId) }
    }

    suspend fun deleteRules(rules: List<RuleEntity>) {
        SagerDatabase.rulesDao.deleteRules(rules)
        ruleIterator {
            rules.forEach {
                onRemoved(it.id)
            }
        }
    }

    suspend fun clearRules() {
        SagerDatabase.rulesDao.reset()
        ruleIterator { onCleared() }
    }

    // 「检查标记-创建默认规则」不是原子的：rulesFirstCreate 为 false 时两个并发
    // 调用会各自创建一整套默认规则，用进程内 Mutex 串行化创建段
    private val defaultRulesMutex = Mutex()

    suspend fun getRules(): List<RuleEntity> {
        if (!DataStore.rulesFirstCreate) defaultRulesMutex.withLock {
            // 等锁期间另一个调用可能已全部建完，锁内复查标记避免重复创建
            if (!DataStore.rulesFirstCreate) createDefaultRules()
        }
        return readWithDistinctOrders(SagerDatabase.rulesDao::allRules, RuleEntity::userOrder) { rule, order ->
            SagerDatabase.rulesDao.updateOrder(rule.id, order)
            rule.userOrder = order
        }
    }

    // 只允许在 defaultRulesMutex 内调用
    private suspend fun createDefaultRules() {
        // 等锁期间前一个调用也可能建到一半失败（标记未置），去重判据用锁内的
        // 最新快照，否则把别人已建的规则再建一遍
        val rules = SagerDatabase.rulesDao.allRules()
        // A previous attempt may have crashed midway through creation;
        // skip the default rules it already created instead of duplicating them.
        suspend fun createDefaultRule(rule: RuleEntity, post: Boolean = true) {
            val exists = rules.any {
                it.port == rule.port && it.network == rule.network &&
                        it.domains == rule.domains && it.ip == rule.ip &&
                        it.outbound == rule.outbound
            }
            if (!exists) createRule(rule, post)
        }
        createDefaultRule(
            RuleEntity(
                name = app.getString(R.string.route_opt_block_quic),
                port = "443",
                network = "udp",
                outbound = -2
            )
        )
        createDefaultRule(
            RuleEntity(
                name = app.getString(R.string.route_opt_block_ads),
                domains = "geosite:category-ads-all",
                outbound = -2
            )
        )
        val fuckedCountry = mutableListOf("cn:中国")
        if (Locale.getDefault().country != Locale.CHINA.country) {
            // 非中文用户
            fuckedCountry += "ir:Iran"
            fuckedCountry += "ru:Russia"
        }
        for (c in fuckedCountry) {
            val country = c.substringBefore(":")
            val displayCountry = c.substringAfter(":")
            //
            if (country == "cn") createDefaultRule(
                RuleEntity(
                    name = app.getString(R.string.route_play_store, displayCountry),
                    domains = "googleapis.cn",
                ), false
            )
            createDefaultRule(
                RuleEntity(
                    name = app.getString(R.string.route_bypass_domain, displayCountry),
                    domains = "geosite:$country",
                    outbound = -1
                ), false
            )
            createDefaultRule(
                RuleEntity(
                    name = app.getString(R.string.route_bypass_ip, displayCountry),
                    ip = "geoip:$country",
                    outbound = -1
                ), false
            )
        }
        // mark only after all default rules were created successfully
        DataStore.rulesFirstCreate = true
    }

}
