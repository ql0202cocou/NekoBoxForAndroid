package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// BUG-012：订阅更新结果只在订阅身份未变时才写库
class SubscriptionIdentityTest {

    private fun group(
        link: String = "https://a.example/sub",
        type: Int = GroupType.SUBSCRIPTION,
        forceResolve: Boolean = false,
        nameserver: String = "",
        edit: SubscriptionBean.() -> Unit = {},
    ) = ProxyGroup(
        id = 1, type = type, proxyServerNameserver = nameserver,
        subscription = SubscriptionBean().apply {
            initializeDefaultValues()
            this.link = link
            this.forceResolve = forceResolve
            edit()
        },
    )

    private fun superseded(started: ProxyGroup, current: ProxyGroup) =
        isSubscriptionSuperseded(started.subscriptionIdentity(), current)

    @Test
    fun `链接从 A 改成 B 后，A 的结果过期`() {
        assertTrue(superseded(group(link = "https://a.example/sub"), group(link = "https://b.example/sub")))
    }

    @Test
    fun `链接只差首尾空白不算换了订阅`() {
        // 旧版本保存时不去空白，编辑器现在保存的是去空白后的链接
        assertFalse(superseded(group(link = "https://a.example/sub \n"), group(link = "https://a.example/sub")))
    }

    @Test
    fun `分组类型改变后结果过期`() {
        assertTrue(superseded(group(), group(type = GroupType.BASIC)))
    }

    @Test
    fun `自定义 UA 与强制解析 去重开关改变后结果过期`() {
        val started = group()
        assertTrue(superseded(started, group { customUserAgent = "other" }))
        assertTrue(superseded(started, group(forceResolve = true)))
        assertTrue(superseded(started, group { deduplication = !(deduplication ?: false) }))
    }

    @Test
    fun `节点解析 DNS 只在强制解析开着时参与身份`() {
        assertTrue(
            superseded(group(forceResolve = true, nameserver = "1.1.1.1"), group(forceResolve = true, nameserver = "8.8.8.8"))
        )
        assertFalse(superseded(group(nameserver = "1.1.1.1"), group(nameserver = "8.8.8.8")))
    }

    @Test
    fun `不影响下载内容的设置改变不让进行中的更新作废`() {
        val started = group()
        val current = group {
            autoUpdate = !(autoUpdate ?: false)
            autoUpdateDelay = 999
            updateWhenConnectedOnly = !(updateWhenConnectedOnly ?: false)
            lastUpdated = 123L
            bytesUsed = 5L
            subscriptionUserinfo = "upload=1"
        }.apply { name = "renamed"; isSelector = true; userOrder = 9 }
        assertFalse(superseded(started, current))
    }

    @Test
    fun `身份相同的分组不过期`() {
        assertFalse(superseded(group(), group()))
        assertEquals(group().subscriptionIdentity(), group().subscriptionIdentity())
    }

    @Test
    fun `订阅链接只接受 http 与 https，不区分大小写`() {
        assertTrue(isHttpSubscriptionLink("https://a.example/sub"))
        assertTrue(isHttpSubscriptionLink("HTTP://a.example/sub"))
        assertFalse(isHttpSubscriptionLink("content://docs/x"))
        assertFalse(isHttpSubscriptionLink("ftp://a.example/sub"))
        assertFalse(isHttpSubscriptionLink("a.example/sub"))
        assertFalse(isHttpSubscriptionLink("httpx://a.example"))
        assertFalse(isHttpSubscriptionLink(" https://a.example"))
    }

    // Go url.Parse 只允许主机里转义非 ASCII 字节与 %25（IPv6 区域标识），其余每次更新都会失败
    @Test
    fun `主机里转义成 ASCII 的链接不放行`() {
        assertFalse(isHttpSubscriptionLink("http://%41bc.example/sub"))
        assertFalse(isHttpSubscriptionLink("https://user@a%2Eexample/sub"))
        assertTrue(isHttpSubscriptionLink("https://%E4%BE%8B.example/sub"))
        assertTrue(isHttpSubscriptionLink("https://user%41@a.example/sub"))
        assertTrue(isHttpSubscriptionLink("https://a.example/%41"))
    }

