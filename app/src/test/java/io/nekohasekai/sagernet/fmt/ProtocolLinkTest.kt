package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.SilencedLogs
import io.nekohasekai.sagernet.assertNoFailures
import io.nekohasekai.sagernet.fmt.ProtocolInventory.fieldsOf
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.http.toUri
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.toUri
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.tuic.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

// QUALITY-004：有专属分享链接的协议，字段齐全的 bean 导出链接再解析回来，字段逐个相等。
// 变体、有意不进链接的字段与原因都在 ProtocolLinkCases.kt。链接里的 base64（SS 的 userinfo、VMess 的 v2rayN JSON、
// 通用链接 sn://）走 android.util.Base64，JVM 上跑不了：SS 与 VMess 把 base64 之外的部分拆成 internal 函数来测，
// 通用链接的信封见 ProtocolContractTest
class ProtocolLinkTest {

    // 解析失败的回退链会写日志，JVM 里没有 libcore
    @get:Rule
    val logs = SilencedLogs()

    @Test
    fun `每个变体导出再解析，除清单里的字段外逐字段相等`() {
        val failures = ArrayList<String>()
        for (spec in ProtocolLinkCases.SPECS) {
            for (case in spec.cases) {
                val where = "${spec.protocol}/${case.id}"
                try {
                    val original = case.bean()
                    val link = spec.export(original)
                    val parsed = spec.parse(link)
                    failures += ProtocolInventory.diff(where, original, parsed, ignore = spec.neverInLink.keys)
                } catch (e: Throwable) {
                    failures += "$where：抛出 $e"
                }
            }
        }
        assertNoFailures(failures)
    }

    @Test
    fun `链接以约定的前缀开头`() {
        val failures = ArrayList<String>()
        for (spec in ProtocolLinkCases.SPECS) {
            // VMess 导出的是 v2rayN 的 JSON（base64 之前），没有前缀可查
            if (spec.protocol == "VMess") continue
            for (case in spec.cases) {
                val link = spec.export(case.bean())
                if (!link.startsWith(spec.prefix)) failures += "${spec.protocol}/${case.id}：链接 ${link.take(24)}… 不以 ${spec.prefix} 开头"
            }
        }
        assertNoFailures(failures)
    }

    @Test
    fun `不在清单里的每个字段至少在一个变体里是非默认值`() {
        val failures = ArrayList<String>()
        for (spec in ProtocolLinkCases.SPECS) {
            val defaults = ProtocolInventory.defaults(spec.beanClass)
            val covered = HashSet<String>()
            for (case in spec.cases) {
                val snapshot = ProtocolInventory.snapshot(case.bean())
                for ((name, value) in snapshot) if (value != defaults[name]) covered += name
            }
            for (field in fieldsOf(spec.beanClass)) {
                if (field.name in spec.neverInLink || field.name in spec.fixedByFormat || field.name in covered) continue
                failures += "${spec.protocol}.${field.name}：没有任何变体把它设成非默认值，漏导出这个字段测不出来。" +
                    "补一个变体，或写进 neverInLink 并说明原因"
            }
            for (name in spec.neverInLink.keys) {
                if (fieldsOf(spec.beanClass).none { it.name == name }) failures += "${spec.protocol}：neverInLink 里的 $name 不是 ${spec.beanClass.simpleName} 的字段"
            }
        }
        assertNoFailures(failures)
    }

    @Test
    fun `清单里的字段确实没被链接带走`() {
        // 清单变陈旧（字段后来进了链接）时要删掉，否则这个字段的导出 / 解析不再被比较
        val failures = ArrayList<String>()
        for (spec in ProtocolLinkCases.SPECS) {
            for (case in spec.cases) {
                val original = case.bean()
                ProtocolInventory.fillNonDefault(original, spec.neverInLink.keys)
                val parsed = try {
                    spec.parse(spec.export(original))
                } catch (e: Throwable) {
                    failures += "${spec.protocol}/${case.id}（清单字段填成非默认值后）：抛出 $e"
                    continue
                }
                val before = ProtocolInventory.snapshot(original)
                val after = ProtocolInventory.snapshot(parsed)
                for (name in spec.neverInLink.keys) {
                    if (before[name] == after[name]) failures += "${spec.protocol}/${case.id}.$name：写在 neverInLink 里，但导出再解析后值保持不变，该从清单删掉"
                }
            }
        }
        assertNoFailures(failures)
    }

    @Test
    fun `协议专属规格覆盖的类型都有清单里的 bean 类`() {
        for (spec in ProtocolLinkCases.SPECS) {
            val proto = ProtocolInventory.proto(spec.type)
            assertEquals(spec.protocol, proto.beanClass, spec.beanClass)
            assertTrue("${spec.protocol} 没有变体", spec.cases.isNotEmpty())
            for (case in spec.cases) assertEquals("${spec.protocol}/${case.id}", spec.beanClass, case.bean().javaClass)
        }
    }

