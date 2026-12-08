package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import java.util.concurrent.Callable

// 备份导出读取数据的入口。节点、分组、规则在同一个 Room 事务里读完：导出期间别处的写入
// （订阅更新、编辑、删除）不会让三张表互相对不上。设置在另一个数据库（PublicDatabase），
// 跨库没有同一事务，也与这三张表没有引用关系，由 readExportableSettings 单独读。
//
// 线程：阻塞调用，只能在后台线程调用（SagerDatabase 不开 allowMainThreadQueries，主线程调用会被 Room 拒绝）。
// 只读，不通知监听器。
object BackupRepository {

    class Snapshot(
        val profiles: List<ProxyEntity>?,
        val groups: List<ProxyGroup>?,
        val rules: List<RuleEntity>?,
    )

    // 备份的设置节：PublicDatabase 里的全部键值，去掉 Clash API 密钥（凭据，不随备份外传）
    // 与恢复代号（本机恢复流程的内部状态）
    fun readExportableSettings(): List<KeyValuePair> = PublicDatabase.kvPairDao.all().filter {
        it.key != Key.CLASH_API_SECRET && it.key != Key.SETTINGS_RESTORE_GENERATION
    }

    // 单项恢复按原始 id 匹配，预览只统计确实找不到目标的规则行。
    internal fun missingRuleTargets(decoded: BackupRestore.Decoded): Int {
        val profiles = decoded.profiles
        val rules = decoded.rules
        require((profiles == null) != (rules == null))
        val ids = profiles?.mapTo(HashSet()) { it.id } ?: SagerDatabase.proxyDao.allIds().toHashSet()
        val targets = rules?.map { it.outbound } ?: SagerDatabase.rulesDao.profileTargets()
        return targets.count { it > 0 && it !in ids }
    }

    // profile 同时决定节点与分组两张表（备份里它们成对出现）；没选的部分为 null。
    // 两项都没选时不开事务，直接返回 null
    fun readSnapshot(profile: Boolean, rule: Boolean): Snapshot? {
        if (!profile && !rule) return null
        return SagerDatabase.instance.runInTransaction(Callable {
            Snapshot(
                if (profile) SagerDatabase.proxyDao.getAll() else null,
                if (profile) SagerDatabase.groupDao.allGroups() else null,
                if (rule) SagerDatabase.rulesDao.allRules() else null,
            )
        })
    }

}
