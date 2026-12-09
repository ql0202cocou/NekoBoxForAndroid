package io.nekohasekai.sagernet.fmt.v2ray

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.google.gson.annotations.SerializedName
import io.nekohasekai.sagernet.fmt.SING_BOX_VMESS_SECURITIES
import io.nekohasekai.sagernet.fmt.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.isLinkFlagTrue
import io.nekohasekai.sagernet.fmt.requireSingBoxValue
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.utils.NGUtil
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

data class VmessQRCode(
    var v: String = "",
    var ps: String = "",
    var add: String = "",
    var port: String = "",
    var id: String = "",
    var aid: String = "0",
    var scy: String = "",
    var net: String = "",
    var type: String = "",
    var host: String = "",
    var path: String = "",
    var tls: String = "",
    var sni: String = "",
    var alpn: String = "",
    var fp: String = "",
    var verify_cert: Boolean = true,
    // not a v2rayN standard field; "ech" matches our ducksoft query param, "echConfig" is the fallback
    @SerializedName("ech", alternate = ["echConfig"])
    var ech: String = "",
    // same story for REALITY: "pbk"/"sid" match the ducksoft query params
    @SerializedName("pbk", alternate = ["publicKey"])
    var pbk: String = "",
    @SerializedName("sid", alternate = ["shortId"])
    var sid: String = "",
    // "pqv" matches the ducksoft query param
    @SerializedName("pqv", alternate = ["mldsa65Verify"])
    var pqv: String = "",
    // "cert" matches the ducksoft query param
    @SerializedName("cert", alternate = ["certificates"])
    var cert: String = "",
    // "certfp" matches the ducksoft query param
    @SerializedName("certfp", alternate = ["certificateFingerprint"])
    var certfp: String = "",
    var packetEncoding: String = "",
    // ws early data, same names as the ducksoft query params
    var ed: Int = 0,
    var eh: String = "",
    // 非标准键，只有 xhttp 用：extra 的 JSON。我们导出字符串（紧凑的规范 JSON），导入时字符串与对象都收，
    // 其它客户端写成对象也能读；用 JsonElement 接，免得 Gson 在类型不符时整份解析失败
    var extra: JsonElement? = null,
)

// 取出 extra 的文本：字符串取其内容，对象 / 数组等取其 JSON 文本（交给 canonicalXhttpExtra 判断是否合格）
private fun JsonElement?.asExtraText(): String? = when {
    this == null || isJsonNull -> null
    isJsonPrimitive && asJsonPrimitive.isString -> asString
    else -> toString()
}

fun StandardV2RayBean.isTLS(): Boolean {
    return security == "tls"
}

fun StandardV2RayBean.setTLS(boolean: Boolean) {
    security = if (boolean) "tls" else ""
}

// -1 是 bean 内部的 VLESS 标记，只允许由已确定的 VLESS 协议设置。
private class InvalidVmessAlterId : IllegalArgumentException("invalid VMess alterId")

internal fun importedVmessAlterId(text: String?): Int? {
    if (text.isNullOrEmpty()) return null
    return text.toIntOrNull()?.takeIf { it >= 0 } ?: throw InvalidVmessAlterId()
}

// 传输方式不认识、alterId 无效时格式已经认准，直接报错；继续试下一种格式只会换成无关的报错
private inline fun tryLenientFormat(name: String, parse: () -> StandardV2RayBean): StandardV2RayBean? = try {
    parse()
} catch (e: Exception) {
    if (e is UnsupportedTransportException || e is InvalidVmessAlterId) throw e
    Logs.i("try $name: " + e.javaClass.simpleName)
    null
}

