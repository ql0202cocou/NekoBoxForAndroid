@file:Suppress("UNCHECKED_CAST")

package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.KEY_NOT_SHOWN
import io.nekohasekai.sagernet.fmt.ClashFieldReason
import io.nekohasekai.sagernet.fmt.ClashFieldRecord
import io.nekohasekai.sagernet.fmt.ClashFieldResult
import io.nekohasekai.sagernet.fmt.ClashNodeFailure
import io.nekohasekai.sagernet.fmt.ClashNodeResult
import io.nekohasekai.sagernet.fmt.EndpointProblem
import io.nekohasekai.sagernet.fmt.shownKeyPath
import io.nekohasekai.sagernet.fmt.clashShownValue
import io.nekohasekai.sagernet.fmt.clashShownValueAt
import io.nekohasekai.sagernet.fmt.endpointProblem
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.isCertificateFingerprint
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.tlsFields
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.InvalidXhttpExtraException
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.clashNetworkTransport
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.muxProtocolType
import io.nekohasekai.sagernet.fmt.v2ray.normalizedXhttpPath
import io.nekohasekai.sagernet.fmt.v2ray.requireXhttpMode
import io.nekohasekai.sagernet.fmt.v2ray.setTLS
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.genReservedList
import io.nekohasekai.sagernet.fmt.wireguard.isImportedAllowedIps
import io.nekohasekai.sagernet.ktx.isIpAddress
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import org.yaml.snakeyaml.error.YAMLException
import kotlin.io.encoding.Base64

// clash 订阅的 YAML 根节点。SafeConstructor：远端订阅绝不能实例化任意类
// （CVE-2022-1471）；它不支持 loadAs(Map)，但 load() 得到的是同样的
// LinkedHashMap 结构。合法 YAML 但根节点不是 map 时同样抛 YAMLException
// （直接强转会抛 ClassCastException，漏过 parseRaw 的 YAMLException 捕获），
// 让它像其他非 clash 内容一样回退到 base64 / 分享链接解析。成环或别名展开过大的结构同样按无效 YAML
// 处理（checkClashYamlGraph）：之后 parseClash 与 dns 段的读取都能放心地对值 toString
fun loadClashYaml(text: String): Map<*, *> {
    val root = clashYaml().load<Any?>(text) as? Map<*, *> ?: throw YAMLException("Root node is not a map")
    checkClashYamlGraph(root, text.length)
    return root
}

// 整份订阅没有 proxies 列表（或它不是列表）。parseRaw 换成本地化的「文件里没有节点」
class ClashNoProxiesException : IllegalStateException("No proxies list in the Clash YAML")

// parseClash 的结果：导入的节点（已补默认值并做过 Clash 修正），以及 proxies 里每个条目的结果，
// 顺序与条目一致。全部条目都被跳过时 beans 为空，由调用方决定怎么报
class ClashParseResult(val beans: List<AbstractBean>, val nodes: List<ClashNodeResult>)

// 节点被整体拒绝，原因来自封闭集合。路径按段给出，构造时每段都按键名规则处理（不能显示的段写成占位串），
// 不带键的原文；value 是原值，只在路径属于可显示的枚举键时按规则显示
internal class ClashNodeRejected(
    val failure: ClashNodeFailure,
    segments: List<Any?>? = null,
    value: Any? = null,
    // 节点的 type，只用于判断按 type 才能显示的值（CLASH_ENUM_PATHS_BY_TYPE）
    type: String? = null,
) : Exception(failure.text) {
    // 只有一段的路径（固定的键名）
    constructor(failure: ClashNodeFailure, key: String, value: Any? = null) : this(failure, listOf(key), value)

    val path: String? = segments?.let { shownKeyPath(it) }
    val shownValue: String? =
        segments?.let { clashShownValueAt(type, it.joinToString("."), value) }
}

// 读一个键时的意外异常（类型不对、数字格式错）换成封闭集合里的原因并指出键，节点照旧被跳过。
// parent 是嵌套对象的键名（如 smux）；键本身按段交给 ClashNodeRejected，不是字符串的键（YAML 复杂键）
// 只显示占位串
private inline fun <T> clashKey(key: Any?, value: Any?, parent: String? = null, read: () -> T): T = try {
    read()
} catch (e: ClashNodeRejected) {
    throw e
} catch (e: UnsupportedTransportException) {
    throw e
} catch (e: Exception) {
    throw when (if (parent == null) (key as? String)?.replace('_', '-') else null) {
        "server" -> if (value == null) ClashNodeRejected(ClashNodeFailure.MISSING_SERVER)
        else ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, "server")

        "port" -> ClashNodeRejected(if (value == null) ClashNodeFailure.MISSING_PORT else ClashNodeFailure.INVALID_PORT)
        else -> ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOfNotNull(parent) + listOf(key), value)
    }
}

// 纯函数：不读 DataStore、不写日志、不取界面文案（JVM 单测直接覆盖）。
// 单个坏节点只跳过它本身，不拖垮整次更新
fun parseClash(yaml: Map<*, *>): ClashParseResult {
    // mihomo 已移除顶层的 global-client-fingerprint（config/config.go parseGeneral 只打一条错误日志），不再读取；
    // 它原来补的是 REALITY 节点没写的 client-fingerprint，这样的节点在字段记录里报告
    val globalFingerprintIgnored = !yaml["global-client-fingerprint"]?.toString().isNullOrEmpty()

    // 用 List<*> 而不带 Map 类型参数：泛型 List<Map> 的强转会被擦除，编译器在判断之后才逐个元素
    // checkcast，一个「- ss://...」字符串条目就会抛 ClassCastException 拖垮整次更新
    val entries = yaml["proxies"] as? List<*> ?: throw ClashNoProxiesException()
    val beans = mutableListOf<AbstractBean>()
    val nodes = ArrayList<ClashNodeResult>(entries.size)
    entries.forEachIndexed { index, entry -> nodes += parseClashEntry(index, entry, beans, globalFingerprintIgnored) }

    // Fix ent
    beans.forEach {
        it.initializeDefaultValues()
        if (it is StandardV2RayBean) it.applyClashFixups()
    }
    return ClashParseResult(beans, nodes)
}

