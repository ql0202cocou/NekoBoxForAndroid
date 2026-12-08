package io.nekohasekai.sagernet.fmt.trojan_go

import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// 链接里的 type 只认 original / ws；其它取值（h2、grpc 等）插件按裸 TLS 跑，必须在导入时拒绝
class TrojanGoLinkTest {

    private fun parse(query: String) =
        parseTrojanGo("trojan-go://pw@tg.example.com:443/?$query#n").apply { initializeDefaultValues() }

    @Test
    fun `original 与 ws 照常导入`() {
        assertEquals("original", parse("type=original").type)
        val ws = parse("type=ws&host=cdn.example.com&path=/tg")
        assertEquals("ws", ws.type)
        assertEquals("cdn.example.com", ws.host)
        assertEquals("/tg", ws.path)
    }

    @Test
    fun `缺省、空值与 none 归为 original`() {
        assertEquals("original", parse("sni=a.example.com").type)
        assertEquals("original", parse("type=").type)
        assertEquals("original", parse("type=none").type)
    }

    @Test
    fun `未知 type 被拒绝`() {
        for (type in listOf("h2", "grpc", "h2%2Bws", "WS")) {
            val e = assertThrows(type, UnsupportedTransportException::class.java) { parse("type=$type&path=/x") }
            assertEquals(type.replace("%2B", "+"), e.transport)
        }
    }
}
