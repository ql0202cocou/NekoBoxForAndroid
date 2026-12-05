package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.MAX_IMPORT_BYTES
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.checkJsonNesting
import io.nekohasekai.sagernet.ktx.lockFile
import io.nekohasekai.sagernet.ktx.readBytesLimited
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

// 一次备份恢复横跨两个 Room 数据库，也就是两个事务。选中的、已校验过的备份
// 在第一次提交之前先暂存在这里；两次提交之间进程被杀的话，下次任一进程启动时
// 会重放（replay）它，所以配置和设置不会停在只恢复了一半的状态。
// 应用备份的做法是先重置再插入，因此重放可以安全地重复执行。
class RestoreJournal(private val dir: File, private val lockFile: File) {

    class IncompleteReplacementException : Exception()

    // DISCARDED：显式重试时日志读不出或选区无效，无法重放，已删除
    enum class Result { NONE, REPLAYED, PENDING, DISCARDED }

    companion object {
        const val MAX_ATTEMPTS = 3
        private const val MAX_JOURNAL_BYTES = MAX_IMPORT_BYTES + 256
        private val sections = setOf("profiles", "rules", "settings")

        val default by lazy {
            RestoreJournal(File(app.filesDir, "restore"), File(app.filesDir, "restore.lock"))
        }
    }

    private val pending get() = File(dir, "pending.json")

    // 自动重放次数耗尽的标记，只是缓存：次数以日志里的 attempts 为准。有它时冷启动不再读取、
    // 解析整份日志（最大约 32 MiB）才得出 PENDING。暂存新日志前先删它，标记就不会挂到新日志上
    private val exhausted get() = File(dir, "pending.exhausted")

    // 旧版本放弃重放后把日志改名留在这里「供诊断」：含全部节点凭证的明文备份，
    // 没有任何代码再读它。下次暂存时清除旧版本留下的副本。
    private val legacyFailed get() = File(dir, "pending.failed.json")

    fun isPending(): Boolean = pending.exists()

    // 返回是否替换了已有的恢复日志。只有覆盖所有待恢复部分的新导入才能接手。
    fun stage(backup: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean): Boolean {
        val wasPending = isPending()
        val payload = JSONObject().apply {
            put("attempts", 0)
            put("profiles", profile)
            put("rules", rule)
            put("settings", setting)
            put("backup", backup)
        }
        val selected = requireNotNull(payload.selectedSections()) { "Invalid restore sections" }
        if (wasPending) {
            // 原日志的范围不明时，只有三项齐全的新备份才覆盖所有可能已经提交的数据。
            val required = readPending()?.selectedSections() ?: sections
            if (!selected.containsAll(required)) throw IncompleteReplacementException()
        }
        // 先删标记再写日志：中途被杀时最多让旧日志多读一次，不会让新日志被当成已耗尽
        if (exhausted.exists() && !exhausted.delete()) throw IOException("Cannot reset restore journal state")
        write(payload)
        legacyFailed.delete()
        return wasPending
    }

    private fun JSONObject.selectedSections(): Set<String>? {
        val backup = optJSONObject("backup") ?: return null
        if (backup.optInt("version") != 1 || sections.any { opt(it) !is Boolean }) return null
        // 老版本可能把隐藏的复选框也记成 true，仅恢复文件实际包含的部分。
        val selected = sections.filterTo(mutableSetOf()) { getBoolean(it) && backup.has(it) }
        if (selected.isEmpty() || selected.any { backup.optJSONArray(it) == null }) return null
        if (getBoolean("profiles") && backup.has("groups") != backup.has("profiles")) return null
        if ("profiles" in selected && backup.optJSONArray("groups") == null) return null
        return selected
    }