private fun parseClashEntry(
    index: Int, entry: Any?, beans: MutableList<AbstractBean>, globalFingerprintIgnored: Boolean,
): ClashNodeResult {
    val proxy = entry as? Map<String, Any?>
        ?: return ClashNodeResult.Failed(index, KEY_NOT_SHOWN, null, ClashNodeFailure.ENTRY_NOT_MAP)
    val name = proxy["name"]?.toString()
    val type = proxy["type"] as? String
        ?: return ClashNodeResult.Failed(
            index, clashShownValue(proxy["type"]), name, ClashNodeFailure.MISSING_TYPE
        )
    val shownType = clashShownValue(type)
    return try {
        val bean = parseClashProxy(type, proxy)
            ?: return ClashNodeResult.UnknownType(index, shownType, name)
        // 端点在 bean 上统一校验；必须早于 parseClash 尾部的 initializeDefaultValues，
        // 否则缺省被填成 127.0.0.1:1080 就验不出缺失
        bean.endpointProblem()?.let { throw ClashNodeRejected(it.clashFailure()) }
        clashRejection(type, proxy, bean)?.let { throw it }
        // 字段记录只读输入与解析结果，不改 bean，也不会因记录本身出错让节点被跳过
        var fields = classifyClashFields(type, proxy, bean)
        // 没写 client-fingerprint 的 REALITY 节点：顶层的 global-client-fingerprint 不再补给它（用默认的 chrome）
        if (globalFingerprintIgnored && bean is StandardV2RayBean && !bean.realityPubKey.isNullOrBlank() &&
            bean.utlsFingerprint.isNullOrBlank()
        ) {
            fields = fields + ClashFieldRecord("global-client-fingerprint", ClashFieldResult.IGNORED, ClashFieldReason.REMOVED_IN_MIHOMO)
        }
        beans.add(bean)
        ClashNodeResult.Imported(index, shownType, name, fields)
    } catch (e: ClashNodeRejected) {
        ClashNodeResult.Failed(index, shownType, name, e.failure, e.path, e.shownValue)
    } catch (e: UnsupportedTransportException) {
        ClashNodeResult.Failed(
            index, shownType, name, ClashNodeFailure.UNSUPPORTED_TRANSPORT, "network", clashShownValue(e.transport)
        )
    } catch (e: Exception) {
        ClashNodeResult.Failed(index, shownType, name, ClashNodeFailure.OTHER, detail = e.javaClass.simpleName)
    }
}

private fun EndpointProblem.clashFailure() = when (this) {
    EndpointProblem.MISSING_SERVER -> ClashNodeFailure.MISSING_SERVER
    EndpointProblem.MISSING_PORT -> ClashNodeFailure.MISSING_PORT
    EndpointProblem.INVALID_PORT -> ClashNodeFailure.INVALID_PORT
}

