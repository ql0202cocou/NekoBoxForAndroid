package moe.matsuri.nb4a.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.DataFormatException

// 只覆盖不依赖 Android 框架的纯函数；b64Decode / b64EncodeUrlSafe 走
// android.util.Base64，在本地 JVM 单测里不可用，不在此测试
class UtilTest {

    @Test
    fun `redactSecrets 打码 JSON 里的密码字段`() {
        assertEquals(
            """{"password":"***"}""",
            Util.redactSecrets("""{"password":"hunter2"}""")
        )
    }

    @Test
    fun `redactSecrets 打码 YAML 里的密码行`() {
        assertEquals(
            "password: ***",
            Util.redactSecrets("password: hunter2")
        )
    }

    @Test
    fun `redactSecrets 打码 URL userinfo 里的用户名与密码`() {
        assertEquals(
            "https://***:***@example.com:443",
            Util.redactSecrets("https://user:hunter2@example.com:443")
        )
    }

    @Test
    fun `redactSecrets 打码整个 userinfo 都是凭据的 URL`() {
        assertEquals(
            "trojan://***@example.com:443",
            Util.redactSecrets("trojan://some-uuid@example.com:443")
        )
    }

    @Test
    fun `redactSecrets 打码 query 里的 secret 参数`() {
        assertEquals(
            "https://example.com/?password=***&key=***",
            Util.redactSecrets("https://example.com/?password=hunter2&key=hunter2")
        )
    }

    @Test
    fun `redactSecrets 打码字符串数组形式的密码`() {
        assertEquals(
            """{"password": ["***"], "remote_port": 443}""",
            Util.redactSecrets("""{"password": ["a", "b\"c"], "remote_port": 443}""")
        )
    }

    @Test
    fun `redactSecrets 打码 hysteria1 的 obfs，hysteria2 的 obfs 对象只打码 password`() {
        assertEquals(
            """{"obfs": "***"}""",
            Util.redactSecrets("""{"obfs": "hunter2"}""")
        )
        assertEquals(
            """{"obfs": {"type": "salamander", "password": "***"}}""",
            Util.redactSecrets("""{"obfs": {"type": "salamander", "password": "hunter2"}}""")
        )
    }

    @Test
    fun `redactDnsServerPaths 只遮蔽 dns servers 的 path`() {
        val config = """{"dns":{"servers":[{"type":"https","server":"dns.nextdns.io","path":"/abc123"},""" +
            """{"type":"udp","server":"1.1.1.1"}]},""" +
            """"outbounds":[{"type":"vmess","transport":{"type":"ws","path":"/ws"}}]}"""
        val redacted = Util.redactDnsServerPaths(config)
        assertFalse(redacted.contains("abc123"))
        assertTrue(redacted.contains("\"/***\""))
        assertTrue(redacted.contains("\"/ws\""))
        assertTrue(redacted.contains("dns.nextdns.io"))
    }

    @Test
    fun `redactDnsServerPaths 无可遮蔽内容时原样返回`() {
        val noPath = """{"dns":{"servers":[{"type":"udp","server":"1.1.1.1"}]}}"""
        assertSame(noPath, Util.redactDnsServerPaths(noPath))
        val notJson = "not a config"
        assertSame(notJson, Util.redactDnsServerPaths(notJson))
        val array = """[{"dns":{}}]"""
        assertSame(array, Util.redactDnsServerPaths(array))
    }

    @Test
    fun `redactSecrets 普通文本保持不变`() {
        val text = "server example.com port 443"
        assertEquals(text, Util.redactSecrets(text))
    }

    @Test
    fun `redactDnsAddresses 只保留 scheme 与主机`() {
        assertEquals("https://***.example.com/***", Util.redactDnsAddresses("https://dns.example.com/per-user-id/query"))
        assertEquals("https://***@dns.google/***", Util.redactDnsAddresses("https://u:p@dns.google?token=x"))
        assertEquals("tls://***.dns.nextdns.io:853", Util.redactDnsAddresses("tls://abc123.dns.nextdns.io:853"))
        assertEquals("udp://1.1.1.1:53\nquic://[2001:db8::1]:853\nlocal\n8.8.8.8",
            Util.redactDnsAddresses("udp://1.1.1.1:53\nquic://[2001:db8::1]:853\nlocal\n8.8.8.8"))
        assertEquals("https://dns.google/***", Util.redactDnsAddresses("https://dns.google/dns-query"))
    }