fun parseV2Ray(link: String): StandardV2RayBean {
    // 先试 v2rayN、Kitsunebi 等非标准格式
    if (!link.contains("?")) tryLenientFormat("v2rayN") { parseV2RayN(link) }?.let { return it }
    tryLenientFormat("Kitsunebi") { tryResolveVmess4Kitsunebi(link) }?.let { return it }

    // "std" format

    val bean = VMessBean().apply { if (link.startsWith("vless://")) alterId = -1 }
    // scheme swap by prefix, not replace(): a global replace also rewrites a
    // fragment or query that happens to contain the scheme string
    val url = link.withHttpScheme().toHttpUrl()

    if (url.password.isNotBlank()) {
        // https://github.com/v2fly/v2fly-github-io/issues/26 (rarely use)
        bean.serverAddress = url.host
        bean.serverPort = url.port
        bean.name = url.fragment

        var protocol = url.username
        require(!bean.isVLESS) { "invalid VLESS user information" }
        bean.alterId = importedVmessAlterId(url.password.substringAfterLast('-'))
            ?: error("invalid v2ray alterId")
        bean.uuid = url.password.substringBeforeLast('-')

        if (protocol.endsWith("+tls")) {
            bean.security = "tls"
            protocol = protocol.substring(0, protocol.length - 4)

            url.queryParameter("tlsServerName")?.let {
                if (it.isNotBlank()) {
                    bean.sni = it
                }
            }
        }
        // 去掉 +tls 后才是传输方式。老的 vmess 标准链接带不了 XHTTP 的参数
        bean.type = requireV2RayTransportWithoutXhttp(protocol)

        when (bean.type) {
            "http" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it.split("|").joinToString(",")
                }
            }

            "ws", "httpupgrade" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "grpc" -> {
                url.queryParameter("serviceName")?.let {
                    bean.path = it
                }
            }
        }
    } else {
        // also vless format
        bean.parseDuckSoft(url)
    }

    // std 兜底也要过最小校验：vmess:// 后接非法 base64 时 parseV2RayN 与
    // Kitsunebi 都已失败，残片仍可能被 toHttpUrl 解析成「能导入但必挂」的
    // 节点；抛异常让 parseProxies 按解析失败跳过。地址与端口由
    // parseProxies 的 requireValidEndpoint 统一验，这里只管 uuid。
    // vless:// 不会走到那种残片，只要求非空：Clash / JSON 订阅导入的非 UUID 字符串 id 导出后要能导回来。
    // 这类 id 在 1–30 字节时 Xray 与 sing-box 按同一个 UUIDv5（命名空间全零）映射；31 字节与 37 字节以上 Xray 报错，
    // 32–36 字节按十六进制分组读，sing-box 仍映射（见已知差异 V2RAY_ID_MAPPING）
    if (bean.uuid.isNullOrBlank() || !bean.isVLESS && !bean.uuid.matches(uuidRegex)) {
        error("invalid v2ray uuid")
    }

    return bean
}

