package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Test

// 强制解析把 serverAddress 改成 IP（GroupUpdater.rewriteAddress）：先 fillSniFromServerAddress、fillHostFromServerAddress，
// 再改地址。空着的传输 Host 要留住原来的域名，否则各核心退到服务器地址，Host 就成了 IP
class ForceResolveHostTest {

    private fun rewrite(bean: AbstractBean, ip: String = "192.0.2.10") {
        fillSniFromServerAddress(bean)
        fillHostFromServerAddress(bean)
        bean.serverAddress = ip
    }

    private fun vmess(type: String, security: String = "none", host: String = "") = VMessBean().apply {
        serverAddress = "node.example.com"
        serverPort = 443
        uuid = "00000000-0000-0000-0000-000000000001"
        initializeDefaultValues()
        this.type = type
        this.security = security
        this.host = host
        path = "/p"
    }

    @Test
    fun `ws、httpupgrade、xhttp 的空 Host 保留原域名，有无 TLS 都一样`() {
        for (type in listOf("ws", "httpupgrade", "xhttp", "websocket", "splithttp")) {
            for (security in listOf("none", "tls")) {
                val bean = vmess(type, security)
                rewrite(bean)
                assertEquals("$type / $security", "node.example.com", bean.host)
                assertEquals("$type / $security", "192.0.2.10", bean.serverAddress)
            }
        }
    }

    @Test
    fun `用户写了 Host 不改`() {
        val bean = vmess("ws", host = "cdn.example.net")
        rewrite(bean)
        assertEquals("cdn.example.net", bean.host)
    }

    @Test
    fun `其它传输不补 Host：http 没写 Host 时两个核心都不取服务器地址`() {
        for (type in listOf("tcp", "http", "grpc")) {
            val bean = vmess(type)
            rewrite(bean)
            assertEquals(type, "", bean.host)
        }
    }

    @Test
    fun `Trojan-Go 只补 ws 的 Host`() {
        val ws = TrojanGoBean().apply {
            serverAddress = "tg.example.com"; serverPort = 443; password = "pw"; type = "ws"; host = ""; sni = ""
        }
        rewrite(ws)
        assertEquals("tg.example.com", ws.host)
        assertEquals("tg.example.com", ws.sni)
        val original = TrojanGoBean().apply {
            serverAddress = "tg.example.com"; serverPort = 443; password = "pw"; type = "original"; host = ""; sni = ""
        }
        rewrite(original)
        assertEquals("", original.host)
    }
}
