package io.nekohasekai.sagernet.bg

import android.os.Build
import io.nekohasekai.sagernet.fmt.ExternalCoreLaunch
import io.nekohasekai.sagernet.fmt.LocalSocksAuth
import io.nekohasekai.sagernet.fmt.ProbeFailure
import io.nekohasekai.sagernet.fmt.WrongPasswordReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import kotlin.concurrent.thread

// 外核启动前校验、启动就绪与认证检查里碰进程、套接字的部分，由 BoxInstance 调用；
// 结论与报错文案在 fmt/ExternalCoreStartup.kt。只用 JDK 与协程：JVM 单测可以拿 /bin/sh 当校验进程、
// 本机 ServerSocket 当外核入站直接跑。三处等待都按 isCancelled（实例已关闭）与协程取消立即结束

/** 校验进程的结果：exitCode 为 null 表示超时被杀；output 是合并后的标准输出与标准错误，只留最后若干行。 */
class CheckProcessResult(val exitCode: Int?, val output: String)

private const val CHECK_POLL_MS = 20L
private const val CHECK_OUTPUT_LINES = 200
private const val CHECK_OUTPUT_LINE_CHARS = 8192
private const val CHECK_DRAIN_MS = 1000L
private const val CHECK_KILL_GRACE_MS = 1000L

// 等待中的取消检查：协程被取消或 isCancelled 为真（实例已关闭）时抛 CancellationException
private suspend fun cancellationCheck(isCancelled: () -> Boolean, message: String): () -> Unit {
    val context = currentCoroutineContext()
    return {
        context.ensureActive()
        if (isCancelled()) throw CancellationException(message)
    }
}

/**
 * 跑一次校验进程直到退出、超时或被取消。超时返回 exitCode 为 null 的结果；isCancelled 为真或协程被取消时
 * 抛 CancellationException。没退出就返回或抛出时先 SIGTERM 并最多等 1 秒，
 * API 26 起仍没退出再强杀（与 GuardedProcessPool 相同），不留进程。进程起不来时 ProcessBuilder 的 IOException 原样抛出。
 */
suspend fun runCheckProcess(
    launch: ExternalCoreLaunch,
    workDir: File?,
    timeoutMs: Long,
    isCancelled: () -> Boolean,
    redactOutput: (String) -> String = { it },
): CheckProcessResult {
    val checkCancelled = cancellationCheck(isCancelled, "external core check cancelled")
    checkCancelled()
    val process = ProcessBuilder(launch.commands).directory(workDir).redirectErrorStream(true).apply {
        environment().putAll(launch.env)
    }.start()
    val name = File(launch.commands.first()).nameWithoutExtension
    val exit = CompletableDeferred<Int>()
    val lines = ArrayDeque<String>()
    // 输出读到 EOF 为止，只留最后若干行（报错在末尾）
    val reader = thread(name = "check-out-$name", isDaemon = true) {
        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                // 先遮蔽再截断，跨过保留长度上限的凭据也不会留下半截。
                val safeLine = redactOutput(line).take(CHECK_OUTPUT_LINE_CHARS)
                synchronized(lines) {
                    lines.addLast(safeLine)
                    if (lines.size > CHECK_OUTPUT_LINES) lines.removeFirst()
                }
            }
        } catch (_: IOException) {
        }
    }
    // waitFor 只能阻塞着等：放在线程里，协程这边按间隔轮询，以便及时响应取消与超时
    thread(name = "check-wait-$name", isDaemon = true) {
        exit.complete(process.waitFor())
    }
    try {
        val _ = runCatching { process.outputStream.close() }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val exitCode = withTimeoutOrNull(CHECK_POLL_MS) { exit.await() }
            if (exitCode != null) {
                // 进程已退出，管道写端随之关闭，读线程很快到 EOF；有继承了管道的子进程时也不无限等
                reader.join(CHECK_DRAIN_MS)
                checkCancelled()
                return CheckProcessResult(exitCode, synchronized(lines) { lines.joinToString("\n") })
            }
            checkCancelled()
            if (System.nanoTime() - deadline >= 0) {
                return CheckProcessResult(null, synchronized(lines) { lines.joinToString("\n") })
            }
        }
    } finally {
        // 先 SIGTERM 等它退出（等待线程随之回收进程）；不退出且系统支持时再强杀
        if (!exit.isCompleted) withContext(NonCancellable) {
            process.destroy()
            if (withTimeoutOrNull(CHECK_KILL_GRACE_MS) { exit.await() } == null) {
                if (Build.VERSION.SDK_INT >= 26) process.destroyForcibly()
            }
        }
        val _ = runCatching { process.inputStream.close() }
    }
}

