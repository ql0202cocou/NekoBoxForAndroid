package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.ktx.parseNumericAddress
import java.net.InetAddress

class Subnet(val address: InetAddress, val prefixSize: Int) {
    companion object {
        fun fromString(value: String): Subnet? {
            val parts = value.split('/', limit = 2)
            val addr = parts[0].parseNumericAddress() ?: return null
            return if (parts.size == 2) try {
                val prefixSize = parts[1].toInt()
                if (prefixSize < 0 || prefixSize > addr.address.size shl 3) null else Subnet(addr,
                    prefixSize)
            } catch (_: NumberFormatException) {
                null
            } else Subnet(addr, addr.address.size shl 3)
        }
    }

    init {
        val addressLength = address.address.size shl 3
        require(prefixSize in 0..addressLength) { "prefixSize $prefixSize not in 0..$addressLength" }
    }
}