// 安全校验不能悄悄丢；导入后永远连不上的节点要大声丢弃（与 TUIC v4、不支持的 SS 插件同一原则）。
// 下面几类在本应用里没有对应实现或解析器读不到，照常导入只会少一道校验或永远连不上，整个节点拒绝。
// 涉及安全的键按 mihomo 的读法找（mihomoEntry）：mihomo 认、解析器不认的写法同样是丢了。路径用节点里的原始键名
private fun clashRejection(type: String, proxy: Map<String, Any?>, bean: AbstractBean): ClashNodeRejected? {
    fun rejected(failure: ClashNodeFailure, vararg path: Any?) = ClashNodeRejected(failure, path.toList())
    // mihomo 读法下打开 TLS 的那个键（键名大小写不同、写成整数 1 都算）；没打开时为 null
    val tls = proxy.mihomoEntry("tls")?.takeIf { it.value.mihomoTrue() }
    // socks5：本应用的 SOCKS 出站没有 TLS，导入成明文永远连不上
    if (bean is SOCKSBean) return tls?.let { rejected(ClashNodeFailure.TLS_NOT_SUPPORTED, it.key) }
    // vmess / vless / http：mihomo 打开了 TLS，导入的节点却是明文
    if (bean is StandardV2RayBean && bean !is TrojanBean && tls != null && !bean.isTLS()) {
        return rejected(ClashNodeFailure.SECURITY_SETTING_NOT_READ, tls.key)
    }
    // VLESS 的 xhttp：download-settings（按 mihomo 的读法找键）是上下行分开的独立拨号目标，整个节点拒绝，
    // 值是空对象也一样（拿不准就拒绝，不悄悄回落到单连接）。network 不是 xhttp 时 mihomo 不读 xhttp-opts，不在此列
    if (bean is VMessBean && bean.isVLESS && bean.type == "xhttp") {
        val opts = proxy.mihomoEntry("xhttp-opts")
        val download = (opts?.value as? Map<*, *>)?.mihomoEntry("download-settings")
        if (opts != null && download != null && download.value != null) {
            return rejected(ClashNodeFailure.DOWNLOAD_SETTINGS_NOT_SUPPORTED, opts.key, download.key)
        }
    }

    // 证书固定（TLS 打开时；vmess / vless / http 的 TLS 关着时它不起作用）：值不是 SHA-256 摘要（解析器会丢掉），
    // 或是摘要却没被解析器读到（键名写法不同）
    val pin = tlsFields(bean)?.let { it.certificateFingerprint.orEmpty() }
    if (pin != null) proxy.mihomoEntry("fingerprint")?.let { fingerprint ->
        val text = fingerprint.value?.toString().orEmpty()
        if (text.isNotEmpty() && !isCertificateFingerprint(text)) {
            return rejected(ClashNodeFailure.CERT_FINGERPRINT_INVALID, fingerprint.key)
        }
        if (text.isNotEmpty() && text != pin) return rejected(ClashNodeFailure.SECURITY_SETTING_NOT_READ, fingerprint.key)
    }

    if (bean is StandardV2RayBean && bean !is HttpBean) {
        // 带 REALITY 公钥，TLS 却被写在后面的 tls: false 关掉：导入成明文节点（mihomo 对这种配置报 REALITY requires TLS）。
        // tls: false 写在 reality-opts 前面时 REALITY 照常打开 TLS，不在此列
        if (!bean.realityPubKey.isNullOrBlank() && !bean.isTLS()) return rejected(ClashNodeFailure.REALITY_WITHOUT_TLS, "tls")
        // mihomo 的结构解码器要求显式对象含 public-key；键存在但值为空时，RealityOptions.Parse 关闭 REALITY。
        proxy.mihomoEntry("reality-opts")?.let { reality ->
            val opts = reality.value ?: return@let
            val publicKey = (opts as? Map<*, *>)?.mihomoEntry("public-key")
                ?: return rejected(ClashNodeFailure.REALITY_PUBLIC_KEY_MISSING, reality.key)
            val text = publicKey.value?.toString().orEmpty()
            if (text.isNotEmpty() && text != bean.realityPubKey) {
                return rejected(ClashNodeFailure.REALITY_PUBLIC_KEY_MISSING, reality.key, publicKey.key)
            }
        }
        if (bean !is TrojanBean && bean.isTLS() && bean.realityPubKey.isNullOrBlank() && tls == null &&
            !proxy["tls"].clashBoolean()
        ) return rejected(ClashNodeFailure.REALITY_PUBLIC_KEY_MISSING, "reality-opts")

        // mihomo 的 VLESS 加密层（encryption 不是空串或 none）
        if (bean is VMessBean && bean.isVLESS) proxy.mihomoEntry("encryption")?.let { encryption ->
            val text = encryption.value?.toString()
            if (text != null && text != "" && text != "none") return rejected(ClashNodeFailure.VLESS_ENCRYPTION, encryption.key)
        }
        // mihomo 的 NewVless：flow 至少 16 个字节而前 16 个字节不是 xtls-rprx-vision，报 unsupported xtls flow type
        if (bean is VMessBean && bean.isVLESS) proxy.mihomoEntry("flow")?.let { flow ->
            val text = flow.value as? String ?: return@let
            if (text.toByteArray(Charsets.UTF_8).size >= 16 && !text.startsWith(StandardV2RayBean.FLOW_VISION)) {
                return ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(flow.key), flow.value, type)
            }
        }
        // mihomo 给 Vision 出站再套一层 sing-mux；内置 sing-box 启用 multiplex 时会清掉 flow。
        // ParseProxy 只读原样的顶层 smux，内部 enabled 则由结构解码器读取。
        if (bean.isVisionFlow) {
            val enabled = (proxy["smux"] as? Map<*, *>)?.mihomoEntry("enabled")
            if (enabled != null && enabled.value.mihomoTrue()) {
                return rejected(ClashNodeFailure.VISION_WITH_SMUX, "smux", enabled.key)
            }
        }
    }

    // TLS 层变体（shadow-tls / restls / jls，vmess 另有 tlsmirror），是否生效按 mihomo 判断；anytls 同样支持前三种
    val variants = when {
        bean is VMessBean && !bean.isVLESS -> listOf("shadow-tls-opts", "restls-opts", "jls-opts", "tlsmirror-opts")
        bean is VMessBean || bean is TrojanBean || bean is AnyTLSBean -> listOf("shadow-tls-opts", "restls-opts", "jls-opts")
        else -> emptyList()
    }
    for (key in variants) {
        val entry = proxy.mihomoEntry(key) ?: continue
        if (clashTlsVariantActive(key, entry.value)) return rejected(ClashNodeFailure.TLS_VARIANT, entry.key)
    }
    // trojan 的 ss-opts 加密层
    if (bean is TrojanBean) {
        val ssOpts = proxy.mihomoEntry("ss-opts")
        if (ssOpts != null && clashTlsVariantActive("ss-opts", ssOpts.value)) {
            return rejected(ClashNodeFailure.EXTRA_ENCRYPTION, ssOpts.key)
        }
    }

    // ss 的 udp-over-tcp-version：mihomo 不接受 1、2 以外的值（0 与不写同义），无论 UoT 开没开
    if (bean is ShadowsocksBean) proxy.mihomoEntry("udp-over-tcp-version")?.let { version ->
        if (version.value != null && clashUdpOverTcpVersion(version.value) == null) {
            return rejected(ClashNodeFailure.INVALID_VALUE, version.key)
        }
    }

    // ss 的 v2ray-plugin：插件打开 TLS 时的证书固定，本应用的插件做不到（键的读法同解析器，见 clashSsPlugin）
    if (bean is ShadowsocksBean && proxy.clashSsPlugin()?.value?.toString() == "v2ray-plugin") {
        val pluginPin = proxy.clashSsPluginOpt("fingerprint")
        if (pluginPin != null && proxy.clashSsPluginOpt("tls")?.value.mihomoTrue() &&
            !pluginPin.value?.toString().isNullOrEmpty()
        ) return rejected(ClashNodeFailure.CERT_PIN_NOT_SUPPORTED, proxy.clashSsPluginOpts()!!.key, pluginPin.key)
    }

    // mihomo 在交给 HTTP/3 前用配置的 ALPN 拨 QUIC；内置核心通过 HTTP/3 拨号，只发 h3。
    if (bean is HysteriaBean && bean.protocolVersion == 2) proxy.mihomoEntry("alpn")?.let { entry ->
        val protocols = entry.value ?: return@let
        if (protocols !is List<*>) return rejected(ClashNodeFailure.INVALID_VALUE, entry.key)
        if (protocols.isNotEmpty() && protocols != listOf("h3")) {
            return rejected(ClashNodeFailure.HYSTERIA2_ALPN_NOT_SUPPORTED, entry.key)
        }
    }
    // hysteria2 的混淆：构建只会写 salamander，gecko 等其它类型本应用没有。只有已知的混淆类型名才显示
    // （CLASH_ENUM_PATHS_BY_TYPE：误写进来的口令不显示；hysteria v1 的 obfs 是口令，从不显示）
    if (bean is HysteriaBean && bean.protocolVersion == 2) proxy.mihomoEntry("obfs")?.let { obfs ->
        val text = obfs.value?.toString().orEmpty()
        if (text.isNotEmpty() && text != "salamander") {
            return ClashNodeRejected(ClashNodeFailure.OBFS_NOT_SUPPORTED, listOf(obfs.key), obfs.value, type)
        }
        if (text == "salamander") {
            // mihomo 的 NewHysteria2：obfs 非空时口令不能为空，否则报 missing obfs password，节点起不来
            val password = proxy.mihomoEntry("obfs-password")?.value?.toString().orEmpty()
            if (password.isEmpty()) {
                return ClashNodeRejected(ClashNodeFailure.MISSING_OBFS_PASSWORD, listOf(obfs.key), obfs.value, type)
            }
            // 口令的键写法与解析器不同（解析器没读到）：导入成不混淆的节点永远连不上
            if (password != bean.obfuscation) return rejected(ClashNodeFailure.SECURITY_SETTING_NOT_READ, obfs.key)
        }
    }

    // hysteria 1 的 auth：mihomo 的 NewHysteria 按标准 base64 解码，解不开就报错，节点起不来
    if (bean is HysteriaBean && bean.protocolVersion == 1) proxy.mihomoEntry("auth")?.let { auth ->
        val text = auth.value?.toString().orEmpty()
        if (text.isNotEmpty() && !isGoStdBase64(text)) return rejected(ClashNodeFailure.INVALID_VALUE, auth.key)
    }
    return null
}

// Go 的 base64.StdEncoding.DecodeString 能解的串：标准字母表、带填充，换行符被忽略
private val GO_STD_BASE64 = Regex("^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$")

private fun isGoStdBase64(text: String) = GO_STD_BASE64.matches(text.replace("\r", "").replace("\n", ""))

// clash 的 type -> bean。不认识的 type 返回 null，按类型不支持报告；已知类型的坏节点抛异常
private fun parseClashProxy(type: String, proxy: Map<String, Any?>): AbstractBean? = when (type) {
    "socks5" -> parseClashSocks(proxy)
    "http" -> parseClashHttp(proxy)
    "ss" -> parseClashShadowsocks(proxy)
    "vmess", "vless", "trojan" -> parseClashV2Ray(proxy)
    "anytls" -> parseClashAnyTLS(proxy)
    "hysteria" -> parseClashHysteria(proxy, 1)
    "hysteria2", "hy2" -> parseClashHysteria(proxy, 2)
    "tuic" -> parseClashTuic(proxy)
    "wireguard" -> parseClashWireGuard(proxy)
    else -> null
}

