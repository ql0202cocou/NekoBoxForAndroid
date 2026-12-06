package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// 启动前校验的报错解析、结论与就绪等待的报错文案。报错样例取自模拟器上内置的
// Xray v26.3.27（run -test）对坏配置的真实输出。升级后的格式与这些样例逐字相同（v26.9.30 复核）
class ExternalCoreStartupTest {

    private fun vless(name: String) = VMessBean().apply {
        this.name = name
        serverAddress = "$name.example.com"
        serverPort = 443
        uuid = "00000000-0000-0000-0000-000000000001"
        alterId = -1
        initializeDefaultValues()
    }

    private val auth = LocalSocksAuth("u0123456789abcdef", "p0123456789abcdef0123456789abcdef")

    // 计划里的跳实例按顺序编号，本机端口从 21000 起；入站支持认证的核心带凭据
    private fun plan(vararg beans: AbstractBean) = ExternalRunPlan(beans.mapIndexed { i, bean ->
        ExternalHop(
            i, 0, i.toLong() + 1, bean, 21000 + i, ExternalDialTarget.Mapped(30000 + i),
            localAuth = auth.takeIf { externalCore(bean)!!.inboundAuth },
        )
    })

    private val xrayGroup = plan(vless("x0"), vless("x1"), vless("x2")).groups.single()
    private val xray get() = xrayGroup.core.check!!

    // ---- Xray 报错解析

    private val xrayBanner = """
        Xray 26.3.27 (Xray, Penetrates Everything.) d2758a0 (go1.26.1 android/arm64)
        A unified platform for anti-censorship.
        2026/10/04 19:12:23.324565 [Info] infra/conf/serial: Reading config: &{Name:/data/user/0/moe.nb4a.debug/cache/tmpcfg/xray_1.json Format:json}
    """.trimIndent()

    private val xrayRealityKey = xrayBanner + "\n" +
        "Failed to start: main: failed to load config files: [/data/user/0/moe.nb4a.debug/cache/tmpcfg/xray_1.json] " +
        "> infra/conf: failed to build outbound config with tag out-2 > infra/conf: failed to build stream settings " +
        "for outbound detour > infra/conf: Failed to build REALITY config. > infra/conf: invalid \"password\": not-a-valid-key"

    // 「Configuration OK.」之前也可能夹着弃用警告：解析不看行的位置
    private val xrayFlow = xrayBanner + "\n" +
        "2026/10/04 19:12:23.183821 [Warning] common/errors: The feature VMess (with no Forward Secrecy, etc.) is " +
        "deprecated, not recommended for using and might be removed. Please migrate to VLESS Encryption as soon as possible.\n" +
        "Failed to start: main: failed to load config files: [xray_1.json] > infra/conf: failed to build outbound config " +
        "with tag out-1 > infra/conf: failed to build outbound handler for protocol vless > infra/conf: VLESS users: " +
        "\"flow\" doesn't support \"xtls-rprx-bogus\" in this version"

    private val xrayDuplicateOutbound =
        "Failed to start: main: failed to create server > app/proxyman/outbound: existing tag found: out-1"

    private val xrayDuplicateInbound =
        "Failed to start: main: failed to create server > app/proxyman/inbound: existing tag found: in-0"

    private val xraySyntax = xrayBanner + "\n" +
        "Failed to start: main: failed to load config files: [xray_1.json] > infra/conf/serial: failed to decode " +
        "config: &{Name:xray_1.json Format:json} > infra/conf/serial: failed to read config file > unexpected EOF"

    @Test
    fun `Xray 按出站 tag 定位，原因去掉定位前缀与 Go 包路径`() {
        val errors = xrayCheckErrors(xrayRealityKey)
        assertEquals(1, errors.size)
        assertEquals("out-2", errors[0].tag)
        assertEquals(
            "invalid REALITY password",
            errors[0].reason,
        )
        assertEquals(
            "unsupported VLESS flow",
            xrayCheckErrors(xrayFlow).single().reason,
        )
    }

    @Test
    fun `Xray 的 tag 重复按那一层定位，原因就是那一层`() {
        xrayCheckErrors(xrayDuplicateOutbound).single().let {
            assertEquals("out-1", it.tag)
            assertEquals("duplicate tag", it.reason)
        }
        assertEquals("in-0", xrayCheckErrors(xrayDuplicateInbound).single().tag)
    }