/**
 * 一个要等的本机端口。strict 为真时连上后还要用 auth 完成 SOCKS5 用户名 / 密码握手（见 probeLocalPort），监听它的
 * 进程被守护放弃（不会再重启）就立即结束等待；否则只等端口能连上，不发任何字节（auth 不用）。process 是监听它的
 * 进程在守护下的状态：进程退出后被守护重启不算失败，等待继续，直到监听回来。
 */
class LocalPortTarget(val port: Int, val strict: Boolean, val auth: LocalSocksAuth?, val process: ProcessState) {
    init {
        require(!strict || auth != null) { "local port $port needs credentials for the SOCKS5 handshake" }
    }
}

/**
 * 等待结束时一个端口的状态：ready 就绪；exitCode 非空表示监听它的进程已退出且没有在跑（守护放弃，或到期时仍在重启
 * 之间）；lastError 是最后一次探测失败的原因。
 */
class LocalPortStatus(val ready: Boolean, val exitCode: Int?, val lastError: ProbeFailure?, val abandoned: Boolean)

internal fun localReadinessSummary(statuses: List<LocalPortStatus>, elapsedMs: Long): String =
    "external cores: ${statuses.count { it.ready }}/${statuses.size} local inbounds ready in $elapsedMs ms"

private const val READY_POLL_MS = 20L
private const val PROBE_TIMEOUT_MS = 200

private fun probeDeadline() = System.nanoTime() + PROBE_TIMEOUT_MS * 1_000_000L

/**
 * 逐个端口确认就绪（合并外核的多个监听并发启动，最后一个能连上不代表前面的都好了）。直到每个端口都就绪或其
 * 进程被守护放弃、或超时为止；不解析日志，也不访问远端。返回与 targets 一一对应。
 * 进程退出但守护重启了它（低端机冷启动叠加被杀常见）不算失败：等待继续，监听回来后照常就绪。只有 strict 端口的
 * 进程被守护放弃（进程退得太快、重启失败、池关闭）才立即整体返回，其余端口的状态是返回时的快照；非 strict 端口的
 * 进程被放弃只停止等它。到期仍未就绪时：进程不在跑按退出码归类（exitCode 非空），在跑则 exitCode 为 null 并带
 * lastError。
 * 就绪必须对应同一次进程生命周期：探测期间进程退出过（哪怕已重启）不算，重新探测；判定 strict 端口就绪后还要
 * 确认进程仍在、没有再退出过——端口被同 uid 的别的进程同时监听（SO_REUSEPORT）时，探测可能先被它应答，而本实例
 * 的进程随后因故退出。isCancelled 为真或协程被取消时抛 CancellationException。
 */
