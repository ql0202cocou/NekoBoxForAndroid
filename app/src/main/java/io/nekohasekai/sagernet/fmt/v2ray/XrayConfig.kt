package io.nekohasekai.sagernet.fmt.v2ray

import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_XRAY
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_TROJAN
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_VMESS
import io.nekohasekai.sagernet.fmt.CoreDecision
import io.nekohasekai.sagernet.fmt.ExternalCoreSettings
import io.nekohasekai.sagernet.fmt.ExternalHop
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.decideCore
import io.nekohasekai.sagernet.fmt.fieldText
import io.nekohasekai.sagernet.fmt.isCertificateFingerprint
import io.nekohasekai.sagernet.fmt.requireLocalAuth
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.ktx.wrapIPV6Host
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.echAsBase64
import moe.matsuri.nb4a.utils.listByLineOrComma

// 没有路由规则命中的流量走 outbounds 的第一项，所以第一项固定是 blackhole：漏了规则的入站只会丢流量，
// 不会串到某个节点
const val XRAY_BLOCK_TAG = "block"

// 同一份配置里的监听端口与标识各不相同。重复的端口 Xray 不报错，重复的标识要么让它启动失败、要么让流量走错节点，
// 所以在生成时拒绝
private fun requireDistinctHops(hops: List<ExternalHop>) {
    require(hops.isNotEmpty()) { "an external core config needs at least one hop" }
    fun requireUnique(what: String, values: List<Any>) {
        values.groupBy { it }.values.firstOrNull { it.size > 1 }?.let {
            throw IllegalStateException("duplicate $what ${it[0]} in one external core config")
        }
    }
    requireUnique("local port", hops.map { it.localPort })
    requireUnique("inbound tag", hops.map { it.inboundTag })
    requireUnique("outbound tag", hops.map { it.outboundTag })
}

// 一组跳实例的 Xray 配置：每个跳实例一个本机 socks 入站，routing 按入站 tag 把它的
// TCP 与 UDP 都指到它自己的出站。outbounds 与 hops 一一对应，是 buildXrayOutbound 的结果。
// 规则指向不存在的出站、端口重复时 Xray 都不报错，tag 重复则整份配置启动失败：都在这里先保证。
// 每个入站都要求跳实例的本机 socks 凭据（ExternalHop.localAuth），拿不到就报错，不生成不认证的入站
fun buildXrayConfig(hops: List<ExternalHop>, outbounds: List<Map<String, Any?>>, settings: ExternalCoreSettings): String {
    require(hops.size == outbounds.size) { "${hops.size} hops but ${outbounds.size} outbounds" }
    requireDistinctHops(hops)
    val auths = hops.map { it.requireLocalAuth() }
    // 用共用的 gson 直接序列化集合；它不输出值为 null 的键，与 org.json put(键, null) 删键的结果一致
    return gson.toJson(LinkedHashMap<String, Any?>().apply {
        put("log", LinkedHashMap<String, Any?>().apply {
            // 与 ConfigBuilder 的 sing-box 档位一致；Xray 没有 trace，最高到 debug
            put(
                "loglevel", when (settings.logLevel) {
                    2 -> "info"
                    3, 4 -> "debug"
                    else -> "warning"
                }
            )
            // 访问日志（每个连接的 accepted / rejected 行）不受 loglevel 控制：整体关掉，
            // 启动就绪探测因此也不留行
            put("access", "none")
        })
        put("inbounds", hops.mapIndexed { i, hop ->
            LinkedHashMap<String, Any?>().apply {
                put("tag", hop.inboundTag)
                put("listen", LOCALHOST)
                put("port", hop.localPort)
                put("protocol", "socks")
                put("settings", LinkedHashMap<String, Any?>().apply {
                    // auth 必须正好是小写的 "password"：别的值 run -test 照样通过，运行时却不要求认证
                    put("auth", "password")
                    put("accounts", listOf(linkedMapOf("user" to auths[i].username, "pass" to auths[i].password)))
                    put("udp", true)
                })
            }
        })
        put("outbounds", ArrayList<Any?>().apply {
            add(LinkedHashMap<String, Any?>().apply {
                put("tag", XRAY_BLOCK_TAG)
                put("protocol", "blackhole")
            })
            hops.forEachIndexed { i, hop ->
                add(LinkedHashMap<String, Any?>().apply {
                    put("tag", hop.outboundTag)
                    putAll(outbounds[i])
                })
            }
        })
        put("routing", LinkedHashMap<String, Any?>().apply {
            put("domainStrategy", "AsIs")
            put("rules", hops.map { hop ->
                LinkedHashMap<String, Any?>().apply {
                    put("type", "field")
                    put("inboundTag", listOf(hop.inboundTag))
                    put("outboundTag", hop.outboundTag)
                }
            })
        })
    })
}