    @Test
    fun `Xray 整体配置错误只给出已知原因`() {
        val error = xrayCheckErrors(xraySyntax).single()
        assertNull(error.tag)
        assertEquals("unexpected EOF", error.reason)
    }

    // v26.9.30 对不合法 id 的真实输出：common/uuid 把整串带进报错
    private val xrayLongUuid = "Failed to start: main: failed to load config files: [sup/T2-S06-k0-vless-uuid-long.json] " +
        "> infra/conf: failed to build outbound config with tag out-1 > infra/conf: failed to build outbound handler " +
        "for protocol vless > common/uuid: invalid UUID: this-string-is-longer-than-thirty-bytes-x"
    private val xrayEmptyUuid = "Failed to start: main: failed to load config files: [sup/T2-S08-k0-vless-uuid-empty.json] " +
        "> infra/conf: failed to build outbound config with tag out-1 > infra/conf: failed to build outbound handler " +
        "for protocol vless > common/uuid: invalid UUID: "

    @Test
    fun `Xray 报错里的 id 遮掉，保留 invalid UUID 前缀`() {
        xrayCheckErrors(xrayLongUuid).single().let {
            assertEquals("out-1", it.tag)
            assertEquals("invalid UUID: ***", it.reason)
        }
        assertEquals(
            "invalid UUID: ***",
            xrayCheckErrors(xrayEmptyUuid).single().reason,
        )
        // 值里带「 > 」也遮到行尾，不会当成下一层漏出来
        val secret = "abc > def > with tag out-0 and more"
        val withSeparator = xrayLongUuid.replace("this-string-is-longer-than-thirty-bytes-x", secret)
        xrayCheckErrors(withSeparator).single().let {
            assertEquals("out-1", it.tag)
            assertFalse(it.reason, "def" in it.reason)
            assertTrue(it.reason, it.reason.endsWith("invalid UUID: ***"))
        }
        // 对不回节点时同样只给出安全类别
        val unbound = "Failed to start: main: failed to create server > common/uuid: invalid UUID: secret-id-value"
        assertEquals("invalid UUID: ***", xrayCheckErrors(unbound).single().reason)
        // 最终给用户的消息里也没有原值
        val error = failure(xray.result(xrayGroup, 23, xrayBanner + "\n" + xrayLongUuid))
        assertEquals("x1: invalid UUID: ***", error.message)
    }

    // 32–36 字节含非十六进制字符的 id：v26.9.30 common/uuid 原样返回 hex.Decode 的错误（按源码构造，未实测）
    private val xrayHexUuid = "Failed to start: main: failed to load config files: [xray_1.json] " +
        "> infra/conf: failed to build outbound config with tag out-1 > infra/conf: failed to build outbound handler " +
        "for protocol vless > encoding/hex: invalid byte: U+0067 'g'"

    @Test
    fun `Xray 的十六进制报错也遮到行尾，不漏出 id 里的字符`() {
        xrayCheckErrors(xrayHexUuid).single().let {
            assertEquals("out-1", it.tag)
            // 原因各层照例去掉开头的包路径（encoding/hex: ），遮掉的部分不回来
            assertEquals("invalid byte: ***", it.reason)
            assertFalse(it.reason, "'g'" in it.reason || "U+0067" in it.reason)
        }
        // 对不回节点时仍能区分十六进制格式错误
        val unbound = "Failed to start: main: failed to create server > encoding/hex: invalid byte: U+0073 's'"
        assertEquals("invalid byte: ***", xrayCheckErrors(unbound).single().reason)
    }

    // v26.9.30 与 v26.10.10 对不合法 REALITY shortId 的真实输出：infra/conf 把值原样带出
    private val xrayShortIdPrefix = "Failed to start: main: failed to load config files: [E4-reality-shortid-nonhex.json] " +
        "> infra/conf: failed to build outbound config with tag out-1 > infra/conf: failed to build stream settings " +
        "for outbound detour > infra/conf: Failed to build REALITY config. > infra/conf: "
    private val xrayShortIdNonHex = xrayShortIdPrefix + "invalid \"shortId\": zz12qq34"
    private val xrayShortIdTooLong = xrayShortIdPrefix + "too long \"shortId\": 0123456789abcdef0"