// https://github.com/XTLS/Xray-core/issues/91
fun StandardV2RayBean.parseDuckSoft(url: HttpUrl) {
    serverAddress = url.host
    serverPort = url.port
    name = url.fragment

    if (this is TrojanBean) {
        password = url.username
    } else {
        uuid = url.username
    }

    // not ducksoft fmt path
    if (url.pathSegments.size > 1 || url.pathSegments[0].isNotBlank()) {
        // pathSegments drops the leading "/" ("ws" instead of "/ws")
        path = "/" + url.pathSegments.joinToString("/")
    }

    type = requireV2RayTransport(url.queryParameter("type"))
    // headerType 是 tcp 的伪 HTTP 头，只对 tcp 有意义；ws、grpc、xhttp 等链接就算带了它也不能把传输方式改掉
    if (url.queryParameter("headerType") == "http" && type == "tcp") type = "http"

    // 未知值（xtls、拼写错误等）抛异常拒绝导入，不按无 TLS 处理
    security = requireV2RaySecurity(url.queryParameter("security"))
    if (security.isNullOrBlank()) {
        security = if (this is TrojanBean) "tls" else "none"
    }

    when (security) {
        "tls", "reality" -> {
            security = "tls"
            url.queryParameter("allowInsecure")?.let {
                allowInsecure = it.isLinkFlagTrue()
            }
            url.queryParameter("sni")?.let {
                sni = it
            }
            url.queryParameter("host")?.let {
                if (sni.isNullOrBlank()) sni = it
            }
            url.queryParameter("alpn")?.let {
                alpn = it
            }
            url.queryParameter("cert")?.let {
                certificates = it
            }
            // 自家参数，与 anytls 的 certfp 同名
            (url.queryParameter("certfp") ?: url.queryParameter("certificateFingerprint"))?.let {
                certificateFingerprint = it
            }
            url.queryParameter("pbk")?.let {
                realityPubKey = it
            }
            url.queryParameter("sid")?.let {
                realityShortId = it
            }
            (url.queryParameter("pqv") ?: url.queryParameter("mldsa65Verify"))?.let {
                realityMldsa65Verify = it
            }
            (url.queryParameter("ech") ?: url.queryParameter("echConfig"))?.let {
                enableECH = true
                // "1" marks enable-only (query DNS for the config), a real config is base64
                if (it != "1") echConfig = it
            }
        }
    }

    when (type) {
        "http", "ws", "httpupgrade" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            if (type == "ws") {
                url.queryParameter("ed")?.let { ed ->
                    wsMaxEarlyData = ed.toIntOrNull()

                    url.queryParameter("eh")?.let {
                        earlyDataHeaderName = it
                    }
                }
            }
        }

        "grpc" -> {
            url.queryParameter("serviceName")?.let {
                path = it
            }
        }

        // 参数不合格（mode 不认识、extra 过不了白名单）直接抛，批量导入按条目跳过。
        // host 原样收下（用户写什么是什么，IPv6 也不动）；缺省的 host 由生成器按 TLS / 无 TLS 兜底，这里不补
        "xhttp" -> {
            host = url.queryParameter("host") ?: ""
            path = normalizedXhttpPath(url.queryParameter("path") ?: path)
            xhttpMode = url.queryParameter("mode")
            xhttpExtra = url.queryParameter("extra")
            canonicalizeXhttp()
        }
    }

    // maybe from matsuri vmess exoprt
    if (this is VMessBean && !isVLESS) {
        url.queryParameter("encryption")?.let {
            encryption = it
        }
    }

    packetEncodingType(url.queryParameter("packetEncoding"))?.let { packetEncoding = it }

    url.queryParameter("flow")?.let {
        if (isVLESS) {
            encryption = it.removeSuffix("-udp443")
        }
    }

    url.queryParameter("fp")?.let {
        utlsFingerprint = it
    }
}