suspend fun awaitLocalPorts(
    targets: List<LocalPortTarget>,
    timeoutMs: Long,
    isCancelled: () -> Boolean,
    probe: ((port: Int, auth: LocalSocksAuth?) -> ProbeFailure?)? = null,
): List<LocalPortStatus> {
    val ready = BooleanArray(targets.size)
    // 就绪判定时的进程退出代次；之后代次变了，说明就绪的探测可能不属于当前这个进程
    val readyExits = IntArray(targets.size)
    // 守护已放弃的目标，不再等
    val gaveUp = BooleanArray(targets.size)
    val exitCodes = arrayOfNulls<Int>(targets.size)
    val errors = arrayOfNulls<ProbeFailure>(targets.size)
    val checkCancelled = cancellationCheck(isCancelled, "closed while waiting for external cores")
    fun statuses(): List<LocalPortStatus> {
        checkCancelled()
        return targets.indices.map { LocalPortStatus(ready[it], exitCodes[it], errors[it], gaveUp[it]) }
    }
    fun giveUp(i: Int, state: ProcessState) {
        gaveUp[i] = true
        ready[i] = false
        exitCodes[i] = state.exitCode
        // 池关闭时进程可能还没退出，没有退出码可报
        if (state.exitCode == null) errors[i] = ProbeFailure.stopped
    }

    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    val checkPort = probe ?: { port, auth ->
        probeLocalPort(port, auth, minOf(deadline, probeDeadline()), checkCancelled)
    }
    while (true) {
        var pending = false
        for ((i, target) in targets.withIndex()) {
            if (ready[i] || gaveUp[i]) continue
            checkCancelled()
            val state = target.process
            if (state.abandoned) {
                giveUp(i, state)
                if (target.strict) return statuses()
                continue
            }
            // 已过时限的不再探测：一个不应答的端口要等满探测超时，端口多时会把时限拖长
            if (System.nanoTime() - deadline >= 0) {
                pending = true
                continue
            }
            // 先取代次再探测：探测成功但期间进程退出过，应答可能来自旧进程，不算
            val exits = state.exits
            val error = checkPort(target.port, if (target.strict) target.auth else null)
            if (error == null && state.exits == exits && System.nanoTime() - deadline < 0) {
                ready[i] = true
                readyExits[i] = exits
            } else {
                errors[i] = error ?: if (state.exits != exits) ProbeFailure.restartedDuringProbe else ProbeFailure.timedOut
                pending = true
            }
        }
        checkCancelled()
        // 复核 strict 端口：进程被放弃，或就绪之后退出过（未重启、或已重启但应答可能来自旧进程）都不算就绪；
        // 已重启的回到待探测，由下一轮重新探测
        for ((i, target) in targets.withIndex()) {
            if (!ready[i] || !target.strict) continue
            val state = target.process
            if (state.abandoned) {
                giveUp(i, state)
                return statuses()
            }
            if (!state.running || state.exits != readyExits[i]) {
                ready[i] = false
                errors[i] = ProbeFailure.exitedAfterProbe
                pending = true
            }
        }
        if (!pending || System.nanoTime() - deadline >= 0) break
        delay(READY_POLL_MS)
    }
    // 到期：没就绪且进程当前不在跑的，按退出码归类；在跑的 exitCode 为 null，由 lastError 说明
    for ((i, target) in targets.withIndex()) {
        if (ready[i] || gaveUp[i]) continue
        val state = target.process
        if (!state.running) exitCodes[i] = state.exitCode
    }
    return statuses()
}

private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

// 选中用户名 / 密码方法（05 02）且认证通过（01 00）
private val SOCKS5_AUTH_ACCEPTED = byteArrayOf(5, 2, 1, 0)

/**
 * 探测一次本机端口：就绪返回 null，否则返回原因（只有应答的字节与套接字的错误，不含凭据）。auth 为 null 时只等
 * 端口能连上，不发字节；否则一次写入 [socks5PasswordHandshake]，读满 4 字节，正好是 05 02 01 00 才算就绪，
 * 别的应答、读超时、连接被关闭都不算。
 */
// 测试入口；生产路径走带截止时间与取消检查的版本
internal fun probeLocalPort(port: Int, auth: LocalSocksAuth?): String? =
    probeLocalPort(port, auth, probeDeadline()) {}?.text

private fun probeLocalPort(
    port: Int,
    auth: LocalSocksAuth?,
    deadline: Long,
    checkCancelled: () -> Unit,
): ProbeFailure? {
    val reply = ByteArray(SOCKS5_AUTH_ACCEPTED.size)
    val error = probeHandshake(port, auth, deadline, checkCancelled, reply)
    if (error != null) return error
    if (System.nanoTime() - deadline >= 0) return replyTimedOut(reply, if (auth == null) 0 else reply.size)
    if (auth == null || reply.contentEquals(SOCKS5_AUTH_ACCEPTED)) return null
    return unexpectedReply(reply, reply.size, null)
}

// 建连和读取都分段检查取消，共用一次握手的截止时间。
private const val PROBE_SLICE_MS = 50

private fun remainingMs(deadline: Long): Int = ((deadline - System.nanoTime() + 999_999L) / 1_000_000L)
    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private fun SocketChannel.connectLoopback(port: Int, deadline: Long, checkCancelled: () -> Unit) {
    configureBlocking(false)
    if (!connect(InetSocketAddress(LOOPBACK, port)) && !finishConnect()) {
        Selector.open().use { selector ->
            register(selector, SelectionKey.OP_CONNECT)
            while (!finishConnect()) {
                checkCancelled()
                val slice = minOf(PROBE_SLICE_MS, remainingMs(deadline))
                if (slice == 0) throw SocketTimeoutException("Connect timed out")
                selector.select(slice.toLong())
                selector.selectedKeys().clear()
            }
        }
    }
    configureBlocking(true)
}