    @Test
    fun `Xray 报错里的 REALITY shortId 遮掉，保留前缀`() {
        xrayCheckErrors(xrayShortIdNonHex).single().let {
            assertEquals("out-1", it.tag)
            assertTrue(it.reason, it.reason.endsWith("invalid \"shortId\": ***"))
            assertFalse(it.reason, "zz12qq34" in it.reason)
        }
        xrayCheckErrors(xrayShortIdTooLong).single().let {
            assertEquals("out-1", it.tag)
            assertTrue(it.reason, it.reason.endsWith("too long \"shortId\": ***"))
            assertFalse(it.reason, "0123456789abcdef0" in it.reason)
        }
        // 值里带「 > 」也遮到行尾，不会当成下一层漏出来
        val withSeparator = xrayShortIdPrefix + "invalid \"shortId\": abc > def > with tag out-0 and more"
        xrayCheckErrors(withSeparator).single().let {
            assertEquals("out-1", it.tag)
            assertFalse(it.reason, "def" in it.reason || "abc" in it.reason)
            assertTrue(it.reason, it.reason.endsWith("invalid \"shortId\": ***"))
        }
        // 对不回节点时同样只给出安全类别
        val unbound = "Failed to start: main: failed to create server > infra/conf: invalid \"shortId\": secret"
        assertEquals("invalid \"shortId\": ***", xrayCheckErrors(unbound).single().reason)
        // 最终给用户的消息里也没有原值
        val message = failure(xray.result(xrayGroup, 23, xrayBanner + "\n" + xrayShortIdNonHex)).message.orEmpty()
        assertTrue(message, message.endsWith("invalid \"shortId\": ***"))
        assertFalse(message, "zz12qq34" in message)
        val tooLong = failure(xray.result(xrayGroup, 23, xrayBanner + "\n" + xrayShortIdTooLong)).message.orEmpty()
        assertFalse(tooLong, "0123456789abcdef0" in tooLong)
    }

    @Test
    fun `Xray 通过或没有报错行时没有失败`() {
        assertTrue(xrayCheckErrors("$xrayBanner\nConfiguration OK.").isEmpty())
        assertTrue(xrayCheckErrors("").isEmpty())
    }

    // ---- 结论与报错文案

    @Test
    fun `退出码 0 通过，超时与被信号杀掉没有结论`() {
        assertSame(ExternalCheckResult.Passed, xray.result(xrayGroup, 0, "$xrayBanner\nConfiguration OK."))
        (xray.result(xrayGroup, null, "") as ExternalCheckResult.Inconclusive).let {
            assertEquals("Xray config check timed out", it.reason)
        }
        (xray.result(xrayGroup, 137, "") as ExternalCheckResult.Inconclusive).let {
            assertEquals("Xray config check was killed (exit code 137)", it.reason)
        }
    }

    // Xray 对每个 Trojan 出站都打一条弃用警告（文本取自模拟器上的实际输出），退出码仍是 0。
    // 警告不一定出现在输出里：同一份配置在模拟器上连跑，条数时有时无
    private val xrayTrojanWarnings = xrayBanner + "\n" + List(2) {
        "2026/10/06 10:21:07.18940$it [Warning] common/errors: The feature Trojan (with no Flow, etc.) is deprecated, " +
            "not recommended for using and might be removed. Please migrate to VLESS with Flow & Seed as soon as possible."
    }.joinToString("\n") + "\nConfiguration OK."

    @Test
    fun `Xray 退出码 0 时输出里的弃用警告不算失败`() {
        assertTrue(xrayCheckErrors(xrayTrojanWarnings).isEmpty())
        assertSame(ExternalCheckResult.Passed, xray.result(xrayGroup, 0, xrayTrojanWarnings))
    }

    private fun failure(result: ExternalCheckResult): Exception = (result as ExternalCheckResult.Failed).error

    @Test
    fun `对得回的报成「节点名 - 核心原因」`() {
        val xrayError = failure(xray.result(xrayGroup, 23, xrayRealityKey))
        assertTrue(xrayError is ProfileBuildException)
        assertEquals("x2", (xrayError as ProfileBuildException).profileName)
        assertEquals(
            "x2: invalid REALITY password",
            xrayError.message,
        )
        assertTrue(xrayError.cause is ExternalCoreCheckException)
    }

