package io.nekohasekai.sagernet.fmt.hysteria

import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_AUTO
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_HYSTERIA
import io.nekohasekai.sagernet.fmt.CoreConflict
import io.nekohasekai.sagernet.fmt.CoreDecision
import io.nekohasekai.sagernet.fmt.decideCore
import io.nekohasekai.sagernet.fmt.isCertificateFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Hysteria 2 官方链接的 pinSHA256：导入成整证书固定，内置核心不能固定时整个节点拒绝，而不是变成不校验
class Hysteria2LinkTest {

    private val hex = "ba88451" + "7a1".repeat(19)
    private val colons = hex.uppercase().chunked(2).joinToString(":")

    private fun parse(query: String) =
        parseHysteria2("hysteria2://pw@hy2.example.com:443/?$query#n").apply { initializeDefaultValues() }

    @Test
    fun `pinSHA256 按官方规整后作为证书固定`() {
        assertEquals(64, hex.length)
        val bean = parse("insecure=1&pinSHA256=$colons")
        assertEquals(hex, bean.certificateFingerprint)
        assertTrue(isCertificateFingerprint(bean.certificateFingerprint))
        assertEquals(hex, parse("pinSHA256=${hex.chunked(2).joinToString("-")}").certificateFingerprint)

        val decision = decideCore(TYPE_HYSTERIA, CORE_AUTO, bean, false)
        assertTrue("应拒绝，实际 $decision", decision is CoreDecision.Rejected)
        assertEquals(
            setOf(CoreConflict.PROTOCOL_CERTIFICATE_PIN),
            (decision as CoreDecision.Rejected).conflicts.map { it.id }.toSet(),
        )
    }

    @Test
    fun `自家 certfp 优先，空的 pinSHA256 不算固定`() {
        val own = "c0".repeat(32)
        assertEquals(own, parse("pinSHA256=$colons&certfp=$own").certificateFingerprint)
        assertEquals("", parse("insecure=1&pinSHA256=").certificateFingerprint)
        assertEquals("", parse("insecure=1").certificateFingerprint)
    }
}
