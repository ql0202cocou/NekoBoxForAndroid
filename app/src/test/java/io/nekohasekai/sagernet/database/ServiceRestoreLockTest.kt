package io.nekohasekai.sagernet.database

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServiceRestoreLockTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun lastServiceMustFinishBeforeRestore() {
        val guard = ServiceRestoreLock(File(temp.root, "lock"))
        val first = checkNotNull(guard.tryAcquire(forService = true))
        val second = checkNotNull(guard.tryAcquire(forService = true))
        first.close()
        first.close()
        assertNull(guard.tryAcquire(forService = false))
        second.close()
        checkNotNull(guard.tryAcquire(forService = false)).use {
            assertNull(guard.tryAcquire(forService = true))
            assertNull(guard.tryAcquire(forService = false))
        }
    }

    @Test
    fun processDeathReleasesEitherSideOfTheLock() {
        val file = File(temp.root, "lock")
        val guard = ServiceRestoreLock(file)
        for (service in listOf(true, false)) {
            withLockHeldByChild(file, service, "$service") { assertNull(guard.tryAcquire(forService = !service)) }
            checkNotNull(guard.tryAcquire(forService = !service)).close()
        }
    }

    @Test
    fun restoreProbeHoldsNothing() {
        val file = File(temp.root, "lock")
        val guard = ServiceRestoreLock(file)
        assertFalse(guard.restoreRunning())
        // 探测后锁照常可用，服务计数也不受影响
        checkNotNull(guard.tryAcquire(forService = false)).use { assertTrue(guard.restoreRunning()) }
        checkNotNull(guard.tryAcquire(forService = true)).use {
            assertFalse(guard.restoreRunning())
            assertNull(guard.tryAcquire(forService = false))
        }
        checkNotNull(guard.tryAcquire(forService = false)).close()

        // 别的进程在恢复
        withLockHeldByChild(file, service = false, "probe") { assertTrue(guard.restoreRunning()) }
        assertFalse(guard.restoreRunning())
    }

    // 子进程持锁（service 区分服务侧与恢复侧）期间执行 block，结束后杀掉子进程
    private fun withLockHeldByChild(file: File, service: Boolean, name: String, block: () -> Unit) {
        val ready = File(temp.root, "ready-$name")
        val output = File(temp.root, "child-$name.log")
        val child = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp", System.getProperty("java.class.path"), ServiceRestoreLockChild::class.java.name,
            file.path, service.toString(), ready.path,
        ).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!ready.exists() && child.isAlive && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(output.readText(), ready.exists())
            block()
        } finally {
            child.destroyForcibly()
            assertTrue(child.waitFor(5, TimeUnit.SECONDS))
        }
    }
}

object ServiceRestoreLockChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val guard = ServiceRestoreLock(File(args[0]))
        checkNotNull(guard.tryAcquire(forService = args[1].toBooleanStrict())).use {
            File(args[2]).createNewFile()
            System.`in`.read()
        }
    }
}