    @Test
    fun `组里没有的 tag 对不回节点，写明核心与原因`() {
        // 标识只在本组里找：out-5 不在这一组
        val xrayError = failure(
            xray.result(
                xrayGroup, 23,
                "Failed to start: main: failed to create server > app/proxyman/outbound: existing tag found: out-5",
            )
        )
        assertTrue(xrayError is ExternalCoreCheckException)
        assertEquals("Xray config check failed: duplicate tag", xrayError.message)
        assertEquals(
            "Xray config check failed: unexpected EOF",
            failure(xray.result(xrayGroup, 23, xraySyntax)).message,
        )
    }

    @Test
    fun `未知错误只显示退出码或安全类别`() {
        for (output in listOf("", "panic: private-value", "internal output\nprivate-value")) {
            assertEquals("Xray config check failed with exit code 23", failure(xray.result(xrayGroup, 23, output)).message)
        }
        val error = failure(xray.result(xrayGroup, 23,
            "Failed to start: infra/conf: failed to build outbound config with tag out-1 > infra/conf: bad TLS file /private-value"))
        assertEquals("x1: invalid core configuration", error.message)
        assertEquals("Xray: out-1: invalid core configuration", xray.logLine(
            "Failed to start: infra/conf: failed to build outbound config with tag out-1 > infra/conf: bad TLS file /private-value"))
        assertEquals("ordinary message", xray.logLine("ordinary message"))
    }

    // ---- 就绪等待的报错文案

    private val refused = ProbeFailure(ProbeFailure.Kind.REFUSED, "Connection refused")

    private fun readiness(
        group: ExternalCoreGroup,
        strict: Boolean,
        ready: Set<Int> = emptySet(),
        exited: Map<Int, Int> = emptyMap(),
        error: ProbeFailure? = refused,
    ) = group.hops.mapIndexed { i, hop ->
        HopReadiness(hop, strict, i in ready, exited[i], if (i in ready) null else error)
    }

    @Test
    fun `全部就绪时没有失败也没有警告`() {
        val outcome = externalReadyOutcome(readiness(xrayGroup, true, ready = setOf(0, 1, 2)), 5000)
        assertNull(outcome.failure)
        assertTrue(outcome.warnings.isEmpty())
    }

    @Test
    fun `内置核心一个节点未就绪时报成「节点名 - 原因」`() {
        val failure = externalReadyOutcome(readiness(xrayGroup, true, ready = setOf(0, 2)), 5000).failure
        assertTrue(failure is ProfileBuildException)
        assertEquals("x1: local inbound 127.0.0.1:21001 not ready after 5000 ms (Connection refused)", failure!!.message)
    }

    @Test
    fun `内置核心多个节点未就绪时列出节点名`() {
        assertEquals(
            "local inbounds of 2 profiles not ready after 5000 ms: x0, x2 (connection refused: 2)",
            externalReadyOutcome(readiness(xrayGroup, true, ready = setOf(1)), 5000).failure!!.message,
        )
        val mixed = listOf(
            HopReadiness(xrayGroup.hops[0], true, false, null, ProbeFailure(ProbeFailure.Kind.SOCKS5_REPLY, "unexpected SOCKS5 reply 05 ff")),
            HopReadiness(xrayGroup.hops[1], true, false, null, ProbeFailure(ProbeFailure.Kind.OTHER, "unrecognized private diagnostic")),
        )
        val mixedMessage = externalReadyOutcome(mixed, 5000).failure!!.message!!
        assertTrue(mixedMessage, mixedMessage.endsWith("(SOCKS5 handshake failed: 1, connection error: 1)"))
        assertFalse(mixedMessage, "private" in mixedMessage)
        // 就绪后退出、到期时已重启的进程按重启归类，不能报成连接问题
        val restarted = listOf(
            HopReadiness(xrayGroup.hops[0], true, false, null, ProbeFailure.exitedAfterProbe),
            HopReadiness(xrayGroup.hops[1], true, false, null, ProbeFailure.restartedDuringProbe),
        )
        val restartedMessage = externalReadyOutcome(restarted, 5000).failure!!.message!!
        assertTrue(restartedMessage, restartedMessage.endsWith("(process restarted: 2)"))
        val many = plan(*Array(8) { vless("n$it") }).groups.single()
        assertEquals(
            "local inbounds of 8 profiles not ready after 5000 ms: n0, n1, n2, n3, n4 and 3 more (connection refused: 8)",
            externalReadyOutcome(readiness(many, true), 5000).failure!!.message,
        )
    }

