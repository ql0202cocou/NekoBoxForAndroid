package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.ClashNodeFailure
import io.nekohasekai.sagernet.fmt.ClashNodeResult
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// 写了键没写值（YAML null，如 `client-fingerprint:`）：这几个键在 mihomo 里都带 omitempty，结构解码器遇到 nil 什么都不设
//（v1.19.32 common/structure/structure.go 的 Decoder.decode），与不写这个键相同。导入结果要与不写一致，不能整节点拒绝
class ClashNullValueTest {

    private val uuid = "00000000-0000-0000-0000-00000000000a"

    private fun parse(node: String) = parseClash(loadClashYaml("proxies:\n  - $node"))

    // 同一节点写 key: 与不写 key 导入出的 bean 逐字节相同
    private fun assertSameAsAbsent(base: String, nullPart: String) {
        val absent = parse("{$base}")
        val withNull = parse("{$base, $nullPart}")
        val node = withNull.nodes.single()
        assertTrue("$nullPart：$node", node is ClashNodeResult.Imported)
        assertArrayEquals(nullPart, KryoConverters.serialize(absent.beans.single()), KryoConverters.serialize(withNull.beans.single()))
    }

    @Test
    fun `client-fingerprint 为空：VMess、VLESS、Trojan 照常导入，与不写相同`() {
        for (base in listOf(
            "name: a, type: vmess, server: s.example.com, port: 443, uuid: $uuid, alterId: 0, cipher: auto, tls: true",
            "name: a, type: vless, server: s.example.com, port: 443, uuid: $uuid, tls: true",
            "name: a, type: trojan, server: s.example.com, port: 443, password: pw",
        )) assertSameAsAbsent(base, "client-fingerprint: ")
    }

    @Test
    fun `smux 的 max-streams 为空：与不写相同`() {
        val base = "name: a, type: vless, server: s.example.com, port: 443, uuid: $uuid, tls: true"
        val absent = parse("{$base, smux: {enabled: true}}")
        val withNull = parse("{$base, smux: {enabled: true, max-streams: }}")
        assertTrue(withNull.nodes.single() is ClashNodeResult.Imported)
        assertArrayEquals(KryoConverters.serialize(absent.beans.single()), KryoConverters.serialize(withNull.beans.single()))
    }

    @Test
    fun `VLESS 的 packet-encoding 为空：仍按默认 xudp，不变成 none`() {
        val base = "name: a, type: vless, server: s.example.com, port: 443, uuid: $uuid, tls: true"
        assertSameAsAbsent(base, "packet-encoding: ")
        assertEquals(2, (parse("{$base, packet-encoding: }").beans.single() as VMessBean).packetEncoding)
        assertSameAsAbsent("name: a, type: vmess, server: s.example.com, port: 443, uuid: $uuid, alterId: 0, cipher: auto", "packet-encoding: ")
    }

    @Test
    fun `写了值但类型不对仍拒绝`() {
        val node = parse("{name: a, type: vless, server: s.example.com, port: 443, uuid: $uuid, tls: true, client-fingerprint: [chrome]}")
            .nodes.single()
        assertTrue("$node", node is ClashNodeResult.Failed && node.failure == ClashNodeFailure.INVALID_VALUE)
    }
}
