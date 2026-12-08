package io.nekohasekai.sagernet.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Test

// 链式代理「替换」成员：列表行只含有效成员，缓存里已删除成员的 id 仍留在原位置，下标换算要跳过它们
class ChainMemberReplaceTest {

    private val a = 1L
    private val deleted = 2L
    private val b = 3L
    private val p = 9L

    @Test
    fun `含已删除成员且未拖动时替换第二个有效成员换的是 B 而不是已删除的位置`() {
        // 列表显示 A、B（行 1、2）与占位行；点 B 的编辑按钮即第 2 行
        assertEquals(listOf(a, deleted, p), replaceChainMember(listOf(a, deleted, b), listOf(deleted), 2, p))
    }

    @Test
    fun `已删除成员排在最前时替换第一个有效成员`() {
        assertEquals(listOf(deleted, p), replaceChainMember(listOf(deleted, a), listOf(deleted), 1, p))
    }

    @Test
    fun `没有已删除成员或成员尚未载入时下标直接对应缓存位置`() {
        assertEquals(listOf(a, p, b), replaceChainMember(listOf(a, deleted, b), emptyList(), 2, p))
        assertEquals(listOf(a, p), replaceChainMember(listOf(a, b), emptyList(), 2, p))
    }

    @Test
    fun `越界或零追加到末尾`() {
        assertEquals(listOf(a, deleted, b, p), replaceChainMember(listOf(a, deleted, b), listOf(deleted), 0, p))
        assertEquals(listOf(a, deleted, b, p), replaceChainMember(listOf(a, deleted, b), listOf(deleted), 3, p))
        assertEquals(listOf(p), replaceChainMember(emptyList(), emptyList(), 1, p))
    }
}