    @Test
    fun `Shadowsocks 导出的 userinfo 是 method 冒号 password 的 URL-safe base64`() {
        val spec = ProtocolLinkCases.SPECS.single { it.protocol == "Shadowsocks" }
        for (case in spec.cases) {
            val bean = case.bean() as io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
            val link = spec.export(bean)
            val decoded = String(java.util.Base64.getUrlDecoder().decode(link.substringAfter("ss://").substringBefore("@")))
            assertEquals("${bean.method}:${bean.password}", decoded)
            // 端口后面不带 "/"（toUri 里去掉的那一段）
            assertTrue(link, link.contains("@${bean.serverAddress}:${bean.serverPort}") && !link.contains("${bean.serverPort}/"))
        }
    }

    // 认证类型为「无」时编辑器只隐藏输入框，payload 原值仍留在 bean 里，不能随链接导出
    @Test
    fun `Hysteria 1 认证类型为无时链接不带 auth`() {
        val bean = HysteriaBean().apply {
            name = "hy1-none"; serverAddress = "hy1.example.com"; serverPorts = "4443"
            protocolVersion = 1
            authPayloadType = HysteriaBean.TYPE_NONE
            authPayload = "leftover-secret"
            initializeDefaultValues()
        }
        val link = bean.toUri()
        assertTrue(link, !link.contains("auth") && !link.contains("leftover-secret"))
    }

    // 分享链接每协议一份：读取时补认的写法只在各自文件里加，导出的文本不变
    @Test
    fun `HTTP 链接的证书指纹认 certfp，也认 certificateFingerprint`() {
        val fp = "aa".repeat(32)
        val base = "https://user:pw@http.example.com:3128"
        val viaCertfp = parseHttp("$base?certfp=$fp#n")
        val viaAlias = parseHttp("$base?certificateFingerprint=$fp#n")
        assertEquals(fp, viaCertfp.certificateFingerprint)
        assertEquals(fp, viaAlias.certificateFingerprint)
        // 两个都写时 certfp 优先
        assertEquals(fp, parseHttp("$base?certificateFingerprint=${"bb".repeat(32)}&certfp=$fp").certificateFingerprint)
        // 没写时保持空
        assertTrue(parseHttp(base).certificateFingerprint.isNullOrEmpty())
        // 导出只写 certfp，两种写法读出的 bean 导出同一条链接
        val exported = viaCertfp.apply { initializeDefaultValues() }.toUri()
        assertEquals(exported, viaAlias.apply { initializeDefaultValues() }.toUri())
        assertTrue(exported, exported.contains("certfp=$fp") && !exported.contains("certificateFingerprint"))
        // 明文 http 没有 TLS，指纹别名同样不读
        assertTrue(parseHttp("http://http.example.com:3128?certificateFingerprint=$fp").certificateFingerprint.isNullOrEmpty())
    }

    @Test
    fun `TUIC 链接的三个布尔参数认 1 与 true，其它值不开`() {
        val head = "tuic://00000000-0000-4000-8000-000000000001:tok@tuic.example.com:8443?congestion_control=bbr&udp_relay_mode=native"
        for (on in listOf("1", "true")) {
            val bean = parseTuic("$head&allow_insecure=$on&disable_sni=$on&zero_rtt=$on#n")
            assertEquals(on, true, bean.allowInsecure)
            assertEquals(on, true, bean.disableSNI)
            assertEquals(on, true, bean.reduceRTT)
        }
        // zero_rtt 的全名同样走标志位判断
        assertEquals(true, parseTuic("$head&zero_rtt_handshake=true").reduceRTT)
        for (off in listOf("0", "false", "yes", "TRUE", "")) {
            val bean = parseTuic("$head&allow_insecure=$off&disable_sni=$off&zero_rtt=$off")
            assertTrue(off, bean.allowInsecure != true && bean.disableSNI != true && bean.reduceRTT != true)
        }
        // 导出始终写 "1"：两种写法读出的 bean 导出同一条链接
        val one = parseTuic("$head&allow_insecure=1&disable_sni=1&zero_rtt=1#n").apply { initializeDefaultValues() }.toUri()
        val word = parseTuic("$head&allow_insecure=true&disable_sni=true&zero_rtt=true#n").apply { initializeDefaultValues() }.toUri()
        assertEquals(one, word)
        assertTrue(one, one.contains("allow_insecure=1") && one.contains("disable_sni=1") && one.contains("zero_rtt=1") && !one.contains("true"))
    }
}
