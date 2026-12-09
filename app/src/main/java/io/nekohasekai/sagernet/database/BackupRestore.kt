package io.nekohasekai.sagernet.database

import android.os.Parcel
import android.os.Process
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.fmt.parseRulePorts
import io.nekohasekai.sagernet.fmt.beanForType
import io.nekohasekai.sagernet.fmt.normalizedLegacyCore
import io.nekohasekai.sagernet.fmt.preserveLegacyAnyTLSCertificatePolicy
import io.nekohasekai.sagernet.fmt.preserveRemovedMihomoAnyTLSOverride
import io.nekohasekai.sagernet.fmt.upgradeLegacyProfile
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.canonicalizeXhttp
import io.nekohasekai.sagernet.ktx.app
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.io.File

// Decode-then-commit half of a backup import, shared by BackupFragment and the
// startup replay driven by RestoreJournal.
object BackupRestore {

    class Decoded(
        val profiles: List<ProxyEntity>?,
        val groups: List<ProxyGroup>?,
        val rules: List<RuleEntity>?,
        val settings: List<KeyValuePair>?,
        val skipped: Int,
    )

    // Settings that describe this installation rather than the user's preferences:
    // the imported value is dropped and the local one kept.
    private val installationKeys = listOf(Key.CLASH_API_SECRET, Key.LEGACY_ASSETS_MIGRATED)

    // 节点与分组的选中 id 随节点表恢复，规则初始化标记随规则表恢复。服务已停止，不导入运行状态。
    fun mergeSettings(
        imported: List<KeyValuePair>, local: List<KeyValuePair>, profilesImported: Boolean, rulesImported: Boolean,
    ): List<KeyValuePair> {
        val retained = buildSet {
            addAll(installationKeys)
            if (!profilesImported) {
                add(Key.PROFILE_ID)
                add(Key.PROFILE_GROUP)
            }
            if (!rulesImported) add(Key.RULES_FIRST_CREATE)
        }
        val dropped = retained + Key.PROFILE_CURRENT + Key.SETTINGS_RESTORE_GENERATION
        return imported.filterNot { it.key in dropped } + local.filter { it.key in retained }
    }

