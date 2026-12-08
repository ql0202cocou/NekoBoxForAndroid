package io.nekohasekai.sagernet.fmt.hysteria

import android.util.Base64
import io.nekohasekai.sagernet.fmt.ExternalCoreSettings
import io.nekohasekai.sagernet.fmt.ExternalDialTarget
import io.nekohasekai.sagernet.fmt.ExternalServerResolver
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.fmt.effectiveAllowInsecure
import io.nekohasekai.sagernet.fmt.isLinkFlagTrue
import io.nekohasekai.sagernet.fmt.shownSingBoxValue
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File


// hysteria://host:port?auth=123456&peer=sni.domain&insecure=1|0&upmbps=100&downmbps=100&alpn=hysteria&obfs=xplus&obfsParam=123456#remarks
fun parseHysteria1(url: String): HysteriaBean {
    val link = url.withHttpScheme().toHttpUrlOrNull() ?: error(
        "invalid hysteria link"
    )
    return HysteriaBean().apply {
        protocolVersion = 1
        serverAddress = link.host
        serverPorts = link.port.toString()
        name = link.fragment

        applyCommonQuery(link)
        link.queryParameter("peer")?.also {
            sni = it
        }
        link.queryParameter("auth")?.takeIf { it.isNotBlank() }?.also {
            // "authType" is our own marker (like "ca"/"hopInterval"); unknown
            // values are ignored and the payload stays a plaintext string
            authPayloadType = if (link.queryParameter("authType") == "base64") {
                HysteriaBean.TYPE_BASE64
            } else {
                HysteriaBean.TYPE_STRING
            }
            authPayload = it
        }
        link.queryParameter("alpn")?.also {
            alpn = it
        }
        link.queryParameter("obfsParam")?.also {
            obfuscation = it
        }
        link.queryParameter("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
    }
}

// hysteria2://[auth@]hostname[:port]/?[key=value]&[key=value]...
fun parseHysteria2(url: String): HysteriaBean {
    val link = url.withHttpScheme().toHttpUrlOrNull()
        ?: error("invalid hysteria2 link")
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = link.port.toString()
        // 官方 parseURI 取 u.User.String()：「user:@」的认证是「user:」。OkHttp 对「user@」与「user:@」都给空密码，
        // 只能看原始 userinfo 里有没有 ':'（密码里的 ':' 已编码成 %3A，不影响）
        val rawUserInfo = url.substringAfter("://").substringBefore('/').substringBefore('?')
            .substringBefore('#').substringBeforeLast('@', "")
        authPayload = if (':' in rawUserInfo) {
            link.username + ":" + link.password
        } else {
            link.username
        }
        name = link.fragment

        applyCommonQuery(link)
        link.queryParameter("sni")?.also {
            sni = it
        }
        link.queryParameter("obfs-password")?.also {
            obfuscation = it
        }
        // 官方链接的整证书 SHA-256 固定，规整方式同 apernet/hysteria app/cmd/client.go normalizeCertHash
        // （转小写，去掉 : 与 -）；自家的 certfp 已读到时以它为准
        if (certificateFingerprint.isNullOrBlank()) {
            link.queryParameter("pinSHA256")?.takeIf { it.isNotBlank() }?.also {
                certificateFingerprint = it.lowercase().replace(":", "").replace("-", "")
            }
        }
    }
}

