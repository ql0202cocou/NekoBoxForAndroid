package io.nekohasekai.sagernet.bg

import android.app.Application
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.RestoreJournal
import io.nekohasekai.sagernet.database.ServiceRestoreLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// 服务启动被备份恢复挡住时的提示：恢复正在进行时让用户等，没有恢复在进行而日志还在时让用户去备份页重试
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RestoreBlockReasonTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `恢复进行中与重放没完成的日志给不同提示`() {
        val journal = RestoreJournal(File(temp.root, "restore"), File(temp.root, "restore.lock"))
        val lock = ServiceRestoreLock(File(temp.root, "service-restore.lock"))
        assertNull(restoreBlockReason(journal, lock))

        journal.stage(JSONObject().put("version", 1).put("rules", JSONArray()), profile = false, rule = true, setting = false)
        assertEquals(R.string.restore_replay_failed, restoreBlockReason(journal, lock))
        checkNotNull(lock.tryAcquire(forService = false)).use {
            assertEquals(R.string.restore_pending, restoreBlockReason(journal, lock))
        }
        // 本进程已有服务持锁（启动途中拿到了租约）时，日志仍是没完成的那种
        checkNotNull(lock.tryAcquire(forService = true)).use {
            assertEquals(R.string.restore_replay_failed, restoreBlockReason(journal, lock))
        }

        // 日志已清、恢复还持着锁（等用户看完跳过记录的告知）：仍然让用户等
        journal.clear()
        checkNotNull(lock.tryAcquire(forService = false)).use {
            assertEquals(R.string.restore_pending, restoreBlockReason(journal, lock))
        }
        assertNull(restoreBlockReason(journal, lock))
    }
}
