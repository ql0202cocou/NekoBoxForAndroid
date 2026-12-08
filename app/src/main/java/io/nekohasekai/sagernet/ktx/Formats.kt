package io.nekohasekai.sagernet.ktx

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.Serializable
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.parseUniversal
import io.nekohasekai.sagernet.fmt.filterValidEndpoint
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

// 标准 UUID：vmess/vless 的 uuid 与 tuic v5 的用户名都按这个判别
val uuidRegex =
    Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

// JSON & Base64

fun JSONObject.toStringPretty(): String {
    return gson.toJson(JsonParser.parseString(this.toString()))
}

inline fun <reified T : Any> JSONArray.filterIsInstance(): List<T> {
    val list = mutableListOf<T>()
    for (i in 0 until this.length()) {
        if (this[i] is T) list.add(this[i] as T)
    }
    return list
}

inline fun JSONArray.forEach(action: (Int, Any) -> Unit) {
    for (i in 0 until this.length()) {
        action(i, this[i])
    }
}

// wtf hutool
fun JSONObject.getStr(name: String): String? {
    val obj = this.opt(name) ?: return null
    if (obj is String) {
        if (obj.isBlank()) {
            return null
        }
        return obj
    } else {
        return null
    }
}

fun JSONObject.getBool(name: String): Boolean? {
    return try {
        getBoolean(name)
    } catch (ignored: Exception) {
        null
    }
}


// 重名了喵
fun JSONObject.getIntNya(name: String): Int? {
    return try {
        getInt(name)
    } catch (ignored: Exception) {
        null
    }
}


fun String.decodeBase64UrlSafe(): String {
    return String(Util.b64Decode(this))
}

// Sub

class SubscriptionFoundException(val link: String) : RuntimeException()

private val httpLinkRegex = "(http|https)://.*".toRegex()

internal fun profileLinkParsers(globalAllowInsecure: () -> Boolean): Map<String, (String) -> AbstractBean> = mapOf(
    "sn" to { link -> parseUniversal(link, globalAllowInsecure) },
    "socks" to ::parseSOCKS,
    "socks4" to ::parseSOCKS,
    "socks4a" to ::parseSOCKS,
    "socks5" to ::parseSOCKS,
    "vmess" to ::parseV2Ray,
    "vless" to ::parseV2Ray,
    "trojan" to ::parseTrojan,
    "trojan-go" to ::parseTrojanGo,
    "ss" to ::parseShadowsocks,
    "naive+https" to ::parseNaive,
    "naive+quic" to ::parseNaive,
    "hysteria" to ::parseHysteria1,
    "hysteria2" to ::parseHysteria2,
    "hy2" to ::parseHysteria2,
    "tuic" to ::parseTuic,
    "anytls" to ::parseAnytls,
)

// globalAllowInsecure：全局「允许不安全」，只在遇到 K1 之前生成的通用链接时读一次（标注见 parseUniversal）
suspend fun parseProxies(
    text: String,
    globalAllowInsecure: () -> Boolean = { DataStore.globalAllowInsecure },
): List<AbstractBean> {
    val links = text.split('\n').flatMap { it.trim().split(' ') }
    val linksByLine = text.split('\n').map { it.trim() }

    val entities = ArrayList<AbstractBean>()
    val entitiesByLine = ArrayList<AbstractBean>()
    // 第一条因传输方式不支持被拒的链接，一个节点都没解析出来时报给调用方
    var unsupportedTransport: UnsupportedTransportException? = null
    // 第一条既不是代理链接的 http(s) 链接对应的 clash 导入链接。它只在整批没有任何节点时才报给调用方：
    // 同一批里有节点时，一行订阅页链接 / 说明链接不能让已解析出的节点整批作废。两遍切分共用同一个变量，保留最先遇到的
    var nonProxyHttpLink: String? = null

    val global by lazy(globalAllowInsecure)
    val linkParsers = profileLinkParsers { global }

    fun String.parseLink(entities: ArrayList<AbstractBean>) {
        if (startsWith("clash://install-config?") || startsWith("sn://subscription?")) {
            throw SubscriptionFoundException(this)
        }

        if (matches(httpLinkRegex)) {
            runCatching {
                entities.add(parseHttp(this))
            }.onFailure {
                Logs.w("Proxy link rejected: ${it.javaClass.simpleName}")
                val clashUrl = HttpUrl.Builder()
                    .scheme("https")
                    .host("install-config")
                    .addQueryParameter("url", this)
                    .build()
                    .toString()
                    .replaceFirst("https://", "clash://")
                if (nonProxyHttpLink == null) nonProxyHttpLink = clashUrl
            }
            return
        }

        val separator = indexOf("://")
        if (separator < 0) return
        val parse = linkParsers[substring(0, separator)] ?: return
        runCatching {
            entities.add(parse(this))
        }.onFailure {
            Logs.w("Proxy link rejected: ${it.javaClass.simpleName}")
            if (it is UnsupportedTransportException && unsupportedTransport == null) {
                unsupportedTransport = it
            }
        }
    }

    for (link in links) {
        link.parseLink(entities)
    }
    // 没有一行含空格时两种切分完全相同，第二遍只会解析出同样的节点，直接复用第一遍
    val sameSplit = linksByLine == links
    if (!sameSplit) {
        for (link in linksByLine) {
            link.parseLink(entitiesByLine)
        }
    }
    // 端点校验必须在 initializeDefaultValues 之前：缺省会被填成
    // 127.0.0.1:1080，之后就验不出缺失；坏节点丢弃，不拖垮整批。
    // 两份候选各自过滤后比大小，只归一化胜出的那份（两份是不同的 bean 实例）
    val validEntities = entities.filterValidEndpoint()
    val validEntitiesByLine =
        if (sameSplit) validEntities else entitiesByLine.filterValidEndpoint()
    val result =
        if (validEntities.size > validEntitiesByLine.size) validEntities else validEntitiesByLine
    // 有节点时坏链接照旧跳过；一个都没有时，先报出非代理 http(s) 链接（按订阅链接导入，与逐行立即抛出时的优先级一致），
    // 再报传输方式不支持，不变成笼统的「没找到节点」
    if (result.isEmpty()) {
        nonProxyHttpLink?.let { throw SubscriptionFoundException(it) }
        unsupportedTransport?.let { throw it }
    }
    result.forEach { it.initializeDefaultValues() }
    return result
}

fun <T : Serializable> T.applyDefaultValues(): T {
    initializeDefaultValues()
    return this
}