// hysteria 1/2 链接共有的查询参数；mport 覆盖 serverPorts，须在按端口赋值之后调用
private fun HysteriaBean.applyCommonQuery(link: HttpUrl) {
    link.queryParameter("mport")?.also {
        serverPorts = it
    }
    link.queryParameter("insecure")?.also {
        allowInsecure = it.isLinkFlagTrue()
    }
    // 自定义 CA，自家参数（与 tuic 的 "ca" 同名）
    link.queryParameter("ca")?.also {
        caText = it
    }
    // 证书 SHA-256 指纹，自家参数（与 anytls 的 certfp 同名）
    link.queryParameter("certfp")?.also {
        certificateFingerprint = it
    }
    link.queryParameter("upmbps")?.also {
        uploadMbps = it.toIntOrNull() ?: uploadMbps
    }
    link.queryParameter("downmbps")?.also {
        downloadMbps = it.toIntOrNull() ?: downloadMbps
    }
    link.queryParameter("hopInterval")?.also {
        hopInterval = it.toIntOrNull() ?: hopInterval
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (protocolVersion == 2) {
        // 与官方分享链接一样按第一个 ':' 拆成用户名和密码；冒号后为空时 OkHttp 会连冒号一起省掉，
        // 改为整串作用户名（':' 编码成 %3A），官方客户端解码后得到的认证相同
        if (authPayload.substringAfter(":", "").isNotEmpty()) {
            un = authPayload.substringBefore(":")
            pw = authPayload.substringAfter(":")
        } else {
            un = authPayload
        }
    }
    //
    val ports = parseHysteriaPorts(serverPorts)
    val builder = linkBuilder()
        .host(serverAddress)
        .port(ports.first().first)
        .username(un)
        .password(pw)
    if (ports.singlePortOrNull() == null) {
        builder.addQueryParameter("mport", ports.joinHysteriaPorts())
    }
    if (name.isNotBlank()) {
        builder.encodedFragment(name.urlSafe())
    }
    if (allowInsecure) {
        builder.addQueryParameter("insecure", "1")
    }
    // custom CA, our own invention (same "ca" name as tuic)
    if (caText.isNotBlank()) {
        builder.addQueryParameter("ca", caText)
    }
    if (certificateFingerprint.isNotBlank()) {
        builder.addQueryParameter("certfp", certificateFingerprint)
    }
    if (protocolVersion == 1) {
        if (sni.isNotBlank()) {
            builder.addQueryParameter("peer", sni)
        }
        if (authPayloadType != HysteriaBean.TYPE_NONE && authPayload.isNotBlank()) {
            if (authPayloadType == HysteriaBean.TYPE_BASE64) {
                // The URI "auth" parameter is plaintext by spec. A payload that
                // decodes to printable UTF-8 is written as-is for interoperability;
                // anything else keeps the base64 text with our own "authType"
                // marker (like "ca"/"hopInterval") so it round-trips.
                val decoded = runCatching { Base64.decode(authPayload, Base64.DEFAULT) }.getOrNull()
                val text = decoded?.let { String(it, Charsets.UTF_8) }
                if (text != null && text.isNotEmpty() && text.none(Char::isISOControl) &&
                    text.toByteArray(Charsets.UTF_8).contentEquals(decoded)
                ) {
                    builder.addQueryParameter("auth", text)
                } else {
                    builder.addQueryParameter("auth", authPayload)
                    builder.addQueryParameter("authType", "base64")
                }
            } else {
                builder.addQueryParameter("auth", authPayload)
            }
        }
        builder.addQueryParameter("upmbps", "$uploadMbps")
        builder.addQueryParameter("downmbps", "$downloadMbps")
        // custom parameter (like anytls's cert/certfp), not part of the standard URI
        builder.addQueryParameter("hopInterval", "$hopInterval")
        if (alpn.isNotBlank()) {
            builder.addQueryParameter("alpn", alpn.replace("\n", ","))
        }
        if (obfuscation.isNotBlank()) {
            builder.addQueryParameter("obfs", "xplus")
            builder.addQueryParameter("obfsParam", obfuscation)
        }
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                builder.addQueryParameter("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                builder.addQueryParameter("protocol", "wechat-video")
            }
        }
    } else {
        if (sni.isNotBlank()) {
            builder.addQueryParameter("sni", sni)
        }
        builder.addQueryParameter("upmbps", "$uploadMbps")
        builder.addQueryParameter("downmbps", "$downloadMbps")
        builder.addQueryParameter("hopInterval", "$hopInterval")
        if (obfuscation.isNotBlank()) {
            builder.addQueryParameter("obfs", "salamander")
            builder.addQueryParameter("obfs-password", obfuscation)
        }
    }
    return builder.toLink(if (protocolVersion == 2) "hy2" else "hysteria")
}

