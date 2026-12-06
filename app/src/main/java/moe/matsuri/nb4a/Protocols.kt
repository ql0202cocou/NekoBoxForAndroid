package moe.matsuri.nb4a

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr

// Settings for all protocols, built-in or plugin
object Protocols {

    // Display

    // 协议名不用主色（避免与选中 / 可用的语义混淆），所有类型统一为次要文字角色
    fun Context.getProtocolColor(): Int =
        getColorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant)

    // Test

    fun genFriendlyMsg(msg: String): String {
        val msgL = msg.lowercase()
        return when {
            msgL.contains("timeout") || msgL.contains("deadline") -> {
                app.getString(R.string.connection_test_timeout)
            }

            msgL.contains("refused") || msgL.contains("closed pipe") -> {
                app.getString(R.string.connection_test_refused)
            }

            else -> msg
        }
    }

}