// Xray 配置里一个跳实例的出站（tag 由 buildXrayConfig 写入）：拨向 dialAddress:dialPort（跳实例的拨号目标），
// 其余与 K0 之前的单节点配置相同，节点本身的校验也在这里报错
fun buildXrayOutbound(
    bean: VMessBean,
    dialAddress: String,
    dialPort: Int,
    settings: ExternalCoreSettings,
): LinkedHashMap<String, Any?> {
    requireXrayCarries(TYPE_VMESS, bean, settings.globalAllowInsecure)
    val user = LinkedHashMap<String, Any?>().apply {
        put("id", bean.uuid)
        if (bean.isVLESS) {
            put("encryption", "none")
            if (bean.encryption.isNotBlank() && bean.encryption != "auto") {
                put("flow", bean.encryption)
            }
        } else {
            put("alterId", bean.alterId)
            put("security", bean.encryption.takeIf { it.isNotBlank() } ?: "auto")
        }
    }

    return LinkedHashMap<String, Any?>().apply {
        put("protocol", if (bean.isVLESS) "vless" else "vmess")
        put("settings", LinkedHashMap<String, Any?>().apply {
            put("vnext", ArrayList<Any?>().apply {
                add(LinkedHashMap<String, Any?>().apply {
                    put("address", dialAddress)
                    put("port", dialPort)
                    put("users", ArrayList<Any?>().apply { add(user) })
                })
            })
        })
        put("streamSettings", buildXrayStreamSettings(bean))
        // packetEncoding = xudp 经 Xray 的 mux 配置表达（xudpConcurrency）；Xray 没有 packetaddr。另外 Xray 的 VMess / VLESS
        // 出站默认就把 53、443 端口以外的 UDP 改走 XUDP，与 packetEncoding 无关。vision 流控不支持 mux，整个不写。
        // 写了 mux 块就写 xudpProxyUDP443 = allow，见 xrayMuxUdp443
        if (!bean.isVisionFlow && (bean.enableMux || bean.packetEncoding == 2)) {
            put("mux", LinkedHashMap<String, Any?>().apply {
                put("enabled", true)
                // 只开 xudp 时写 -1：TCP 不复用，只把 UDP 改走 XUDP（与 sing-box 的 packet_encoding 含义相同）；
                // TCP 走 Mux.Cool 要显式开 enableMux
                put("concurrency", if (bean.enableMux) bean.xrayMuxConcurrency() else -1)
                if (bean.packetEncoding == 2) put("xudpConcurrency", 16)
                xrayMuxUdp443()
            })
        }
    }
}

// Trojan 节点的 Xray 出站（D10），tag 与拨号目标同 VMess / VLESS。settings.servers 只放一项（Xray 只许一个），
// 不写 flow（Xray 对 Trojan 的 flow 一律报已移除）；传输与 TLS / REALITY 与 VMess / VLESS 共用一套生成。
// Xray 对每个 Trojan 出站都打一条弃用警告，run -test 的退出码仍是 0，校验照常通过
fun buildXrayOutbound(
    bean: TrojanBean,
    dialAddress: String,
    dialPort: Int,
    settings: ExternalCoreSettings,
): LinkedHashMap<String, Any?> {
    requireXrayCarries(TYPE_TROJAN, bean, settings.globalAllowInsecure)
    // Xray 自己也拒绝空密码，在这里报出来，调用方能带上节点名
    if (bean.password.isNullOrEmpty()) error("Trojan password is empty")

    return LinkedHashMap<String, Any?>().apply {
        put("protocol", "trojan")
        put("settings", LinkedHashMap<String, Any?>().apply {
            put("servers", ArrayList<Any?>().apply {
                add(LinkedHashMap<String, Any?>().apply {
                    put("address", dialAddress)
                    put("port", dialPort)
                    put("password", bean.password)
                })
            })
        })
        put("streamSettings", buildXrayStreamSettings(bean))
        // 只有 enableMux 打开 Mux.Cool，写法同 VMess / VLESS。Trojan 没有 packet encoding：trojan:// 链接可能带进
        // packetEncoding，这里不读，不因它写 xudpConcurrency；Trojan 也没有 vision 流控
        if (bean.enableMux) {
            put("mux", LinkedHashMap<String, Any?>().apply {
                put("enabled", true)
                put("concurrency", bean.xrayMuxConcurrency())
                xrayMuxUdp443()
            })
        }
    }
}