// 原生配置的带宽有两种写法：整数 up_mbps / down_mbps，或字符串 up / down（如 "100 Mbps"）。
// 两个键都有时沿用 up_mbps / down_mbps；字符串解析不了的留空，之后走默认值
fun JSONObject.parseHysteria1Json(): HysteriaBean {
    return HysteriaBean().apply {
        protocolVersion = 1
        applyJsonServer(getStr("server") ?: error("Missing hysteria1 server"))
        uploadMbps = getIntNya("up_mbps") ?: hysteria1RateToMbps(getStr("up"))
        downloadMbps = getIntNya("down_mbps") ?: hysteria1RateToMbps(getStr("down"))
        obfuscation = getStr("obfs")
        getStr("auth")?.also {
            authPayloadType = HysteriaBean.TYPE_BASE64
            authPayload = it
        }
        getStr("auth_str")?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        getStr("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
        sni = getStr("server_name")
        alpn = getStr("alpn")
        allowInsecure = getBool("insecure")

        streamReceiveWindow = getIntNya("recv_window_conn")
        connectionReceiveWindow = getIntNya("recv_window")
        disableMtuDiscovery = getBool("disable_mtu_discovery")
    }
}

// hysteria 1 的带宽字符串：「数字 + 可选空格 + 可选 K/M/G/T + b（比特）或 B（字节）+ ps」，大小写敏感，
// K/M/G/T 按 1000 进位。依据：sing 的 common/byteformats/json.go（networkUnitValueTable），sing-box 的
// hysteria 出站用它解析 up / down。本应用按整 Mbps 存：四舍五入，不足 1 Mbps 的正值取 1，
// 解析不了、0 或溢出返回 null
private val HYSTERIA1_RATE = Regex("^(\\d+)\\s*([KMGT]?)([Bb])ps$")

private fun hysteria1RateToMbps(text: String?): Int? {
    val match = HYSTERIA1_RATE.matchEntire(text?.trim() ?: return null) ?: return null
    val unit = when (match.groupValues[2]) {
        "K" -> 1_000L
        "M" -> 1_000_000L
        "G" -> 1_000_000_000L
        "T" -> 1_000_000_000_000L
        else -> 1L
    }
    // 全部按每秒比特数算，最后才除成 Mbps，免得先除以 8 丢精度
    val mbps = try {
        val bits = Math.multiplyExact(match.groupValues[1].toLong(), unit)
        val bitsPerSecond = if (match.groupValues[3] == "B") Math.multiplyExact(bits, 8L) else bits
        if (bitsPerSecond <= 0) return null
        Math.addExact(bitsPerSecond, 500_000L) / 1_000_000L
    } catch (_: ArithmeticException) {
        return null
    } catch (_: NumberFormatException) {
        return null
    }
    return mbps.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
}

// sing-box hysteria2 outbound:
// {"type": "hysteria2", "server", "server_port" | "server_ports", "password",
//  "up_mbps", "down_mbps", "hop_interval", "obfs": {...}, "tls": {...}, "tag"}
fun JSONObject.parseHysteria2Json(): HysteriaBean {
    return HysteriaBean().apply {
        protocolVersion = 2
        name = getStr("tag")
        applyJsonServer(getStr("server") ?: error("Missing hysteria2 server"))
        getIntNya("server_port")?.also {
            serverPorts = it.toString()
        }
        // sing-box spells hopping ranges "first:last"; the shared parser keeps
        // the bean's hysteria form, the same normalization as clash "ports"
        optJSONArray("server_ports")?.also { ranges ->
            val ports = runCatching {
                (0 until ranges.length()).map { ranges.optString(it) }
                    .filter { it.isNotBlank() }
                    .flatMap { parseHysteriaPorts(it) }
                    .joinHysteriaPorts()
            }.getOrNull()
            if (!ports.isNullOrBlank()) {
                serverPorts = ports
            }
        }
        uploadMbps = getIntNya("up_mbps")
        downloadMbps = getIntNya("down_mbps")
        // sing-box duration text ("10s"); a value without the unit also parses
        getStr("hop_interval")?.also {
            hopInterval = it.removeSuffix("s").toIntOrNull() ?: hopInterval
        }
        authPayload = getStr("password")
        optJSONObject("obfs")?.also { obfs ->
            val type = obfs.getStr("type")
            // salamander is the only obfs sing-box and the hysteria2 builder know
            if (type == null || type == "salamander") {
                obfuscation = obfs.getStr("password")
            } else {
                // 值来自远端，只有形态合格才回显
                Logs.w("unsupported hysteria2 obfs type ${shownSingBoxValue(type)}, dropped")
            }
        }
        optJSONObject("tls")?.apply {
            sni = getStr("server_name")
            getBool("insecure")?.also { allowInsecure = it }
            // inline PEM only, like clash "ca-str"; "certificate_path" is a local
            // file and stays unimported
            caText = getStr("certificate")
            // 当前内置核心的 HTTP/3 拨号只发送 h3。
        }
    }
}

// JSON 的 "server" 字段：只有带方括号的值会拆分失败，地址仍取括号内部分；
// 括号未闭合或为空时保留原值（与裸 IPv6 一样保留全部冒号）。没给端口就用 443
private fun HysteriaBean.applyJsonServer(server: String) {
    val (host, portText) = server.splitHostPort() ?: run {
        val end = server.indexOf(']')
        (if (end > 1) server.substring(1, end) else server) to null
    }
    serverAddress = host
    serverPorts = portText?.ifBlank { null } ?: "443"
}

// apernet/hysteria v1.3.5 app/cmd/config.go clientConfig.Check(): the plugin (used for
// faketcp / wechat-video) rejects a non-zero receive window below 65536 and a non-zero
// hop_interval below 8 seconds; zero keeps the plugin defaults. The sing-box path has
// no such minimums, so the editor applies these only when the plugin will run.
fun isHysteria1PluginWindow(value: Int): Boolean = value == 0 || value >= 65536

fun isHysteria1PluginHopInterval(value: Int): Boolean = value == 0 || value >= 8

// port 是本机 socks 入站的端口，target 是跳实例的拨号目标，resolver 是不映射时解析服务器域名用的 DNS（跳实例的
// serverResolver）
fun HysteriaBean.buildHysteria1Config(
    port: Int,
    target: ExternalDialTarget,
    settings: ExternalCoreSettings,
    resolver: ExternalServerResolver?,
    cacheFile: (() -> File)?,
): String {
    // hysteria v1 插件没有证书固定选项：判断与报错在 requireBuildableHop（ChainPlan.kt），
    // 这里只兜底（同 buildSingBoxOutboundTLS）
    check(certificateFingerprint.isBlank()) { "certificate pin reached the hysteria plugin builder" }
    if (protocolVersion != 1) {
        throw Exception("error version: $protocolVersion")
    }
    require(isHysteria1PluginWindow(streamReceiveWindow) && isHysteria1PluginWindow(connectionReceiveWindow)) {
        "hysteria 1 receive windows must be 0 or at least 65536"
    }
    require(isHysteria1PluginHopInterval(hopInterval)) {
        "hysteria 1 hop interval must be 0 or at least 8 seconds"
    }
    val ports = parseHysteriaPorts(serverPorts).joinHysteriaPorts()
    val config = LinkedHashMap<String, Any>().apply {
        // 经映射的跳一律拨 sing-box 的映射入站；直拨时使用节点的 serverPorts，保留端口跳跃。
        put("server", when (target) {
            is ExternalDialTarget.Mapped -> "$LOCALHOST:${target.port}"
            ExternalDialTarget.Direct -> "${serverAddress.wrapIPV6Host()}:$ports"
        })
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                put("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                put("protocol", "wechat-video")
            }
        }
        // 不映射时插件自己解析服务器域名：resolver 换掉整个进程的默认解析（v1.3.5 app/cmd/resolver.go，一个地址、
        // 失败不回退），构建给的是 sing-box 的本机 DNS 入站，分组 DNS 的回退由 sing-box 做。经映射时拨的是本机，
        // 解析在映射入站上做，不写。不写 resolve_preference：客户端只在 ACL 里用它，拨服务器的解析不看它
        //（core/pktconns/funcs.go，Go 默认先取 IPv4）
        if (target is ExternalDialTarget.Direct && resolver != null) {
            put("resolver", "${resolver.network}://${resolver.address.wrapIPV6Host()}:${resolver.port}")
        }
        put("up_mbps", uploadMbps)
        put("down_mbps", downloadMbps)
        put("socks5", mapOf("listen" to "$LOCALHOST:$port"))
        put("retry", 5)
        put("fast_open", true)
        put("lazy_start", true)
        put("obfs", obfuscation)
        when (authPayloadType) {
            HysteriaBean.TYPE_BASE64 -> put("auth", authPayload)
            HysteriaBean.TYPE_STRING -> put("auth_str", authPayload)
        }
        // 经映射时拨的是本机，SNI 回退到服务器域名。回退值只留在局部变量里，写回 bean 会让用户没设过的
        // SNI 出现在之后的分享链接里
        val serverName = sni.ifBlank {
            if (target is ExternalDialTarget.Mapped && !serverAddress.isIpAddress()) serverAddress else ""
        }
        if (serverName.isNotBlank()) {
            put("server_name", serverName)
        }
        // hysteria 1 offers exactly one ALPN (NextProtos: []string{config.ALPN}); a
        // Clash import joins several with "\n", which would corrupt the handshake
        alpn.listByLineOrComma().firstOrNull()?.let { put("alpn", it) }
        if (caText.isNotBlank() && cacheFile != null) {
            val caFile = cacheFile()
            caFile.writeText(caText)
            put("ca", caFile.absolutePath)
        }

        // 全局「允许不安全」叠加在节点开关上，与 sing-box 出站一致。证书固定已在上面兜底拒绝，不会并存；
        // 自定义 CA 与 insecure 并存时两者都写，同 sing-box 的 certificate + insecure
        if (effectiveAllowInsecure(allowInsecure, settings.globalAllowInsecure)) put("insecure", true)
        if (streamReceiveWindow > 0) put("recv_window_conn", streamReceiveWindow)
        if (connectionReceiveWindow > 0) put("recv_window", connectionReceiveWindow)
        if (disableMtuDiscovery) put("disable_mtu_discovery", true)

        put("hop_interval", hopInterval)
    }
    return gson.toJson(config)
}

