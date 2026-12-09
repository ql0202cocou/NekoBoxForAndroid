package io.nekohasekai.sagernet.database

import android.database.sqlite.SQLiteException
import io.nekohasekai.sagernet.database.RestoreJournal.Result
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.uitest.UiTestBase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RestoreJournalReplayTest : UiTestBase() {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun damagedJournalRequiresACompleteReplacement() {
        val dir = temp.newFolder()
        val journal = RestoreJournal(dir, File(temp.root, "restore.lock"))
        val pending = File(dir, "pending.json")
        val rulesOnly = JSONObject().put("version", 1).put("rules", JSONArray())
        val full = JSONObject(rulesOnly.toString()).put("profiles", JSONArray())
            .put("groups", JSONArray()).put("settings", JSONArray())
        val badFlags = """{"profiles":false,"rules":true,"backup":$rulesOnly}"""
        val badGroup = """{"profiles":true,"rules":true,"settings":false,"backup":{"version":1,"profiles":[],"rules":[]}}"""
        for (damaged in listOf("{", "{}", badFlags, badGroup)) {
            pending.writeText(damaged)
            assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> fail() })
            assertThrows(RestoreJournal.IncompleteReplacementException::class.java) {
                journal.withLock { journal.stage(rulesOnly, true, true, true) }
            }
            assertThrows(RestoreJournal.IncompleteReplacementException::class.java) {
                journal.withLock { journal.stage(full, true, true, false) }
            }
            assertEquals(damaged, pending.readText())
            assertTrue(journal.withLock { journal.stage(full, true, true, true) })
            assertEquals(Result.REPLAYED, journal.completePending { backup, profile, rule, setting ->
                assertEquals(full.toString(), backup.toString())
                assertTrue(profile && rule && setting)
            })
            assertFalse(journal.isPending())
        }
        // 历史日志中隐藏项也可能被勾选；有效的单项恢复仍能重放。
        pending.writeText("""{"profiles":true,"rules":true,"settings":true,"backup":$rulesOnly}""")
        assertEquals(Result.REPLAYED, journal.completePending { _, profile, rule, setting ->
            assertTrue(!profile && rule && !setting)
        })
    }

    @Test
    fun unreplayableJournalIsDiscardedOnlyOnExplicitRetry() {
        val dir = temp.newFolder()
        val journal = RestoreJournal(dir, File(temp.root, "restore.lock"))
        val pending = File(dir, "pending.json")
        val badFlags = """{"profiles":false,"rules":true,"backup":{"version":1,"rules":[]}}"""
        for (damaged in listOf("{", "{}", badFlags)) {
            pending.writeText(damaged)
            // 启动时的自动重放保留它，服务据此拒绝启动并提示
            assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> fail() })
            assertTrue(journal.isPending())
            // 备份页的显式重试无法重放它，删除后交给用户另行导入
            assertEquals(Result.DISCARDED, journal.completePending(retry = true) { _, _, _, _ -> fail() })
            assertFalse(journal.isPending())
        }
    }

    @Test
    fun exhaustedMarkerSkipsReadingUntilRetryOrNewStage() {
        val dir = temp.newFolder()
        val journal = RestoreJournal(dir, File(temp.root, "restore.lock"))
        val pending = File(dir, "pending.json")
        val marker = File(dir, "pending.exhausted")
        val rules = JSONObject().put("version", 1).put("rules", JSONArray())
        journal.withLock { journal.stage(rules, false, true, false) }
        repeat(RestoreJournal.MAX_ATTEMPTS) {
            assertFalse(marker.exists())
            assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> error("test") })
        }
        // 第 MAX_ATTEMPTS 次失败时写标记
        assertTrue(marker.exists())
        // 有标记时不读日志：换成次数为 0 的日志也不会自动重放
        val fresh = pending.readText()
        pending.writeText(JSONObject(fresh).put("attempts", 0).toString())
        assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> fail("有标记时不该读日志") })
        // 显式重试忽略标记，成功后连同标记一起清掉
        assertEquals(Result.REPLAYED, journal.completePending(retry = true) { _, _, rule, _ -> assertTrue(rule) })
        assertFalse(journal.isPending())
        assertFalse(marker.exists())

        // 暂存新日志会先删掉旧标记
        marker.createNewFile()
        journal.withLock { journal.stage(rules, false, true, false) }
        assertFalse(marker.exists())
        assertEquals(Result.REPLAYED, journal.completePending { _, _, rule, _ -> assertTrue(rule) })

        // 第 MAX_ATTEMPTS 次尝试中途被杀、没写标记：下次启动读到次数已满时补上
        journal.withLock { journal.stage(rules, false, true, false) }
        pending.writeText(JSONObject(pending.readText()).put("attempts", RestoreJournal.MAX_ATTEMPTS).toString())
        assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> fail("自动重试已达上限") })
        assertTrue(marker.exists())
        journal.withLock { journal.clear() }
        assertFalse(marker.exists())
    }

    // 两次提交都成功、只是删不掉日志：不记成失败的重放，次数用满时也不标记耗尽
    @Test
    fun committedReplayWhoseJournalCannotBeClearedIsNotAFailure() {
        val dir = temp.newFolder()
        val journal = RestoreJournal(dir, File(temp.root, "restore.lock"))
        val pending = File(dir, "pending.json")
        val marker = File(dir, "pending.exhausted")
        val rules = JSONObject().put("version", 1).put("rules", JSONArray())
        journal.withLock { journal.stage(rules, false, true, false) }
        pending.writeText(JSONObject(pending.readText()).put("attempts", RestoreJournal.MAX_ATTEMPTS - 1).toString())
        // 提交期间把日志换成非空目录，clear() 删不掉它
        assertEquals(Result.PENDING, journal.completePending { _, _, _, _ ->
            assertTrue(pending.delete())
            assertTrue(File(pending, "keep").mkdirs())
        })
        assertTrue(journal.isPending())
        assertFalse(marker.exists())
    }

    @Test
    fun replayReportsSkippedRecordsOnlyWhenItCompletes() = ui.bg {
        val journal = RestoreJournal.default
        val rule = RuleEntity(id = 1, name = "Imported", domains = "example.org")
        SagerDatabase.rulesDao.insert(listOf(rule))
        val backup = JSONObject(BackupFragment().doBackup(false, true, false))
        // 一条解不出来的记录：重放照常完成，只是跳过它
        backup.getJSONArray("rules").put("not a record")
        val db = SagerDatabase.instance.openHelper.writableDatabase
        try {
            journal.withLock { journal.stage(backup, profile = false, rule = true, setting = false) }
            val reported = mutableListOf<Int>()
            db.execSQL("""CREATE TRIGGER reject_rules BEFORE INSERT ON rules
                BEGIN SELECT RAISE(ABORT, 'test'); END""")
            assertEquals(Result.PENDING, BackupRestore.replayPending(retry = true) { reported += it })
            assertEquals("重放没完成时不回调", emptyList<Int>(), reported)
            db.execSQL("DROP TRIGGER reject_rules")
            assertEquals(Result.REPLAYED, BackupRestore.replayPending(retry = true) { reported += it })
            assertEquals(listOf(1), reported)
            assertEquals(listOf(rule), SagerDatabase.rulesDao.allRules())
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS reject_rules")
            journal.withLock { journal.clear() }
        }
    }

    @Test
    fun repeatedSettingsFailureKeepsRecoveryAvailableToTheNextProcess() = ui.bg {
        val journal = RestoreJournal.default
        val settings = PublicDatabase.kvPairDao
        val db = PublicDatabase.instance.openHelper.writableDatabase
        val rulesDb = SagerDatabase.instance.openHelper.writableDatabase
        val rule = RuleEntity(id = 1, name = "Imported", domains = "example.org")
        val fragment = BackupFragment()
        SagerDatabase.rulesDao.insert(listOf(rule))
        settings.put(KeyValuePair("restore_test").put("new"))
        val backup = JSONObject(fragment.doBackup(false, true, true))
        val decoded = BackupRestore.decode(backup, false, true, true)
        val oldRule = rule.copy(name = "Original")
        SagerDatabase.rulesDao.reset()
        SagerDatabase.rulesDao.insert(listOf(oldRule))
        settings.put(KeyValuePair("restore_test").put("old"))
        db.execSQL("""CREATE TRIGGER reject_settings BEFORE INSERT ON KeyValuePair
            BEGIN SELECT RAISE(ABORT, 'test'); END""")
        try {
            // 普通失败能补偿时退回完整旧状态，无需在下次启动再恢复。
            assertThrows(SQLiteException::class.java) { fragment.finishImport(backup, decoded) }
            assertEquals(listOf(oldRule), SagerDatabase.rulesDao.allRules())
            assertFalse(journal.isPending())
            // 首库已提交，第二库失败，首库的补偿也被 SQLite 拒绝。
            rulesDb.execSQL("""CREATE TRIGGER reject_compensation BEFORE INSERT ON rules WHEN NEW.name='Original'
                BEGIN SELECT RAISE(ABORT, 'test'); END""")
            assertThrows(SQLiteException::class.java) { fragment.finishImport(backup, decoded) }
            assertEquals(listOf(rule), SagerDatabase.rulesDao.allRules())
            assertTrue(journal.isPending())
            repeat(RestoreJournal.MAX_ATTEMPTS) {
                assertEquals(Result.PENDING, BackupRestore.replayPending())
                assertEquals(listOf(rule), SagerDatabase.rulesDao.allRules())
                assertEquals("old", settings["restore_test"]!!.string)
            }
            // 模拟后台先耗尽次数，随后主进程检查同一日志；不会再自动写库，仍能得到待恢复提示。
            assertEquals(Result.PENDING, journal.completePending { _, _, _, _ -> fail("自动重试已达上限") })
            assertEquals(Result.PENDING, BackupRestore.replayPending(retry = true))
            assertTrue(journal.isPending())
            val rulesOnly = BackupRestore.decode(backup, false, true, false)
            assertThrows(RestoreJournal.IncompleteReplacementException::class.java) {
                fragment.finishImport(backup, rulesOnly)
            }
            assertTrue(journal.isPending())
            db.execSQL("DROP TRIGGER reject_settings")
            assertEquals(Result.REPLAYED, BackupRestore.replayPending(retry = true))
            assertEquals(listOf(rule), SagerDatabase.rulesDao.allRules())
            assertEquals("new", settings["restore_test"]!!.string)
            assertFalse(journal.isPending())
            assertEquals(Result.NONE, BackupRestore.replayPending())
        } finally {
            rulesDb.execSQL("DROP TRIGGER IF EXISTS reject_compensation")
            db.execSQL("DROP TRIGGER IF EXISTS reject_settings")
            journal.withLock { journal.clear() }
        }
    }
}