private fun parseClashSocks(proxy: Map<String, Any?>) = SOCKSBean().apply {
    serverAddress = clashKey("server", proxy["server"]) { proxy["server"] as String }
    serverPort = clashKey("port", proxy["port"]) { proxy["port"].toString().toInt() }
    username = proxy["username"]?.toString()
    password = proxy["password"]?.toString()
    name = proxy["name"]?.toString()
}

private fun parseClashHttp(proxy: Map<String, Any?>) = HttpBean().apply {
    serverAddress = clashKey("server", proxy["server"]) { proxy["server"] as String }
    serverPort = clashKey("port", proxy["port"]) { proxy["port"].toString().toInt() }
    username = proxy["username"]?.toString()
    password = proxy["password"]?.toString()
    setTLS(proxy["tls"].clashBoolean())
    sni = proxy["sni"]?.toString()
    name = proxy["name"]?.toString()
    allowInsecure = proxy["skip-cert-verify"].clashBoolean()
    // 证书固定（mihomo 只在 TLS 打开时用）：合法摘要读进来，本应用的 HTTP 出站做不到，构建时由选核明确拒绝
    // （PROTOCOL_CERTIFICATE_PIN），不再悄悄丢掉；不合法的值整个节点被拒（clashRejection）
    if (isTLS()) proxy["fingerprint"]?.let { certificateFingerprint = parseCertificateFingerprint(it) }
}

// ss 的插件与 UoT 键按 mihomo 的读法找，解析器、clashRejection 与字段记录共用这几个函数（NewShadowSocks）：
// - 顶层的 plugin、plugin-opts、udp-over-tcp、udp-over-tcp-version 由主解码器读，先找原样的键，没有再不区分大小写、
//   把 _ 当作 -（common/structure 的 decodeStructFromMap，adapter/parser.go 传入 DefaultKeyReplacer）；同一个键写了几种
//   拼法时原样的优先
// - plugin-opts 里的子键由插件自己的解码器读（NewShadowSocks 里 TagName 为 obfs、没有 KeyReplacer）：不区分大小写，
//   但不把 _ 当作 -
// - 插件名 option.Plugin 的比较区分大小写；空白的 plugin 视为没有插件
internal fun Map<*, *>.clashSsPlugin(): Map.Entry<*, *>? =
    mihomoEntry("plugin")?.takeIf { !it.value?.toString().isNullOrBlank() }

internal fun Map<*, *>.clashSsPluginOpts(): Map.Entry<*, *>? = mihomoEntry("plugin-opts")

internal fun Map<*, *>.clashSsPluginOpt(name: String): Map.Entry<*, *>? =
    (clashSsPluginOpts()?.value as? Map<*, *>)?.mihomoEntry(name, underscoreAsDash = false)

private fun parseClashShadowsocks(proxy: Map<String, Any?>): ShadowsocksBean {
    val ssPlugin = mutableListOf<String>()
    val pluginEntry = proxy.clashSsPlugin()
    val ssPluginName = pluginEntry?.value?.toString()
    if (ssPluginName != null) {
        fun opt(name: String) = proxy.clashSsPluginOpt(name)?.value
        fun mode(vararg supported: String): String {
            val opts = proxy.clashSsPluginOpts()
            val parent = opts?.key ?: "plugin-opts"
            if (opts?.value != null && opts.value !is Map<*, *>) {
                throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(parent))
            }
            val entry = proxy.clashSsPluginOpt("mode")
            val value = entry?.value
            if (value !is String || value !in supported) {
                throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(parent, entry?.key ?: "mode"))
            }
            return value
        }
        val host = opt("host")?.toString() ?: "bing.com"
        when (ssPluginName) {
            "obfs" -> {
                ssPlugin.apply {
                    add("obfs-local")
                    add("obfs=" + mode("http", "tls"))
                    add("obfs-host=$host")
                }
            }

            "v2ray-plugin" -> {
                ssPlugin.apply {
                    add("v2ray-plugin")
                    // 保留内置插件已经支持的 quic 扩展；mihomo 只接受 websocket。
                    add("mode=" + mode("websocket", "quic"))
                    if (opt("tls").mihomoTrue()) add("tls")
                    add("host=$host")
                    add("path=" + (opt("path")?.toString() ?: ""))
                    proxy.clashSsPluginOpt("mux")?.let { entry ->
                        val value = entry.value ?: return@let
                        // 两端缺省都开 mux；sing-box 只在显式传 0 时关闭。
                        val mux = value.mihomoBoolean() ?: throw ClashNodeRejected(
                            ClashNodeFailure.INVALID_VALUE, listOf(proxy.clashSsPluginOpts()?.key, entry.key)
                        )
                        add(if (mux) "mux=8" else "mux=0")
                    }
                }
            }

            // shadow-tls / restls 等通过各自的 *-opts 键配置，这里没有对应的 sip003 插件；
            // 导入成没有它们的节点看起来正常却永远连不上，所以明确拒绝
            else -> throw ClashNodeRejected(
                ClashNodeFailure.UNSUPPORTED_SS_PLUGIN, pluginEntry.key.toString(), ssPluginName
            )
        }
    }
    return ShadowsocksBean().apply {
        serverAddress = clashKey("server", proxy["server"]) { proxy["server"] as String }
        serverPort = clashKey("port", proxy["port"]) { proxy["port"].toString().toInt() }
        password = proxy["password"]?.toString()
        method = clashKey("cipher", proxy["cipher"]) { clashCipher(proxy["cipher"] as String) }
        plugin = ssPlugin.joinToString(";")
        // 布尔值按 mihomo 的弱类型规则：true 或非 0 的整数
        sUoT = proxy.mihomoEntry("udp-over-tcp")?.value.mihomoTrue()
        // 版本不属于 sing-box 默认值（2）时才记下；UoT 没开时版本不起作用，留默认值
        if (sUoT == true) sUoTVersion = clashUdpOverTcpVersion(proxy.mihomoEntry("udp-over-tcp-version")?.value) ?: 1
        name = proxy["name"]?.toString()
    }
}

// mihomo 的 NewShadowSocks：udp-over-tcp-version 是 1 或 2，不写（或写 0）时用 1，其它值报错（报错与 UoT 开没开无关，
// 在 clashRejection 里拒绝）。返回 null 表示这个值 mihomo 不接受。sing-box 的 udp_over_tcp 只写 true 时用 2，
// 所以不写版本的 Clash 节点要显式带上版本 1
internal fun clashUdpOverTcpVersion(value: Any?): Int? {
    if (value == null) return 1
    return when (clashInt(value.toString())) {
        0L, 1L -> 1
        2L -> 2
        else -> null
    }
}

