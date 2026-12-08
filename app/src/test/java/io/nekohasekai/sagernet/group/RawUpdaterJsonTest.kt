package io.nekohasekai.sagernet.group

import android.app.Application
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// parseJSON 的分派：hysteria 1 原生客户端配置与 sing-box 格式的 hysteria 出站要走不同分支
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RawUpdaterJsonTest {

    private val singBoxHysteria = """
        {"type":"hysteria","tag":"hy-node","server":"1.2.3.4","server_port":8443,
         "up_mbps":10,"down_mbps":50,"auth_str":"x",
         "tls":{"enabled":true,"server_name":"a.com","insecure":true}}
    """.trimIndent()

    @Test
    fun `sing-box 的 hysteria 出站作为自定义出站原样保留`() {
        val beans = parseJSON(JSONObject(singBoxHysteria))
        assertEquals(1, beans.size)
        val bean = beans.single() as ConfigBean
        val kept = JSONObject(bean.config)
        assertEquals("hysteria", kept.getString("type"))
        assertEquals(8443, kept.getInt("server_port"))
        assertEquals("a.com", kept.getJSONObject("tls").getString("server_name"))
        assertTrue(kept.getJSONObject("tls").getBoolean("insecure"))
        assertEquals("x", kept.getString("auth_str"))
    }

    @Test
    fun `hysteria 1 原生客户端配置仍解析为 HysteriaBean`() {
        val beans = parseJSON(
            JSONObject(
                """
                {"server":"hy.example.com:8443","up_mbps":10,"down_mbps":50,"auth_str":"pw",
                 "obfs":"o","server_name":"sni.example.com","insecure":true}
                """.trimIndent()
            )
        )
        val bean = beans.single() as HysteriaBean
        assertEquals(1, bean.protocolVersion)
        assertEquals("hy.example.com", bean.serverAddress)
        assertEquals("8443", bean.serverPorts)
        assertEquals(10, bean.uploadMbps)
        assertEquals(50, bean.downloadMbps)
        assertEquals(HysteriaBean.TYPE_STRING, bean.authPayloadType)
        assertEquals("pw", bean.authPayload)
        assertEquals("o", bean.obfuscation)
        assertEquals("sni.example.com", bean.sni)
        assertTrue(bean.allowInsecure)
    }

    @Test
    fun `出站数组里的 hysteria 与其它出站各自按自己的分支处理`() {
        val array = JSONArray(
            "[$singBoxHysteria," +
                """{"type":"trojan","tag":"t","server":"5.6.7.8","server_port":443,"password":"p"},""" +
                """{"server":"hy.example.com:8443","up":"10 Mbps","down":"50 Mbps","auth_str":"pw"}]"""
        )
        val beans = parseJSON(array)
        assertEquals(3, beans.size)
        assertEquals("hysteria", JSONObject((beans[0] as ConfigBean).config).getString("type"))
        assertEquals("trojan", JSONObject((beans[1] as ConfigBean).config).getString("type"))
        assertEquals("hy.example.com", (beans[2] as HysteriaBean).serverAddress)
    }
}