private fun probeHandshake(
    port: Int,
    auth: LocalSocksAuth?,
    deadline: Long,
    checkCancelled: () -> Unit,
    reply: ByteArray,
): ProbeFailure? {
    checkCancelled()
    var read = 0
    val error = try {
        SocketChannel.open().use { channel ->
            if (remainingMs(deadline) == 0) return@use replyTimedOut(reply, read)
            channel.connectLoopback(port, minOf(deadline, probeDeadline()), checkCancelled)
            if (auth == null) return@use null
            checkCancelled()
            val socket = channel.socket()
            socket.getOutputStream().apply {
                write(socks5PasswordHandshake(auth))
                flush()
            }
            val input = socket.getInputStream()
            while (read < reply.size) {
                checkCancelled()
                val slice = minOf(PROBE_SLICE_MS, remainingMs(deadline))
                if (slice == 0) return@use replyTimedOut(reply, read)
                socket.soTimeout = slice
                val n = try {
                    input.read(reply, read, reply.size - read)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (n < 0) return@use unexpectedReply(reply, read, "connection closed")
                read += n
            }
            null
        }
    } catch (e: IOException) {
        val kind = when (e) {
            is ConnectException -> ProbeFailure.Kind.REFUSED
            is SocketTimeoutException -> ProbeFailure.Kind.TIMED_OUT
            else -> ProbeFailure.Kind.OTHER
        }
        ProbeFailure(kind, e.message ?: e.javaClass.simpleName)
    }
    checkCancelled()
    // 完整的认证应答仍是有效证据；就绪探测另行检查自己的截止时间。
    return error
}

// 没读到预期应答时的原因：读到的字节（十六进制）加提前结束的原因
private fun unexpectedReply(
    reply: ByteArray,
    read: Int,
    ended: String?,
    kind: ProbeFailure.Kind = ProbeFailure.Kind.SOCKS5_REPLY,
): ProbeFailure {
    val got = if (read == 0) "no SOCKS5 reply" else "unexpected SOCKS5 reply " + reply.take(read).toHex()
    return ProbeFailure(kind, got + ended?.let { " ($it)" }.orEmpty())
}

private fun replyTimedOut(reply: ByteArray, read: Int) =
    unexpectedReply(reply, read, "timed out", ProbeFailure.Kind.TIMED_OUT)

private fun List<Byte>.toHex() = joinToString(" ") { "%02x".format(it) }

/**
 * 认证检查的一次握手（结论在 fmt/ExternalCoreStartup.kt 的 externalAuthOutcome）：用 auth 的用户名与
 * [LocalSocksAuth.withWrongPassword] 的错误密码，一次写入与就绪探测同构的 [socks5PasswordHandshake]，
 * 读满 4 字节、读到对端关闭或超过 timeoutMs 为止。正好是 05 02 01 00 为 Accepted；读满且是 05 02 01 后跟非 00 的
 * 状态为 Rejected；其余（别的应答、断开、超时、连接错误）为 Unclear。isCancelled 为真或协程被取消时抛
 * CancellationException。
 */
suspend fun probeWrongPassword(
    port: Int,
    auth: LocalSocksAuth,
    timeoutMs: Long,
    isCancelled: () -> Boolean,
): WrongPasswordReply {
    val checkCancelled = cancellationCheck(isCancelled, "closed while checking local inbound authentication")
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    val reply = ByteArray(SOCKS5_AUTH_ACCEPTED.size)
    val error = probeHandshake(port, auth.withWrongPassword(), deadline, checkCancelled, reply)
    return when {
        error != null -> WrongPasswordReply.Unclear(error.text)
        reply.contentEquals(SOCKS5_AUTH_ACCEPTED) -> WrongPasswordReply.Accepted
        reply[0] == SOCKS5_AUTH_ACCEPTED[0] && reply[1] == SOCKS5_AUTH_ACCEPTED[1] &&
            reply[2] == SOCKS5_AUTH_ACCEPTED[2] && reply[3] != 0.toByte() ->
            WrongPasswordReply.Rejected(reply.toList().toHex())
        else -> WrongPasswordReply.Unclear(unexpectedReply(reply, reply.size, null).text)
    }
}

/**
 * 只提供用户名 / 密码一种方法的问候 05 01 02，紧接 RFC 1929 认证包 01 <ULEN> <USER> <PLEN> <PASS>。
 * 两个内置核心都按这个顺序应答 05 02、01 00，所以一次写完再读。
 */
fun socks5PasswordHandshake(auth: LocalSocksAuth): ByteArray {
    val user = auth.username.toByteArray(Charsets.UTF_8)
    val pass = auth.password.toByteArray(Charsets.UTF_8)
    return byteArrayOf(5, 1, 2, 1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass
}