private fun parseClashV2Ray(proxy: Map<String, Any?>): StandardV2RayBean {
    val bean = when (proxy["type"] as String) {
        "vmess" -> VMessBean()
        "vless" -> VMessBean().apply {
            alterId = -1 // make it VLESS
            packetEncoding = 2 // clash meta default XUDP
        }

        "trojan" -> TrojanBean().apply {
            security = "tls"
        }

        else -> error("impossible")
    }

    // 抛异常而不是 continue：调用方只跳过这一个节点
    bean.serverAddress = proxy["server"]?.toString()
        ?: throw ClashNodeRejected(ClashNodeFailure.MISSING_SERVER)
    val port = proxy["port"]?.toString() ?: throw ClashNodeRejected(ClashNodeFailure.MISSING_PORT)
    bean.serverPort = port.toIntOrNull() ?: throw ClashNodeRejected(ClashNodeFailure.INVALID_PORT)

    // 传输方式的 *-opts 与 network 的先后无关：循环里只暂存，network 定下来之后只套用当前 network 的那个
    // （含 ws-opts 的 v2ray-http-upgrade），其它 network 的 opts 不会改写 host / path / SNI
    val network = proxy.mihomoEntry("network")?.value?.toString()
    val transportOpts = HashMap<String, Any?>()
    for (opt in proxy) clashKey(opt.key, opt.value) {
        when (opt.key) {
            "name" -> bean.name = opt.value?.toString()
            "password" -> if (bean is TrojanBean) bean.password =
                opt.value?.toString()

            "uuid" -> if (bean is VMessBean) bean.uuid =
                opt.value?.toString()

            // mihomo 的 NewVmess 把 cipher 转成小写再用（strings.ToLower）
            "cipher" -> if (bean is VMessBean && !bean.isVLESS) bean.encryption =
                (opt.value as? String)?.lowercase()

            // 不走 packetEncodingType：未知值要显式归 0（覆盖上面 vless 默认的 xudp）。
            // mihomo 把 packet 当作 packetaddr（NewVmess / NewVless 里的 case "packetaddr", "packet"）。
            // 写了键没写值（YAML null）与不写相同，保留默认：这三个键（packet-encoding、client-fingerprint、smux 的
            // max-streams）都带 omitempty，mihomo 的结构解码器遇到 nil 什么都不设（common/structure/structure.go 的
            // Decoder.decode，v1.19.32）
            "packet-encoding" -> if (bean is VMessBean && opt.value != null) {
                bean.packetEncoding = when ((opt.value as? String)) {
                    "packetaddr", "packet" -> 1
                    "xudp" -> 2
                    else -> 0
                }
            }

            "tls" -> if (bean is VMessBean) {
                bean.security =
                    if (opt.value.clashBoolean()) "tls" else ""
            }

            "skip-cert-verify" -> bean.allowInsecure =
                opt.value.clashBoolean()

            "fingerprint" -> bean.certificateFingerprint =
                parseCertificateFingerprint(opt.value)

            "client-fingerprint" -> if (opt.value != null) bean.utlsFingerprint = opt.value as String

            "reality-opts" -> (opt.value as? Map<String, Any?>)?.also {
                for (realityOpt in it) {
                    bean.security = "tls"

                    when (realityOpt.key) {
                        "public-key" -> bean.realityPubKey =
                            realityOpt.value?.toString()

                        "short-id" -> bean.realityShortId =
                            realityOpt.value?.toString()
                    }
                }
            }

            // xhttp-opts 不在这里暂存：它按 mihomo 的读法单独读（applyClashXhttpOpts）
            "ws-opts", "h2-opts", "http-opts", "grpc-opts" -> transportOpts[opt.key] = opt.value

            "smux" -> (opt.value as? Map<String, Any?>)?.also {
                for (smuxOpt in it) clashKey(smuxOpt.key, smuxOpt.value, "smux") {
                    when (smuxOpt.key) {
                        "enabled" -> bean.enableMux =
                            smuxOpt.value.clashBoolean()

                        "max-streams" -> if (smuxOpt.value != null) bean.muxConcurrency =
                            smuxOpt.value.toString().toInt()

                        "padding" -> bean.muxPadding =
                            smuxOpt.value.clashBoolean()

                        "protocol" -> bean.muxType =
                            muxProtocolType(smuxOpt.value?.toString())
                    }
                }
            }

            "ech-opts" -> (opt.value as? Map<String, Any?>)?.also {
                for (echOpt in it) {
                    when (echOpt.key) {
                        "enable" -> bean.enableECH =
                            echOpt.value.clashBoolean()

                        "config" -> bean.echConfig =
                            echOpt.value?.toString() ?: ""
                    }
                }
            }
        }
    }
    // NewVless 取 flow 的前 16 个字节，因此带 -udp443 后缀的写法也启用 Vision。
    if (bean.isVLESS && (proxy.mihomoEntry("flow")?.value as? String)?.startsWith(StandardV2RayBean.FLOW_VISION) == true) {
        bean.encryption = StandardV2RayBean.FLOW_VISION
    }
    if (bean is VMessBean && !bean.isVLESS) {
        proxy.mihomoEntry("alterId")?.let { entry ->
            bean.alterId = clashKey(entry.key, entry.value) {
                val text = entry.value?.toString()
                if (text.isNullOrEmpty()) null else {
                    val value = clashInt(text)
                    require(value != null && value in 0L..Int.MAX_VALUE.toLong())
                    value.toInt()
                }
            }
        }
    }
    val trojan = bean is TrojanBean
    bean.sni = proxy.mihomoEntry(if (trojan) "sni" else "servername")?.value?.toString()
    val configuredAlpn = proxy.mihomoEntry("alpn")?.value as? List<*>
    val fixedAlpn = if (bean.isTLS()) clashTransportAlpn(trojan, network) else null
    bean.alpn = fixedAlpn ?: configuredAlpn?.joinToString("\n")
    val clashType = proxy["type"] as String
    bean.type = clashV2RayTransport(clashType, network)
    checkClashTransportTls(bean.type, network, bean.isTLS())
    val optsKey = optsKeyOf(clashType, network)
    if (bean.type == "xhttp") {
        // 同样放在 clashKey 里：读 opts 时的意外异常按带键路径的 INVALID_VALUE 报
        clashKey("xhttp-opts", proxy["xhttp-opts"]) { bean.applyClashXhttpOpts(proxy) }
    } else if (optsKey != null && clashKey(optsKey, transportOpts[optsKey]) {
            // mihomo 只读当前 network 的 *-opts（含 ws-opts 的升级标记，它只在 network 为 ws 时出现）
            // 仍放在 clashKey 里：读 opts 时的意外异常按带键路径的 INVALID_VALUE 报，不变成 OTHER
            bean.applyClashTransportOpts(optsKey, transportOpts[optsKey])
        }
    ) bean.type = "httpupgrade"
    if (bean.isTLS() && !trojan && network == "ws" && bean.sni.isNullOrBlank()) {
        bean.sni = bean.host?.substringBefore('\n')
    }
    return bean
}

