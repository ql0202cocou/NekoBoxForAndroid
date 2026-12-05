package io.nekohasekai.sagernet.bg

import android.database.Cursor
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabase
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.uitest.UiFixtures
import io.nekohasekai.sagernet.uitest.UiSettle
import io.nekohasekai.sagernet.uitest.UiTestBase
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.util.concurrent.atomic.AtomicInteger

// 该类不在编译用的 SDK 存根里，影子按类名挂
private const val CURSOR_DRIVER = "android.database.sqlite.SQLiteDirectCursorDriver"

// 选择器切换的回调在后台重读节点；库打不开时 getProfile 抛 IOException（guardedRead 契约），
// 磁贴（:bg）与主界面都只能放弃这次刷新，不能让进程崩溃。未捕获异常由 UiTestRule 收集并判失败
@Config(shadows = [SelectorUpdateDatabaseFailureTest.ShadowUnopenableDatabase::class])
class SelectorUpdateDatabaseFailureTest : UiTestBase() {

    private fun <T> withUnopenableDatabase(block: () -> T): T {
        val before = ShadowUnopenableDatabase.rejected.get()
        ShadowUnopenableDatabase.failReads = true
        try {
            return block().also { UiSettle.settle() }
        } finally {
            ShadowUnopenableDatabase.failReads = false
            assertTrue("回调没有读库，测试没有覆盖到打不开的情形", ShadowUnopenableDatabase.rejected.get() > before)
        }
    }

    @Test
    fun `磁贴的选择器回调遇到库打不开不崩溃`() {
        val profiles = UiFixtures.install().profiles
        val tile = Robolectric.buildService(TileService::class.java).create().get()
        withUnopenableDatabase { tile.cbSelectorUpdate(profiles[0].id, profiles[1].id) }
    }

    @Test
    fun `主界面的选择器回调遇到库打不开不崩溃`() {
        val profiles = UiFixtures.install().profiles
        val activity = ui.launch<MainActivity>().get()
        withUnopenableDatabase { activity.cbSelectorUpdate(profiles[0].id, profiles[1].id) }
    }

    // Room 的查询都经过 SQLiteDatabase.rawQueryWithFactory，它每次新建一个 SQLiteDirectCursorDriver 来执行。
    // 影子挂在这个每次新建的对象上：共享的测试库可能在注册本影子之前就已打开，挂在 SQLiteDatabase 上取不到影子实例
    @Implements(className = CURSOR_DRIVER, isInAndroidSdk = false)
    class ShadowUnopenableDatabase {
        @RealObject
        private lateinit var real: Any

        @Implementation
        fun query(factory: SQLiteDatabase.CursorFactory?, args: Array<String>?): Cursor {
            if (failReads) {
                rejected.incrementAndGet()
                throw SQLiteCantOpenDatabaseException("test: database cannot be opened")
            }
            return Shadow.directlyOn<Cursor>(
                real, CURSOR_DRIVER, "query",
                from(SQLiteDatabase.CursorFactory::class.java, factory),
                from(Array<String>::class.java, args),
            )
        }

        companion object {
            @Volatile
            var failReads = false
            val rejected = AtomicInteger()
        }
    }
}
