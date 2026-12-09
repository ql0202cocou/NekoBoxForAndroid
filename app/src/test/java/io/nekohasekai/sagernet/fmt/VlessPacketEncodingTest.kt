package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import moe.matsuri.nb4a.SingBoxOptions.Outbound_VLESSOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_VMessOptions
import org.junit.Assert.assertEquals
import org.junit.Test

// sing-box 出站的 packet_encoding：vision 流控下一律写 xudp，不看包编码的设置（原生 UDP 命令不带流控，sing-box
// 服务端拒绝，packetaddr 走的也是这条命令）；不用 vision 时照旧——没选写空串（协议原生 UDP），选了照写
class VlessPacketEncodingTest {

    private fun vless(flow: String, packetEncoding: Int) = VMessBean().apply {
        alterId = -1
        initializeDefaultValues()
        serverAddress = "vless.example.com"
        serverPort = 443
        uuid = "5783a3e7-e373-51cd-8642-c83782b807c5"
        encryption = flow
        security = "tls"
        this.packetEncoding = packetEncoding
    }

    private fun encodingOf(bean: VMessBean) =
        (buildSingBoxOutboundStandardV2RayBean(bean, false) as Outbound_VLESSOptions).packet_encoding

    @Test
    fun `vision 流控下不管选了什么包编码都写 xudp`() {
        assertEquals("没选", "xudp", encodingOf(vless(StandardV2RayBean.FLOW_VISION, 0)))
        assertEquals("选了 packetaddr", "xudp", encodingOf(vless(StandardV2RayBean.FLOW_VISION, 1)))
        assertEquals("选了 xudp", "xudp", encodingOf(vless(StandardV2RayBean.FLOW_VISION, 2)))
    }

    @Test
    fun `不用 vision 时显式选的包编码照写`() {
        assertEquals("packetaddr", encodingOf(vless("", 1)))
        assertEquals("xudp", encodingOf(vless("", 2)))
    }

    @Test
    fun `不用 vision 时没选包编码仍写空串`() {
        assertEquals("", encodingOf(vless("", 0)))
        assertEquals("", encodingOf(vless("auto", 0)))
        val vmess = VMessBean().apply {
            initializeDefaultValues()
            serverAddress = "vmess.example.com"
            serverPort = 443
            uuid = "5783a3e7-e373-51cd-8642-c83782b807c5"
        }
        assertEquals("", (buildSingBoxOutboundStandardV2RayBean(vmess, false) as Outbound_VMessOptions).packet_encoding)
    }
}
