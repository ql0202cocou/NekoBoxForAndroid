package io.nekohasekai.sagernet.fmt.v2ray

import io.nekohasekai.sagernet.SilencedLogs
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.ktx.parseProxies
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

// VLESS / Trojan 链接的 sni：导入时空 sni 回退到 host，导出须让往返后的 TLS 服务器名不变。
// sni 为空时两个核心都用服务器地址（sing-box common/tls/std_client.go newSTDClient、XrayConfig 的兜底）
class TlsLinkSniTest {

    @get:Rule
    val logs = SilencedLogs()

    private fun roundTrip(bean: StandardV2RayBean): StandardV2RayBean {
        val link = bean.toUriVMessVLESSTrojan(bean is TrojanBean)
        return runBlocking { parseProxies(link) { false } }.single() as StandardV2RayBean
    }

    private fun sniParam(bean: StandardV2RayBean) =
        bean.toUriVMessVLESSTrojan(bean is TrojanBean).replaceBefore("://", "https").toHttpUrl().queryParameter("sni")

    private fun vless(block: VMessBean.() -> Unit) = VMessBean().apply {
        serverAddress = "server.example.com"; serverPort = 443
        uuid = "00000000-0000-4000-8000-000000000001"; alterId = -1
        block(); initializeDefaultValues()
    }

    private fun trojan(block: TrojanBean.() -> Unit) = TrojanBean().apply {
        serverAddress = "server.example.com"; serverPort = 443; password = "pw"
        block(); initializeDefaultValues()
    }

    @Test
    fun `空 sni 加 host 往返后仍是服务器地址`() {
        val beans = listOf(
            vless { type = "ws"; host = "cdn.example.com"; path = "/ws"; security = "tls" },
            vless { type = "httpupgrade"; host = "cdn.example.com"; security = "tls" },
            trojan { type = "ws"; host = "cdn.example.com"; security = "tls" },
            vless { type = "ws"; host = "cdn.example.com"; security = "tls"; serverAddress = "203.0.113.7" },
        )
        for (bean in beans) {
            val back = roundTrip(bean)
            assertEquals(bean.serverAddress, back.sni)
            assertEquals("cdn.example.com", back.host)
        }
    }

    @Test
    fun `填了 sni 或没有 host 时照旧`() {
        assertEquals("sni.example.com", sniParam(vless { type = "ws"; host = "cdn.example.com"; security = "tls"; sni = "sni.example.com" }))
        assertNull(sniParam(vless { type = "ws"; security = "tls" }))
        assertNull(sniParam(trojan { security = "tls" }))
        // 不开 TLS 不写 sni
        assertNull(sniParam(vless { type = "ws"; host = "cdn.example.com"; security = "none" }))
    }
}
