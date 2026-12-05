package moe.matsuri.nb4a

import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

// 去重按去掉名字后的整份配置：同一 CDN 入口后的不同节点保留，只是名字不同的同一节点去掉
class ProtocolsDeduplicationTest {

    private fun vmess(name: String, uuid: String, path: String = "/ws") = VMessBean().apply {
        this.name = name
        serverAddress = "cdn.example.com"
        serverPort = 443
        this.uuid = uuid
        initializeDefaultValues()
        type = "ws"
        this.path = path
    }

    private fun key(bean: io.nekohasekai.sagernet.fmt.AbstractBean) = Protocols.Deduplication(bean)

    @Test
    fun `同一入口、配置不同的节点不算重复`() {
        val a = vmess("a", "00000000-0000-0000-0000-000000000001")
        assertNotEquals(key(a), key(vmess("b", "00000000-0000-0000-0000-000000000002")))
        assertNotEquals(key(a), key(vmess("c", "00000000-0000-0000-0000-000000000001", path = "/other")))
    }

    @Test
    fun `只是名字不同的同一节点算重复`() {
        val a = vmess("HK 01", "00000000-0000-0000-0000-000000000001")
        val b = vmess("HK 01 (1)", "00000000-0000-0000-0000-000000000001")
        assertEquals(key(a), key(b))
        assertEquals(key(a).hashCode(), key(b).hashCode())
        assertEquals(1, linkedSetOf(key(a), key(b)).size)
    }

    @Test
    fun `不同协议的同一入口不算重复`() {
        val trojan = TrojanBean().apply {
            serverAddress = "cdn.example.com"; serverPort = 443; password = "pw"; initializeDefaultValues()
        }
        assertNotEquals(key(vmess("a", "00000000-0000-0000-0000-000000000001")), key(trojan))
    }
}
