package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import org.junit.Assert.assertEquals
import org.junit.Test

// hysteria / hysteria2 的 up、down 按 mihomo 的 StringToBps（common/utils/mbps.go）解析后换成整 Mbps，
// 不能只取空格前的数字把单位都当 Mbps
class ClashHysteriaRateTest {

    private fun bean(type: String, up: String, down: String) =
        parseClash(loadClashYaml("proxies:\n  - {name: h, type: $type, server: h.example.com, port: 443, up: '$up', down: '$down', password: pw}"))
            .beans.single() as HysteriaBean

    private fun assertRate(expected: Int, text: String) {
        for (type in listOf("hysteria", "hysteria2")) {
            val bean = bean(type, text, text)
            assertEquals("$type up $text", expected, bean.uploadMbps)
            assertEquals("$type down $text", expected, bean.downloadMbps)
        }
    }

    @Test
    fun `带单位的按 mihomo 换算`() {
        assertRate(100, "100")
        assertRate(100, "100 Mbps")
        assertRate(100, "100Mbps")
        assertRate(1000, "1 Gbps")
        assertRate(800, "100 MBps")
        assertRate(2_000_000, "2 Tbps")
        assertRate(8, "1000 KBps")
    }

    @Test
    fun `不是整 Mbps 的四舍五入，非零至少 1`() {
        assertRate(1, "500 Kbps")
        assertRate(2, "1500 Kbps")
        assertRate(1, "1 Bps")
        assertRate(1, "100 Kbps")
        // mihomo 对小写 b 按整数除以 8：1 bps 得 0 字节
        assertRate(0, "1 bps")
    }

    @Test
    fun `对不上格式的取各版本默认值`() {
        for (text in listOf("100 mbps", "fast", "-5", "1.5", "")) {
            assertEquals(text, 100, bean("hysteria", text, text).uploadMbps)
            assertEquals(text, 0, bean("hysteria2", text, text).uploadMbps)
        }
    }
}