    @Test
    fun `分享链接里的混淆密码、shortId 与自定义头不进日志`() {
        val link = "hysteria2://h.example.com:443/?obfs=salamander&obfs-password=op1&sid=ab12&eh=X-K%3Av&extra-headers=e1#n"
        val redacted = Util.redactSecrets(link)
        for (secret in listOf("op1", "ab12", "X-K", "e1")) assertFalse(secret, redacted.contains(secret))
        assertTrue(redacted.contains("obfs=salamander"))
        assertFalse(Util.redactSecrets("proxies:\n  - {name: a, type: hysteria2, obfs-password: op2}").contains("op2"))
    }

    @Test
    fun `zlib 压缩解压往返一致`() {
        val raw = "一段要被压缩的文本 text to compress".toByteArray()
        assertArrayEquals(raw, Util.zlibDecompress(Util.zlibCompress(raw, 9)))
    }

    @Test
    fun `zlib 压缩后比输入大时不截断`() {
        // 1 字节输入压缩后比输入的 4 倍长；随机数据压不小，跨过多个缓冲区
        val random = ByteArray(100_000).also { java.util.Random(1).nextBytes(it) }
        for (raw in listOf(byteArrayOf(7), random)) {
            assertArrayEquals(raw, Util.zlibDecompress(Util.zlibCompress(raw, 9)))
        }
        // 空输入也要是完整的 zlib 流（zlibDecompress 把解不出字节的流当作截断，这里用标准库验）
        val empty = java.util.zip.InflaterInputStream(Util.zlibCompress(ByteArray(0), 9).inputStream()).readBytes()
        assertEquals(0, empty.size)
    }

    @Test
    fun `zlibDecompress 损坏数据抛 DataFormatException`() {
        assertThrows(DataFormatException::class.java) {
            Util.zlibDecompress(byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun `decodeFilename 保留 filename* 里的字面加号`() {
        assertEquals("My+Sub", Util.decodeFilename("attachment; filename*=UTF-8''My+Sub"))
        assertEquals("My Sub", Util.decodeFilename("attachment; filename*=UTF-8''My%20Sub; size=1"))
    }

    @Test
    fun `decodeFilename 参数名不区分大小写`() {
        assertEquals("sub", Util.decodeFilename("attachment; Filename*=UTF-8''sub"))
    }

    @Test
    fun `mergeMap 嵌套 map 深合并`() {
        val dst = mutableMapOf<String, Any?>("a" to mapOf("x" to 1, "y" to 2))
        Util.mergeMap(dst, mapOf("a" to mapOf("y" to 3, "z" to 4)))
        assertEquals(mapOf("x" to 1, "y" to 3, "z" to 4), dst["a"])
    }

    @Test
    fun `mergeMap 加号前缀的 key 前置列表`() {
        val dst = mutableMapOf<String, Any?>("outbounds" to listOf("b"))
        Util.mergeMap(dst, mapOf("+outbounds" to listOf("a")))
        assertEquals(listOf("a", "b"), dst["outbounds"])
    }

    @Test
    fun `mergeMap 加号后缀的 key 追加列表`() {
        val dst = mutableMapOf<String, Any?>("outbounds" to listOf("a"))
        Util.mergeMap(dst, mapOf("outbounds+" to listOf("b")))
        assertEquals(listOf("a", "b"), dst["outbounds"])
    }

    @Test
    fun `mergeMap 普通 key 直接覆盖`() {
        val dst = mutableMapOf<String, Any?>("k" to 1)
        Util.mergeMap(dst, mapOf("k" to 2))
        assertEquals(2, dst["k"])
    }

    @Test
    fun `mergeMap null 值可以覆盖已有 key`() {
        val dst = mutableMapOf<String, Any?>("k" to 1)
        Util.mergeMap(dst, mapOf("k" to null))
        assertEquals(null, dst["k"])
    }
}
