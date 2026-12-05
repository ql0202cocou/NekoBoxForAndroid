package io.nekohasekai.sagernet.ktx

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

// 用 Robolectric 里 Android 自带的 org.json 对照：检查放行的输入，JSONTokener 解析出的层数不超过上限
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JsonNestingTest {

    private fun depthOf(value: Any?): Int = when (value) {
        is JSONArray -> 1 + (0 until value.length()).maxOfOrNull { depthOf(value.opt(it)) }.let { it ?: 0 }
        is JSONObject -> 1 + value.keys().asSequence().maxOfOrNull { depthOf(value.opt(it)) }.let { it ?: 0 }
        else -> 0
    }

    private fun rejected(text: String, maxDepth: Int = 64) =
        assertThrows(IllegalArgumentException::class.java) { text.checkJsonNesting(maxDepth) }

    @Test
    fun `字面量中间的引号不能藏起后面的括号`() {
        val payload = "[a\", " + "[".repeat(100_000) + "\"]"
        rejected(payload)
        // 单引号与对象键同理
        rejected("{k': " + "[".repeat(100) + "'}")
    }

    @Test
    fun `等号箭头分隔符不吞掉字符串开头的引号`() {
        val nested = "[".repeat(3) + "1" + "]".repeat(3)
        val text = "{\"a\"=>\"x,\", k: $nested, \"z\": \"q\"}"
        assertEquals(4, depthOf(JSONTokener(text).nextValue()))
        text.checkJsonNesting(4)
        rejected(text, 3)
    }

    @Test
    fun `开头的 BOM 不当作字面量`() {
        // 当成字面量会吞掉开头的引号，把字符串里的括号算进层数
        val text = "\uFEFF\"[x\""
        assertEquals("[x", JSONTokener(text).nextValue())
        text.checkJsonNesting(0)
    }

    @Test
    fun `字符串与注释里的括号不计层数`() {
        val text = """
            # [[[[
            // {{{{
            /* [[[[ */ {"a[": 'b{', "c": ["\"[[", 'it\'s [']}
        """.trimIndent()
        assertEquals(2, depthOf(JSONTokener(text).nextValue()))
        text.checkJsonNesting(2)
        rejected(text, 1)
    }

    @Test
    fun `随机输入放行时解析层数不超过上限`() {
        val alphabet = "[]{}\"'\\,:=>#/*\n a1"
        val random = Random(20261205)
        var parsed = 0
        repeat(300_000) {
            val text = String(CharArray(random.nextInt(1, 15)) { alphabet[random.nextInt(alphabet.length)] })
            if (runCatching { text.checkJsonNesting(2) }.isFailure) return@repeat
            val value = runCatching { JSONTokener(text).nextValue() }.getOrNull() ?: return@repeat
            parsed++
            assertTrue("放行了 ${depthOf(value)} 层：$text", depthOf(value) <= 2)
        }
        assertTrue("解析成功的样本太少：$parsed", parsed > 1000)
    }
}