    @Test
    fun `内置核心的进程退出时报退出，不列节点`() {
        val outcome = externalReadyOutcome(readiness(xrayGroup, true, ready = setOf(0), exited = mapOf(1 to 255)), 5000)
        assertEquals(
            "Xray exited with code 255 before its local inbounds were ready; see the log for details",
            outcome.failure!!.message,
        )
    }

    @Test
    fun `严格进程提前停止不把其余入站报成超时或将继续启动`() {
        val strict = xrayGroup.hops
        val pendingPlugin = HopReadiness(plan(naive("pending")).hops.single(), false, false, null, null)
        for (code in listOf(null, 17)) {
            val outcome = externalReadyOutcome(listOf(
                pendingPlugin,
                HopReadiness(strict[0], true, false, code, null, abandoned = true),
                HopReadiness(strict[1], true, false, null, null),
            ), 5000)
            val expected = if (code == null) "Xray stopped before its local inbounds were ready"
                else "Xray exited with code 17 before its local inbounds were ready; see the log for details"
            assertEquals(expected, outcome.failure?.message)
            assertTrue(outcome.warnings.isEmpty())
        }
    }

    @Test
    fun `严格失败时仍记下非严格进程的退出，但不说将继续启动`() {
        val exitedPlugin = HopReadiness(plan(naive("exited")).hops.single(), false, false, 1, null)
        val pendingPlugin = HopReadiness(plan(naive("pending")).hops.single(), false, false, null, refused)
        val strict = xrayGroup.hops
        for (strictResult in listOf(
            HopReadiness(strict[0], true, false, null, refused),
            HopReadiness(strict[0], true, false, 255, null),
            HopReadiness(strict[0], true, false, null, null, abandoned = true),
        )) {
            val outcome = externalReadyOutcome(listOf(exitedPlugin, pendingPlugin, strictResult), 5000)
            assertNotNull(outcome.failure)
            assertEquals(1, outcome.warnings.size)
            val warning = outcome.warnings.single()
            assertTrue(warning, warning.contains("exited with code 1 before exited"))
            assertFalse(warning, warning.contains("starting anyway"))
        }
        // 整体照常启动时两条都记，并说明将继续启动
        val started = externalReadyOutcome(listOf(exitedPlugin, pendingPlugin), 5000)
        assertNull(started.failure)
        assertEquals(2, started.warnings.size)
        assertTrue(started.warnings.all { it.endsWith("; starting anyway") })
    }

    @Test
    fun `就绪等待的报错文案里没有凭据`() {
        val texts = listOf(
            externalReadyOutcome(readiness(xrayGroup, true, ready = setOf(0, 2), error = ProbeFailure(ProbeFailure.Kind.SOCKS5_REPLY, "unexpected SOCKS5 reply 05 ff")), 5000),
            externalReadyOutcome(readiness(xrayGroup, true), 5000),
            externalReadyOutcome(readiness(xrayGroup, true, exited = mapOf(0 to 23)), 5000),
            externalReadyOutcome(readiness(xrayGroup, false), 5000),
        ).flatMap { listOfNotNull(it.failure?.message) + it.warnings }
        assertTrue(texts.isNotEmpty())
        for (text in texts) {
            assertFalse(text, auth.username in text || auth.password in text)
        }
    }

    @Test
    fun `插件核心未就绪或退出只警告`() {
        val group = plan(naive("nv"), naive("nw")).groups
        val results = listOf(
            HopReadiness(group[0].hops[0], false, false, null, refused),
            HopReadiness(group[1].hops[0], false, false, 1, null),
        )
        val outcome = externalReadyOutcome(results, 5000)
        assertNull(outcome.failure)
        assertEquals(
            listOf(
                "naive-plugin: nv (127.0.0.1:21000) not ready after 5000 ms (Connection refused); starting anyway",
                "naive-plugin exited with code 1 before nw (127.0.0.1:21001) was ready; starting anyway",
            ),
            outcome.warnings,
        )
    }