// network -> bean.type。Trojan（mihomo 的 trojan.go）只认 ws 与 grpc，其它值（包括 h2、http、xhttp、kcp）都当作 TCP 跑；
// VLESS 另认 xhttp（vless.go 的 xhttp-opts），VMess 的 xhttp 与 VMess / VLESS 不认识的 network 一样抛异常，
// 按已知类型的坏节点记日志并跳过（忽略它的话 type 停在默认的 tcp，之后再也看不出来）
private fun clashV2RayTransport(clashType: String, network: String?): String = when {
    clashType == "trojan" -> when (network) {
        "ws", "grpc" -> network
        else -> "tcp"
    }

    clashType == "vless" && network == "xhttp" -> "xhttp"
    else -> clashNetworkTransport(network)
}

// VLESS xhttp-opts -> host / path / mode（mihomo v1.19.32 adapter/outbound/vless.go 的 XHTTPOptions）。
// 键按 mihomo 的读法找（不区分大小写、_ 当作 -），解析器与 mihomo 不会各读各的；
// 取值规则：host 空即不写（mihomo 取 servername，再取 server，与应用的默认一致）、path 空是 "/"、mode 空是 auto。
// 其余键（headers、x-padding-*、session-*、reuse-settings 等）不翻译成 extra，由字段记录报为有损。
// mode 不认识、取值不是标量时整个节点被拒（INVALID_VALUE）；download-settings 在 clashRejection 里拒绝
private fun StandardV2RayBean.applyClashXhttpOpts(proxy: Map<String, Any?>) {
    path = normalizedXhttpPath(null)
    val entry = proxy.mihomoEntry("xhttp-opts") ?: return
    val optsKey = entry.key
    val opts = entry.value
    if (opts.isFalseOrEmpty()) return
    // 不是 map：mihomo 解码失败
    if (opts !is Map<*, *>) throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(optsKey))
    fun scalar(name: String): Pair<Any?, String>? {
        val item = opts.mihomoEntry(name) ?: return null
        val value = item.value ?: return null
        if (value is Map<*, *> || value is List<*>) {
            throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(optsKey, item.key))
        }
        return item.key to value.toString()
    }
    host = scalar("host")?.second.orEmpty()
    path = normalizedXhttpPath(scalar("path")?.second)
    scalar("mode")?.let { (key, text) ->
        // 值只在路径是 xhttp-opts.mode 时按枚举规则显示
        xhttpMode = try {
            requireXhttpMode(text)
        } catch (e: InvalidXhttpExtraException) {
            throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(optsKey, key), text)
        }
    }
}

// mihomo 的 h2 是 HTTP/2 传输（带 TLS 时在 TLS 上，不带 TLS 是明文 h2c），http 是 TCP 上的 HTTP/1.1 伪装头（带 TLS 时在
// TLS 里）。本应用的 http 传输带 TLS 时是 h2、不带 TLS 时是 HTTP/1.1 伪装头，所以只有 h2 + TLS 与 http + 明文
// 对得上；另外两种组合没有对应的表示，导入成别的传输只会永远连不上，整个节点被拒
private fun checkClashTransportTls(type: String, network: String?, tls: Boolean) {
    if (type != "http") return
    if ((network == "h2") != tls) throw ClashNodeRejected(ClashNodeFailure.TRANSPORT_TLS_MISMATCH, "network", network)
}

// clash *-opts -> StandardV2RayBean 的 host / path 与 ws early data 两个字段，
// 即 buildSingBoxOutboundStreamSettings 的解析一侧。返回 ws-opts 是否要求 HTTP upgrade：
// 它改的是传输方式，要等 network 定下来再由调用方套用
private fun StandardV2RayBean.applyClashTransportOpts(key: String, value: Any?): Boolean {
    var httpUpgrade = false
    when (key) {
        "ws-opts" -> (value as? Map<String, Any?>)?.also {
            for (wsOpt in it) {
                when (wsOpt.key) {
                    "headers" -> (wsOpt.value as? Map<Any, Any?>)?.forEach { (name, headerValue) ->
                        when (name.toString().lowercase()) {
                            "host" -> {
                                host = headerValue?.toString()
                            }
                        }
                    }

                    "path" -> {
                        path = wsOpt.value?.toString()
                    }

                    "max-early-data" -> {
                        wsMaxEarlyData =
                            wsOpt.value?.toString()?.toIntOrNull()
                    }

                    "early-data-header-name" -> {
                        earlyDataHeaderName =
                            wsOpt.value?.toString()
                    }

                    "v2ray-http-upgrade" -> {
                        if (wsOpt.value.clashBoolean()) httpUpgrade = true
                    }
                }
            }
        }

        "h2-opts" -> (value as? Map<String, Any?>)?.also {
            for (h2Opt in it) {
                when (h2Opt.key) {
                    "host" -> host =
                        (h2Opt.value as? List<Any>)?.joinToString("\n")

                    "path" -> path = h2Opt.value?.toString()
                }
            }
        }

        "http-opts" -> (value as? Map<String, Any?>)?.also {
            for (httpOpt in it) {
                when (httpOpt.key) {
                    "path" -> {
                        val paths = httpOpt.value as? List<*>
                        if (paths != null && paths.any { it != paths.first() }) {
                            throw ClashNodeRejected(ClashNodeFailure.MULTIPLE_HTTP_PATHS, listOf("http-opts", "path"))
                        }
                        path = paths?.firstOrNull()?.toString()
                    }

                    "headers" -> {
                        // Map<*, *>: a typed value cast is erased and the
                        // destructuring checkcasts it, so a scalar
                        // "Host: example.com" would drop the whole node
                        (httpOpt.value as? Map<*, *>)?.forEach { (name, headerValue) ->
                            when (name.toString().lowercase()) {
                                "host" -> host = when (headerValue) {
                                    is List<*> -> headerValue.mapNotNull { it?.toString() }
                                        .joinToString("\n")

                                    else -> headerValue?.toString()
                                }
                            }
                        }
                    }
                }
            }
        }

        "grpc-opts" -> (value as? Map<String, Any?>)?.also {
            for (grpcOpt in it) {
                when (grpcOpt.key) {
                    "grpc-service-name" -> path =
                        grpcOpt.value?.toString()
                }
            }
        }
    }
    return httpUpgrade
}