// 生成器的最后一道防线：判定之外的调用方把 Xray 承载不了的节点交给 Xray 时，生成前报错，不生成 run -test 能过、
// 运行时才失败（或核心直接拒绝）的配置。不另写规则：按手动指定 Xray 跑一遍选核判定（decideCore，与编辑器保存、构建
// 同一套能力表与组合规则），有冲突就拒绝。已知差异不是冲突，不在这里报。报错只用冲突自带的字段键、英文原因与
// 已按 shownConflictValue 处理的取值，不带凭据。全局「允许不安全」由调用方传入（buildXrayOutbound 取 ExternalCoreSettings）
private fun requireXrayCarries(type: Int, bean: StandardV2RayBean, globalAllowInsecure: Boolean) {
    val decision = decideCore(type, CORE_XRAY, bean, globalAllowInsecure)
    if (decision is CoreDecision.Rejected) {
        error("xray-core cannot run this profile: " + decision.conflicts.joinToString("; ") { it.fieldText() })
    }
}

// ws / httpupgrade / xhttp 的 Host 用户没写时的兜底。Xray 依次取 host、TLS 的 serverName、拨号地址
// （v26.11.9 transport/internet/websocket/dialer.go、httpupgrade/dialer.go）：有 TLS / REALITY 时 serverName 已由应用
// 兜底成服务器地址，不用补；没有 TLS 时取拨号地址，经映射就是 127.0.0.1，前面有 CDN、按 Host 分流的反代或服务端设了
// host 校验时请求会被拒，所以补上服务器地址，与直连时 Xray 自己发的相同（IPv6 带方括号，同 Xray 的地址写法）
private fun StandardV2RayBean.xrayHostFallback(): String =
    if (security == "tls") "" else serverAddress?.trim().orEmpty().wrapIPV6Host()

// xhttpSettings 的键集固定为 host（可省）、path、mode、extra（可省），不写别的键：
//  - path：参数残缺的旧节点（path 为空，见 xhttpParametersLost）直接报错，不猜测；
//  - mode：requireXhttpMode 规范成小写，Xray 区分大小写，写 Stream-One 会让整份配置起不来（K2 回环 XT-10）；
//  - host：用户写了就原样用（带端口也行，Xray 原样发出）。没写时按 xrayHostFallback 兜底（K2 回环 XL-08 / XL-09）。
//    IPv6 字面量必须带方括号：裸写 Xray 会报 invalid port、一个请求都发不出去（XL-03），带方括号发出的 Host 与直连 IPv6
//    时 Xray 自己发的一致（XL-05）；
//  - extra：重新跑一遍白名单重建（requireXhttpParams），直接作为 JSON 对象写入。写成字符串 Xray 会报错（XT-02），
//    未知键 Xray 会静默忽略（XT-03），所以一切把关都靠这里的白名单；downloadSettings 会让 Xray 另拨一个目标（XT-15），
//    sockopt / dialerProxy 从不出现。错误信息只带键名，不带值（header 的值可能是凭据）
private fun buildXhttpSettings(bean: StandardV2RayBean): Map<String, Any?> {
    val xhttp = bean.requireXhttpParams()
    return LinkedHashMap<String, Any?>().apply {
        val host = bean.host?.trim().orEmpty().ifEmpty { bean.xrayHostFallback() }
        if (host.isNotEmpty()) put("host", host)
        put("path", bean.path)
        put("mode", xhttp.mode)
        xhttp.extra?.let { put("extra", it) }
    }
}

