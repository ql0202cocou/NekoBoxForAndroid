package io.nekohasekai.sagernet.uitest

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.fmt.ClashImportException
import io.nekohasekai.sagernet.fmt.ProfileBuildException
import io.nekohasekai.sagernet.fmt.v2ray.InvalidXhttpExtraException
import io.nekohasekai.sagernet.fmt.v2ray.canonicalXhttpExtra
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.userMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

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
}