private fun parseClashAnyTLS(proxy: Map<String, Any?>): AnyTLSBean {
    val bean = AnyTLSBean()
    for (opt in proxy.mihomoNormalizedEntries()) {
        if (opt.value == null) continue
        clashKey(opt.key, opt.value) {
            when (opt.key.replace("_", "-")) {
                "name" -> bean.name = opt.value.toString()
                "server" -> bean.serverAddress = opt.value as String
                "port" -> bean.serverPort = opt.value.toString().toInt()
                "password" -> bean.password = opt.value.toString()
                "client-fingerprint" -> bean.utlsFingerprint =
                    opt.value as String

                "sni" -> bean.sni = opt.value.toString()
                "skip-cert-verify" -> bean.allowInsecure =
                    opt.value.clashBoolean()

                // mihomo 的 certificate / private-key 是 mTLS 的客户端证书（ca.GetTLSConfig ->
                // GetClientCertificate），不是自定义 CA：映射到 bean.certificates 会变成永远对不上的
                // 服务端证书固定。不导入，由字段记录报告

                "fingerprint" -> bean.certificateFingerprint =
                    parseCertificateFingerprint(opt.value)

                "alpn" -> {
                    val alpn = (opt.value as? (List<String>))
                    bean.alpn = alpn?.joinToString("\n")
                }

                "ech-opts" -> (opt.value as? Map<String, Any?>)?.also {
                    bean.enableECH = it["enable"].clashBoolean()
                    // mihomo 的 ECHOptions.Parse：没有 enable 就不开 ECH，config 也不用。AnyTLSBean 里填了 config
                    // 就等于启用 ECH，所以 enable 没打开时不能保存 config
                    if (bean.enableECH) {
                        bean.echConfig =
                            it["config"]?.toString() ?: ""
                    }
                }
            }
        }
    }
    return bean
}

// mihomo 的 StringToBps（common/utils/mbps.go）：纯数字按 Mbps，否则按「数字 [KMGT]bps / Bps」，K/M/G/T 按 1000 进位，
// 小写 b 是位（按整数除以 8），结果是每秒字节数。mihomo 对空串和对不上格式的得 0，这里返回 null，好让调用方与写了 0 区分
private val CLASH_RATE = Regex("^(\\d+)\\s*([KMGT]?)([Bb])ps$")

internal fun clashRateBytesPerSecond(text: String): Long? {
    // 纯数字改写成「N Mbps」再解析，负数在那里对不上格式
    text.toLongOrNull()?.let { return if (it < 0) null else runCatching { Math.multiplyExact(it, 125_000L) }.getOrNull() }
    val match = CLASH_RATE.matchEntire(text) ?: return null
    val unit = when (match.groupValues[2]) {
        "K" -> 1_000L
        "M" -> 1_000_000L
        "G" -> 1_000_000_000L
        "T" -> 1_000_000_000_000L
        else -> 1L
    }
    val n = runCatching { Math.multiplyExact(match.groupValues[1].toLong(), unit) }.getOrNull() ?: return null
    return if (match.groupValues[3] == "b") n / 8 else n
}

// 本应用按整 Mbps 存：不是整数的四舍五入，非零的至少 1（hysteria 2 的 0 表示不设带宽，用 BBR）
internal fun clashRateMbps(bytesPerSecond: Long): Int {
    if (bytesPerSecond <= 0) return 0
    val mbps = (bytesPerSecond / 125_000) + if (bytesPerSecond % 125_000 >= 62_500) 1 else 0
    return mbps.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
}

// hysteria and hysteria2 share most keys; the version-specific ones sit in
// the nested when. hysteria 1 defaults a missing bandwidth to 100 Mbps where
// hysteria 2 leaves it at 0.
private fun parseClashHysteria(proxy: Map<String, Any?>, version: Int): HysteriaBean {
    val bean = HysteriaBean()
    bean.protocolVersion = version
    val defaultMbps = if (version == 1) 100 else 0
    var hopPorts = ""
    // 认证与混淆都要等所有键读完再定：mihomo 不看键的先后（NewHysteria / NewHysteria2）
    var auth: String? = null
    var authStr: String? = null
    var obfsType: String? = null
    var obfsPassword: String? = null
    for (opt in proxy.mihomoNormalizedEntries()) {
        if (opt.value == null) continue
        clashKey(opt.key, opt.value) {
            when (val key = opt.key.replace("_", "-")) {
                "name" -> bean.name = opt.value.toString()
                "server" -> bean.serverAddress = opt.value as String
                "port" -> bean.serverPorts = opt.value.toString()
                "ports" -> hopPorts = opt.value.toString()

                "sni" -> bean.sni = opt.value.toString()

                "fingerprint" -> bean.certificateFingerprint =
                    parseCertificateFingerprint(opt.value)

                "skip-cert-verify" -> bean.allowInsecure =
                    opt.value.clashBoolean()

                "up" -> bean.uploadMbps =
                    clashRateBytesPerSecond(opt.value.toString())?.let(::clashRateMbps) ?: defaultMbps

                "down" -> bean.downloadMbps =
                    clashRateBytesPerSecond(opt.value.toString())?.let(::clashRateMbps) ?: defaultMbps

                // clash "ca" is a local file path, only
                // "ca-str" carries an inline PEM
                "ca-str" -> bean.caText = opt.value.toString()

                "hop-interval" -> bean.hopInterval =
                    opt.value.toString().toIntOrNull() ?: bean.hopInterval

                else -> if (version == 1) when (key) {
                    "obfs" -> bean.obfuscation = opt.value.toString()

                    "auth-str" -> authStr = opt.value.toString()
                    "auth" -> auth = opt.value.toString()

                    "protocol" -> {
                        when (opt.value.toString()) {
                            "faketcp" -> bean.protocol =
                                HysteriaBean.PROTOCOL_FAKETCP

                            "wechat-video" -> bean.protocol =
                                HysteriaBean.PROTOCOL_WECHAT_VIDEO
                        }
                    }

                    "recv-window-conn" -> bean.streamReceiveWindow =
                        opt.value.toString().toIntOrNull() ?: 0

                    "recv-window" -> bean.connectionReceiveWindow =
                        opt.value.toString().toIntOrNull() ?: 0

                    "disable-mtu-discovery" -> bean.disableMtuDiscovery =
                        opt.value.clashBoolean() || opt.value.toString() == "1"

                    "alpn" -> {
                        val alpn = (opt.value as? (List<String>))
                        bean.alpn = alpn?.joinToString("\n") ?: "h3"
                    }
                } else when (key) {
                    "obfs" -> obfsType = opt.value.toString()
                    "obfs-password" -> obfsPassword = opt.value.toString()

                    "password" -> bean.authPayload = opt.value.toString()
                }
            }
        }
    }
    if (hopPorts.isNotBlank()) {
        bean.serverPorts = hopPorts
    }
    // hysteria 1：auth 非空时总是用它（按 base64 解码），auth-str 只在 auth 为空时用（mihomo NewHysteria）
    if (!auth.isNullOrEmpty()) {
        bean.authPayloadType = HysteriaBean.TYPE_BASE64
        bean.authPayload = auth
    } else if (authStr != null) {
        bean.authPayloadType = HysteriaBean.TYPE_STRING
        bean.authPayload = authStr
    }
    // hysteria 2：只有 obfs 写了 salamander 才混淆，口令是 obfs-password；只写 obfs-password 不混淆
    // （mihomo NewHysteria2）。obfs 写了别的类型、或写了 salamander 却没有口令的节点已在 clashRejection 里被拒
    if (version == 2 && obfsType == "salamander") bean.obfuscation = obfsPassword.orEmpty()
    return bean
}

