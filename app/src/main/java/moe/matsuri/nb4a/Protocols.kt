package moe.matsuri.nb4a

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.protocolColorAttr
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr

// Settings for all protocols, built-in or plugin
object Protocols {

    // 去重：去掉名字后整份配置相同才算重复（同类且序列化相同，见 AbstractBean.comparisonKey）。
    // 只比服务器、端口与协议时，同一 CDN 入口后 uuid / path / host 不同的节点会被当成重复删掉
    class Deduplication(val bean: AbstractBean) {
        private val key = bean.comparisonKey()

        override fun hashCode(): Int = key.hashCode()

        override fun equals(other: Any?): Boolean = other is Deduplication && key == other.key
    }

    // Display

    fun Context.getProtocolColor(): Int {
        return getColorAttr(protocolColorAttr())
    }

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