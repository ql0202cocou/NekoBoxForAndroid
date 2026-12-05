package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

// fakeip 只答 A/AAAA；别的类型交给它会报错，劫持的 DNS 出错时 sing-box 不回应答，客户端（ECH 的 HTTPS 记录查询、
// 应用的 SRV / TXT 查询）只能等到超时。内置规则和「代理」用户规则生成的 fakeip 规则都要限定查询类型，
// 并且之后仍有按同样条件匹配的非 fakeip 规则接住其余类型
class FakeDnsQueryTypeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dnsRules(mode: ConfigBuildMode, rules: List<RuleEntity>): List<JsonObject> {
        val main = ProxyEntity(id = 1, groupId = 1, userOrder = 1).putBean(SOCKSBean().apply {
            name = "socks"
            serverAddress = "s.example.org"
            serverPort = 1080
            initializeDefaultValues()
        })
        val source = MemoryConfigDataSource(listOf(ProxyGroup(id = 1)), listOf(main), rules)
        val record = ProfileRecord.of(main)
        val snapshot = ConfigSnapshot.collect(source, record, mode)
        val input = ConfigInput(mode, record, testConfigSettings(), snapshot, emptyMap(),
            FakeConfigPlatform(tempDir = tmp.newFolder()))
        val random = Random(1)
        val result = buildConfig(input, ArrayList()) { LocalSocksAuth.generate(random) }
        val config = JsonParser.parseString(result.config).asJsonObject
        return config.getAsJsonObject("dns").getAsJsonArray("rules").map { it.asJsonObject }
    }

    private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString

    @Test
    fun `fakeip 规则只接 A 与 AAAA，其余类型落到后面的规则`() {
        val proxyRule = RuleEntity(id = 1, name = "rule-1", userOrder = 1, enabled = true, domains = "domain:p.example.com", outbound = 0)
        for (mode in listOf(ConfigBuildMode.RUN, ConfigBuildMode.EXPORT)) {
            val rules = dnsRules(mode, listOf(proxyRule))
            val fake = rules.withIndex().filter { it.value.str("server") == "dns-fake" }
            assertEquals("$mode：内置与用户规则各一条 fakeip 规则：$rules", 2, fake.size)
            for ((_, rule) in fake) {
                assertEquals("$mode：fakeip 规则须限定查询类型：$rule",
                    FAKE_IP_QUERY_TYPES, rule.getAsJsonArray("query_type")?.map { it.asString })
            }
            // 用户规则的 fakeip 规则之后紧跟同一域名条件的远程 DNS 规则，接住其余类型
            val (userIndex, userFake) = fake.first { it.value.has("domain") || it.value.has("domain_suffix") }
            val next = rules[userIndex + 1]
            assertEquals("$mode：$rules", "dns-remote", next.str("server"))
            assertTrue("$mode：$rules", listOf("domain", "domain_suffix").all { next.get(it) == userFake.get(it) })
        }
    }
}
