package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.database.ProxyGroup
import java.net.URI
import java.net.URISyntaxException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 订阅更新「下载什么、怎么解析」的身份：下载开始时记下，写库事务开头与分组当前行比对，
 * 不一致说明用户在下载期间改了订阅（甚至整个换成了另一个订阅），这次结果不再属于这个分组，
 * 整体放弃，不写节点也不写 lastUpdated。
 *
 * 只收会改变下载内容或解析结果的字段：分组类型、订阅类型、链接、自定义 UA（服务端可能按 UA
 * 下发不同内容）、强制解析与去重开关（节点列表是按这两项处理出来的）、节点解析 DNS（只在
 * 强制解析开着时才影响结果）。自动更新开关 / 间隔、仅连接时更新、分组名、排序、前置 / 落地
 * 代理不影响下载内容，改动这些不该让进行中的更新作废。
 */
data class SubscriptionIdentity(
    val groupType: Int,
    val subscriptionType: Int?,
    val link: String?,
    val customUserAgent: String?,
    val forceResolve: Boolean?,
    val deduplication: Boolean?,
    val proxyServerNameserver: String?,
)

fun ProxyGroup.subscriptionIdentity(): SubscriptionIdentity {
    val subscription = subscription
    return SubscriptionIdentity(
        groupType = type,
        subscriptionType = subscription?.type,
        // 编辑器保存时去掉首尾空白：只差空白的链接是同一个订阅，不让进行中的更新因此作废
        link = subscription?.link?.trim(),
        customUserAgent = subscription?.customUserAgent,
        forceResolve = subscription?.forceResolve,
        deduplication = subscription?.deduplication,
        // 强制解析关着时 DNS 设置不参与解析，不计入身份
        proxyServerNameserver = proxyServerNameserver.takeIf { subscription?.forceResolve == true },
    )
}

/** 订阅更新的结果已过期：下载期间订阅身份变了。不是失败，也不是协程取消，由 executeUpdate 单独处理。 */
class SubscriptionSupersededException(groupId: Long) :
    Exception("Subscription of group $groupId changed during the update")

/** [started] 是下载开始时的身份，[current] 是事务里重新读到的分组行（分组被删除的情况由调用方先处理）。 */
fun isSubscriptionSuperseded(started: SubscriptionIdentity, current: ProxyGroup): Boolean =
    current.subscriptionIdentity() != started

/** 断开代理时，手动更新明文订阅和指定仅连接时更新的订阅都要确认，包括旧库的混合大小写协议名。 */
internal fun needsDisconnectedUpdateConfirmation(subscription: SubscriptionBean): Boolean =
    subscription.updateWhenConnectedOnly == true || subscription.link?.trim()?.substringBefore(':', "").equals("http", ignoreCase = true)

/**
 * 后台自动更新在每组开始下载前按重新读出的设置复核。整批只在开始时按连接状态筛过一次，逐组串行执行，
 * 排队期间用户可能关了本组的自动更新，或服务已经停止而本组只在连接时更新。
 */
internal fun skipsBackgroundUpdate(subscription: SubscriptionBean, connected: Boolean): Boolean =
    subscription.autoUpdate != true || (subscription.updateWhenConnectedOnly == true && !connected)

/** 只在连接时更新的后台下载不回退直连：下载途中服务停止时宁可失败，也不绕过代理 */
internal fun requiresProxyOnlyDownload(subscription: SubscriptionBean, byUser: Boolean): Boolean =
    !byUser && subscription.updateWhenConnectedOnly == true

// 不成对的百分号转义：Go 的 url.Parse 拒绝路径和片段里的这种写法
private val invalidPercentEscape = Regex("%(?![0-9A-Fa-f]{2})")

// 主机里转义成 ASCII 字节的写法（%25 除外）：Go url.Parse 的 unescape 在 encodeHost 模式下拒绝，
// 主机里的百分号转义只能用于非 ASCII 字节（RFC 3986），%25 是 IPv6 区域标识（RFC 6874）
private val asciiHostEscape = Regex("%(?!25)[0-7][0-9A-Fa-f]")

/**
 * 远程订阅原文交给 Go 下载，按 Go url.Parse 的宽严判断：
 * - 原文本身要带 authority（scheme 后紧跟 //），避免 HTTP 解析器宽松补斜杠后看似可用；
 *   authority 按 URI 规则校验，反斜杠、空格等主机里不合法的字符不放行；
 * - 路径与片段只拒绝不成对的百分号转义，空格、| 等字符照常放行（Go 发请求时自行转义）；
 * - 查询串原样保留（订阅过滤器可含 |），整条原文拒绝控制字符。
 */
fun isHttpSubscriptionLink(link: String): Boolean {
    if (link.any { it.code < 0x20 || it.code == 0x7f } || link.toHttpUrlOrNull() == null) return false
    val scheme = link.substringBefore(':')
    val hierarchical = link.substring(scheme.length + 1)
    if (!hierarchical.startsWith("//")) return false
    val afterSlashes = hierarchical.substring(2)
    val authority = afterSlashes.takeWhile { it != '/' && it != '?' && it != '#' }
    if (authority.isEmpty()) return false
    val valid = try {
        !URI("$scheme://$authority").rawAuthority.isNullOrEmpty()
    } catch (_: URISyntaxException) {
        false
    }
    if (!valid || asciiHostEscape.containsMatchIn(authority.substringAfterLast('@'))) return false
    val rest = afterSlashes.substring(authority.length)
    val path = rest.takeWhile { it != '?' && it != '#' }
    val fragment = rest.substringAfter('#', "")
    return !invalidPercentEscape.containsMatchIn(path) && !invalidPercentEscape.containsMatchIn(fragment)
}

/**
 * 编辑器里订阅链接的唯一规则（输入框 LinkOrContentPreference 与保存前的检查共用）：空值放行（可以先建分组再填）；
 * 经「选择文件」得到的 content:// 放行（更新时按这个前缀读本地文件）；其余必须是单行的合法 http(s) 链接。
 * 返回不能保存的原因，null 表示可以保存。深链导入不接受 content://，仍用 [isHttpSubscriptionLink]
 */
fun subscriptionLinkError(link: String): String? {
    if (link.isBlank()) return null
    if ('\n' in link || '\r' in link) return "Unexpected new line"
    val trimmed = link.trim()
    if (trimmed.startsWith("content://") || isHttpSubscriptionLink(trimmed)) return null
    return "Invalid HTTP(S) subscription URL"
}

fun isEditableSubscriptionLink(link: String): Boolean = subscriptionLinkError(link) == null
