package io.nekohasekai.sagernet.uitest

import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ui.ConfigurationViewModel
import io.nekohasekai.sagernet.ui.GroupViewModel
import io.nekohasekai.sagernet.ui.ProfileListViewModel
import io.nekohasekai.sagernet.ui.RouteViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** 让旧读先从真实 Room 取完快照，再扣住它返回主线程的任务，直到新读完成提交。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListReloadOrderTest : UiTestBase() {
    private class QueuedMain : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()
        private val received = AtomicInteger()
        private val taken = AtomicInteger()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            received.incrementAndGet()
            tasks.add(block)
        }

        fun next(): Runnable = tasks.poll(10, TimeUnit.SECONDS)?.also { taken.incrementAndGet() } ?: error(timeoutReport())

        // 超时时区分：读库结果投到了 Robolectric 主 looper（主 looper 有待处理消息）；主 looper 空闲且
        // 已收 = 已取，则是没有东西再派发过来——withContext 没挂起、续体已在上一个任务里跑完（见 startRead），
        // 或读库任务没被调度。已收 / 已取对照用例步骤定位卡在第几次取任务；线程栈看读库是否卡在锁、连接或 IO 调度器上
        private fun timeoutReport(): String {
            val looper = shadowOf(Looper.getMainLooper())
            val next = looper.nextScheduledTaskTime
            return "没有收到主线程任务：本调度器已收 ${received.get()} / 已取 ${taken.get()}\n" +
                "主 looper：isIdle=${looper.isIdle}，下一条消息 " +
                (if (next == Duration.ZERO) "无" else "在 ${next.toMillis() - SystemClock.uptimeMillis()} ms 后") + "\n" +
                Thread.getAllStackTraces().entries.joinToString("\n") { (t, stack) ->
                    "  ${t.name} [${t.state}]\n" + stack.take(30).joinToString("\n") { "    at $it" }
                }
        }
        fun runNext() = next().run()

        /**
         * 跑下一个任务：它是 reload 的协程体，会进 withContext(Dispatchers.IO) 读库。
         * 先用 [IoGate] 占满 IO，读库块在协程体挂起之前跑不起来，读完后的续体一定派发回本调度器。
         * 不占的话，IO 线程可能在调用方挂起前就读完（调用方线程被抢占时），withContext 不挂起、
         * 续体直接在本线程接着跑完，本调度器收不到下一个任务，之后的 next() 等满 10 秒超时
         */
        fun startRead() = IoGate().use { runNext() }
    }

    private fun withQueuedMain(block: QueuedMain.() -> Unit) {
        val main = QueuedMain()
        Dispatchers.setMain(main)
        try {
            main.block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun groupAndConfigurationListsKeepTheNewSnapshot() {
        val group = UiFixtures.install().normalGroup
        withQueuedMain {
            val groups = GroupViewModel(SavedStateHandle())
            val config = ConfigurationViewModel(SavedStateHandle())
            fun checkReload(reload: () -> Unit, names: () -> List<String?>, newName: String) {
                startRead()
                val old = next()
                ui.offMain {
                    group.name = newName
                    SagerDatabase.groupDao.updateGroup(group)
                }
                reload()
                startRead()
                runNext()
                val expected = ui.offMain { SagerDatabase.groupDao.allGroups() }.map { it.name }
                assertEquals(expected, names())
                old.run()
                assertEquals(expected, names())
            }
            checkReload(groups::reload, { groups.groupList.map { it.name } }, "Groups updated")
            config.reload()
            checkReload({ config.reload() }, { config.groupList.map { it.name } }, "Tabs updated")
        }
    }

    @Test
    fun deferredPagerUpdateCannotOverwriteAnImmediateReload() {
        val fixtures = UiFixtures.install()
        val group = fixtures.normalGroup
        withQueuedMain {
            val model = ConfigurationViewModel(SavedStateHandle())
            lateinit var deferred: () -> Unit
            var selection = 0L
            model.attach(object : ConfigurationViewModel.Host {
                override fun postWhenAttached(block: () -> Unit) { deferred = block }
                override fun applyGroups(groups: ArrayList<ProxyGroup>, selectedGroup: Long) {
                    selection = selectedGroup
                    model.commitGroups(groups)
                }
                override fun groupInserted(group: ProxyGroup) = Unit
                override fun groupRemovedAt(index: Int) = Unit
                override fun groupRenamed(index: Int, group: ProxyGroup) = Unit
            })
            model.reload()
            startRead()
            runNext()
            ui.offMain {
                group.name = "Updated before pager attach"
                SagerDatabase.groupDao.updateGroup(group)
            }
            model.reload(now = true)
            startRead()
            runNext()
            deferred()
            assertEquals(group.name, model.groupList.single { it.id == group.id }.name)
            model.reload()
            startRead()
            runNext()
            model.selectedGroupId = fixtures.subscriptionGroup.id
            deferred()
            assertEquals(fixtures.subscriptionGroup.id, selection)
        }
    }

    @Test
    fun profileListKeepsTheNewSnapshot() {
        val fixtures = UiFixtures.install()
        val group = fixtures.normalGroup.id
        withQueuedMain {
            val model = ProfileListViewModel(SavedStateHandle(mapOf(ProfileListViewModel.ARG_GROUP_ID to group)))
            ui.offMain { model.reloadProfiles() }
            val old = next()
            val id = fixtures.profiles.first().id
            ui.offMain {
                SagerDatabase.proxyDao.updateStatus(id, 1, 271, null)
                model.reloadProfiles()
            }
            runNext()
            assertEquals(271, model.latestEntity(id)!!.ping)
            old.run()
            assertEquals(271, model.latestEntity(id)!!.ping)
        }
    }

    @Test
    fun oldRouteReadCannotReviveAConfirmedDeletion() {
        UiFixtures.install()
        withQueuedMain {
            val model = RouteViewModel()
            startRead()
            runNext()
            model.reload()
            startRead()
            val old = next()
            val deleted = model.removeAt(0)
            ui.offMain { SagerDatabase.rulesDao.deleteById(deleted.id) }
            model.confirmRemoved(listOf(deleted))
            model.reload()
            startRead()
            runNext()
            val expected = UiFixtures.ruleIds()
            assertEquals(expected, model.ruleList.map { it.id })
            old.run()
            assertEquals(expected, model.ruleList.map { it.id })
        }
    }
}