private fun parseClashTuic(proxy: Map<String, Any?>): TuicBean {
    val bean = TuicBean()
    var ip = ""
    for (opt in proxy.mihomoNormalizedEntries()) {
        if (opt.value == null) continue
        clashKey(opt.key, opt.value) {
            when (opt.key.replace("_", "-")) {
                "name" -> bean.name = opt.value.toString()
                "server" -> bean.serverAddress = opt.value.toString()
                "ip" -> ip = opt.value.toString()
                "port" -> bean.serverPort = opt.value.toString().toInt()

                // mihomo treats a "token" node as TUIC v4, which the
                // core dropped; importing it would only fail at connect
                // time, so skip it like an unsupported ss plugin
                "token" -> throw ClashNodeRejected(ClashNodeFailure.TUIC_V4, "token")

                "uuid" -> bean.uuid = opt.value.toString()

                "password" -> bean.token = opt.value.toString()

                "skip-cert-verify" -> bean.allowInsecure =
                    opt.value.clashBoolean()

                "disable-sni" -> bean.disableSNI =
                    opt.value.clashBoolean()

                "reduce-rtt" -> bean.reduceRTT =
                    opt.value.clashBoolean()

                "sni" -> bean.sni = opt.value.toString()

                "ca-str" -> bean.caText = opt.value.toString()

                "fingerprint" -> bean.certificateFingerprint =
                    parseCertificateFingerprint(opt.value)

                "fast-open" -> bean.fastConnect =
                    opt.value.clashBoolean()

                "alpn" -> {
                    val alpn = (opt.value as? (List<String>))
                    bean.alpn = alpn?.joinToString("\n")
                }

                "congestion-controller" -> bean.congestionController =
                    opt.value.toString()

                "udp-relay-mode" -> bean.udpRelayMode = opt.value.toString()

                // mihomo milliseconds, sing-box seconds (rounded)
                "heartbeat-interval" -> bean.heartbeatInterval =
                    opt.value.toString().toLongOrNull()
                        ?.let { ((it + 500) / 1000).toInt().coerceAtLeast(0) }
                        ?: bean.heartbeatInterval

            }
        }
    }
    if (ip.isNotBlank()) {
        val domain = bean.serverAddress
        bean.serverAddress = ip
        if (bean.sni.isNullOrBlank() && !domain.isNullOrBlank() && !domain.isIpAddress()) {
            bean.sni = domain
        }
    }
    return bean
}

private fun clashWireGuardReserved(value: Any?): String? {
    if (value == null) return ""
    if (value is List<*>) {
        if (value.isEmpty()) return ""
        if (value.size != 3) return null
        return value.map { it?.toString()?.toIntOrNull()?.takeIf { byte -> byte in 0..255 } ?: return null }
            .joinToString(",")
    }
    if (value !is String) return null
    // 保留旧导入器接受的十进制写法。mihomo 的字符串按标准 Base64 解码，可含 CR / LF。
    if (',' in value || '\n' in value) genReservedList(value)?.let { return it.joinToString(",") }
    val encoded = value.replace("\r", "").replace("\n", "")
    if (encoded.isEmpty()) return ""
    if (encoded.length != 4 || '=' in encoded) return null
    return try {
        Base64.decode(encoded).joinToString(",") { (it.toInt() and 0xff).toString() }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun parseClashWireGuard(proxy: Map<String, Any?>): WireGuardBean {
    // 不做 applyDefaultValues：serverPort 填了默认值后，缺 port 的节点会
    // 瞒过 requireValidEndpoint；归一化统一由调用处尾部完成
    val bean = WireGuardBean()
    for (opt in proxy.mihomoNormalizedEntries()) {
        if (opt.value == null) continue
        clashKey(opt.key, opt.value) {
            when (opt.key.replace("_", "-")) {
                "name" -> bean.name = opt.value.toString()
                "server" -> bean.serverAddress = opt.value.toString()
                "port" -> bean.serverPort = opt.value.toString().toInt()
                "mtu" -> bean.mtu =
                    opt.value.toString().toIntOrNull() ?: bean.mtu

                "persistent-keepalive" -> bean.peerKeepalive =
                    opt.value.toString().toIntOrNull() ?: 0

                // remote-dns-resolve、amnezia-wg-option 不支持，由字段记录报告
            }
        }
    }
    bean.privateKey = proxy.mihomoEntry("private-key")?.value?.toString()
    bean.peerPublicKey = proxy.mihomoEntry("public-key")?.value?.toString()
    bean.peerPreSharedKey = proxy.mihomoEntry("pre-shared-key")?.value?.toString()
    proxy.mihomoEntry("reserved")?.let { entry ->
        bean.reserved = clashWireGuardReserved(entry.value)
            ?: throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(entry.key))
    }
    proxy.mihomoEntry("allowed-ips")?.let { entry ->
        val value = entry.value
        val raw = when (value) {
            null -> ""
            is List<*> -> value.joinToString(",") {
                if (it !is String || it.isBlank()) throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(entry.key))
                it
            }
            else -> value.toString()
        }
        if (!isImportedAllowedIps(raw)) {
            throw ClashNodeRejected(ClashNodeFailure.INVALID_VALUE, listOf(entry.key))
        }
        bean.peerAllowedIps = raw
    }
    // mihomo 的 WireGuardOption.Prefixes 总是先取 ip，再取 ipv6，按键给裸地址补前缀。
    bean.localAddress = listOf("ip", "ipv6").mapNotNull { key ->
        val address = proxy.mihomoEntry(key)?.value?.toString()?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        if ('/' in address) address else address + if (key == "ip") "/32" else "/128"
    }.joinToString("\n")
    return bean
}

private fun StandardV2RayBean.applyClashFixups() {
    // REALITY 缺省使用 chrome。
    if (!realityPubKey.isNullOrBlank() && utlsFingerprint.isNullOrBlank()) {
        utlsFingerprint = "chrome"
    }
}

private fun clashCipher(cipher: String): String {
    return when (cipher) {
        "dummy" -> "none"
        else -> cipher
    }
}

// mihomo 的 fingerprint 是服务端证书的 SHA-256 摘要；别的形状的值进了核心也只会失败，这里丢掉
// （字段记录报告它）
private fun parseCertificateFingerprint(value: Any?): String {
    val text = value?.toString() ?: ""
    if (text.isNotEmpty() && !isCertificateFingerprint(text)) return ""
    return text
}
