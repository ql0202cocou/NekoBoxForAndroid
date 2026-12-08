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

    // ---- hysteria 1 原生配置里字符串形式的 up / down

    private fun hy1(extra: String): HysteriaBean {
        val json = JSONObject("""{"server":"hy.example.com:8443","auth_str":"pw",$extra}""")
        return parseJSON(json).single().apply { initializeDefaultValues() } as HysteriaBean
    }

    @Test
    fun `up 与 down 字符串按比特与字节单位换算成整 Mbps`() {
        // 比特单位：数字就是 Mbps 数
        hy1(""""up":"100 Mbps","down":"50 Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
        // 字节单位乘 8
        hy1(""""up":"12 MBps","down":"50 MBps"""").let {
            assertEquals(96, it.uploadMbps)
            assertEquals(400, it.downloadMbps)
        }
        // 空格可有可无
        hy1(""""up":"100Mbps","down":"20   Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(20, it.downloadMbps)
        }
        // 前缀按 1000 进位：G 是 1000 Mbps，K 是 0.001 Mbps，T 是 1000000 Mbps
        hy1(""""up":"1 Gbps","down":"2 GBps"""").let {
            assertEquals(1000, it.uploadMbps)
            assertEquals(16000, it.downloadMbps)
        }
        hy1(""""up":"1500 Kbps","down":"1 Tbps"""").let {
            assertEquals(2, it.uploadMbps)
            assertEquals(1_000_000, it.downloadMbps)
        }
        // 不带前缀的 bps / Bps
        hy1(""""up":"8000000 bps","down":"1000000 Bps"""").let {
            assertEquals(8, it.uploadMbps)
            assertEquals(8, it.downloadMbps)
        }
    }

    @Test
    fun `不足 1 Mbps 的正值取 1`() {
        hy1(""""up":"500 Kbps","down":"1 Bps"""").let {
            assertEquals(1, it.uploadMbps)
            assertEquals(1, it.downloadMbps)
        }
    }

    @Test
    fun `up_mbps 与 down_mbps 存在时优先于 up 与 down`() {
        hy1(""""up_mbps":5,"down_mbps":6,"up":"100 Mbps","down":"200 Mbps"""").let {
            assertEquals(5, it.uploadMbps)
            assertEquals(6, it.downloadMbps)
        }
        // 两个方向各自判断
        hy1(""""up_mbps":5,"up":"100 Mbps","down":"200 Mbps"""").let {
            assertEquals(5, it.uploadMbps)
            assertEquals(200, it.downloadMbps)
        }
    }

    @Test
    fun `解析不了的 up 与 down 留空走默认值，不抛异常`() {
        for (bad in listOf("fast", "100 mbps", "100 Mb", "Mbps", "-5 Mbps", "0 Mbps", "0", "30", "1.5 Mbps", "100 MiB", "100 Pbps", "99999999999999999999 Mbps", "")) {
            val bean = hy1(""""up":"$bad","down":"$bad"""")
            assertEquals(bad, 10, bean.uploadMbps)
            assertEquals(bad, 50, bean.downloadMbps)
        }
        // 非字符串的 up 不读
        hy1(""""up":true,"down":["100 Mbps"]""").let {
            assertEquals(10, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
    }

    @Test
    fun `只有 up 没有 down 时 down 走默认值`() {
        hy1(""""up":"100 Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
        hy1(""""down":"30 Mbps","up_mbps":8""").let {
            assertEquals(8, it.uploadMbps)
            assertEquals(30, it.downloadMbps)
        }
    }
}