    @Test
    fun `订阅过滤器保留原始查询串且拒绝控制字符`() {
        val link = "https://a.example/sub?include=HK|JP"
        assertTrue(isHttpSubscriptionLink(link))
        assertTrue(isEditableSubscriptionLink(link))
        assertTrue(isHttpSubscriptionLink("$link#list"))
        assertFalse(isHttpSubscriptionLink("$link#%zz"))
        assertFalse(isHttpSubscriptionLink("https://?include=HK|JP"))
        assertFalse(isHttpSubscriptionLink("https:///sub?include=HK|JP"))
        assertFalse(isHttpSubscriptionLink("https://a.example/sub?include=HK\tJP"))
    }

    @Test
    fun `路径与片段的宽松字符照 Go 放行，主机与转义仍严格`() {
        // Go url.Parse 接受、下载照常的写法：片段带空格，路径带 | { } ^
        for (link in listOf("https://a.example/sub?token=x#My Sub", "https://a.example/a|b",
            "https://a.example/sub/{token}", "https://a.example/a^b#机场", "https://user@[2001:db8::1]:8443/sub")) {
            assertTrue(link, isHttpSubscriptionLink(link))
            assertTrue(link, isEditableSubscriptionLink(link))
        }
        // 主机里的反斜杠、空格，以及路径或片段里不成对的百分号转义，Go 同样拒绝
        for (link in listOf("https://a.example\\@b.example/sub", "https://a .example/sub",
            "https://a.example/%zz", "https://a.example/sub#%z")) {
            assertFalse(link, isHttpSubscriptionLink(link))
        }
    }

    @Test
    fun `手动更新沿用订阅原文也能识别明文 HTTP`() {
        val subscription = group().subscription!!.apply { updateWhenConnectedOnly = false }
        for (link in listOf("http://a.example/sub", "HtTp://a.example/sub", "  HTTP://a.example/sub  ")) {
            subscription.link = link
            assertTrue(needsDisconnectedUpdateConfirmation(subscription))
        }
        subscription.link = "HTTPS://a.example/sub"
        assertFalse(needsDisconnectedUpdateConfirmation(subscription))
        subscription.updateWhenConnectedOnly = true
        assertTrue(needsDisconnectedUpdateConfirmation(subscription))
    }

    @Test
    fun `后台更新按重新读出的设置复核`() {
        val subscription = group().subscription!!.apply { autoUpdate = true; updateWhenConnectedOnly = false }
        assertFalse(skipsBackgroundUpdate(subscription, connected = false))
        subscription.updateWhenConnectedOnly = true
        assertTrue(skipsBackgroundUpdate(subscription, connected = false))
        assertFalse(skipsBackgroundUpdate(subscription, connected = true))
        subscription.autoUpdate = false
        assertTrue(skipsBackgroundUpdate(subscription, connected = true))
    }

    @Test
    fun `只在连接时更新的后台下载不回退直连`() {
        val subscription = group().subscription!!.apply { updateWhenConnectedOnly = true }
        assertTrue(requiresProxyOnlyDownload(subscription, byUser = false))
        assertFalse(requiresProxyOnlyDownload(subscription, byUser = true))
        subscription.updateWhenConnectedOnly = false
        assertFalse(requiresProxyOnlyDownload(subscription, byUser = false))
    }

    @Test
    fun `编辑器额外接受选择文件得到的 content 链接，深链规则不变`() {
        assertTrue(isEditableSubscriptionLink("https://a.example/sub"))
        assertTrue(isEditableSubscriptionLink("content://docs/x"))
        assertFalse(isEditableSubscriptionLink("ftp://a.example/sub"))
        assertFalse(isEditableSubscriptionLink("javascript:alert(1)"))
        assertFalse(isEditableSubscriptionLink("not a link"))
        // 与输入框同一条规则：空值放行，http(s) 要单行且能解析，前缀对了不够
        assertTrue(isEditableSubscriptionLink(""))
        assertFalse(isEditableSubscriptionLink("https://a.example/sub\nhttps://b.example/sub"))
        assertFalse(isEditableSubscriptionLink("https://"))
        for (link in listOf("https:example.org/sub", "https:///example.org/sub", "https:/example.org/sub")) {
            assertFalse(link, isHttpSubscriptionLink(link))
            assertFalse(link, isEditableSubscriptionLink(link))
        }
        assertTrue(isEditableSubscriptionLink("  HTTP://example.org/sub  "))
        assertFalse(isEditableSubscriptionLink("https://a.example/\rsub"))
        assertEquals("Unexpected new line", subscriptionLinkError("https://a\nb"))
        assertFalse(isHttpSubscriptionLink("content://docs/x"))
    }
}