fun isMultiPort(hyAddr: String): Boolean {
    if (!hyAddr.contains(":")) return false
    val p = hyAddr.substringAfterLast(":")
    return p.contains("-") || p.contains(",")
}

// Same parser as everywhere else; a value the editor would have rejected keeps
// falling back to the default port instead of failing the caller.
fun getFirstPort(portStr: String): Int =
    runCatching { parseHysteriaPorts(portStr).first().first }.getOrDefault(443)

fun HysteriaBean.canUseSingBox(): Boolean = protocol == HysteriaBean.PROTOCOL_UDP

fun buildSingBoxOutboundHysteriaBean(bean: HysteriaBean, globalAllowInsecure: Boolean): SingBoxOptions.SingBoxOption {
    val ports = parseHysteriaPorts(bean.serverPorts)
    val singlePort = ports.singlePortOrNull()
    return when (bean.protocolVersion) {
        1 -> SingBoxOptions.Outbound_HysteriaOptions().apply {
            type = "hysteria"
            server = bean.serverAddress
            if (singlePort != null) server_port = singlePort
            else server_ports = ports.toSingBoxPorts()
            hop_interval = "${bean.hopInterval}s"
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            obfs = bean.obfuscation
            disable_mtu_discovery = bean.disableMtuDiscovery
            when (bean.authPayloadType) {
                HysteriaBean.TYPE_BASE64 -> auth = bean.authPayload
                HysteriaBean.TYPE_STRING -> auth_str = bean.authPayload
            }
            if (bean.streamReceiveWindow > 0) {
                recv_window_conn = bean.streamReceiveWindow.toLong()
            }
            if (bean.connectionReceiveWindow > 0) {
                recv_window = bean.connectionReceiveWindow.toLong()
            }
            tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
        }

        2 -> SingBoxOptions.Outbound_Hysteria2Options().apply {
            type = "hysteria2"
            server = bean.serverAddress
            if (singlePort != null) server_port = singlePort
            else server_ports = ports.toSingBoxPorts()
            hop_interval = "${bean.hopInterval}s"
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            if (bean.obfuscation.isNotBlank()) {
                obfs = SingBoxOptions.Hysteria2Obfs().apply {
                    type = "salamander"
                    password = bean.obfuscation
                }
            }
            password = bean.authPayload
            // 与内置核心的 HTTP/3 拨号使用相同的 ALPN。
            tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)?.apply { alpn = listOf("h3") }
        }

        else -> error("error_version ${bean.protocolVersion}")
    }
}