// 不确定是谁的格式
private fun tryResolveVmess4Kitsunebi(server: String): VMessBean {
    // vmess://YXV0bzo1YWY1ZDBlYy02ZWEwLTNjNDMtOTNkYi1jYTMwMDg1MDNiZGJAMTgzLjIzMi41Ni4xNjE6MTIwMg
    // ?remarks=*%F0%9F%87%AF%F0%9F%87%B5JP%20-355%20TG@moon365free&obfsParam=%7B%22Host%22:%22183.232.56.161%22%7D&path=/v2ray&obfs=websocket&alterId=0

    var result = server.removePrefix("vmess://")
    val indexSplit = result.indexOf("?")
    if (indexSplit > 0) {
        result = result.substring(0, indexSplit)
    }
    result = NGUtil.decode(result)

    val arr1 = result.split('@')
    if (arr1.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val arr21 = arr1[0].split(':')
    val arr22 = arr1[1].split(':')
    if (arr21.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }

    return VMessBean().apply {
        serverAddress = arr22[0]
        serverPort = NGUtil.parseInt(arr22[1])
        uuid = arr21[1]
        encryption = arr21[0]
        // 与 parseV2Ray 的 std 兜底同一层最小校验：畸形链接不该导入成必坏
        // 节点。地址与端口同样交给 requireValidEndpoint
        if (!uuid.matches(uuidRegex)) {
            error("invalid kitsunebi vmess link")
        }
        if (indexSplit < 0) return@apply

        val url = ("https://localhost/path?" + server.substringAfter("?")).toHttpUrl()
        url.queryParameter("remarks")?.apply { name = this }
        url.queryParameter("alterId")?.apply { alterId = importedVmessAlterId(this) ?: 0 }
        url.queryParameter("path")?.apply { path = this }
        url.queryParameter("tls")?.apply { security = "tls" }
        url.queryParameter("allowInsecure")
            ?.apply { if (isLinkFlagTrue()) allowInsecure = true }
        url.queryParameter("obfs")?.apply {
            // Kitsunebi 链接带不了 XHTTP 的参数
            type = requireV2RayTransportWithoutXhttp(this)
            if (type == "ws") {
                url.queryParameter("obfsParam")?.apply {
                    if (this.startsWith("{")) {
                        host = JSONObject(this).getStr("Host")
                    } else if (security == "tls") {
                        sni = this
                    }
                }
            }
        }
    }
}

// SagerNet's
// Do not support some format and then throw exception
fun parseV2RayN(link: String): VMessBean {
    val result = link.substringAfter("vmess://").decodeBase64UrlSafe()
    if (result.contains("= vmess")) {
        return parseCsvVMess(result)
    }
    return parseV2RayNJson(result)
}

// v2rayN JSON 的解析与生成共用一个默认配置的 Gson，不在每条 vmess 链接上重建
private val v2rayNGson = Gson()

// 解码后的 v2rayN JSON 分享内容（拆出来便于 JVM 单测，base64 解码走 JNI）
internal fun parseV2RayNJson(result: String): VMessBean {
    val bean = VMessBean()
    val vmessQRCode = v2rayNGson.fromJson(result, VmessQRCode::class.java)

    // Although VmessQRCode fields are non null, looks like Gson may still create null fields
    if (vmessQRCode.add.isNullOrEmpty()
        || vmessQRCode.port.isNullOrEmpty()
        || vmessQRCode.id.isNullOrEmpty()
        || vmessQRCode.net.isNullOrEmpty()
    ) {
        throw Exception("invalid VmessQRCode")
    }

    bean.name = vmessQRCode.ps
    bean.serverAddress = vmessQRCode.add
    // reject rather than fall back to the 1080 default: a bogus profile looks imported
    bean.serverPort = vmessQRCode.port.toIntOrNull() ?: throw Exception("invalid VmessQRCode port")
    bean.encryption = vmessQRCode.scy
    bean.uuid = vmessQRCode.id
    bean.alterId = importedVmessAlterId(vmessQRCode.aid)
    // v2rayN 把 h2 写作 "h2"，归一化后是 "http"
    bean.type = requireV2RayTransport(vmessQRCode.net)
    bean.host = vmessQRCode.host
    bean.path = vmessQRCode.path
    // tcp 带伪 HTTP 头
    if (bean.type == "tcp" && vmessQRCode.type == "http") bean.type = "http"
    if (bean.type == "xhttp") {
        // v2rayN 用 type 字段装 xhttp 的 mode（tcp 才是伪装类型）；留着 tcp 的占位值 none 的当作没写。
        // 不合格的 mode / extra 抛异常，批量导入按条目跳过
        bean.path = normalizedXhttpPath(vmessQRCode.path)
        bean.xhttpMode = vmessQRCode.type?.takeUnless { it.equals("none", ignoreCase = true) }
        bean.xhttpExtra = vmessQRCode.extra.asExtraText()
        bean.canonicalizeXhttp()
    }
    // 未知值抛异常拒绝导入，不按无 TLS 处理
    val vmessTls = requireV2RaySecurity(vmessQRCode.tls)
    when (vmessTls) {
        "tls", "reality" -> {
            bean.security = "tls"
            bean.sni = vmessQRCode.sni
            if (bean.sni.isNullOrBlank()) bean.sni = bean.host
            bean.alpn = vmessQRCode.alpn
            bean.utlsFingerprint = vmessQRCode.fp
            if (!vmessQRCode.cert.isNullOrBlank()) bean.certificates = vmessQRCode.cert
            if (!vmessQRCode.certfp.isNullOrBlank()) bean.certificateFingerprint = vmessQRCode.certfp
            if (!vmessQRCode.verify_cert) bean.allowInsecure = true
            if (!vmessQRCode.ech.isNullOrBlank()) {
                bean.enableECH = true
                // "1" marks enable-only, a real config is base64
                if (vmessQRCode.ech != "1") bean.echConfig = vmessQRCode.ech
            }
            if (vmessTls == "reality") {
                bean.realityPubKey = vmessQRCode.pbk
                bean.realityShortId = vmessQRCode.sid
                if (!vmessQRCode.pqv.isNullOrBlank()) bean.realityMldsa65Verify = vmessQRCode.pqv
            }
        }
    }

    packetEncodingType(vmessQRCode.packetEncoding)?.let { bean.packetEncoding = it }

    if (bean.type == "ws" && vmessQRCode.ed > 0) {
        bean.wsMaxEarlyData = vmessQRCode.ed
        if (!vmessQRCode.eh.isNullOrBlank()) {
            bean.earlyDataHeaderName = vmessQRCode.eh
        }
    }

    return bean
}

internal fun parseCsvVMess(csv: String): VMessBean {

    // Quantumult writes "name = vmess, host, port, ..." with a space after every
    // comma; untrimmed, the port never parsed and the host kept its leading space
    val args = csv.split(",").map { it.trim() }

    val bean = VMessBean()

    bean.serverAddress = args[1]
    bean.serverPort = args[2].toIntOrNull() ?: error("invalid port in csv vmess")
    bean.encryption = args[3]
    bean.uuid = args[4].replace("\"", "")

    args.subList(5, args.size).forEach {

        when {
            it == "over-tls=true" -> bean.security = "tls"
            it.startsWith("tls-host=") -> bean.host = it.substringAfter("=")
            // Quantumult 的 CSV 行带不了 XHTTP 的参数
            it.startsWith("obfs=") -> bean.type = requireV2RayTransportWithoutXhttp(it.substringAfter("="))
            it.startsWith("obfs-path=") || it.contains("Host:") -> {
                // each marker guarded on its own: substringAfter() without a match
                // returns the whole field, which used to land in host/path
                if (it.startsWith("obfs-path=")) {
                    bean.path = it.substringAfter("obfs-path=\"").substringBefore("\"obfs")
                }
                if (it.contains("Host:")) {
                    bean.host = it.substringAfter("Host:").substringBefore("[")
                }
            }

        }

    }

    return bean

}

fun VMessBean.toV2rayN(): String = "vmess://" + NGUtil.encode(toV2rayNJson())

// v2rayN 分享内容的 JSON（拆出来便于 JVM 单测，base64 编码走 android.util.Base64）
internal fun VMessBean.toV2rayNJson(): String {
    val bean = this
    return v2rayNGson.toJson(VmessQRCode().apply {
        v = "2"
        ps = bean.name
        add = bean.serverAddress
        port = bean.serverPort.toString()
        id = bean.uuid
        aid = bean.alterId.toString()
        net = bean.type
        host = bean.host
        path = bean.path

        // xhttp：从不写旧名 splithttp；mode 放在 type 字段（v2rayN 的写法），extra 写成字符串（紧凑的规范 JSON），
        // host 只写用户填的（生成器的兜底不进链接）。残缺的旧节点与不合格的 mode / extra 在这里抛，不导出会被导成别的东西的链接
        if (bean.isXhttp()) {
            val xhttp = bean.requireXhttpParams()
            net = "xhttp"
            type = xhttp.mode
            xhttp.extraText.takeIf { it.isNotEmpty() }?.let { extra = JsonPrimitive(it) }
        }

        when (net) {
            "http" -> {
                if (isTLS()) {
                    // v2rayN spells the h2 transport "h2"; "http" means the
                    // tcp fake-http header
                    net = "h2"
                } else {
                    type = "http"
                    net = "tcp"
                }
            }
        }

        if (isTLS()) {
            tls = "tls"
            if (bean.certificates.isNotBlank()) {
                cert = bean.certificates
            }
            if (bean.certificateFingerprint.isNotBlank()) {
                certfp = bean.certificateFingerprint
            }
            if (bean.realityPubKey.isNotBlank()) {
                tls = "reality"
                pbk = bean.realityPubKey
                sid = bean.realityShortId
                if (bean.realityMldsa65Verify.isNotBlank()) {
                    pqv = bean.realityMldsa65Verify
                }
            }
        }

        packetEncodingName(bean.packetEncoding)?.let { packetEncoding = it }

        if (net == "ws" && bean.wsMaxEarlyData > 0) {
            ed = bean.wsMaxEarlyData
            if (bean.earlyDataHeaderName.isNotBlank()) {
                eh = bean.earlyDataHeaderName
            }
        }

        scy = bean.encryption
        sni = if (isTLS()) bean.exportedSni() else bean.sni
        alpn = bean.alpn.replace("\n", ",")
        fp = bean.utlsFingerprint
        verify_cert = !bean.allowInsecure
        if (bean.enableECH) {
            // "1" marks enable-only (no pinned config)
            ech = bean.echConfig.ifBlank { "1" }
        }
    })
}


// 导出（分享链接、v2rayN JSON）用的 SNI：导入方遇到空 SNI 会回退到 host，所以有 host 时写出核心实际
// 使用的服务器地址；请求主机可以与 TLS 使用的服务器地址不同
private fun StandardV2RayBean.exportedSni(): String =
    if (sni.isBlank() && host.isNotBlank()) serverAddress else sni

fun StandardV2RayBean.toUriVMessVLESSTrojan(isTrojan: Boolean): String {
    // VMess
    if (this is VMessBean && !isVLESS) {
        return toV2rayN()
    }

    // VLESS & Trojan (ducksoft fmt)
    val builder = linkBuilder()
        .username(if (this is TrojanBean) password else uuid)
        .host(serverAddress)
        .port(serverPort)
        .addQueryParameter("type", if (isXhttp()) "xhttp" else type)

    if (isVLESS) {
        builder.addQueryParameter("encryption", "none")
        if (encryption.isNotBlank() && encryption != "auto") builder.addQueryParameter("flow", encryption)
    }

    when (type) {
        "tcp" -> {}
        "ws", "http", "httpupgrade" -> {
            if (host.isNotBlank()) {
                builder.addQueryParameter("host", host)
            }
            if (path.isNotBlank()) {
                builder.addQueryParameter("path", path)
            }
            if (type == "ws") {
                if (wsMaxEarlyData > 0) {
                    builder.addQueryParameter("ed", "$wsMaxEarlyData")
                    if (earlyDataHeaderName.isNotBlank()) {
                        builder.addQueryParameter("eh", earlyDataHeaderName)
                    }
                }
            } else if (type == "http" && !isTLS()) {
                builder.setQueryParameter("type", "tcp")
                builder.addQueryParameter("headerType", "http")
            }
        }

        "grpc" -> {
            if (path.isNotBlank()) {
                builder.setQueryParameter("serviceName", path)
            }
        }
    }

    // xhttp：host 只写用户填的（生成器的兜底不进链接），mode 总是写，extra 写紧凑的规范 JSON（有才写）。
    // 残缺的旧节点与不合格的 mode / extra 在这里抛，不导出会被导成别的东西的链接
    if (isXhttp()) {
        val xhttp = requireXhttpParams()
        if (host.isNotBlank()) builder.addQueryParameter("host", host)
        builder.addQueryParameter("path", path)
        builder.addQueryParameter("mode", xhttp.mode)
        xhttp.extraText.takeIf { it.isNotEmpty() }?.let { builder.addQueryParameter("extra", it) }
    }

    // "none" must be written for trojan: the parser defaults a missing
    // security param back to "tls" for trojan links
    if (security.isNotBlank() && (security != "none" || isTrojan)) {
        builder.addQueryParameter("security", security)
        when (security) {
            "tls" -> {
                val linkSni = exportedSni()
                if (linkSni.isNotBlank()) {
                    builder.addQueryParameter("sni", linkSni)
                }
                if (alpn.isNotBlank()) {
                    builder.addQueryParameter("alpn", alpn.replace("\n", ","))
                }
                if (certificates.isNotBlank()) {
                    builder.addQueryParameter("cert", certificates)
                }
                if (certificateFingerprint.isNotBlank()) {
                    builder.addQueryParameter("certfp", certificateFingerprint)
                }
                if (allowInsecure) {
                    builder.addQueryParameter("allowInsecure", "1")
                }
                if (utlsFingerprint.isNotBlank()) {
                    builder.addQueryParameter("fp", utlsFingerprint)
                }
                if (enableECH) {
                    // "1" marks enable-only (no pinned config)
                    builder.addQueryParameter("ech", echConfig.ifBlank { "1" })
                }
                if (realityPubKey.isNotBlank()) {
                    builder.setQueryParameter("security", "reality")
                    builder.addQueryParameter("pbk", realityPubKey)
                    builder.addQueryParameter("sid", realityShortId)
                    if (realityMldsa65Verify.isNotBlank()) {
                        builder.addQueryParameter("pqv", realityMldsa65Verify)
                    }
                }
            }
        }
    }

    packetEncodingName(packetEncoding)?.let { builder.addQueryParameter("packetEncoding", it) }

    if (name.isNotBlank()) {
        builder.encodedFragment(name.urlSafe())
    }

    return builder.toLink(if (isTrojan) "trojan" else "vless")
}

// WS early-data convention shared by all cores: "?ed=N" / "&ed=N" embedded in the
// path, overridden by the explicit wsMaxEarlyData/earlyDataHeaderName fields.
class WsEarlyData(val path: String, val maxEarlyData: Int?, val headerName: String?)

fun StandardV2RayBean.resolveWsEarlyData(): WsEarlyData {
    // Remove only the early-data parameter, preserving unrelated query values.
    val queryIndex = path.indexOf('?').takeIf { it >= 0 } ?: path.indexOf("&ed=")
    val parameters = if (queryIndex >= 0) path.substring(queryIndex + 1).split('&') else emptyList()
    val embedded = parameters.firstOrNull { it.startsWith("ed=") }
    val basePath = if (embedded != null) {
        val remaining = parameters.filterNot { it.startsWith("ed=") }.joinToString("&")
        path.substring(0, queryIndex).ifBlank { "/" } +
            if (remaining.isNotEmpty()) "?$remaining" else ""
    } else path.ifBlank { "/" }
    val maxEarlyData = wsMaxEarlyData.takeIf { it > 0 } ?: embedded?.let {
        it.substringAfter("=").toIntOrNull() ?: 2048
    }
    val headerName = earlyDataHeaderName.takeIf { it.isNotBlank() }
        ?: if (embedded != null) "Sec-WebSocket-Protocol" else null
    return WsEarlyData(basePath, maxEarlyData, headerName)
}

// TLS fingerprint policy shared by all cores: REALITY requires uTLS, defaulting to chrome.
fun StandardV2RayBean.effectiveUtlsFingerprint(): String? {
    if (!utlsFingerprint.isNullOrBlank()) return utlsFingerprint
    return if (!realityPubKey.isNullOrBlank()) "chrome" else null
}

fun buildSingBoxOutboundStreamSettings(bean: StandardV2RayBean): V2RayTransportOptions? {
    // 存量节点可能带着导入时没拦住的未知传输方式，明确报错，不退成 TCP
    when (requireV2RayTransport(bean.type)) {
        "tcp" -> {
            return null
        }

        "ws" -> {
            return V2RayTransportOptions_WebsocketOptions().apply {
                type = "ws"
                headers = mutableMapOf()

                if (bean.host.isNotBlank()) {
                    headers["Host"] = bean.host
                }

                val ed = bean.resolveWsEarlyData()
                path = ed.path
                ed.maxEarlyData?.let { max_early_data = it }
                ed.headerName?.let { early_data_header_name = it }
            }
        }

        "http" -> {
            return V2RayTransportOptions_HTTPOptions().apply {
                type = "http"
                if (!bean.isTLS()) method = "GET" // v2ray tcp header
                if (bean.host.isNotBlank()) {
                    // clash h2-opts/http-opts hosts arrive newline-joined
                    host = bean.host.listByLineOrComma()
                }
                path = bean.path.takeIf { it.isNotBlank() } ?: "/"
            }
        }

        "quic" -> {
            return V2RayTransportOptions().apply {
                type = "quic"
            }
        }

        "grpc" -> {
            return V2RayTransportOptions_GRPCOptions().apply {
                type = "grpc"
                service_name = bean.path
            }
        }

        "httpupgrade" -> {
            return V2RayTransportOptions_HTTPUpgradeOptions().apply {
                type = "httpupgrade"
                host = bean.host
                path = bean.path
            }
        }

        // vendored sing-box 没有 XHTTP。选核阶段已经把它记成冲突挡在前面，这里是最后一道防线，不退成 TCP
        "xhttp" -> throw UnsupportedTransportException(bean.type)

        else -> error("can't reach")
    }
}

// StandardV2RayBean.muxType 的取值：0–2 是 sing-mux 的三种协议，3 是 Xray 的 Mux.Cool
const val MUX_H2MUX = 0
const val MUX_SMUX = 1
const val MUX_YAMUX = 2
const val MUX_COOL = 3

// StandardV2RayBean.muxType -> sing-mux 的协议名；0 是 h2mux。
// Mux.Cool 与不认识的取值抛异常，不再当作 h2mux：这是 sing-box 一侧的最后防线，面向用户的拒绝由能力表在规划时报出
fun muxProtocolName(type: Int): String = when (type) {
    MUX_H2MUX -> "h2mux"
    MUX_SMUX -> "smux"
    MUX_YAMUX -> "yamux"
    MUX_COOL -> throw IllegalStateException("Mux.Cool only runs on Xray")
    else -> throw IllegalStateException("unknown mux type $type")
}

fun muxProtocolType(name: String?): Int = when (name) {
    "smux" -> MUX_SMUX
    "yamux" -> MUX_YAMUX
    else -> MUX_H2MUX
}

// StandardV2RayBean.packetEncoding <-> 分享链接 / sing-box 的 packet encoding 名；
// 0 与未知值都返回 null，由调用处决定省略还是写空串
fun packetEncodingName(type: Int?): String? = when (type) {
    1 -> "packetaddr"
    2 -> "xudp"
    else -> null
}

// 分享链接解析用；未知值返回 null，调用处保持字段不动
fun packetEncodingType(name: String?): Int? = when (name) {
    // 我们导出 "packetaddr"，v2rayN 写的是 "packet"
    "packetaddr", "packet" -> 1
    "xudp" -> 2
    else -> null
}

fun buildSingBoxOutboundStandardV2RayBean(bean: StandardV2RayBean, globalAllowInsecure: Boolean): Outbound {
    when (bean) {
        is HttpBean -> {
            return Outbound_HTTPOptions().apply {
                type = "http"
                server = bean.serverAddress
                server_port = bean.serverPort
                username = bean.username
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
            }
        }

        is VMessBean -> {
            if (bean.isVLESS) return Outbound_VLESSOptions().apply {
                type = "vless"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                if (bean.encryption.isNotBlank() && bean.encryption != "auto") {
                    flow = bean.encryption
                }
                // vision 流控下一律写 xudp，不看包编码的设置：原生的 UDP 命令不带流控（sing-vmess 的 WritePacketRequest
                // 不写 flow），sing-box 服务端按 flow mismatch 拒绝（sing-vmess vless/service.go），packetaddr 走的也是这条
                // 命令，Xray 服务端又没有 packetaddr；走 Mux 命令的 XUDP 两种服务端都接受。Xray 客户端在 vision 下同样
                // 忽略这项设置、UDP 一律 XUDP。选核不受影响：选了 packetaddr 的节点仍由 sing-box 承载（CoreRequirements）
                packet_encoding = when {
                    bean.isVisionFlow -> "xudp"
                    bean.packetEncoding != 0 -> packetEncodingName(bean.packetEncoding)
                    else -> ""
                }
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
            val vmessTls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
            // 名单外的加密方式 sing-box 只在创建出站时报错，先在这里报（SingBoxValueSets.kt）
            val vmessSecurity = requireSingBoxValue(
                "vmess security", bean.encryption.takeIf { it.isNotBlank() } ?: "auto", SING_BOX_VMESS_SECURITIES,
            )
            return Outbound_VMessOptions().apply {
                type = "vmess"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                alter_id = bean.alterId
                // 带 TLS（含 REALITY）时 auto 写成 aes-128-gcm（维护者 2026-10-06 定）：vendored
                // sing-box 在有 TLS 时把 auto 换成 zero（libcore/sing-box/protocol/vmess/outbound.go:99-100），而 Xray
                // 服务端自 v26.7.11 起删掉了 none / zero，这样的节点连新服务端静默失败（回环实测，写 aes-128-gcm 能通）。
                // 不带 TLS 时 auto 照写。sing-vmess 在两个 Android ABI 上均选 AES-128-GCM；Xray 的 AUTO 取决于 CPU 是否支持 AES-GCM 加速。
                // 用户显式选的 none / zero 等照写，见已知差异
                // VMESS_SECURITY_NONE_ZERO
                security = if (vmessTls != null && vmessSecurity == "auto") "aes-128-gcm" else vmessSecurity
                packet_encoding =
                    if (bean.packetEncoding == 0) "" else packetEncodingName(bean.packetEncoding)
                tls = vmessTls
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        is TrojanBean -> {
            return Outbound_TrojanOptions().apply {
                type = "trojan"
                server = bean.serverAddress
                server_port = bean.serverPort
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        else -> throw IllegalStateException("can't reach")
    }
}