    // 逐条解开备份里的 Parcel，单条损坏交给调用方计数。
    private inline fun <T> unmarshal(b64: String?, create: (Parcel) -> T): T? = runCatching {
        if (b64 == null) return@runCatching null
        val data = Util.b64Decode(b64)
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(data, 0, data.size)
            parcel.setDataPosition(0)
            create(parcel)
        } finally {
            parcel.recycle()
        }
    }.getOrNull()

    // Decode and validate every selected section before touching either database:
    // a malformed later section must not erase earlier data.
    // 引用断链（BackupIntegrity）抛 BackupIntegrityException，同样发生在写库之前
    fun decode(content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean): Decoded {
        var skipped = 0
        val skippedProfileIds = mutableSetOf<Long>()
        var unknownProfileSkipped = false

        fun <T> decodeArray(key: String, decode: (String?) -> T?): List<T> {
            val result = mutableListOf<T>()
            val array = content.getJSONArray(key)
            for (i in 0 until array.length()) {
                val item = decode(array.get(i) as? String)
                if (item == null) {
                    skipped++
                } else {
                    result.add(item)
                }
            }
            require(array.length() == 0 || result.isNotEmpty()) {
                "$key contains no valid records"
            }
            return result
        }

        val profiles = if (profile && content.has("profiles")) {
            decodeArray("profiles") { encoded ->
                val entity = unmarshal(encoded, ProxyEntity.CREATOR::createFromParcel)
                if (entity == null) {
                    unknownProfileSkipped = true
                    return@decodeArray null
                }
                try {
                    entity.clearHistoricalTestError()
                    val bean = entity.requireBean()
                    (bean as? StandardV2RayBean)?.canonicalizeXhttp()
                    entity
                } catch (_: RuntimeException) {
                    // 整行已解码，只是配置未通过校验。此时能判定哪些引用确实受损。
                    if (entity.id > 0) skippedProfileIds.add(entity.id) else unknownProfileSkipped = true
                    null
                }
            }
        } else null
        val groups = if (profiles != null) {
            decodeArray("groups") { encoded ->
                unmarshal(encoded, ProxyGroup.CREATOR::createFromParcel)
            }
        } else null
        val rules = if (rule && content.has("rules")) {
            decodeArray("rules") { encoded ->
                // 旧版编辑器不校验端口，备份里可能有端口写坏的规则（常是停用的）：按损坏记录跳过并计数，
                // 不拖垮整次恢复；恢复出来的规则因此都能通过构建
                unmarshal(encoded, ParcelizeBridge::createRule)?.takeIf {
                    parseRulePorts(it.port) != null && parseRulePorts(it.sourcePort) != null
                }
            }
        } else null
        val settings = if (setting && content.has("settings")) {
            decodeArray("settings") { encoded ->
                unmarshal(encoded) {
                    KeyValuePair.CREATOR.createFromParcel(it).also { pair -> pair.validate() }
                }
            }
        } else null
        require(profiles != null || rules != null || settings != null) { "No backup sections selected" }
        // 设置表以键为主键、按普通插入写：重复键要到第二次提交才失败（节点库已提交、要补偿），在写库前拒绝
        require(settings == null || settings.distinctBy { it.key }.size == settings.size) { "settings contains duplicate keys" }
        // 被跳过的损坏记录若被别处引用，恢复出来就是断链（节点成了孤儿、链缺成员等）：整体拒绝，不写库
        val breaks = BackupIntegrity.check(profiles, groups, rules, if (unknownProfileSkipped) null else skippedProfileIds)
        if (breaks.isNotEmpty()) throw BackupIntegrityException(breaks)
        if (profiles != null && groups != null) BackupIntegrity.clearStaleGroupProxies(profiles, groups)
        // profiles 与 settings 都解出来之后才标注：全局「允许不安全」取哪一份要看这次会不会导入设置。
        // 启动时重放中断的恢复也走这里，结果相同
        profiles?.let { upgradeLegacyProfiles(it) { restoredGlobalAllowInsecure(settings) { DataStore.globalAllowInsecure } } }
        return Decoded(profiles, groups, rules, settings, skipped)
    }

    // K1 之前的备份里还没标注的节点（StandardV2Ray v7 之前写下的 bean，见 legacyUnlabeled）按 K1 的选核就地标注一次
    // （fmt/LegacyProfileUpgrade.kt），core 用实体自己的 core 列，标注完清掉标记。globalAllowInsecure 只在
    // 遇到这样的节点时取一次。返回有改动的节点数。
    // 不是 StandardV2Ray 系的节点没有版本标记，分不出新旧：手动核心值一律按规则 c 规范（AnyTLS 不在 0 / 1 / 3 之内的
    // 改成 sing-box，其余不能选核的协议改回自动）。K1 写出的备份里这些值本来就在范围内，规范是空操作
    fun upgradeLegacyProfiles(profiles: List<ProxyEntity>, globalAllowInsecure: () -> Boolean): Int {
        val global by lazy(globalAllowInsecure)
        var changed = 0
        for (entity in profiles) {
            // 两条规则互斥且都读改 core 前的值：v3 及更早走旧策略迁移（K1 之前的无效核心值原本由 sing-box 承载），
            // v4+ 才补旧覆写的作用对象。
            val beanChanged = entity.anyTLSBean?.let { bean ->
                preserveLegacyAnyTLSCertificatePolicy(bean, normalizedLegacyCore(entity.type, entity.core)) ||
                    preserveRemovedMihomoAnyTLSOverride(bean, entity.core)
            } ?: false
            val bean = entity.beanForType() as? StandardV2RayBean
            if (bean == null) {
                // mihomo 移除后，旧备份里的手动 AnyTLS 核心回到自动。
                val removedMihomo = entity.type == ProxyEntity.TYPE_ANYTLS && entity.core == ProxyEntity.CORE_MIHOMO
                val normalized = if (removedMihomo) ProxyEntity.CORE_AUTO else normalizedLegacyCore(entity.type, entity.core)
                if (normalized != entity.core || beanChanged) {
                    entity.core = normalized
                    changed++
                }
                continue
            }
            if (!bean.legacyUnlabeled) continue
            val upgrade = upgradeLegacyProfile(entity.type, entity.core, bean, global)
            entity.core = upgrade.core
            bean.legacyUnlabeled = false
            if (upgrade.changed) changed++
        }
        return changed
    }

    // 标注用的全局「允许不安全」：这次恢复会导入设置时，导入后本机的设置整表换成备份里的（mergeSettings 不保留
    // 这个键），取备份里的值，没有这个键就是默认的 false；不导入设置时取本机当前值
    fun restoredGlobalAllowInsecure(settings: List<KeyValuePair>?, local: () -> Boolean): Boolean =
        if (settings != null) {
            settings.firstOrNull { it.key == Key.GLOBAL_ALLOW_INSECURE }?.boolean ?: false
        } else {
            local()
        }

    // skipped：重放完成（REPLAYED）时回调一次，给出这次重放跳过的无效记录数；没完成时不回调
    fun replayPending(retry: Boolean = false, skipped: (Int) -> Unit = {}): RestoreJournal.Result {
        var count = 0
        val result = RestoreJournal.default.completePending(retry) { content, profile, rule, setting ->
            val decoded = decode(content, profile, rule, setting)
            commit(decoded, null)
            count = decoded.skipped
        }
        if (result == RestoreJournal.Result.REPLAYED) skipped(count)
        return result
    }

    // Debug-only fault injection for the window between the two commits:
    // `adb shell run-as <package> touch files/debug.restore-crash`.
    private val crashBetweenCommits
        get() = BuildConfig.DEBUG && File(app.filesDir, "debug.restore-crash").exists()

    // Two databases, two transactions. The journal is cleared once both committed, or
    // once the in-process compensation restored the first database; it stays only when
    // that compensation failed too, so the next start replays the backup.
    fun commit(decoded: Decoded, journal: RestoreJournal?) {
        val profiles = decoded.profiles
        val groups = decoded.groups
        val rules = decoded.rules
        val settings = decoded.settings

        // 补偿用的旧数据：在第一次提交的同一事务里、替换之前读，之间不会插进别的提交
        var oldProfiles: List<ProxyEntity>? = null
        var oldGroups: List<ProxyGroup>? = null
        var oldRules: List<RuleEntity>? = null

        fun replaceSagerData(
            newProfiles: List<ProxyEntity>?,
            newGroups: List<ProxyGroup>?,
            newRules: List<RuleEntity>?,
            saveOld: Boolean = false,
        ) {
            SagerDatabase.instance.runInTransaction {
                if (saveOld) {
                    oldProfiles = newProfiles?.let { SagerDatabase.proxyDao.getAll() }
                    oldGroups = newGroups?.let { SagerDatabase.groupDao.allGroups() }
                    oldRules = newRules?.let { SagerDatabase.rulesDao.allRules() }
                }
                if (newProfiles != null && newGroups != null) {
                    // 整表替换会按备份原 id 插回，世代号 +1 让跨过这次替换的订阅更新在提交时整次放弃
                    // （DataGeneration）。恢复（界面导入）、启动重放（RestoreJournal.completePending）、第二次提交
                    // 失败后的补偿回写都经过这里，每次替换节点与分组都 +1：补偿把 id 换回恢复前，期间按恢复后数据
                    // 开始的更新同样作废。只恢复规则不换节点 id，不 +1
                    SagerDatabase.bumpDataGeneration()
                    SagerDatabase.proxyDao.reset()
                    SagerDatabase.proxyDao.insert(newProfiles)
                    SagerDatabase.groupDao.reset()
                    SagerDatabase.groupDao.insert(newGroups)
                }
                if (newRules != null) {
                    SagerDatabase.rulesDao.reset()
                    SagerDatabase.rulesDao.insert(newRules)
                }
            }
        }

        var sagerCommitted = false
        try {
            if (profiles != null || rules != null) {
                replaceSagerData(profiles, groups, rules, saveOld = true)
                sagerCommitted = true
                if (crashBetweenCommits) Process.killProcess(Process.myPid())
            }
            if (settings != null) {
                PublicDatabase.instance.runInTransaction {
                    val dao = PublicDatabase.kvPairDao
                    // 设置世代与本次替换一起提交，不能从备份带入。
                    val nextGeneration = DataStore.configRestoreGeneration + 1
                    val merged = mergeSettings(settings, dao.all(), profiles != null, rules != null)
                    dao.reset()
                    dao.insert(merged)
                    DataStore.configRestoreGeneration = nextGeneration
                    fixDanglingSelections()
                }
            } else if (profiles != null || rules != null) {
                PublicDatabase.instance.runInTransaction {
                    if (profiles != null) fixDanglingSelections()
                    if (rules != null) {
                        // 规则已整体替换。阻止追加默认规则，也让按旧规则建好配置的启动失效。
                        DataStore.rulesFirstCreate = true
                        DataStore.configRestoreGeneration++
                    }
                }
            }
        } catch (failure: Throwable) {
            // Room makes each database transaction atomic. Compensate the
            // already-committed other database if the second commit fails.
            if (sagerCommitted) {
                try {
                    replaceSagerData(oldProfiles, oldGroups, oldRules)
                    journal?.clear()
                } catch (rollbackFailure: Throwable) {
                    failure.addSuppressed(rollbackFailure)
                }
            } else {
                journal?.clear()
            }
            throw failure
        }
        // 两库均已提交。即使清日志失败也只能重放，不能单独补偿首库。
        journal?.clear()
    }

    // Imported selections may reference rows that do not exist here (e.g. a
    // settings-only or profiles-only import): currentGroupId() trusts any
    // positive value and the configuration page would stay blank; the service
    // would try to start a missing profile.
    // 两个清理函数都只读选择、不建分组，可以在 RestoreJournal 文件锁持有
    // 期间（completePending 重放）和 PublicDatabase 事务内安全调用
    private fun fixDanglingSelections() {
        GroupManager.resetSelectedGroupIfGone()
        ProfileManager.clearSelectedProxyIfGone()
    }
}
