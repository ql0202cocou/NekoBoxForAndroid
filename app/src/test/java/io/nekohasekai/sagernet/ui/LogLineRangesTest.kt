package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

// 日志着色的切行：范围必须落在真实的行上，\r\n 不能让后面的行错位
class LogLineRangesTest {

    private fun lines(text: String): List<String> {
        val out = mutableListOf<String>()
        forEachLogLine(text) { start, end -> out += text.substring(start, end) }
        return out
    }

    @Test
    fun crlfDoesNotShiftLaterLines() {
        val text = "INFO[0] a\r\nERROR[1] b\nWARN[2] c"
        assertEquals(listOf("INFO[0] a\r", "ERROR[1] b", "WARN[2] c"), lines(text))
    }

    @Test
    fun trailingNewlineAndEmptyLines() {
        assertEquals(listOf("a", "", "b"), lines("a\n\nb\n"))
        assertEquals(emptyList<String>(), lines(""))
    }
}
