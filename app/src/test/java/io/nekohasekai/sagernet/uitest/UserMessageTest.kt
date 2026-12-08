package io.nekohasekai.sagernet.uitest

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.fmt.ClashImportException
import io.nekohasekai.sagernet.fmt.ProfileBuildException
import io.nekohasekai.sagernet.fmt.VALUE_NOT_SHOWN
import io.nekohasekai.sagernet.fmt.v2ray.InvalidXhttpExtraException
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedSecurityException
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import io.nekohasekai.sagernet.fmt.v2ray.XhttpParametersLostException
import io.nekohasekai.sagernet.fmt.v2ray.canonicalXhttpExtra
import io.nekohasekai.sagernet.fmt.v2ray.requireV2RaySecurity
import io.nekohasekai.sagernet.fmt.v2ray.requireV2RayTransport
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.userMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** 给用户看的错误文字（userMessage）：英文的异常消息换成本地化文案，只带计数与已过滤的键名，不带值 */
class UserMessageTest : UiTestBase() {

    @Test
    fun clashImportWithNothingImportedShowsLocalizedCounts() {
        val e = assertThrows(ClashImportException::class.java) {
            runBlocking {
                RawUpdater.parseRaw(
                    "proxies:\n" +
                            "  - {name: node-zq20, type: snell, server: snell-zq21.example.com, port: 443, psk: psk-zq22}\n" +
                            "  - {name: node-zq23, type: socks5, server: 192.0.2.88, port: port-zq27}",
                )
            }
        }
        val message = e.userMessage
        assertEquals(app.getString(R.string.clash_import_none, 2, 1, 1), message)
        for (secret in listOf("zq20", "zq21", "zq22", "zq23", "192.0.2.88", "zq27")) {
            assertFalse(secret, message.contains(secret))
        }
    }

    @Test
    fun xhttpRejectionOfTheWholeExtraHasNoKeyPath() {
        val e = assertThrows(InvalidXhttpExtraException::class.java) { canonicalXhttpExtra("[1]") }
        assertEquals(
            app.getString(R.string.xhttp_extra_invalid, app.getString(R.string.xhttp_reject_not_json_object)),
            e.userMessage,
        )
    }

    @Test
    fun profileBuildFailureKeepsTheNameAndLocalizesTheCause() {
        val cause = assertThrows(InvalidXhttpExtraException::class.java) { canonicalXhttpExtra("[1]") }
        assertEquals("xh: ${cause.userMessage}", ProfileBuildException("xh", cause).userMessage)
        // 其余原因与原来的消息一字不差
        val plain = IllegalStateException("plain reason")
        assertEquals(ProfileBuildException("xh", plain).message, ProfileBuildException("xh", plain).userMessage)
    }

    // 传输方式 / security 不支持与 xhttp 参数丢失：本地化文案，取值只回显形态合格的（与英文消息同一规则）
    private fun assertImportRejections(
        transport: String, security: String, lost: String, notJsonObject: String,
    ) {
        val unsupported = assertThrows(UnsupportedTransportException::class.java) { requireV2RayTransport("h9") }
        assertEquals(transport.format("\"h9\""), unsupported.userMessage)
        // 英文消息留给日志，不变
        assertEquals("unsupported transport \"h9\"", unsupported.message)

        val badSecurity = assertThrows(UnsupportedSecurityException::class.java) { requireV2RaySecurity("xtls") }
        assertEquals(security.format("\"xtls\""), badSecurity.userMessage)

        assertEquals(lost, XhttpParametersLostException().userMessage)

        // 形态不合格的取值不回显，也不透露长度
        for (e in listOf(
            UnsupportedTransportException("ws zq40/secret"),
            UnsupportedSecurityException("tls zq41/secret"),
            UnsupportedTransportException("a".repeat(65)),
            UnsupportedTransportException(null),
        )) {
            val message = e.userMessage
            assertTrue(message, message.endsWith(VALUE_NOT_SHOWN))
            for (secret in listOf("zq40", "zq41", "secret", "65", "aaaa")) {
                assertFalse(secret, message.contains(secret))
            }
        }

        // InvalidXhttpExtraException 同属 UnsupportedTransportException，仍走自己的分支
        val xhttp = assertThrows(InvalidXhttpExtraException::class.java) { canonicalXhttpExtra("[1]") }
        assertEquals(
            app.getString(R.string.xhttp_extra_invalid, notJsonObject),
            xhttp.userMessage,
        )

        // 构建失败包着这类原因时同样取本地化文案
        assertEquals("xh: ${transport.format("\"h9\"")}", ProfileBuildException("xh", unsupported).userMessage)
        assertEquals("xh: $lost", ProfileBuildException("xh", XhttpParametersLostException()).userMessage)
    }

    @Test
    fun importRejectionsAreLocalizedInEnglish() = assertImportRejections(
        transport = "Unsupported transport: %1\$s",
        security = "Unsupported security: %1\$s",
        lost = "XHTTP parameters were lost; re-import the node or update the subscription",
        notJsonObject = "not a valid JSON object",
    )

    @Test
    @Config(qualifiers = "zh-rCN-w411dp-h914dp-port-notnight-xhdpi")
    fun importRejectionsAreLocalizedInSimplifiedChinese() = assertImportRejections(
        transport = "不支持的传输方式：%1\$s",
        security = "不支持的 security 取值：%1\$s",
        lost = "XHTTP 参数已丢失，请重新导入节点或更新订阅",
        notJsonObject = "不是有效的 JSON 对象",
    )
}
