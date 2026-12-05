package io.nekohasekai.sagernet.database.preference

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyValuePairToStringTest {
    // 旧版写的 int 设置由 long 读出，调试输出也要显示数值，不是 "null"
    @Test
    fun `旧 int 设置显示数值`() {
        @Suppress("DEPRECATION")
        assertEquals("5", KeyValuePair("k").put(5).toString())
        assertEquals("7", KeyValuePair("k").put(7L).toString())
    }
}