// 开 mux 时 Mux.Cool 每条连接的子连接上限；没填（≤0）时取 8
private fun StandardV2RayBean.xrayMuxConcurrency(): Int = if (muxConcurrency > 0) muxConcurrency else 8

// 有 mux 块时 UDP/443 怎么走（VMess / VLESS / Trojan 一致）：写 allow，与其它 UDP 一样经 mux（XUDP），与 sing-box 一致。
// Xray 缺省（不写）是 reject：只开 Mux.Cool 时 UDP/443 被丢，拒绝记录只在 info 级，应用缺省的 warning 级下看不到
// （回环实测 v26.3.27 与 v26.9.30 相同；reject / allow / skip 的解析见 Xray infra/conf/xray.go 的 MuxConfig）。
// 要不要挡 QUIC 由路由规则（缺省的「屏蔽 QUIC」）决定，不该由外核替用户决定。维护者 2026-10-06 定（K1b D16）
private fun LinkedHashMap<String, Any?>.xrayMuxUdp443() {
    put("xudpProxyUDP443", "allow")
}

private fun buildXrayStreamSettings(bean: StandardV2RayBean): Map<String, Any?> {
    // 经 mapping 外核只能拨到本地地址，TLS SNI 需要显式兜底；
    // 与 sing-box 对齐：sni 为空时兜底为 serverAddress（IP 也一样）
    val sni = bean.sni.takeIf { it.isNotBlank() }
        ?: bean.serverAddress.takeIf { it.isNotBlank() }
    return LinkedHashMap<String, Any?>().apply {
        // transport；存量节点的未知传输方式明确报错，不退成 TCP。
        // Xray v24.9.30 起把 tcp 改名为 raw，tcp / tcpSettings 仍作别名（infra/conf/transport_internet.go 的
        // TransportProtocol.Build 与 StreamConfig.Build）；编辑器显示为 raw。输出仍写旧名：受信任的外部 xray-plugin
        // 优先于内置核心（Plugins.getPlugin），MatsuriDayo 官方插件最后一版是 Xray v1.7.5，不认识 raw
        when (requireV2RayTransport(bean.type)) {
            "ws" -> {
                put("network", "ws")
                put("wsSettings", LinkedHashMap<String, Any?>().apply {
                    // Xray 只从路径里的「?ed=N」读 early data 上限；maxEarlyData / earlyDataHeaderName 这两个键会被静默忽略
                    val earlyData = bean.resolveWsEarlyData()
                    var path = earlyData.path
                    earlyData.maxEarlyData?.let {
                        path += (if (path.contains("?")) "&" else "?") + "ed=$it"
                    }
                    put("path", path)
                    // Host 写独立的 host 键：写在 headers 里会打一条弃用警告，再被迁到 host（infra/conf/transport_method.go
                    // 的 WebSocketConfig.Build，v26.9.30），两种写法发出的 Host 头相同。没写时的兜底见 xrayHostFallback
                    val host = bean.host.ifBlank { bean.xrayHostFallback() }
                    if (host.isNotBlank()) put("host", host)
                })
            }

            // h2 已被 requireXrayCarries 拦下（XRAY_TRANSPORT_H2），到这里的只有 tcp 的伪 HTTP 头
            "http" -> {
                put("network", "tcp")
                put("tcpSettings", LinkedHashMap<String, Any?>().apply {
                    put("header", LinkedHashMap<String, Any?>().apply {
                        put("type", "http")
                        put("request", LinkedHashMap<String, Any?>().apply {
                            put("path", ArrayList<Any?>().apply {
                                add(bean.path.takeIf { it.isNotBlank() } ?: "/")
                            })
                            if (bean.host.isNotBlank()) {
                                put("headers", LinkedHashMap<String, Any?>().apply {
                                    put("Host", bean.host.listByLineOrComma())
                                })
                            }
                        })
                    })
                })
            }

            "grpc" -> {
                put("network", "grpc")
                put("grpcSettings", LinkedHashMap<String, Any?>().apply {
                    put("serviceName", bean.path)
                })
            }

            "httpupgrade" -> {
                put("network", "httpupgrade")
                // 键名大小写不敏感，只有拼错的键才丢；保持全小写只是与上游文档一致
                put("httpupgradeSettings", LinkedHashMap<String, Any?>().apply {
                    val host = bean.host.ifBlank { bean.xrayHostFallback() }
                    if (host.isNotBlank()) put("host", host)
                    put("path", bean.path.takeIf { it.isNotBlank() } ?: "/")
                })
            }

            "tcp" -> put("network", "tcp")

            // XHTTP（旧名 splithttp）：network 写 xhttp。参数残缺的旧节点、extra 或 mode 不合格的节点在这里报错，
            // 选核阶段与编辑器保存已经挡过一遍，这是最后一道防线（导入的、升级留下的值绕过编辑器也进不来）
            "xhttp" -> {
                put("network", "xhttp")
                put("xhttpSettings", buildXhttpSettings(bean))
            }

            // quic 已被 requireXrayCarries 拦下（XRAY_TRANSPORT_QUIC）
            else -> error("can't reach")
        }

        // security
        val fp = bean.effectiveUtlsFingerprint()
        // Hidden REALITY fields survive disabling TLS in the editor. Honor the
        // security switch, matching buildSingBoxOutboundTLS, before using them.
        if (bean.security == "tls" && bean.realityPubKey.isNotBlank()) {
            requireValidReality(bean.realityPubKey, bean.realityShortId)
            require(isRealityMldsa65Verify(bean.realityMldsa65Verify)) {
                "Invalid REALITY mldsa65Verify: expected 2603 URL-safe Base64 characters (1952 bytes)"
            }
            put("security", "reality")
            put("realitySettings", LinkedHashMap<String, Any?>().apply {
                if (sni != null) put("serverName", sni)
                put("publicKey", bean.realityPubKey)
                if (bean.realityShortId.isNotBlank()) put("shortId", bean.realityShortId)
                // 抗量子的 REALITY 校验，只有 Xray 有；vendored sing-box 的 REALITY 客户端不支持，升级 sing-box 时按 CoreCapabilities 第 22 条复核
                if (bean.realityMldsa65Verify.isNotBlank()) {
                    put("mldsa65Verify", bean.realityMldsa65Verify)
                }
                fp?.let { put("fingerprint", it) }
            })
        } else if (bean.security == "tls") {
            put("security", "tls")
            put("tlsSettings", LinkedHashMap<String, Any?>().apply {
                if (sni != null) put("serverName", sni)
                if (bean.alpn.isNotBlank()) {
                    put("alpn", bean.alpn.listByLineOrComma())
                }
                // 证书固定优先于 allowInsecure。Xray 按十六进制解码
                // pinnedPeerCertSha256，比对在 transport/internet/tls/config.go 的 verifyPeerCert / verifyChain 里
                // （pin.go 只负责求哈希）：命中叶子证书时跳过校验；命中链上 IsCA 的证书时仍按 serverName 与有效期
                // 校验；命中非 CA 的中间证书不算命中
                val certPin = bean.certificateFingerprint.takeIf { it.isNotBlank() }
                if (certPin != null) {
                    require(isCertificateFingerprint(certPin)) {
                        "Invalid certificate fingerprint: expected a SHA-256 digest of 64 hex characters (colons allowed)"
                    }
                    put("pinnedPeerCertSha256", certPin)
                }
                // 从不写 allowInsecure：Xray 已移除这个功能（固定版本的 infra/conf/transport_security.go 无条件拒绝，写 false
                // 不报错），能力表也不让这类节点走 Xray；没有证书指纹而 allowInsecure 生效的节点在 requireXrayCarries 已报错
                // （XRAY_ALLOW_INSECURE），到不了这里
                fp?.let { put("fingerprint", it) }
                if (bean.certificates.isNotBlank()) {
                    put("certificates", ArrayList<Any?>().apply {
                        add(LinkedHashMap<String, Any?>().apply {
                            put("usage", "verify")
                            put("certificate", bean.certificates.lines())
                        })
                    })
                }
                // presence of echConfigList enables ECH; blank means "query DNS", leave that to sing-box
                if (bean.enableECH && bean.echConfig.isNotBlank()) {
                    put("echConfigList", bean.echConfig.echAsBase64())
                }
            })
        }
    }
}