    // ---- 认证检查（K0b）

    private fun naive(name: String) = NaiveBean().apply {
        this.name = name
        serverAddress = "$name.example.com"
        serverPort = 443
        initializeDefaultValues()
    }

    @Test
    fun `每个 strict 进程恰好查第一个跳实例，非 strict 的不查`() {
        val processes = plan(vless("x0"), naive("nv"), vless("x1"), naive("nw"))
            .groups.map { ExternalCoreProcess(it, "") }
        assertEquals(listOf("xray-plugin", "naive-plugin", "naive-plugin"), processes.map { it.group.pluginId })
        assertEquals(
            listOf("x0"),
            localAuthCheckHops(processes) { it.group.core.check != null }.map { it.bean.displayName() },
        )
        assertEquals(
            listOf("x0"),
            localAuthCheckHops(processes) { it.group.pluginId == "xray-plugin" }.map { it.bean.displayName() },
        )
        assertTrue(localAuthCheckHops(processes) { false }.isEmpty())
        assertTrue(localAuthCheckHops(emptyList()) { true }.isEmpty())
    }

    @Test
    fun `错误的密码被接受时失败，消息写明核心、不带节点名与凭据`() {
        val outcome = externalAuthOutcome(listOf(xrayGroup.hops[0] to WrongPasswordReply.Accepted))
        val failure = outcome.failure
        assertTrue("$failure", failure is ExternalCoreAuthException)
        val message = failure!!.message!!
        assertEquals(
            "Xray: local inbound accepted a wrong password, so local SOCKS authentication is not in effect; " +
                "refusing to start",
            message,
        )
        assertFalse(message, "x0" in message || auth.username in message || auth.password in message)
        assertTrue(outcome.warnings.isEmpty())
    }

    @Test
    fun `明确拒绝即通过，其它情况只警告`() {
        externalAuthOutcome(listOf(xrayGroup.hops[0] to WrongPasswordReply.Rejected("05 02 01 ff"))).let {
            assertNull(it.failure)
            assertTrue(it.warnings.isEmpty())
        }
        val outcome = externalAuthOutcome(
            listOf(xrayGroup.hops[0] to WrongPasswordReply.Unclear("unexpected SOCKS5 reply 05 ff (connection closed)"))
        )
        assertNull(outcome.failure)
        assertEquals(
            listOf(
                "Xray: local inbound 127.0.0.1:21000 gave no clear rejection of a wrong password " +
                    "(unexpected SOCKS5 reply 05 ff (connection closed)); starting anyway",
            ),
            outcome.warnings,
        )
        assertTrue(externalAuthOutcome(emptyList()).let { it.failure == null && it.warnings.isEmpty() })
    }

    // ---- 校验输出按值遮蔽

    @Test
    fun `校验输出先按值遮蔽，解析出的报错里搜不到凭据`() {
        val result = ConfigBuildResult("{}", emptyList(), 1L, TrafficBindings(emptyMap(), emptyMap(), emptySet()), emptyMap(), -1L, localAuth = auth)
        val creds = "user ${auth.username} password ${auth.password}"
        val outputs = listOf(
            // 对得回节点
            "Failed to start: main: failed to load config files: [xray_1.json] > infra/conf: failed to build " +
                "inbound config with tag in-0 > infra/conf: invalid $creds",
            // 对不回节点
            "Failed to start: main: failed to load config files: [xray_1.json] > infra/conf/serial: $creds",
            // 未知格式的尾行也可能含凭据
            "panic: $creds",
        )
        for (output in outputs) {
            // 即使误传原文，展示层也只返回已知类别。
            val raw = failure(xray.result(xrayGroup, 23, output)).message!!
            assertFalse(raw, auth.username in raw || auth.password in raw)
            val message = failure(xray.result(xrayGroup, 23, result.redactLocalAuth(output))).message!!
            assertFalse(message, auth.username in message || auth.password in message)
            assertEquals(raw, message)
        }
    }
}
