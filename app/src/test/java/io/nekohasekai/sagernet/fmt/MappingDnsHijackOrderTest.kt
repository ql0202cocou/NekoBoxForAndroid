package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

// 映射入站把目的地改写成外核跳的服务器再路由（sing-box direct 入站的 override），内置的 port 53 / protocol dns 劫持
// 排在它们前面时，服务端口为 53 的外核跳整条连接被当成 DNS 截走。映射入站的规则必须先于这两条，用户规则仍在其后。
// 「解析目标地址」的全局 resolve 同理排在映射入站规则之后：否则外核跳的服务器地址先按 IPv6 模式解析，查询失败即拒绝连接
class MappingDnsHijackOrderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun trojanGo(id: Long, port: Int) = ProxyEntity(id = id, groupId = 1, userOrder = id)
        .putBean(TrojanGoBean().apply {
            name = "trojan-go-$id"
            serverAddress = "t$id.example.org"
            serverPort = port
            password = "fake-password"
            initializeDefaultValues()
        })

    // VLESS + REALITY 自动选核走 Xray（外核，经映射）
    private fun vless(id: Long, port: Int) = ProxyEntity(id = id, groupId = 1, userOrder = id)
        .putBean(VMessBean().apply {
            name = "vless-$id"
            serverAddress = "x$id.example.com"
            serverPort = port
            uuid = "00000000-0000-0000-0000-0000000000%02x".format(id)
            alterId = -1
            initializeDefaultValues()
            security = "tls"
            sni = "x$id.example.com"
            realityPubKey = CoreTestNodes.REALITY_KEY
            realityShortId = CoreTestNodes.SHORT_ID
        })

    private fun chain(id: Long, vararg members: Long) = ProxyEntity(id = id, groupId = 1, userOrder = id)
        .putBean(ChainBean().apply {
            name = "chain-$id"
            proxies = members.toList()
            initializeDefaultValues()
        })

    private fun rules(
        main: ProxyEntity, profiles: List<ProxyEntity>, rules: List<RuleEntity>, resolveDestination: Boolean = false,
    ): List<JsonObject> {
        val source = MemoryConfigDataSource(listOf(ProxyGroup(id = 1)), profiles, rules)
        val record = ProfileRecord.of(main)
        val snapshot = ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN)
        val settings = testConfigSettings().copy(resolveDestination = resolveDestination)
        val input = ConfigInput(ConfigBuildMode.RUN, record, settings, snapshot, emptyMap(),
            FakeConfigPlatform(tempDir = tmp.newFolder()))
        val random = Random(1)
        val result = buildConfig(input, ArrayList()) { LocalSocksAuth.generate(random) }
        val config = JsonParser.parseString(result.config).asJsonObject
        return config.getAsJsonObject("route").getAsJsonArray("rules").map { it.asJsonObject }
    }

    private fun List<JsonObject>.indexOfHijack(key: String, value: String) = indexOfFirst {
        it.get("action")?.asString == "hijack-dns" && !it.has("inbound") && it.get(key)?.toString() == value
    }

    private fun List<JsonObject>.mappingIndices() = indices.filter { i ->
        this[i].getAsJsonArray("inbound")?.all { it.asString.contains("-mapping-") } == true
    }

    @Test
    fun `端口 53 的外核跳：映射入站规则排在 DNS 劫持之前，用户规则在其后`() {
        // 链 9：最先拨号的 Trojan-Go（53 端口）→ 出口 Xray（53 端口）；两跳都经映射
        val profiles = listOf(trojanGo(1, 53), vless(2, 53), chain(9, 1, 2))
        val userRule = RuleEntity(id = 1, name = "rule-1", userOrder = 1, enabled = true, domains = "r.example.com", outbound = -1)
        val list = rules(profiles[2], profiles, listOf(userRule))

        val mapping = list.mappingIndices()
        assertEquals("两跳各有映射入站的规则：$list", true, mapping.size >= 2)
        val port53 = list.indexOfHijack("port", "[53]")
        val dns = list.indexOfHijack("protocol", "[\"dns\"]")
        assertTrue("缺少内置 DNS 劫持：$list", port53 >= 0 && dns >= 0)
        assertTrue("映射入站规则须先于 port 53 劫持：$list", mapping.all { it < port53 && it < dns })
        assertEquals("两条劫持紧挨在映射入站规则之后", listOf(mapping.max() + 1, mapping.max() + 2), listOf(port53, dns))

        val user = list.indexOfFirst { it.toString().contains("r.example.com") }
        assertTrue("用户规则仍在 DNS 劫持之后：$list", user > dns)
        // sniff 仍是第一条，作用于所有入站
        assertEquals("sniff", list.first().get("action")?.asString)
    }

    @Test
    fun `解析目标地址：全局 resolve 排在映射入站规则之后、DNS 劫持之前，sniff 仍在最前`() {
        val profiles = listOf(trojanGo(1, 443), vless(2, 443), chain(9, 1, 2))
        val userRule = RuleEntity(id = 1, name = "rule-1", userOrder = 1, enabled = true, domains = "r.example.com", outbound = -1)
        val list = rules(profiles[2], profiles, listOf(userRule), resolveDestination = true)

        val mapping = list.mappingIndices()
        assertTrue("两跳各有映射入站的规则：$list", mapping.size >= 2)
        val resolve = list.indexOfFirst { it.get("action")?.asString == "resolve" && !it.has("inbound") }
        assertTrue("缺少全局 resolve：$list", resolve >= 0)
        assertEquals("全局 resolve 紧接在映射入站规则之后：$list", mapping.max() + 1, resolve)
        assertEquals("sniff", list.first().get("action")?.asString)
        val port53 = list.indexOfHijack("port", "[53]")
        assertTrue("全局 resolve 仍在 DNS 劫持之前：$list", resolve < port53)
        val user = list.indexOfFirst { it.toString().contains("r.example.com") }
        assertTrue("用户规则在全局 resolve 之后：$list", user > resolve)
    }
}