    private fun readPending(): JSONObject? = try {
        // 已通过导入大小与深度检查的备份，在日志里多一层对象及固定的状态字段。
        JSONObject(pending.inputStream().use {
            it.readBytesLimited(MAX_JOURNAL_BYTES).toString(Charsets.UTF_8).checkJsonNesting(65)
        })
    } catch (e: Exception) {
        Logs.w("Restore journal unreadable: ${e.javaClass.simpleName}")
        null
    }

    fun clear() {
        if (pending.exists() && !pending.delete()) throw IOException("Cannot clear restore journal")
        // 没有日志时标记不起作用（completePending 先查日志），删不掉也无妨，下次暂存前会再删
        exhausted.delete()
    }

    private fun markExhausted() {
        try {
            exhausted.createNewFile()
        } catch (e: IOException) {
            Logs.w("Cannot mark restore journal exhausted: ${e.javaClass.simpleName}")
        }
    }

    // 与安装标记共用的跨进程文件锁：main 和 :bg 都会跑启动检查，
    // 阻塞式的锁让后到的那个等着。
    fun <T> withLock(block: () -> T): T = lockFile(lockFile, block)

    // 启动时重放。`apply` 负责解码并提交暂存的备份；失败的话日志留给下次启动，
    // 达到上限后保留唯一的恢复来源，只有备份页发起的显式重试才再提交。
    // 读不出或选区无效的日志永远无法重放，留着只会一直挡住服务启动：自动重放保留它，
    // 显式重试时删除并返回 DISCARDED，由用户另行导入完整备份。
    fun completePending(retry: Boolean = false, apply: (JSONObject, Boolean, Boolean, Boolean) -> Unit): Result {
        if (!isPending()) return Result.NONE
        return withLock {
            if (!isPending()) return@withLock Result.NONE
            if (!retry && exhausted.exists()) return@withLock Result.PENDING
            val selected = readPending()?.let { payload -> payload.selectedSections()?.let { payload to it } }
                ?: return@withLock if (retry) {
                    clear()
                    Result.DISCARDED
                } else Result.PENDING
            val (payload, sections) = selected
            // 先计一次尝试再应用：崩溃循环必须能终止。
            val previous = payload.optInt("attempts", 0)
            // 第 MAX_ATTEMPTS 次尝试中途被杀时没来得及写标记，在这里补上
            if (previous >= MAX_ATTEMPTS && !retry) {
                markExhausted()
                return@withLock Result.PENDING
            }
            val attempts = previous.coerceIn(0, MAX_ATTEMPTS - 1) + 1
            try {
                if (attempts != previous) {
                    payload.put("attempts", attempts)
                    write(payload)
                }
                apply(
                    payload.getJSONObject("backup"),
                    "profiles" in sections,
                    "rules" in sections,
                    "settings" in sections,
                )
            } catch (e: Exception) {
                Logs.w("Restore replay failed (attempt $attempts): ${e.javaClass.simpleName}")
                if (attempts >= MAX_ATTEMPTS) markExhausted()
                return@withLock Result.PENDING
            }
            try {
                clear()
            } catch (e: IOException) {
                // 两次提交都已成功，只是删不掉日志：数据一致，不算失败的重放，也不标记耗尽；
                // 日志还在就仍挡住启动，下次重放（可重复执行）后再删
                Logs.w("Restore replay committed, journal not cleared: ${e.javaClass.simpleName}")
                return@withLock Result.PENDING
            }
            Result.REPLAYED
        }
    }

    // 临时文件 + fsync + 重命名：日志要么完整，要么不存在。
    private fun write(payload: JSONObject) {
        dir.mkdirs()
        val tmp = File(dir, "pending.json.tmp")
        try {
            FileOutputStream(tmp).use {
                val bytes = payload.toString().toByteArray()
                if (bytes.size > MAX_JOURNAL_BYTES) throw IOException("Restore journal exceeds size limit")
                it.write(bytes)
                it.fd.sync()
            }
            if (!tmp.renameTo(pending)) throw IOException("Cannot stage restore journal")
        } finally {
            tmp.delete()
        }
    }
}
