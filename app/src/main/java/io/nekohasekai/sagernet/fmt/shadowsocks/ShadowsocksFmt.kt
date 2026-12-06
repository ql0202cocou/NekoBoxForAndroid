package io.nekohasekai.sagernet.fmt.shadowsocks

import io.nekohasekai.sagernet.fmt.SING_BOX_SHADOWSOCKS_METHODS
import io.nekohasekai.sagernet.fmt.SING_BOX_SHADOWSOCKS_PLUGINS
import io.nekohasekai.sagernet.fmt.isLinkFlagTrue
import io.nekohasekai.sagernet.fmt.requireSingBoxValue
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

fun ShadowsocksBean.fixPluginName() {
    if (plugin.startsWith("simple-obfs")) {
        plugin = plugin.replaceFirst("simple-obfs", "obfs-local")
    }
}

// parseShadowsocks 三个分支共用的查询串部分。整体 base64 的 v2rayN 变体把
// ?plugin= / ?uot= 一起编码在内，静默丢掉即成无混淆的死节点 / UDP 静默直连
private fun ShadowsocksBean.applySsQuery(link: HttpUrl) {
    plugin = link.queryParameter("plugin") ?: ""
    link.queryParameter("uot")?.let {
        if (it.isLinkFlagTrue()) sUoT = true
    }
    fixPluginName()
}

// Error messages carry no link on purpose: they end up in neko.log, and the
// v2rayN form (ss://<base64 of method:password@host:port>) has no "@" for
// redactSecrets to mask, so the credentials would land there in the clear.
fun parseShadowsocks(url: String): ShadowsocksBean {

    if (url.substringBefore("#").contains("@")) {
        var link = url.withHttpScheme().toHttpUrlOrNull() ?: error(
            "invalid ss-android link"
        )

        if (link.username.isBlank()) { // fix justmysocks's shit link
            link = (("https://" + url.substringAfter("ss://")
                .substringBefore("#")
                .decodeBase64UrlSafe()).toHttpUrlOrNull()
                ?: error("invalid jms link")
                    ).newBuilder().apply {
                // substringAfter("#") returns the whole url when there is no '#'
                url.substringAfter("#", "").takeIf { it.isNotEmpty() }?.let { fragment(it) }
            }.build()
        }

        // ss-android style

        if (link.password.isNotBlank()) {
            return ShadowsocksBean().apply {
                serverAddress = link.host
                serverPort = link.port
                method = link.username
                password = link.password
                name = link.fragment
                applySsQuery(link)
            }
        }

        val methodAndPswd = link.username.decodeBase64UrlSafe()
        if (!methodAndPswd.contains(":")) error("invalid ss method/password")

        return ShadowsocksBean().apply {
            serverAddress = link.host
            serverPort = link.port
            method = methodAndPswd.substringBefore(":")
            password = methodAndPswd.substringAfter(":")
            name = link.fragment
            applySsQuery(link)
        }
    } else {
        // v2rayN style
        var v2Url = url

        if (v2Url.contains("#")) v2Url = v2Url.substringBefore("#")

        val link = ("https://" + v2Url.substringAfter("ss://")
            .decodeBase64UrlSafe()).toHttpUrlOrNull() ?: error("invalid v2rayN ss link")

        return ShadowsocksBean().apply {
            serverAddress = link.host
            serverPort = link.port
            method = link.username
            password = link.password
            // 整段 base64 里没有 "#"，备注只能从原始 url 上取
            val remarks = url.substringAfter("#", "").unUrlSafe()
            if (remarks.isNotBlank()) name = remarks
            applySsQuery(link)
        }
    }

}

fun ShadowsocksBean.toUri(): String = toUri(Util::b64EncodeUrlSafe)

// userinfo 的 base64 编码走 android.util.Base64，拆出编码器参数便于 JVM 单测
internal fun ShadowsocksBean.toUri(encodeUserInfo: (String) -> String): String {

    val builder = linkBuilder().username(encodeUserInfo("$method:$password"))
        .host(serverAddress)
        .port(serverPort)

    if (plugin.isNotBlank()) {
        builder.addQueryParameter("plugin", plugin)
    }

    if (sUoT) {
        builder.addQueryParameter("uot", "1")
    }

    if (name.isNotBlank()) {
        builder.encodedFragment(name.urlSafe())
    }

    // drop the "/" path after the authority; first match only, since a plugin or
    // fragment value containing "<port>/" must survive (userinfo is URL-safe base64
    // and hosts carry no "/", so the authority is always the first match)
    return builder.toLink("ss").replaceFirst("$serverPort/", "$serverPort")

}

fun JSONObject.parseShadowsocks(): ShadowsocksBean {
    val address = getStr("server")?.takeIf { it.isNotBlank() }
        ?: error("Missing Shadowsocks server")
    val port = getIntNya("server_port")?.takeIf { it in 1..65535 }
        ?: error("Invalid Shadowsocks port")
    val cipher = getStr("method") ?: error("Missing Shadowsocks method")
    return ShadowsocksBean().apply {
        serverAddress = address
        serverPort = port
        password = getStr("password")
        method = cipher
        name = optString("remarks", "")

        val pId = getStr("plugin")
        if (!pId.isNullOrBlank()) {
            plugin = pId + ";" + optString("plugin_opts", "")
        }
    }.applyDefaultValues()
}

fun buildSingBoxOutboundShadowsocksBean(bean: ShadowsocksBean): SingBoxOptions.Outbound_ShadowsocksOptions {
    return SingBoxOptions.Outbound_ShadowsocksOptions().apply {
        type = "shadowsocks"
        server = bean.serverAddress
        server_port = bean.serverPort
        password = bean.password
        // sing-box 只在创建出站时才校验这两项，名单外的值先在这里报错（BUG-001，SingBoxValueSets.kt）
        method = requireSingBoxValue("shadowsocks method", bean.method, SING_BOX_SHADOWSOCKS_METHODS)
        if (bean.plugin.isNotBlank()) {
            plugin = bean.plugin.substringBefore(";")
            plugin_opts = bean.plugin.substringAfter(";", "")
            // 插件名为空（如 ";obfs=http"）与 none 一样不写插件、不查名单：sing-box 对空插件名本来就不建插件
            if (plugin.isNullOrBlank() || plugin == "none") {
                plugin = null
                plugin_opts = null
            } else {
                requireSingBoxValue("shadowsocks plugin", plugin, SING_BOX_SHADOWSOCKS_PLUGINS)
            }
        }
    }
}
