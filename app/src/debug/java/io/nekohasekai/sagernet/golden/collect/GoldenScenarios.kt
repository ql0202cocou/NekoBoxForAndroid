package io.nekohasekai.sagernet.golden.collect

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.TunImplementation
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_AUTO
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_MIHOMO
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_SING_BOX
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.CORE_XRAY
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.WS_EARLY_DATA_PROTOCOL_HEADER
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.preserveLegacyAnyTLSCertificatePolicy
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.v2ray.MUX_COOL
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean.FLOW_VISION
import java.util.Base64
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean

// 场景表：一个场景一组输入（设置、分组、节点、规则、选中的节点），三种模式各采一次。
// 新增场景只往这里加；场景 id 只用小写字母、数字和连字符，一经入库不要改名（基线按 id 对照）。
// 主节点默认是 id 1，分组默认是 1（普通分组）。
// K1（能力表选核）之后：测「某个核心上的某个特性」或合并配置的场景，凡自动选核会换核的，都手动指定原来的核心，输出
// 与 K1 之前相同；测自动选核本身的场景保留自动。K1 的选核变化另由 k1- 前缀的场景钉住（k1Selection）
fun goldenScenarios(): List<Scenario> = scenarioTable {
    singBoxNodes()
    xrayNodes()
    anyTlsNodes()
    pluginNodes()
    customConfigs()
    chains()
    frontAndLanding()
    selectors()
    routeRules()
    settingsVariants()
    groupNameservers()
    multiExternal()
    k1Selection()
    bug001Precheck()
    bug001Trial()
    k2Xhttp()
    realityPsk()
}

private fun ScenarioTable.realityPsk() {
    for ((index, fingerprint) in listOf("hellochrome_100_psk", "hellochrome_112_psk_shuf", "hellochrome_114_padding_psk_shuf", "hellochrome_115_pq_psk").withIndex()) {
        single("xray-reality-psk-${index + 1}", "REALITY 拒绝会让 Xray 崩溃的 PSK 模板", CORE_XRAY) {
            vless("golden-reality-psk-${index + 1}").reality().apply { utlsFingerprint = fingerprint }
        }
    }
}

private fun ScenarioTable.single(
    id: String,
    description: String,
    core: Int = CORE_AUTO,
    global: Boolean = false,
    bean: () -> AbstractBean,
) = scenario(id, description) {
    node(1, bean(), core = core)
    if (global) settings { copy(globalAllowInsecure = true) }
}

// 一份自洽的完整 sing-box 配置（全配置型自定义节点）
private const val FULL_CONFIG = """{
  "log": {
    "level": "warn"
  },
  "inbounds": [
    {
      "type": "mixed",
      "tag": "mixed-in",
      "listen": "127.0.0.1",
      "listen_port": 2080
    }
  ],
  "outbounds": [
    {
      "type": "vless",
      "tag": "proxy",
      "server": "full-config.example.com",
      "server_port": 443,
      "uuid": "${Fx.UUID_B}",
      "tls": {
        "enabled": true,
        "server_name": "full-config.example.com"
      }
    },
    {
      "type": "direct",
      "tag": "direct"
    }
  ],
  "route": {
    "final": "proxy"
  }
}"""

private const val OUTBOUND_JSON =
    """{"type":"shadowsocks","server":"custom.example.com","server_port":8389,"method":"aes-128-gcm","password":"golden-pass-custom"}"""

private val HY1_AUTH_BASE64 = Base64.getEncoder().encodeToString("golden-hy1-auth-bytes".toByteArray())

private fun ScenarioTable.singBoxNodes() {
    single("sb-socks5", "SOCKS5，带用户名密码，域名服务器") { socks("golden-socks5") }
    single("sb-socks4", "SOCKS4，IPv4 服务器，无认证") {
        socks("golden-socks4", server = "192.0.2.11", protocol = SOCKSBean.PROTOCOL_SOCKS4, username = "", password = "")
    }
    single("sb-socks4a", "SOCKS4a") { socks("golden-socks4a", protocol = SOCKSBean.PROTOCOL_SOCKS4A) }
    single("sb-socks5-uot-ipv6", "SOCKS5 + UDP over TCP，IPv6 服务器") {
        socks("golden-socks5-uot", server = "2001:db8::11", uot = true)
    }
    single("sb-http", "HTTP 代理，带认证") { httpProxy("golden-http") }
    single("sb-https", "HTTPS 代理（SNI、ALPN）") {
        httpProxy("golden-https", port = 8443).tls(sni = "proxy.example.com", alpn = "h2,http/1.1")
    }
    single("sb-ss-aead", "Shadowsocks aes-256-gcm") { shadowsocks("golden-ss-aead") }
    single("sb-ss-2022-uot", "Shadowsocks 2022 + UDP over TCP") {
        shadowsocks("golden-ss-2022", method = "2022-blake3-aes-128-gcm", password = Fx.SS2022_KEY, uot = true)
    }
    single("sb-ss-plugin-obfs", "Shadowsocks + obfs-local 插件参数") {
        shadowsocks("golden-ss-obfs", plugin = "obfs-local;obfs=http;obfs-host=cdn.example.org")
    }
    single("sb-ss-plugin-v2ray", "Shadowsocks + v2ray-plugin 插件参数") {
        shadowsocks("golden-ss-v2ray-plugin", plugin = "v2ray-plugin;mode=websocket;tls;host=ws.example.org;path=/golden")
    }
    single("sb-ss-plugin-none", "Shadowsocks 插件写作 none") { shadowsocks("golden-ss-plugin-none", plugin = "none") }

    // VMess 未设证书指纹时自动选 sing-box
    single("sb-vmess-tcp", "VMess tcp") { vmess("golden-vmess-tcp") }
    single("sb-vmess-tcp-tls", "VMess tcp + TLS") { vmess("golden-vmess-tls").tls(sni = "vmess.example.com") }
    single("sb-vmess-security-aes", "VMess 加密方式 aes-128-gcm") {
        vmess("golden-vmess-aes", security = "aes-128-gcm")
    }
    single("sb-vmess-ws", "VMess ws，路径里带 ?ed=2048") { vmess("golden-vmess-ws").ws(path = "/golden-ws?ed=2048") }
    single("sb-vmess-ws-tls-earlydata", "VMess ws + TLS，显式 early data 与头名") {
        vmess("golden-vmess-ws-ed").ws(maxEarlyData = 2048, headerName = "Sec-WebSocket-Protocol")
            .tls(sni = "cdn.example.org")
    }
    single("sb-vmess-http", "VMess http 传输不带 TLS（tcp 伪 HTTP 头），多个 Host") {
        vmess("golden-vmess-http").transport("http", host = "a.example.org,b.example.org", path = "/golden-http")
    }
    single("sb-vmess-h2", "VMess http 传输带 TLS（h2）") {
        vmess("golden-vmess-h2").transport("http", host = "h2.example.org", path = "/golden-h2").tls(sni = "h2.example.org")
    }
    single("sb-vmess-grpc-tls", "VMess gRPC + TLS") {
        vmess("golden-vmess-grpc").transport("grpc", path = "golden-grpc").tls(sni = "grpc.example.org", alpn = "h2")
    }
    single("sb-vmess-httpupgrade", "VMess httpupgrade") {
        vmess("golden-vmess-hu").transport("httpupgrade", host = "hu.example.org", path = "/golden-hu")
    }
    single("sb-vmess-quic-tls", "VMess quic + TLS") {
        vmess("golden-vmess-quic").transport("quic").tls(sni = "quic.example.org")
    }
    single("sb-vmess-tls-insecure", "VMess TLS allowInsecure") {
        vmess("golden-vmess-insecure").tls(sni = "vmess.example.com", insecure = true)
    }
    single("sb-vmess-tls-utls", "VMess TLS uTLS 指纹") {
        vmess("golden-vmess-utls").tls(sni = "vmess.example.com", utls = "firefox")
    }
    single("sb-vmess-tls-ech-config", "VMess TLS + ECH（内联配置）") {
        vmess("golden-vmess-ech").tls(sni = "vmess.example.com").ech(Fx.ECH_CONFIG)
    }
    single("sb-vmess-tls-ech-auto", "VMess TLS + ECH（不带配置）") {
        vmess("golden-vmess-ech-auto").tls(sni = "vmess.example.com").ech()
    }
    single("sb-vmess-tls-certificates", "VMess TLS 自定义 CA") {
        vmess("golden-vmess-ca").tls(sni = "golden.example.com", certificates = Fx.CERT_PEM)
    }
    single("sb-vmess-reality", "VMess + REALITY 跑在 sing-box 上（默认 uTLS chrome）", core = CORE_SING_BOX) {
        vmess("golden-vmess-reality").reality()
    }
    single("sb-vmess-mux-h2mux", "VMess mux h2mux + padding") {
        vmess("golden-vmess-h2mux").tls(sni = "vmess.example.com").mux(type = 0, padding = true, concurrency = 4)
    }
    single("sb-vmess-mux-smux", "VMess mux smux") { vmess("golden-vmess-smux").mux(type = 1) }
    single("sb-vmess-mux-yamux", "VMess mux yamux") { vmess("golden-vmess-yamux").mux(type = 2, concurrency = 8) }
    single("sb-vmess-packetaddr", "VMess packet encoding packetaddr") {
        vmess("golden-vmess-packetaddr").packetEncoding(1)
    }
    single("sb-vmess-ipv6-server", "VMess IPv6 服务器") { vmess("golden-vmess-v6", server = "2001:db8::20").ws() }
    single("sb-vmess-bracketed-ipv6", "VMess 地址带方括号（初始化时去掉）") {
        vmess("golden-vmess-bracket", server = "[2001:db8::21]")
    }
    single("sb-vmess-unknown-transport", "存量节点的未知传输方式 kcp：应报错（K2 起 xhttp 已是支持的传输，这里换成真正未知的）") {
        vmess("golden-vmess-kcp").transport("kcp", host = "x.example.org", path = "/x")
    }

    single("sb-vless-tcp-tls", "VLESS 手动指定 sing-box，tcp + TLS", core = CORE_SING_BOX) {
        vless("golden-sb-vless-tls").tls(sni = "vless.example.com", alpn = "h2")
    }
    single("sb-vless-reality-vision-xudp", "VLESS REALITY + vision + xudp，手动指定 sing-box", core = CORE_SING_BOX) {
        vless("golden-sb-vless-reality", flow = FLOW_VISION).reality().packetEncoding(2)
    }
    single("sb-vless-vision-mux", "VLESS vision 开 mux：sing-box 上不输出 multiplex", core = CORE_SING_BOX) {
        vless("golden-sb-vless-vision-mux", flow = FLOW_VISION).tls(sni = "vless.example.com").mux(type = 1)
    }
    single("sb-vless-ws-tls", "VLESS ws + TLS，手动指定 sing-box", core = CORE_SING_BOX) {
        vless("golden-sb-vless-ws").ws().tls(sni = "cdn.example.org")
    }
    single("sb-vless-grpc-mux", "VLESS gRPC + TLS + mux，手动指定 sing-box", core = CORE_SING_BOX) {
        vless("golden-sb-vless-grpc").transport("grpc", path = "golden-grpc").tls(sni = "grpc.example.org").mux()
    }
    single("sb-vless-httpupgrade", "VLESS httpupgrade，手动指定 sing-box", core = CORE_SING_BOX) {
        vless("golden-sb-vless-hu").transport("httpupgrade", host = "hu.example.org", path = "/golden-hu")
    }
    single("sb-vless-quic-auto", "VLESS quic：Xray 不支持，自动落到 sing-box") {
        vless("golden-vless-quic").transport("quic").tls(sni = "quic.example.org")
    }
    single("sb-vless-h2-auto", "VLESS h2：Xray 不支持，自动落到 sing-box") {
        vless("golden-vless-h2").transport("http", host = "h2.example.org", path = "/h2").tls(sni = "h2.example.org")
    }
    single("sb-vless-insecure-auto", "VLESS allowInsecure：Xray 不支持，自动落到 sing-box") {
        vless("golden-vless-insecure").tls(sni = "vless.example.com", insecure = true)
    }
    single("sb-vless-reality-mldsa65", "VLESS mldsa65Verify 手动指定 sing-box：应报错", core = CORE_SING_BOX) {
        vless("golden-sb-vless-mldsa", flow = FLOW_VISION).reality(mldsa65Verify = Fx.MLDSA65_VERIFY)
    }

    single("sb-trojan-tcp", "Trojan tcp + TLS") { trojan("golden-trojan").tls(sni = "trojan.example.com") }
    single("sb-trojan-no-tls", "Trojan 关闭 TLS") { trojan("golden-trojan-plain").noTls() }
    single("sb-trojan-ws-tls", "Trojan ws + TLS") { trojan("golden-trojan-ws").ws().tls(sni = "cdn.example.org") }
    single("sb-trojan-grpc-tls", "Trojan gRPC + TLS") {
        trojan("golden-trojan-grpc").transport("grpc", path = "golden-grpc").tls(sni = "grpc.example.org")
    }
    single("sb-trojan-httpupgrade-tls", "Trojan httpupgrade + TLS") {
        trojan("golden-trojan-hu").transport("httpupgrade", host = "hu.example.org", path = "/golden-hu")
            .tls(sni = "hu.example.org")
    }
    single("sb-trojan-h2", "Trojan h2") {
        trojan("golden-trojan-h2").transport("http", host = "h2.example.org", path = "/h2").tls(sni = "h2.example.org")
    }
    single("sb-trojan-quic", "Trojan quic") { trojan("golden-trojan-quic").transport("quic").tls(sni = "quic.example.org") }
    single("sb-trojan-insecure-alpn", "Trojan allowInsecure + ALPN") {
        trojan("golden-trojan-insecure").tls(sni = "trojan.example.com", alpn = "h2\nhttp/1.1", insecure = true)
    }
    single("sb-trojan-utls", "Trojan uTLS") { trojan("golden-trojan-utls").tls(sni = "trojan.example.com", utls = "ios") }
    single("sb-trojan-reality", "Trojan + REALITY（sing-box）", core = CORE_SING_BOX) { trojan("golden-trojan-reality").reality(utls = "edge") }
    single("sb-trojan-mux-smux-padding", "Trojan mux smux + padding") {
        trojan("golden-trojan-mux").tls(sni = "trojan.example.com").mux(type = 1, padding = true, concurrency = 2)
    }
    single("sb-trojan-certpin", "Trojan 证书固定：sing-box 不支持，应报错", core = CORE_SING_BOX) {
        trojan("golden-trojan-pin").tls(sni = "trojan.example.com", pin = Fx.CERT_PIN)
    }
    single("sb-trojan-mldsa65", "Trojan mldsa65Verify 手动指定 sing-box：应报错", core = CORE_SING_BOX) {
        trojan("golden-trojan-mldsa").reality(mldsa65Verify = Fx.MLDSA65_VERIFY)
    }
    single("sb-trojan-reality-bad-key", "REALITY 公钥格式不对：应报错", core = CORE_SING_BOX) {
        trojan("golden-trojan-bad-key").reality(publicKey = "golden-short-key")
    }
    single("sb-trojan-reality-bad-short-id", "REALITY short ID 奇数位：应报错", core = CORE_SING_BOX) {
        trojan("golden-trojan-bad-sid").reality(shortId = "abc")
    }

    single("sb-wireguard", "WireGuard：双栈本地地址、reserved、keepalive、allowed IPs、PSK") {
        wireguard(
            "golden-wg", reserved = "1,2,3", keepalive = 25, allowedIps = "0.0.0.0/0\n::/0",
            preSharedKey = Fx.WG_PRESHARED_KEY,
        )
    }
    single("sb-wireguard-defaults", "WireGuard：allowed IPs 留空、无 reserved") {
        wireguard("golden-wg-defaults", server = "198.51.100.30", localAddress = "10.66.0.3/32")
    }
    single("sb-wireguard-reserved-brackets", "WireGuard reserved 写成 [a, b, c]") {
        wireguard("golden-wg-reserved", reserved = "[0, 128, 255]", allowedIps = "10.0.0.0/8,fd00::/8")
    }
    single("sb-wireguard-bad-allowed-ips", "WireGuard allowed IPs 不是 CIDR：应报错") {
        wireguard("golden-wg-bad-ips", allowedIps = "0.0.0.0")
    }
    single("sb-wireguard-bad-reserved", "WireGuard reserved 不是三个字节：应报错") {
        wireguard("golden-wg-bad-reserved", reserved = "1,2")
    }

    single("sb-ssh-password", "SSH 密码认证") { ssh("golden-ssh-password") }
    single("sb-ssh-private-key", "SSH 私钥认证 + host key") {
        ssh(
            "golden-ssh-key", server = "203.0.113.25", authType = SSHBean.AUTH_TYPE_PRIVATE_KEY,
            privateKey = Fx.SSH_PRIVATE_KEY, passphrase = "golden-passphrase", hostKey = Fx.SSH_HOST_KEY,
        )
    }

    single("sb-tuic-v5", "TUIC v5：ALPN、quic 中继、0-RTT、心跳、自定义 CA") {
        tuic(
            "golden-tuic", sni = "tuic.example.com", alpn = "h3", udpRelayMode = "quic", congestion = "bbr",
            zeroRtt = true, heartbeat = 10, ca = Fx.CERT_PEM,
        )
    }
    single("sb-tuic-v5-disable-sni-insecure", "TUIC v5：IP 服务器、禁用 SNI、allowInsecure") {
        tuic("golden-tuic-ip", server = "203.0.113.40", disableSni = true, insecure = true)
    }
    single("sb-tuic-v4", "TUIC v4：已不支持，应报错") { tuic("golden-tuic-v4", version = 4) }
    single("sb-tuic-certpin", "TUIC 证书固定：应报错") { tuic("golden-tuic-pin", pin = Fx.CERT_PIN) }

    single("sb-hy2", "Hysteria 2：obfs、SNI、allowInsecure") {
        hysteria2("golden-hy2", sni = "hy2.example.com", obfs = "golden-obfs", insecure = true)
    }
    single("sb-hy2-hopping", "Hysteria 2 端口跳跃与带宽") {
        hysteria2("golden-hy2-hop", ports = "20000-20100,21000", hopInterval = 30, up = 100, down = 500)
    }
    single("sb-hy2-ca", "Hysteria 2 自定义 CA") { hysteria2("golden-hy2-ca", sni = "golden.example.com", ca = Fx.CERT_PEM) }
    single("sb-hy2-certpin", "Hysteria 2 证书固定：应报错") {
        hysteria2("golden-hy2-pin").apply { certificateFingerprint = Fx.CERT_PIN }
    }
    single("sb-hy1-udp", "Hysteria 1（UDP，sing-box）：obfs、接收窗口、关闭 MTU 探测") {
        hysteria1(
            "golden-hy1-udp", obfs = "golden-obfs", streamWindow = 131072, connectionWindow = 262144,
            disableMtuDiscovery = true, sni = "hy1.example.com",
        )
    }
    single("sb-hy1-udp-base64-hopping", "Hysteria 1（UDP）：base64 认证、端口跳跃") {
        hysteria1(
            "golden-hy1-b64", authType = HysteriaBean.TYPE_BASE64, auth = HY1_AUTH_BASE64,
            ports = "20000-20010", hopInterval = 15,
        )
    }

    single("sb-anytls", "AnyTLS 手动指定 sing-box：SNI、ALPN、uTLS、ECH", core = CORE_SING_BOX) {
        anytls("golden-sb-anytls", sni = "anytls.example.com", alpn = "h2,http/1.1", utls = "chrome", echConfig = Fx.ANYTLS_ECH_CONFIG)
    }
    single("sb-anytls-certificates", "AnyTLS 手动指定 sing-box：自定义信任池，保留旧证书策略", core = CORE_SING_BOX) {
        anytls("golden-sb-anytls-ca", certificates = Fx.CERT_PEM).apply { certificatePolicy = AnyTLSBean.CERTIFICATE_POLICY_TRUST }
    }
    single("sb-anytls-certpin", "AnyTLS 手动指定 sing-box：整证书指纹固定", core = CORE_SING_BOX) {
        anytls("golden-sb-anytls-pin", pin = Fx.CERT_PIN)
    }
    single("sb-anytls-native-overrides", "旧 AnyTLS 自动选核：原生会话参数、TLS 分片和最低版本") {
        anytls("golden-sb-anytls-native", certificates = Fx.CERT_PEM).apply {
            certificatePolicy = AnyTLSBean.CERTIFICATE_POLICY_TRUST
            customOutboundJson = """{"idle_session_timeout":"90s","min_idle_session":2,"tls":{"fragment":true,"min_version":"1.3"}}"""
        }
    }

    single("sb-shadowtls-v3", "ShadowTLS v3：ALPN、uTLS") { shadowtls("golden-shadowtls", alpn = "h2", utls = "chrome") }
    single("sb-shadowtls-v2", "ShadowTLS v2") { shadowtls("golden-shadowtls-v2", version = 2) }
}

private fun ScenarioTable.xrayNodes() {
    // VLESS + REALITY 自动选核走 Xray；不带 REALITY 的 VLESS 自动选核走 sing-box（K1），这里手动指定 Xray
    single("xray-vless-reality-vision", "VLESS REALITY + vision") {
        vless("golden-xray-reality", flow = FLOW_VISION).reality()
    }
    single("xray-vless-reality-mldsa65", "VLESS REALITY + mldsa65Verify + uTLS") {
        vless("golden-xray-mldsa", flow = FLOW_VISION).reality(mldsa65Verify = Fx.MLDSA65_VERIFY, utls = "firefox")
    }
    single("xray-vless-reality-bad-mldsa65", "mldsa65Verify 长度不对：应报错") {
        vless("golden-xray-bad-mldsa").reality(mldsa65Verify = "golden-too-short")
    }
    single("xray-vless-tls-tcp", "VLESS tcp + TLS + ALPN", core = CORE_XRAY) {
        vless("golden-xray-tls").tls(sni = "vless.example.com", alpn = "h2,http/1.1")
    }
    single("xray-vless-tls-no-sni-ip", "VLESS TLS 不填 SNI、IP 服务器：SNI 兜底为服务器地址", core = CORE_XRAY) {
        vless("golden-xray-ip", server = "192.0.2.50").tls()
    }
    single("xray-vless-ws-tls-earlydata", "VLESS ws（?ed=2048）+ TLS", core = CORE_XRAY) {
        vless("golden-xray-ws").ws(path = "/golden-ws?ed=2048").tls(sni = "cdn.example.org")
    }
    // 不填头名时 sing-box 把 early data 拼在路径里、Xray 放进 Sec-WebSocket-Protocol 头，含义不同（K1 能力表拒绝）：
    // 显式写上 Xray 用的头名，Xray 的输出不变
    single("xray-vless-ws-maxearlydata", "VLESS ws 显式 early data（Sec-WebSocket-Protocol 头），路径已有查询参数", core = CORE_XRAY) {
        vless("golden-xray-ws-ed").ws(path = "/golden-ws?x=1", maxEarlyData = 1024, headerName = WS_EARLY_DATA_PROTOCOL_HEADER)
            .tls(sni = "cdn.example.org")
    }
    single("xray-vless-grpc-tls", "VLESS gRPC + TLS + uTLS", core = CORE_XRAY) {
        vless("golden-xray-grpc").transport("grpc", path = "golden-grpc").tls(sni = "grpc.example.org", utls = "safari")
    }
    single("xray-vless-httpupgrade", "VLESS httpupgrade（路径留空）", core = CORE_XRAY) {
        vless("golden-xray-hu").transport("httpupgrade", host = "hu.example.org")
    }
    single("xray-vless-http-tcp-header", "VLESS http 传输不带 TLS（tcp 伪 HTTP 头），多个 Host", core = CORE_XRAY) {
        vless("golden-xray-http").transport("http", host = "a.example.org\nb.example.org")
    }
    single("xray-vless-mux", "VLESS Mux.Cool（并发 0 → 8）", core = CORE_XRAY) {
        vless("golden-xray-mux").tls(sni = "vless.example.com").mux(type = MUX_COOL, concurrency = 0)
    }
    single("xray-vless-xudp", "VLESS packet encoding xudp", core = CORE_XRAY) {
        vless("golden-xray-xudp").tls(sni = "vless.example.com").packetEncoding(2)
    }
    single("xray-vless-mux-xudp", "VLESS Mux.Cool + xudp", core = CORE_XRAY) {
        vless("golden-xray-mux-xudp").tls(sni = "vless.example.com").mux(type = MUX_COOL, concurrency = 4).packetEncoding(2)
    }
    single("xray-vless-vision-mux", "VLESS vision 开 mux：Xray 上不输出 mux", core = CORE_XRAY) {
        vless("golden-xray-vision-mux", flow = FLOW_VISION).tls(sni = "vless.example.com").mux()
    }
    single("xray-vless-packetaddr", "VLESS packetaddr 手动指定 Xray：Xray 没有 packetaddr，应报错", core = CORE_XRAY) {
        vless("golden-xray-packetaddr").tls(sni = "vless.example.com").packetEncoding(1)
    }
    single("xray-vless-ech", "VLESS TLS + ECH（内联配置）", core = CORE_XRAY) {
        vless("golden-xray-ech").tls(sni = "vless.example.com").ech(Fx.ECH_CONFIG)
    }
    single("xray-vless-ech-auto", "VLESS TLS + ECH 不带配置，手动指定 Xray：Xray 不能自动查询，应报错", core = CORE_XRAY) {
        vless("golden-xray-ech-auto").tls(sni = "vless.example.com").ech()
    }
    single("xray-vless-certificates", "VLESS TLS 自定义证书", core = CORE_XRAY) {
        vless("golden-xray-ca").tls(sni = "golden.example.com", certificates = Fx.CERT_PEM)
    }
    single("xray-vless-ipv6-server", "VLESS REALITY，IPv6 服务器") {
        vless("golden-xray-v6", server = "2001:db8::50").reality()
    }
    single("xray-vless-unknown-transport", "VLESS 未知传输方式 kcp：应报错（K2 起 xhttp / splithttp 已是支持的传输，这里换成真正未知的）") {
        vless("golden-xray-kcp").transport("kcp", path = "/s").tls(sni = "vless.example.com")
    }

    // VMess 手动指定 Xray
    single("xray-vmess-tcp", "VMess 手动指定 Xray，tcp", core = CORE_XRAY) { vmess("golden-xray-vmess") }
    single("xray-vmess-ws", "VMess 手动指定 Xray，ws", core = CORE_XRAY) {
        vmess("golden-xray-vmess-ws").ws(host = "", path = "")
    }
    single("xray-vmess-grpc-tls", "VMess 手动指定 Xray，gRPC + TLS", core = CORE_XRAY) {
        vmess("golden-xray-vmess-grpc").transport("grpc", path = "golden-grpc").tls(sni = "grpc.example.org")
    }
    single("xray-vmess-httpupgrade-tls", "VMess 手动指定 Xray，httpupgrade + TLS", core = CORE_XRAY) {
        vmess("golden-xray-vmess-hu").transport("httpupgrade", host = "hu.example.org", path = "/golden-hu")
            .tls(sni = "hu.example.org")
    }
    single("xray-vmess-http-tcp-header", "VMess 手动指定 Xray，tcp 伪 HTTP 头", core = CORE_XRAY) {
        vmess("golden-xray-vmess-http").transport("http", host = "a.example.org", path = "/golden-http")
    }
    single("xray-vmess-security-mux", "VMess 手动指定 Xray，加密方式 + Mux.Cool", core = CORE_XRAY) {
        vmess("golden-xray-vmess-mux", security = "chacha20-poly1305").mux(type = MUX_COOL, concurrency = 3)
    }
    single("xray-vmess-quic", "VMess 手动指定 Xray 却用 quic：应报错", core = CORE_XRAY) {
        vmess("golden-xray-vmess-quic").transport("quic").tls(sni = "quic.example.org")
    }
    single("xray-vmess-h2", "VMess 手动指定 Xray 却用 h2：应报错", core = CORE_XRAY) {
        vmess("golden-xray-vmess-h2").transport("http", path = "/h2").tls(sni = "h2.example.org")
    }
    single("xray-vmess-insecure", "VMess 手动指定 Xray 却开 allowInsecure：应报错", core = CORE_XRAY) {
        vmess("golden-xray-vmess-insecure").tls(sni = "vmess.example.com", insecure = true)
    }
    single("xray-vmess-certpin", "VMess 设证书指纹，自动选 Xray") {
        vmess("golden-xray-vmess-pin").tls(sni = "vmess.example.com", pin = Fx.CERT_PIN)
    }
    single("xray-vmess-certpin-insecure", "证书指纹优先于 allowInsecure") {
        vmess("golden-xray-vmess-pin-insecure").tls(sni = "vmess.example.com", insecure = true, pin = Fx.CERT_PIN)
    }
    single("xray-vmess-certpin-invalid", "证书指纹格式不对：应报错") {
        vmess("golden-xray-vmess-bad-pin").tls(sni = "vmess.example.com", pin = Fx.CERT_PIN_INVALID)
    }
    single("xray-vmess-certpin-quic", "证书指纹 + quic：落到 sing-box 后无法固定，应报错") {
        vmess("golden-vmess-pin-quic").transport("quic").tls(sni = "quic.example.org", pin = Fx.CERT_PIN)
    }
}

// AnyTLS 节点固定走 sing-box 内部兼容实现；旧场景 ID 与节点名里的 mihomo 仅为保持基线兼容。
private fun ScenarioTable.anyTlsNodes() {
    single("mihomo-anytls", "AnyTLS：SNI 留空，兜底为服务器域名") { anytls("golden-anytls") }
    single("mihomo-anytls-local-override", "旧 mihomo AnyTLS 恢复自动：旧本地 SOCKS 覆写应明确报错") {
        anytls("golden-local-override").apply {
            certificatePolicy = AnyTLSBean.CERTIFICATE_POLICY_LEGACY
            customOutboundJson = """{"network":"tcp"}"""
            preserveLegacyAnyTLSCertificatePolicy(this, CORE_MIHOMO)
        }
    }
    single("mihomo-anytls-full", "AnyTLS：SNI、多行 ALPN、uTLS") {
        anytls("golden-anytls-full", sni = "anytls.example.com", alpn = "h2\nhttp/1.1", utls = "chrome")
    }
    single("mihomo-anytls-certpin", "AnyTLS 证书指纹（带冒号、大写）") {
        anytls("golden-anytls-pin", sni = "anytls.example.com", pin = Fx.CERT_PIN)
    }
    single("mihomo-anytls-certificates", "AnyTLS 自定义 CA") {
        anytls("golden-anytls-ca", sni = "golden.example.com", certificates = Fx.CERT_PEM)
    }
    single("mihomo-anytls-certpin-over-insecure", "证书指纹优先于 allowInsecure") {
        anytls("golden-anytls-pin-insecure", pin = Fx.CERT_PIN, insecure = true)
    }
    single("mihomo-anytls-insecure", "AnyTLS allowInsecure") { anytls("golden-anytls-insecure", insecure = true) }
    single("mihomo-anytls-ech-config", "AnyTLS ECH 内联配置") { anytls("golden-anytls-ech", echConfig = Fx.ECH_CONFIG) }
    single("mihomo-anytls-ech-enable", "AnyTLS 只开 ECH") { anytls("golden-anytls-ech-on", enableEch = true) }
    single("mihomo-anytls-ip-server", "AnyTLS IPv4 服务器") { anytls("golden-anytls-ip", server = "203.0.113.60") }
    single("mihomo-anytls-ipv6-server", "AnyTLS IPv6 服务器") { anytls("golden-anytls-v6", server = "2001:db8::60") }
    single("mihomo-anytls-bad-certificate", "AnyTLS 证书解析失败：应报错") {
        anytls("golden-anytls-bad-ca", certificates = "-----BEGIN CERTIFICATE-----\ngolden-not-a-cert\n-----END CERTIFICATE-----")
    }
    single("mihomo-anytls-certpin-invalid", "AnyTLS 证书指纹格式不对：应报错") {
        anytls("golden-anytls-bad-pin", pin = Fx.CERT_PIN_INVALID)
    }
    scenario("mihomo-anytls-group-missing", "AnyTLS 所在分组不存在") {
        node(1, anytls("golden-anytls-orphan"), group = 9)
        missingGroups += 9L
    }
}

private fun ScenarioTable.pluginNodes() {
    single("ext-trojango", "Trojan-Go original + SNI") { trojanGo("golden-trojan-go", sni = "trojan-go.example.com") }
    single("ext-trojango-no-sni", "Trojan-Go 不填 SNI：经映射时兜底为服务器域名") { trojanGo("golden-trojan-go-nosni") }
    single("ext-trojango-ws-ss-insecure", "Trojan-Go ws + Shadowsocks 加密 + allowInsecure") {
        trojanGo(
            "golden-trojan-go-ws", type = "ws", host = "cdn.example.org", path = "/golden-tg",
            encryption = "ss;aes-128-gcm:golden-pass-tg-ss", insecure = true,
        )
    }
    single("ext-trojango-ip-server", "Trojan-Go IPv4 服务器") { trojanGo("golden-trojan-go-ip", server = "198.51.100.70") }
    single("ext-naive-https", "Naive https：SNI、额外请求头、insecure-concurrency、证书") {
        naive(
            "golden-naive", sni = "naive-sni.example.com", extraHeaders = "X-Golden: a\nX-Fixture: b",
            insecureConcurrency = 2, certificates = Fx.CERT_PEM,
        )
    }
    single("ext-naive-quic-uot", "Naive quic + UDP over TCP") { naive("golden-naive-quic", proto = "quic", uot = true) }
    single("ext-naive-ip-server", "Naive IPv4 服务器、无 SNI") { naive("golden-naive-ip", server = "198.51.100.71") }
    single("ext-naive-ipv6-server", "Naive IPv6 服务器") { naive("golden-naive-v6", server = "2001:db8::71") }
    single("ext-mieru-tcp", "Mieru TCP") { mieru("golden-mieru") }
    single("ext-mieru-udp", "Mieru UDP + MTU") { mieru("golden-mieru-udp", protocol = "UDP", mtu = 1350) }
    single("ext-hy1-faketcp", "Hysteria 1 faketcp（不能映射）+ base64 认证") {
        hysteria1(
            "golden-hy1-faketcp", protocol = HysteriaBean.PROTOCOL_FAKETCP,
            authType = HysteriaBean.TYPE_BASE64, auth = HY1_AUTH_BASE64,
        )
    }
    single("ext-hy1-wechat-ca-hopping", "Hysteria 1 wechat-video：CA 临时文件、多端口、接收窗口、obfs") {
        hysteria1(
            "golden-hy1-wechat", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO, ports = "20000-20010",
            ca = Fx.CERT_PEM, streamWindow = 131072, connectionWindow = 262144, hopInterval = 20,
            insecure = true, obfs = "golden-obfs", alpn = "h3,hysteria",
        )
    }
    single("ext-hy1-bad-window", "Hysteria 1 插件接收窗口过小：应报错") {
        hysteria1("golden-hy1-bad-window", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO, streamWindow = 1000)
    }
    single("ext-hy1-bad-hop-interval", "Hysteria 1 插件跳跃间隔过短：应报错") {
        hysteria1("golden-hy1-bad-hop", protocol = HysteriaBean.PROTOCOL_FAKETCP, hopInterval = 5)
    }
    single("ext-hy1-certpin", "Hysteria 1 插件证书固定：应报错") {
        hysteria1("golden-hy1-pin", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO, pin = Fx.CERT_PIN)
    }
}

private fun ScenarioTable.customConfigs() {
    single("custom-full-config", "全配置型自定义节点：整份配置原样运行") {
        customBean("golden-full-config", 0, FULL_CONFIG)
    }
    single("custom-outbound-json", "自定义出站 JSON 节点") { customBean("golden-custom-outbound", 1, OUTBOUND_JSON) }
    single("custom-outbound-json-invalid", "自定义出站 JSON 解析失败：应报错") {
        customBean("golden-custom-broken", 1, "{golden-broken")
    }
    single("custom-outbound-json-array", "自定义出站 JSON 不是对象：应报错") {
        customBean("golden-custom-array", 1, "[1, 2]")
    }
    single("custom-node-outbound-json", "节点自带的自定义出站 JSON") {
        vmess("golden-vmess-custom-outbound").ws().customOutbound("""{"connect_timeout":"5s","tcp_fast_open":true}""")
    }
    single("custom-node-outbound-json-invalid", "节点自带的自定义出站 JSON 解析失败：应报错") {
        vmess("golden-vmess-custom-outbound-broken").customOutbound("{golden-broken")
    }
    single("custom-node-config-json", "节点自带的整份自定义配置（合并进最终配置）") {
        vmess("golden-vmess-custom-config")
            .customConfig("""{"log":{"timestamp":true},"route":{"final":"direct"}}""")
    }
    single("custom-node-config-json-not-object", "节点自带的自定义配置不是对象：应报错") {
        vmess("golden-vmess-custom-config-array").customConfig("[1]")
    }
    single("custom-xray-node-outbound-json", "外核节点的自定义出站 JSON 合并到本机 socks 出站") {
        vless("golden-xray-custom-outbound").reality().customOutbound("""{"udp_fragment":true}""")
    }
    scenario("custom-global-config", "全局自定义配置：只在运行模式合并") {
        node(1, vmess("golden-vmess-global-config").ws())
        settings {
            copy(globalCustomConfig = """{"experimental":{"cache_file":{"enabled":true}},"log":{"timestamp":true}}""")
        }
    }
    scenario("custom-full-config-in-chain", "全配置型节点作链成员：应报错") {
        node(2, customBean("golden-full-config-member", 0, FULL_CONFIG))
        node(3, vmess("golden-chain-exit"))
        chain(1, 2, 3)
    }
    scenario("custom-outbound-json-in-chain", "自定义出站 JSON 节点作链成员") {
        node(2, customBean("golden-custom-outbound-member", 1, OUTBOUND_JSON))
        node(3, vmess("golden-chain-entry").ws())
        chain(1, 3, 2)
    }
}

private fun ScenarioTable.chains() {
    scenario("chain-2-internal", "两跳全内核") {
        node(2, vmess("golden-chain-vmess").ws().tls(sni = "cdn.example.org"))
        node(3, trojan("golden-chain-trojan").tls(sni = "trojan.example.com"))
        chain(1, 2, 3)
    }
    for (withExternal in listOf(false, true)) {
        val id = if (withExternal) "chain-internal-mux-xray-internal-mux" else "chain-2-internal-mux"
        val description = if (withExternal) "两个内部 mux 跳之间夹 Xray，只有出口保留 mux" else "两个内部 mux 跳，只有出口保留 mux"
        scenario(id, description) {
            // 两端用不同参数，防止仅检查 mux 数量时漏掉分配给错误节点的回归。
            node(2, vmess("golden-chain-mux-entry").mux(type = 1, concurrency = 2), core = CORE_SING_BOX)
            node(
                3,
                trojan("golden-chain-mux-exit").tls(sni = "trojan.example.com")
                    .mux(type = 0, padding = true, concurrency = 4),
                core = CORE_SING_BOX,
            )
            if (withExternal) {
                node(4, vless("golden-chain-mux-middle").ws().tls(sni = "cdn.example.org"), core = CORE_XRAY)
                chain(1, 2, 4, 3)
            } else {
                chain(1, 2, 3)
            }
        }
    }
    // 三跳混合：2 Shadowsocks、3 Xray、4 AnyTLS，按不同顺序组链
    for ((suffix, order) in listOf(
        "sb-xray-mihomo" to longArrayOf(2, 3, 4),
        "xray-sb-mihomo" to longArrayOf(3, 2, 4),
        "mihomo-xray-sb" to longArrayOf(4, 3, 2),
        "xray-mihomo-sb" to longArrayOf(3, 4, 2),
        "mihomo-sb-xray" to longArrayOf(4, 2, 3),
    )) scenario("chain-3-$suffix", "三跳混合链，顺序 $suffix") {
        node(2, shadowsocks("golden-chain-ss"))
        node(3, vless("golden-chain-xray").reality())
        node(4, anytls("golden-chain-anytls"))
        chain(1, *order)
    }
    scenario("chain-2-xray-xray", "两跳都走 Xray") {
        node(2, vless("golden-chain-xray-a").reality())
        node(3, vmess("golden-chain-xray-b").ws(), core = CORE_XRAY)
        chain(1, 2, 3)
    }
    scenario("chain-all-external", "混合链：Trojan-Go、Naive、Mieru、Hysteria 1、Xray、AnyTLS") {
        allExternalChain()
    }
    scenario("chain-nested", "链里嵌套链") {
        node(2, shadowsocks("golden-nested-ss"))
        node(3, vless("golden-nested-xray").reality())
        node(4, anytls("golden-nested-anytls"))
        chain(5, 3, 4, name = "golden-inner-chain")
        chain(1, 2, 5)
    }
    scenario("chain-nested-twice", "同一子链出现两次") {
        node(2, shadowsocks("golden-twice-ss"))
        node(3, trojan("golden-twice-trojan").tls(sni = "trojan.example.com"))
        chain(5, 2, 3, name = "golden-inner-twice")
        node(4, vmess("golden-twice-vmess"))
        chain(1, 5, 4, 5)
    }
    scenario("chain-shared-node", "同一个 Xray 节点被两条链共享（主链与路由目标链）") {
        node(2, vmess("golden-shared-exit-a"))
        node(3, vless("golden-shared-xray").reality())
        node(4, anytls("golden-shared-exit-b"))
        chain(1, 3, 2)
        chain(5, 3, 4, name = "golden-shared-chain-b")
        rule(1, outbound = 5) { domains = "domain:shared.example.org" }
    }
    scenario("chain-same-external-twice", "同一外核节点在一条链里出现两次：应报错") {
        node(2, vmess("golden-dup-exit"))
        node(3, vless("golden-dup-xray").reality())
        chain(1, 3, 2, 3)
    }
    scenario("chain-same-internal-twice", "同一内核节点在一条链里出现两次（tag 加序号）") {
        node(2, shadowsocks("golden-dup-ss"))
        node(3, trojan("golden-dup-trojan").tls(sni = "trojan.example.com"))
        chain(1, 2, 3, 2)
    }
    scenario("chain-empty", "空链：应报错") { chain(1) }
    scenario("chain-missing-member", "成员缺失：跳过缺失的成员") {
        node(2, shadowsocks("golden-missing-ss"))
        node(3, vmess("golden-missing-vmess"))
        chain(1, 2, 99, 3)
    }
    scenario("chain-all-missing", "成员全部缺失：应报错") { chain(1, 98, 99) }
    scenario("chain-loop", "循环引用：应报错") {
        node(2, shadowsocks("golden-loop-ss"))
        chain(1, 2, 3)
        chain(3, 1, name = "golden-loop-inner")
    }
    scenario("chain-self-loop", "链引用自己：应报错") { chain(1, 1) }
    scenario("chain-single-member", "只有一个成员的链") {
        node(2, vmess("golden-single-member").ws())
        chain(1, 2)
    }
    scenario("chain-hy1-faketcp-middle", "faketcp 在链中间：不能映射、接不到前一跳后面，整条链应报错") {
        node(2, shadowsocks("golden-ft-ss"))
        node(3, hysteria1("golden-ft-hy1", protocol = HysteriaBean.PROTOCOL_FAKETCP))
        node(4, vmess("golden-ft-vmess"))
        chain(1, 2, 3, 4)
    }
    scenario("chain-hy1-faketcp-first", "faketcp 是最先拨号的一跳") {
        node(2, vmess("golden-ft-first-exit"))
        node(3, hysteria1("golden-ft-first", protocol = HysteriaBean.PROTOCOL_FAKETCP))
        chain(1, 3, 2)
    }
    scenario("chain-hy1-wechat-first", "Hysteria 1 插件节点是最先拨号的一跳：免映射") {
        node(2, vmess("golden-hy1-first-exit"))
        node(3, hysteria1("golden-hy1-first", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO, ca = Fx.CERT_PEM))
        chain(1, 3, 2)
    }
    scenario("chain-hy1-wechat-exit", "Hysteria 1 插件节点是出口：经映射") {
        node(2, shadowsocks("golden-hy1-exit-entry"))
        node(3, hysteria1("golden-hy1-exit", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO))
        chain(1, 2, 3)
    }
    scenario("chain-cross-group-member", "链成员在别的分组") {
        group(1)
        group(2)
        node(2, vmess("golden-cross-other-group"), group = 2)
        node(3, trojan("golden-cross-same-group").tls(sni = "trojan.example.com"))
        chain(1, 2, 3)
    }
}

// 混合链：2 Trojan-Go → 3 Naive → 4 Mieru → 5 Hysteria 1 → 6 Xray → 7 AnyTLS（出口）
private fun ScenarioBuilder.allExternalChain() {
    node(2, trojanGo("golden-ext-trojan-go", sni = "trojan-go.example.com"))
    node(3, naive("golden-ext-naive", sni = "naive-sni.example.com"))
    node(4, mieru("golden-ext-mieru"))
    node(5, hysteria1("golden-ext-hy1", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO, ca = Fx.CERT_PEM))
    node(6, vless("golden-ext-xray").reality())
    node(7, anytls("golden-ext-anytls"))
    chain(1, 2, 3, 4, 5, 6, 7, name = "golden-all-external")
}

private fun ScenarioTable.frontAndLanding() {
    scenario("group-front", "分组前置代理") {
        group(1, front = 10)
        group(2)
        node(1, vmess("golden-front-main").ws())
        node(10, shadowsocks("golden-front"), group = 2)
    }
    scenario("group-landing", "分组落地代理") {
        group(1, landing = 11)
        group(2)
        node(1, vmess("golden-landing-main").ws())
        node(11, trojan("golden-landing").tls(sni = "trojan.example.com"), group = 2)
    }
    scenario("group-front-landing", "前置与落地同时存在") {
        group(1, front = 10, landing = 11)
        group(2)
        node(1, vmess("golden-fl-main").ws())
        node(10, shadowsocks("golden-fl-front"), group = 2)
        node(11, trojan("golden-fl-landing").tls(sni = "trojan.example.com"), group = 2)
    }
    scenario("group-front-chain", "前置本身是链") {
        group(1, front = 12)
        group(2)
        node(1, vmess("golden-fc-main").ws())
        node(13, shadowsocks("golden-fc-a"), group = 2)
        node(14, socks("golden-fc-b"), group = 2)
        chain(12, 13, 14, group = 2, name = "golden-front-chain")
    }
    scenario("group-front-xray", "前置是 Xray 节点") {
        group(1, front = 10)
        group(2)
        node(1, vmess("golden-fx-main").ws())
        node(10, vless("golden-fx-front").reality(), group = 2)
    }
    scenario("group-landing-mihomo", "主节点走 Xray，落地是 AnyTLS 节点") {
        group(1, landing = 11)
        group(2)
        node(1, vless("golden-lm-main").reality())
        node(11, anytls("golden-lm-landing"), group = 2)
    }
    scenario("group-front-anytls-main", "AnyTLS 走 sing-box 且分组有前置") {
        group(1, front = 10)
        group(2)
        node(1, anytls("golden-fa-main"))
        node(10, shadowsocks("golden-fa-front"), group = 2)
    }
    scenario("group-front-plugin", "前置是 Trojan-Go 节点") {
        group(1, front = 10)
        group(2)
        node(1, vmess("golden-fp-main").ws())
        node(10, trojanGo("golden-fp-front"), group = 2)
    }
    scenario("group-front-main-chain", "主节点是链，分组有前置") {
        group(1, front = 10)
        group(2)
        node(2, vmess("golden-fmc-a"))
        node(3, vless("golden-fmc-b").reality())
        chain(1, 2, 3)
        node(10, shadowsocks("golden-fmc-front"), group = 2)
    }
    scenario("group-front-missing", "前置节点已不存在：忽略") {
        group(1, front = 99)
        node(1, vmess("golden-fm-main").ws())
    }
    scenario("group-landing-empty-chain", "落地是没有成员的链：应报错") {
        group(1, landing = 12)
        group(2)
        node(1, vmess("golden-lec-main").ws())
        chain(12, group = 2, name = "golden-empty-landing")
    }
}

private fun ScenarioTable.selectors() {
    fun ScenarioBuilder.mixedMembers() {
        group(1, selector = true)
        node(1, vmess("golden-sel-vmess").ws().tls(sni = "cdn.example.org"))
        node(2, vless("golden-sel-xray").reality())
        node(3, anytls("golden-sel-anytls"))
        node(4, trojan("golden-sel-trojan").tls(sni = "trojan.example.com"))
        node(5, hysteria2("golden-sel-hy2", ports = "20000-20100"))
    }
    scenario("selector-mixed", "选择器：内核与外核成员混合，选中内核成员") { mixedMembers() }
    scenario("selector-main-xray", "选择器：选中 Xray 成员") {
        mixedMembers()
        main = 2
    }
    scenario("selector-main-anytls", "选择器：选中内部 AnyTLS 成员") {
        mixedMembers()
        main = 3
    }
    scenario("selector-bad-members", "选择器：预检失败的成员被跳过") {
        group(1, selector = true)
        node(1, vmess("golden-sel-good").ws())
        node(2, tuic("golden-sel-tuic-v4", version = 4))
        node(3, trojan("golden-sel-trojan-pin").tls(sni = "trojan.example.com", pin = Fx.CERT_PIN), core = CORE_SING_BOX)
        node(4, wireguard("golden-sel-wg-bad", reserved = "1,2"))
        node(5, vless("golden-sel-mldsa").reality(mldsa65Verify = Fx.MLDSA65_VERIFY), core = CORE_SING_BOX)
        node(6, customBean("golden-sel-custom-broken", 1, "{golden-broken"))
        node(7, vmess("golden-sel-kcp").transport("kcp"))
        node(8, anytls("golden-sel-anytls-bad-ca", certificates = "golden-not-a-cert"))
    }
    scenario("selector-main-bad", "选择器：选中的节点本身构建失败（不预检，照常报错）") {
        group(1, selector = true)
        node(1, tuic("golden-sel-main-tuic-v4", version = 4))
        node(2, vmess("golden-sel-other").ws())
    }
    scenario("selector-plugin-members", "选择器：需要插件 app 的成员（模拟器上未安装，被预检跳过）") {
        group(1, selector = true)
        node(1, vmess("golden-selp-vmess").ws())
        node(2, trojanGo("golden-selp-trojan-go"))
        node(3, naive("golden-selp-naive"))
        node(4, mieru("golden-selp-mieru"))
        node(5, hysteria1("golden-selp-hy1-wechat", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO))
        node(6, hysteria1("golden-selp-hy1-faketcp", protocol = HysteriaBean.PROTOCOL_FAKETCP))
    }
    scenario("selector-main-plugin", "选择器：选中需要插件的成员（选中的不预检）") {
        group(1, selector = true)
        node(1, trojanGo("golden-selmp-trojan-go"))
        node(2, vmess("golden-selmp-vmess").ws())
    }
    scenario("selector-full-config-member", "选择器：全配置型成员被跳过") {
        group(1, selector = true)
        node(1, vmess("golden-self-vmess").ws())
        node(2, customBean("golden-self-full", 0, FULL_CONFIG))
        node(3, customBean("golden-self-outbound", 1, OUTBOUND_JSON))
    }
    scenario("selector-main-full-config", "选择器：选中全配置型成员时整份配置单独运行") {
        group(1, selector = true)
        node(1, customBean("golden-selmf-full", 0, FULL_CONFIG))
        node(2, vmess("golden-selmf-vmess").ws())
    }
    scenario("selector-chain-members", "选择器：链成员的首跳 / 出口同时是组内成员") {
        group(1, selector = true)
        node(1, vmess("golden-selc-vmess").ws())
        node(2, vless("golden-selc-xray").reality())
        chain(3, 2, 1, name = "golden-selc-chain")
        chain(4, 1, name = "golden-selc-single")
        node(5, shadowsocks("golden-selc-ss"))
    }
    scenario("selector-name-collision", "选择器：成员名与内置 tag / 生成 tag 撞名、重名") {
        group(1, selector = true)
        node(1, vmess("proxy").ws())
        node(2, shadowsocks("g-2"))
        node(3, trojan("direct").tls(sni = "trojan.example.com"))
        node(4, socks("dup"))
        node(5, httpProxy("dup"))
        node(6, socks("c-9-x", server = "192.0.2.66"))
    }
    scenario("selector-front-landing", "选择器分组带前置与落地") {
        group(1, selector = true, front = 10, landing = 11)
        group(2)
        node(1, vmess("golden-selfl-vmess").ws())
        node(2, vless("golden-selfl-xray").reality())
        node(10, shadowsocks("golden-selfl-front"), group = 2)
        node(11, trojan("golden-selfl-landing").tls(sni = "trojan.example.com"), group = 2)
    }
    scenario("selector-rule-targets", "选择器：路由规则指向组内成员与组外节点") {
        group(1, selector = true)
        group(2)
        node(1, vmess("golden-selr-vmess").ws())
        node(2, vless("golden-selr-xray").reality())
        node(10, shadowsocks("golden-selr-outside"), group = 2)
        node(11, anytls("golden-selr-outside-mihomo"), group = 2)
        rule(1, outbound = 2) { domains = "domain:member.example.org" }
        rule(2, outbound = 10) { domains = "domain:outside.example.org" }
        rule(3, outbound = 11) { domains = "domain:outside-mihomo.example.org" }
        rule(4, outbound = 1) { domains = "domain:main.example.org" }
    }
}

// 规则类型样本：域名各前缀、IP / geoip、端口与范围、源端口 / 源 IP、网络、协议、
// 自定义规则 JSON、停用的规则、重复的 rule set、空规则
private fun ScenarioBuilder.ruleTypeSamples() {
    node(1, vmess("golden-rules-main").ws().tls(sni = "cdn.example.org"))
    rule(1, outbound = -2, name = "golden-block-ads") { domains = "geosite:category-ads-all" }
    rule(2, outbound = -1, name = "golden-direct-domains") {
        domains = "full:direct.example.com\ndomain:example.net\nregexp:^golden\\d+\\.example\\.org$\n" +
            "keyword:golden-kw\ngeosite:cn\nPlain.Example.ORG"
    }
    rule(3, outbound = -1, name = "golden-direct-ip") { ip = "192.0.2.0/24\n2001:db8::/32\ngeoip:private\ngeoip:cn" }
    rule(4, outbound = 0, name = "golden-proxy-ports") {
        port = "443,8443,1000:2000"
        network = "tcp"
    }
    rule(5, outbound = -2, name = "golden-block-quic") {
        port = "443"
        network = "udp"
    }
    rule(6, outbound = 0, name = "golden-source") {
        sourcePort = "12000,13000:14000"
        source = "10.0.0.0/8,fd00::/8"
    }
    rule(7, outbound = -1, name = "golden-protocols") { protocol = "bittorrent\nstun" }
    rule(8, outbound = 0, name = "golden-domain-and-ip") {
        domains = "geosite:google"
        ip = "geoip:us"
    }
    rule(9, outbound = -1, name = "golden-disabled", enabled = false) { domains = "disabled.example.com" }
    rule(10, outbound = 0, name = "golden-custom-rule") {
        domains = "domain:invert.example.com"
        config = """{"invert":true}"""
    }
    rule(11, outbound = 0, name = "golden-config-only") { config = """{"ip_version":6}""" }
    rule(12, outbound = -1, name = "golden-duplicate-rule-set") { domains = "geosite:cn" }
    rule(13, outbound = 0, name = "golden-empty")
    rule(14, outbound = 0, name = "golden-proxy-domains") { domains = "domain:proxy.example.org" }
}

private fun ScenarioTable.routeRules() {
    for (selector in listOf(false, true)) scenario(
        if (selector) "selector-rule-reused-global" else "rules-reused-global",
        "规则直接使用主链的内部前置，外核映射回流与用户分流共享该出站",
    ) {
        group(1, selector = selector)
        group(2)
        node(2, shadowsocks("golden-r2-front"), group = 2)
        node(3, vmess("golden-r2-exit"), group = 2, core = CORE_XRAY)
        chain(1, 2, 3)
        rule(1, outbound = 2) { domains = "domain:r2.example.org" }
    }
    scenario("rules-types", "各类规则（含 DNS 规则）") { ruleTypeSamples() }
    scenario("rules-types-dns-routing-off", "各类规则，关闭 DNS 分流") {
        ruleTypeSamples()
        settings { copy(enableDnsRouting = false) }
    }
    scenario("rules-types-fakedns-off", "各类规则，关闭 FakeDNS") {
        ruleTypeSamples()
        settings { copy(enableFakeDns = false) }
    }
    scenario("rules-types-proxy-mode", "各类规则，仅代理模式") {
        ruleTypeSamples()
        settings { copy(serviceMode = Key.MODE_PROXY) }
    }
    scenario("rules-to-node-sb", "规则目标是另一个内核节点") {
        node(1, vmess("golden-rt-main").ws())
        node(2, shadowsocks("golden-rt-ss"))
        rule(1, outbound = 2) { domains = "domain:ss.example.org" }
    }
    scenario("rules-to-node-xray", "规则目标是 Xray 节点") {
        node(1, vmess("golden-rtx-main").ws())
        node(2, vless("golden-rtx-xray").reality())
        rule(1, outbound = 2) { domains = "domain:xray.example.org" }
    }
    scenario("rules-to-node-mihomo", "规则目标是 AnyTLS 节点") {
        node(1, vmess("golden-rtm-main").ws())
        node(2, anytls("golden-rtm-anytls"))
        rule(1, outbound = 2) { ip = "198.51.100.0/24" }
    }
    scenario("rules-to-node-anytls", "规则目标是内部 AnyTLS：运行保留规则，导出整体拒绝") {
        node(1, vmess("golden-rta-main").ws())
        node(2, anytls("golden-rta-anytls"))
        rule(1, outbound = 2) { ip = "198.51.100.0/24" }
    }
    scenario("rules-to-chain", "规则目标是另一条链") {
        node(1, vmess("golden-rtc-main").ws())
        node(2, shadowsocks("golden-rtc-ss"))
        node(3, vless("golden-rtc-xray").reality())
        chain(4, 2, 3, name = "golden-rtc-chain")
        rule(1, outbound = 4) { domains = "domain:chain.example.org" }
    }
    scenario("rules-to-missing", "规则目标节点不存在") {
        node(1, vmess("golden-rtmiss-main").ws())
        rule(1, outbound = 99) { domains = "domain:missing.example.org" }
    }
    scenario("rules-to-main", "规则目标就是选中的节点") {
        node(1, vmess("golden-rtself-main").ws())
        rule(1, outbound = 1) { domains = "domain:self.example.org" }
    }
    scenario("rules-to-broken-node", "规则目标预检失败：跳过并按目标不存在处理") {
        node(1, vmess("golden-rtb-main").ws())
        node(2, tuic("golden-rtb-tuic-v4", version = 4))
        rule(1, outbound = 2) { domains = "domain:broken.example.org" }
    }
    scenario("rules-to-plugin-node", "规则目标需要插件 app（运行时被预检跳过，导出不查插件）") {
        node(1, vmess("golden-rtp-main").ws())
        node(2, trojanGo("golden-rtp-trojan-go"))
        rule(1, outbound = 2) { domains = "domain:plugin.example.org" }
    }
    scenario("rules-to-full-config", "规则目标是全配置型节点：预检跳过") {
        node(1, vmess("golden-rtf-main").ws())
        node(2, customBean("golden-rtf-full", 0, FULL_CONFIG))
        rule(1, outbound = 2) { domains = "domain:full.example.org" }
    }
    scenario("rules-to-node-with-front", "规则目标所在分组有前置") {
        group(1)
        group(2, front = 10)
        node(1, vmess("golden-rtfront-main").ws())
        node(2, shadowsocks("golden-rtfront-target"), group = 2)
        node(10, trojan("golden-rtfront-front").tls(sni = "trojan.example.com"), group = 2)
        rule(1, outbound = 2) { domains = "domain:front.example.org" }
    }
    scenario("rules-two-to-same-node", "两条规则指向同一节点") {
        node(1, vmess("golden-rt2-main").ws())
        node(2, vless("golden-rt2-xray").reality())
        rule(1, outbound = 2) { domains = "domain:a.example.org" }
        rule(2, outbound = 2) { ip = "203.0.113.0/24" }
    }
    // 包名只用 UID 由平台固定的系统包：android / com.android.providers.settings 1000、
    // com.android.phone 1001、com.android.shell 2000
    scenario("rules-apps-vpn", "按应用分流（VPN 模式，UID 去重）") {
        node(1, vmess("golden-apps-main").ws())
        rule(1, outbound = 0) {
            packages = linkedSetOf("android", "com.android.providers.settings", "com.android.phone", "com.android.shell")
            domains = "domain:apps.example.org"
        }
        rule(2, outbound = -1) { packages = linkedSetOf("com.android.shell") }
    }
    scenario("rules-apps-proxy-mode", "按应用分流的规则在仅代理模式下") {
        node(1, vmess("golden-apps-proxy-main").ws())
        rule(1, outbound = 0) {
            packages = linkedSetOf("android", "com.android.phone")
            domains = "domain:apps.example.org"
        }
        settings { copy(serviceMode = Key.MODE_PROXY) }
    }
    scenario("rules-apps-not-installed", "按应用分流，应用都未安装：整条跳过") {
        node(1, vmess("golden-apps-missing-main").ws())
        rule(1, outbound = 0) {
            packages = linkedSetOf("com.example.golden.notinstalled")
            domains = "domain:apps.example.org"
        }
    }
    scenario("rules-apps-partly-installed", "按应用分流，部分应用未安装") {
        node(1, vmess("golden-apps-partly-main").ws())
        rule(1, outbound = -2) { packages = linkedSetOf("com.example.golden.notinstalled", "android") }
    }
    scenario("rules-bad-port", "规则端口不是数字：应报错") {
        node(1, vmess("golden-badport-main").ws())
        rule(1, outbound = 0) { port = "443,https" }
    }
    scenario("rules-bad-source-port", "规则源端口不是数字：应报错") {
        node(1, vmess("golden-badsport-main").ws())
        rule(1, outbound = 0) { sourcePort = "golden" }
    }
    scenario("rules-custom-config-not-object", "规则自定义 JSON 不是对象：应报错") {
        node(1, vmess("golden-badrule-main").ws())
        rule(1, outbound = 0) {
            domains = "domain:bad.example.org"
            config = "[1]"
        }
    }
}

// 设置变体的公共夹具：内核主节点（域名服务器）+ 指向 Xray 节点的规则 + 直连 / 拦截规则
private fun ScenarioBuilder.settingsBase() {
    node(1, vmess("golden-set-main").ws().tls(sni = "cdn.example.org"))
    node(2, vless("golden-set-xray").reality())
    rule(1, outbound = 2) { domains = "domain:xray.example.org" }
    rule(2, outbound = -1) { domains = "domain:direct.example.org\ngeosite:cn" }
    rule(3, outbound = -2) { domains = "domain:block.example.org" }
}

private fun ScenarioTable.settingsVariants() {
    val variants = listOf<Triple<String, String, GoldenSettings.() -> GoldenSettings>>(
        Triple("defaults", "除 DNS、mixed 端口与 Clash secret 外都不写，按代码默认值") {
            GoldenSettings(
                serviceMode = null, allowAccess = null, bypassLanInCore = null, enableDnsRouting = null,
                enableFakeDns = null, trafficSniffing = null, resolveDestination = null, ipv6Mode = null,
                logLevel = null, mtu = null, tunImplementation = null, globalCustomConfig = null,
                enableClashAPI = null, globalAllowInsecure = null, domainStrategyRemote = null,
                domainStrategyDirect = null, domainStrategyServer = null,
            )
        },
        Triple("fakedns-off", "关闭 FakeDNS") { copy(enableFakeDns = false) },
        Triple("ipv6-enable", "IPv6 启用") { copy(ipv6Mode = IPv6Mode.ENABLE) },
        Triple("ipv6-prefer", "IPv6 优先") { copy(ipv6Mode = IPv6Mode.PREFER) },
        Triple("ipv6-only", "仅 IPv6") { copy(ipv6Mode = IPv6Mode.ONLY) },
        Triple("ipv6-out-of-range", "IPv6 模式值越界") { copy(ipv6Mode = 7) },
        Triple("proxy-mode", "仅代理模式") { copy(serviceMode = Key.MODE_PROXY) },
        Triple("dns-routing-off", "关闭 DNS 分流") { copy(enableDnsRouting = false) },
        Triple("sniff-off", "关闭嗅探") { copy(trafficSniffing = 0) },
        Triple("allow-access", "允许局域网访问") { copy(allowAccess = true) },
        Triple("bypass-lan-in-core", "内核绕过局域网") { copy(bypassLanInCore = true) },
        Triple("resolve-destination", "解析目标地址（IPv6 禁用）") { copy(resolveDestination = true) },
        Triple("resolve-destination-ipv6-prefer", "解析目标地址（IPv6 优先）") {
            copy(resolveDestination = true, ipv6Mode = IPv6Mode.PREFER)
        },
        Triple("resolve-destination-ipv6-out-of-range", "解析目标地址（IPv6 模式越界）") {
            copy(resolveDestination = true, ipv6Mode = 7)
        },
        Triple("clash-api", "开启 Clash API（固定 secret）") { copy(enableClashAPI = true) },
        Triple("global-insecure", "全局 allowInsecure（REALITY 节点不受影响，仍走 Xray）") { copy(globalAllowInsecure = true) },
        Triple("loglevel-1", "日志级别 warn") { copy(logLevel = 1) },
        Triple("loglevel-2", "日志级别 info") { copy(logLevel = 2) },
        Triple("loglevel-3", "日志级别 debug") { copy(logLevel = 3) },
        Triple("loglevel-4", "日志级别 trace") { copy(logLevel = 4) },
        Triple("tun-system", "tun 实现 system") { copy(tunImplementation = TunImplementation.SYSTEM) },
        Triple("tun-mixed", "tun 实现 mixed") { copy(tunImplementation = 2) },
        Triple("mtu-1500", "MTU 1500") { copy(mtu = 1500) },
        Triple("mixed-port", "mixed 端口 7890") { copy(mixedPort = 7890) },
        Triple("domain-strategy-explicit", "三个 domain strategy 显式取值") {
            copy(domainStrategyRemote = "prefer_ipv6", domainStrategyDirect = "ipv4_only", domainStrategyServer = "prefer_ipv4")
        },
        Triple("domain-strategy-unset", "三个 domain strategy 都没写过") {
            copy(domainStrategyRemote = null, domainStrategyDirect = null, domainStrategyServer = null)
        },
        Triple("domain-strategy-server-ipv6-only", "节点服务器解析 ipv6_only，IPv6 优先") {
            copy(domainStrategyServer = "ipv6_only", ipv6Mode = IPv6Mode.PREFER)
        },
        Triple("dns-tls-udp", "远程 DNS tls://、直连 DNS udp:// 带端口") {
            copy(remoteDns = "tls://dns.example.net", directDns = "udp://192.0.2.53:5353")
        },
        Triple("dns-h3-quic", "远程 DNS h3://、直连 DNS quic:// IPv6") {
            copy(remoteDns = "h3://dns.example.net/dns-query", directDns = "quic://[2001:db8::53]:853")
        },
        Triple("dns-tcp-local", "远程 DNS tcp://、直连 DNS local") {
            copy(remoteDns = "tcp://192.0.2.54", directDns = "local")
        },
        Triple("dns-multiline", "多行 DNS（注释、空行，只取第一条）") {
            copy(
                remoteDns = "# golden\n\nhttps://dns.example.net/q\nhttps://dns.example.org/q",
                directDns = "  # comment\n192.0.2.53\n192.0.2.54",
            )
        },
        Triple("dns-bare", "裸地址：域名与 [IPv6]:端口") {
            copy(remoteDns = "dns.example.net", directDns = "[2001:db8::53]:53")
        },
        Triple("dns-https-ipv6-port", "https:// 带 IPv6 与端口") {
            copy(remoteDns = "https://[2001:db8::54]:8443/dns-query", directDns = "https://dns.example.org:8443/q?x=1")
        },
        Triple("dns-direct-dhcp", "直连 DNS dhcp://：不支持，应报错") { copy(directDns = "dhcp://auto") },
        Triple("dns-direct-empty", "直连 DNS 为空：应报错") { copy(directDns = "") },
        Triple("dns-remote-empty", "远程 DNS 为空：运行 / 导出报错，测速不用远程 DNS") { copy(remoteDns = "") },
        Triple("dns-bad-port", "DNS 端口越界：应报错") { copy(remoteDns = "https://dns.example.net:99999/dns-query") },
        Triple("dns-unknown-scheme", "DNS 未知 scheme：应报错") { copy(remoteDns = "golden://dns.example.net") },
        Triple("dns-bare-ipv6-unbracketed", "裸 IPv6 不带括号") { copy(directDns = "2001:db8::53") },
    )
    for ((suffix, description, transform) in variants) scenario("settings-$suffix", description) {
        settingsBase()
        settings { transform() }
    }
    // 影响外核生成器的设置（日志级别、IPv6 模式、全局 allowInsecure），用全外核链各采一次
    val externalVariants = listOf<Triple<String, String, GoldenSettings.() -> GoldenSettings>>(
        Triple("loglevel-0", "全外核链，日志级别 0") { copy(logLevel = 0) },
        Triple("loglevel-1", "全外核链，日志级别 1") { copy(logLevel = 1) },
        Triple("loglevel-2", "全外核链，日志级别 2") { copy(logLevel = 2) },
        Triple("loglevel-3", "全外核链，日志级别 3") { copy(logLevel = 3) },
        Triple("loglevel-4", "全外核链，日志级别 4") { copy(logLevel = 4) },
        Triple("ipv6-enable", "全外核链，IPv6 启用") { copy(ipv6Mode = IPv6Mode.ENABLE) },
        Triple("ipv6-prefer", "全外核链，IPv6 优先") { copy(ipv6Mode = IPv6Mode.PREFER) },
        Triple("ipv6-only", "全外核链，仅 IPv6") { copy(ipv6Mode = IPv6Mode.ONLY) },
        Triple("global-insecure", "全外核链，全局 allowInsecure") { copy(globalAllowInsecure = true) },
    )
    for ((suffix, description, transform) in externalVariants) scenario("settings-ext-$suffix", description) {
        allExternalChain()
        settings { transform() }
    }
}

private fun ScenarioTable.groupNameservers() {
    // 分组「节点解析 DNS」：本组域名节点用它解析；system / local / 回环地址会被过滤
    val nameservers = "https://dns.example.org/dns-query\n192.0.2.1\nsystem\nlocal\n127.0.0.1\n[::1]:53\ntls://dns.example.com#h3"
    scenario("group-dns", "分组 DNS：本组域名节点、IP 节点与别组节点") {
        group(1, nameserver = nameservers)
        group(2)
        node(1, vmess("golden-gdns-main").ws())
        node(2, shadowsocks("golden-gdns-other-group"), group = 2)
        node(3, trojan("golden-gdns-ip", server = "203.0.113.80").tls(sni = "trojan.example.com"))
        node(4, vless("golden-gdns-xray").reality())
        rule(1, outbound = 2) { domains = "domain:other.example.org" }
        rule(2, outbound = 3) { domains = "domain:ip.example.org" }
        rule(3, outbound = 4) { domains = "domain:xray.example.org" }
    }
    scenario("group-dns-chain", "分组 DNS：主节点是链，成员跨分组") {
        group(1, nameserver = nameservers)
        group(2)
        node(2, vmess("golden-gdnsc-a"))
        node(3, shadowsocks("golden-gdnsc-b"), group = 2)
        node(4, vless("golden-gdnsc-xray").reality())
        chain(1, 2, 3, 4)
    }
    scenario("group-dns-unparseable", "分组 DNS 有解析不了的地址：跳过它") {
        group(1, nameserver = "dhcp://auto\nhttps://dns.example.org/dns-query\nudp://dns.example.net:99999")
        node(1, vmess("golden-gdnsu-main").ws())
    }
    scenario("group-dns-ip-nodes", "分组 DNS，但本组节点全是 IP：不输出分组 DNS") {
        group(1, nameserver = nameservers)
        node(1, vmess("golden-gdnsip-main", server = "192.0.2.90").ws())
    }
    scenario("group-dns-all-filtered", "分组 DNS 只有被过滤的地址") {
        group(1, nameserver = "system\nlocal\n127.0.0.1\nlocalhost")
        node(1, vmess("golden-gdnsf-main").ws())
    }
    scenario("group-dns-selector", "分组 DNS + 选择器分组") {
        group(1, selector = true, nameserver = nameservers)
        node(1, vmess("golden-gdnss-vmess").ws())
        node(2, vless("golden-gdnss-xray").reality())
        node(3, anytls("golden-gdnss-anytls"))
    }
    scenario("group-dns-domain-strategy", "分组 DNS + 显式 domain strategy") {
        group(1, nameserver = "https://dns.example.org/dns-query\n192.0.2.1")
        node(1, vmess("golden-gdnsds-main").ws())
        settings { copy(domainStrategyServer = "ipv4_only", ipv6Mode = IPv6Mode.ENABLE) }
    }
    // 不映射的 Hysteria 1 插件跳自己解析服务器域名：插件配置的 resolver 取分组 DNS 里第一台明文 DNS、IP、端口 53 的
    // 服务器（这里跳过 DoH，取 192.0.2.1）；经映射的跳、别组节点与导出都不带
    val hy1Nameservers = "https://dns.example.org/dns-query\n192.0.2.1"
    scenario("group-dns-hy1-wechat", "分组 DNS + 免映射的 Hysteria 1 插件节点：插件配置带 resolver（导出不带）") {
        group(1, nameserver = hy1Nameservers)
        node(1, hysteria1("golden-gdnshy-wechat", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO))
    }
    scenario("group-dns-hy1-chain", "分组 DNS + Hysteria 1 插件链：最先拨号的本组节点带 resolver，经映射的别组中间跳与出口不带") {
        group(1, nameserver = hy1Nameservers)
        group(2)
        node(2, hysteria1("golden-gdnshy-first", server = "hy1-first.example.com", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO))
        node(
            3, hysteria1("golden-gdnshy-middle", server = "hy1-middle.example.net", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO),
            group = 2,
        )
        node(4, hysteria1("golden-gdnshy-exit", server = "hy1-exit.example.org", protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO))
        chain(1, 2, 3, 4)
    }
}

// 同一次构建里多个 Xray 与内部 AnyTLS 节点的各种来路（K0 合并外核进程前的旧场景）。
// 每个节点用各自的服务器域名与 SNI，方便在配置里分辨；Xray 走 VLESS + REALITY，
// 其他内核节点走 AnyTLS / Shadowsocks，Trojan-Go / Naive / Mieru 是要装插件 app 的节点
private fun xrayNode(name: String, n: Int) =
    vless(name, server = "xray-$n.example.com").reality(sni = "reality-$n.example.org")

private fun xrayWsNode(name: String, n: Int) =
    vmess(name, server = "xray-ws-$n.example.com").ws(host = "ws-$n.example.org").tls(sni = "ws-$n.example.org")

private fun anyTlsNode(name: String, n: Int) =
    anytls(name, server = "mihomo-$n.example.com", port = 8443 + n, sni = "mihomo-$n.example.org")

private fun ssNode(name: String, n: Int) = shadowsocks(name, server = "ss-$n.example.com", port = 8388 + n)

// 选择器分组：3 个 Xray、2 个 AnyTLS、2 个其他内核成员；id 1-3 Xray，4-5 AnyTLS，6-7 其他内核
private fun ScenarioBuilder.multiSelectorMembers() {
    group(1, selector = true)
    node(1, xrayNode("golden-multi-xray-1", 1))
    node(2, xrayNode("golden-multi-xray-2", 2))
    node(3, xrayWsNode("golden-multi-xray-3", 3), core = CORE_XRAY)
    node(4, anyTlsNode("golden-multi-mihomo-1", 1))
    node(5, anyTlsNode("golden-multi-mihomo-2", 2))
    node(6, ssNode("golden-multi-ss-1", 1))
    node(7, vmess("golden-multi-vmess-1", server = "vmess-1.example.com").ws().tls(sni = "cdn.example.org"))
}

private fun ScenarioTable.multiExternal() {
    scenario("multi-selector-main-sb", "选择器：多个 Xray 与 AnyTLS 成员，选中 Shadowsocks 成员") {
        multiSelectorMembers()
        main = 6
    }
    scenario("multi-selector-main-xray", "选择器：多个 Xray 与 AnyTLS 成员，选中 Xray 成员") {
        multiSelectorMembers()
        main = 2
    }
    scenario("multi-selector-main-mihomo", "选择器：多个 Xray 与 AnyTLS 成员，选中 AnyTLS 成员") {
        multiSelectorMembers()
        main = 5
    }
    scenario("multi-rules-targets", "主节点走 Xray，规则目标是 2 个 Xray、2 个 AnyTLS 与 1 个 Shadowsocks 节点") {
        node(1, xrayNode("golden-multi-rt-main", 1))
        node(2, xrayNode("golden-multi-rt-xray-2", 2))
        node(3, xrayWsNode("golden-multi-rt-xray-3", 3), core = CORE_XRAY)
        node(4, anyTlsNode("golden-multi-rt-mihomo-1", 1))
        node(5, anyTlsNode("golden-multi-rt-mihomo-2", 2))
        node(6, ssNode("golden-multi-rt-ss", 1))
        rule(1, outbound = 2) { domains = "domain:xray-2.example.org" }
        rule(2, outbound = 3) { domains = "domain:xray-3.example.org" }
        rule(3, outbound = 4) { domains = "domain:mihomo-1.example.org" }
        rule(4, outbound = 5) { ip = "198.51.100.0/24" }
        rule(5, outbound = 6) { domains = "domain:ss.example.org" }
    }
    scenario("multi-chain-mihomo-xray-mihomo", "一条链：AnyTLS、Xray、AnyTLS，再接内核出口") {
        node(2, anyTlsNode("golden-multi-cm-mihomo-1", 1))
        node(3, xrayNode("golden-multi-cm-xray", 1))
        node(4, anyTlsNode("golden-multi-cm-mihomo-2", 2))
        node(5, ssNode("golden-multi-cm-ss", 1))
        chain(1, 2, 3, 4, 5)
    }
    scenario("multi-chain-xray-x3", "一条链：三个 Xray 节点") {
        node(2, xrayNode("golden-multi-cx-xray-1", 1))
        node(3, xrayWsNode("golden-multi-cx-xray-2", 2), core = CORE_XRAY)
        node(4, xrayNode("golden-multi-cx-xray-3", 3))
        chain(1, 2, 3, 4)
    }
    scenario("multi-chains-shared-nonfirst", "两条链共用中间的 Xray 与出口的 AnyTLS，都不是最先拨号的一跳") {
        node(2, ssNode("golden-multi-sh-ss-1", 1))
        node(3, ssNode("golden-multi-sh-ss-2", 2))
        node(4, xrayNode("golden-multi-sh-xray", 1))
        node(5, anyTlsNode("golden-multi-sh-mihomo", 1))
        chain(1, 2, 4, 5)
        chain(6, 3, 4, 5, name = "golden-multi-sh-chain-b")
        rule(1, outbound = 6) { domains = "domain:chain-b.example.org" }
    }
    scenario("multi-chains-shared-swapped", "两条链共用 Xray 与 AnyTLS 节点但顺序相反，主链另带一个独占的 Xray") {
        node(2, ssNode("golden-multi-sw-ss-1", 1))
        node(3, ssNode("golden-multi-sw-ss-2", 2))
        node(4, xrayNode("golden-multi-sw-xray-shared", 1))
        node(5, anyTlsNode("golden-multi-sw-mihomo-shared", 1))
        node(6, xrayNode("golden-multi-sw-xray-own", 2))
        chain(1, 2, 4, 5, 6)
        chain(7, 3, 5, 4, name = "golden-multi-sw-chain-b")
        rule(1, outbound = 7) { domains = "domain:chain-b.example.org" }
    }
    scenario("multi-selector-front-landing", "选择器分组：前置走 Xray、落地走 AnyTLS，选中 Xray 成员；落地在每个成员的链里各出现一次") {
        group(1, selector = true, front = 10, landing = 11)
        group(2)
        node(1, xrayNode("golden-multi-fl-xray-1", 1))
        node(2, xrayNode("golden-multi-fl-xray-2", 2))
        node(3, anyTlsNode("golden-multi-fl-mihomo-1", 1))
        node(4, ssNode("golden-multi-fl-ss", 1))
        node(10, xrayNode("golden-multi-fl-front", 3), group = 2)
        node(11, anyTlsNode("golden-multi-fl-landing", 2), group = 2)
    }
    scenario("multi-selector-chain-members", "选择器成员本身是链，链里有多个 Xray 与 AnyTLS 节点（节点在别的分组）") {
        group(1, selector = true)
        group(2)
        node(2, xrayNode("golden-multi-sc-xray-1", 1), group = 2)
        node(3, xrayNode("golden-multi-sc-xray-2", 2), group = 2)
        node(4, anyTlsNode("golden-multi-sc-mihomo-1", 1), group = 2)
        node(5, anyTlsNode("golden-multi-sc-mihomo-2", 2), group = 2)
        node(6, ssNode("golden-multi-sc-ss", 1), group = 2)
        node(7, ssNode("golden-multi-sc-ss-member", 2))
        chain(1, 2, 4, name = "golden-multi-sc-chain-a")
        chain(8, 6, 3, 5, name = "golden-multi-sc-chain-b")
        chain(9, 2, 3, name = "golden-multi-sc-chain-c")
    }
    scenario("multi-chain-plugin-mix", "一条链里 Xray、AnyTLS 与 Trojan-Go、Naive、Mieru 节点交错") {
        node(2, trojanGo("golden-multi-pm-trojan-go"))
        node(3, xrayNode("golden-multi-pm-xray-1", 1))
        node(4, naive("golden-multi-pm-naive"))
        node(5, anyTlsNode("golden-multi-pm-mihomo-1", 1))
        node(6, mieru("golden-multi-pm-mieru"))
        node(7, xrayNode("golden-multi-pm-xray-2", 2))
        node(8, anyTlsNode("golden-multi-pm-mihomo-2", 2))
        chain(1, 2, 3, 4, 5, 6, 7, 8, name = "golden-multi-pm-chain")
    }
    scenario("multi-selector-plugin-chain-members", "选择器成员是链：外核节点与要装插件 app 的节点混合（模拟器上无插件）") {
        group(1, selector = true)
        group(2)
        node(2, trojanGo("golden-multi-sp-trojan-go"), group = 2)
        node(3, naive("golden-multi-sp-naive"), group = 2)
        node(4, xrayNode("golden-multi-sp-xray-1", 1), group = 2)
        node(5, anyTlsNode("golden-multi-sp-mihomo-1", 1), group = 2)
        node(6, xrayNode("golden-multi-sp-xray-2", 2))
        node(7, anyTlsNode("golden-multi-sp-mihomo-2", 2))
        chain(1, 2, 4, name = "golden-multi-sp-chain-a")
        chain(8, 4, 3, 5, name = "golden-multi-sp-chain-b")
        chain(9, 4, 5, name = "golden-multi-sp-chain-c")
    }
    scenario("multi-group-front-chain-landing", "分组前置是 Xray 加 AnyTLS 的链、落地是 Xray，主节点走 Xray") {
        group(1, front = 12, landing = 11)
        group(2)
        node(1, xrayNode("golden-multi-fcl-main", 1))
        node(10, xrayNode("golden-multi-fcl-front-xray", 2), group = 2)
        node(13, anyTlsNode("golden-multi-fcl-front-mihomo", 1), group = 2)
        node(11, xrayNode("golden-multi-fcl-landing", 3), group = 2)
        chain(12, 10, 13, group = 2, name = "golden-multi-fcl-front-chain")
    }
    scenario("multi-rules-front-groups", "规则目标所在的分组有走 Xray 的前置：前置在每个目标的链里各出现一次") {
        group(1)
        group(2, front = 10)
        node(1, xrayNode("golden-multi-rf-main", 1))
        node(2, xrayNode("golden-multi-rf-xray", 2), group = 2)
        node(3, anyTlsNode("golden-multi-rf-mihomo", 1), group = 2)
        node(4, ssNode("golden-multi-rf-ss", 1), group = 2)
        node(10, xrayNode("golden-multi-rf-front", 3), group = 2)
        rule(1, outbound = 2) { domains = "domain:xray.example.org" }
        rule(2, outbound = 3) { domains = "domain:mihomo.example.org" }
        rule(3, outbound = 4) { domains = "domain:ss.example.org" }
    }
}

// K1 的选核（能力表，fmt/CoreSelection.kt）。描述写明预期：选中的核心，或拒绝。「对照表 N」指选核变更对照表的第 N 行
// （按 K1 之前的冻结规则与 K1 的判定对比，行按顺序匹配），每行至少一个场景；另有手动值与协议不匹配、mux 协议族与核心、
// Trojan 走 Xray（D10）与几种组合。没写全局「允许不安全」的场景都是关着的
private fun ScenarioTable.k1Selection() {
    // ---- 对照表各行（自动选核，除第 5 行按定义是手动 Xray）
    single("k1-vmess-utls-xray-only", "对照表 1：VMess TLS 的 uTLS 指纹只有 Xray 认（randomizednoalpn），走 Xray") {
        vmess("golden-k1-utls-xray-only").tls(sni = "vmess.example.com", utls = "randomizednoalpn")
    }
    single("k1-vless-reality-ws", "对照表 2：VLESS + REALITY + ws，Xray 不支持，落到 sing-box") {
        vless("golden-k1-reality-ws").ws(path = "/golden-ws").reality()
    }
    single("k1-anytls-utls-unknown", "AnyTLS 的 uTLS 指纹不在兼容实现名单里（netscape）：应报错") {
        anytls("golden-k1-anytls-netscape", sni = "anytls.example.com", utls = "netscape")
    }
    single("k1-vless-ech-auto", "对照表 4：VLESS TLS + ECH 不带配置，走 sing-box（ECH 自动查询生效）") {
        vless("golden-k1-ech-auto").tls(sni = "vless.example.com").ech()
    }
    single("k1-vless-packetaddr", "对照表 4：VLESS TLS + packetaddr，走 sing-box（packetaddr 生效）") {
        vless("golden-k1-packetaddr").tls(sni = "vless.example.com").packetEncoding(1)
    }
    single("k1-vless-ws-early-data-header", "对照表 4：VLESS ws 的 early data 用自定义头名，走 sing-box（头名生效）") {
        vless("golden-k1-ws-ed-header").ws(path = "/golden-ws", maxEarlyData = 2048, headerName = "X-Golden-Early-Data")
            .tls(sni = "cdn.example.org")
    }
    single("k1-vmess-certpin-ech-auto", "对照表 4：证书指纹 + ECH 不带配置，sing-box 不能固定、Xray 不能查询：应报错") {
        vmess("golden-k1-pin-ech-auto").tls(sni = "vmess.example.com", pin = Fx.CERT_PIN).ech()
    }
    single("k1-vless-reality-insecure-xray", "对照表 5：手动 Xray 的 VLESS + REALITY 开了 allowInsecure，照常走 Xray", core = CORE_XRAY) {
        vless("golden-k1-reality-insecure-xray", flow = FLOW_VISION).reality(insecure = true)
    }
    single("k1-trojan-certpin", "对照表 6：Trojan 证书固定，走 Xray（pinnedPeerCertSha256）") {
        trojan("golden-k1-trojan-pin").tls(sni = "trojan.example.com", pin = Fx.CERT_PIN)
    }
    single("k1-trojan-certpin-smux", "对照表 6：Trojan 证书固定 + smux，sing-box 不能固定、Xray 没有 sing-mux：应报错") {
        trojan("golden-k1-trojan-pin-smux").tls(sni = "trojan.example.com", pin = Fx.CERT_PIN).mux(type = 1)
    }
    single("k1-trojan-reality-mldsa65", "对照表 7：Trojan + REALITY + mldsa65Verify，走 Xray") {
        trojan("golden-k1-trojan-mldsa").reality(mldsa65Verify = Fx.MLDSA65_VERIFY)
    }
    single("k1-vless-tls", "对照表 8：VLESS tcp + TLS 不带 REALITY，走 sing-box") {
        vless("golden-k1-vless-tls").tls(sni = "vless.example.com", alpn = "h2,http/1.1")
    }
    single("k1-vless-mux-cool", "对照表 8 的例外：VLESS TLS 开了 Mux.Cool，留在 Xray") {
        vless("golden-k1-vless-mux-cool").tls(sni = "vless.example.com").mux(type = MUX_COOL, concurrency = 4)
    }
    single("k1-vmess-notls-residual-pin", "对照表 9：VMess 关了 TLS、残留证书指纹，走 sing-box") {
        vmess("golden-k1-vmess-residual-pin").tls(sni = "vmess.example.com", pin = Fx.CERT_PIN).noTls()
    }
    single("k1-vmess-reality", "对照表 10：VMess + REALITY，走 Xray") {
        vmess("golden-k1-vmess-reality").reality()
    }
    single("k1-vless-reality-insecure", "对照表 11：VLESS + REALITY 开了 allowInsecure，走 Xray") {
        vless("golden-k1-reality-insecure", flow = FLOW_VISION).reality(insecure = true)
    }
    single("k1-vless-reality-global-insecure", "对照表 11：VLESS + REALITY，全局允许不安全，走 Xray", global = true) {
        vless("golden-k1-reality-global-insecure", flow = FLOW_VISION).reality()
    }
    single("k1-trojan-reality", "对照表 12：Trojan + REALITY，走 Xray（D10）") {
        trojan("golden-k1-trojan-reality").reality(utls = "edge")
    }
    single("k1-trojan-reality-smux", "对照表 12 的例外：Trojan + REALITY 开了 smux，Xray 没有 sing-mux，留在 sing-box") {
        trojan("golden-k1-trojan-reality-smux").reality().mux(type = 1, concurrency = 2)
    }
    single("k1-anytls", "对照表 13：AnyTLS 不带证书指纹与 certificates，默认走 sing-box") {
        anytls("golden-k1-anytls", sni = "anytls.example.com", alpn = "h2", utls = "firefox")
    }
    single("k1-anytls-mihomo-only-utls", "AnyTLS 使用兼容实现支持的 chrome120，走 sing-box") {
        anytls("golden-k1-anytls-chrome120", sni = "anytls.example.com", utls = "chrome120")
    }
    single(
        "k1-anytls-psk-fingerprint-certificates",
        "AnyTLS 带 certificates、指纹 chrome_psk：兼容实现明确拒绝，不退回旧原生实现",
    ) {
        anytls("golden-k1-anytls-psk-ca", sni = "anytls.example.com", utls = "chrome_psk", certificates = Fx.CERT_PEM)
    }
    single(
        "k1-anytls-randomized-mihomo-manual",
        "AnyTLS 使用兼容实现不支持的 randomized：应报错",
    ) {
        anytls("golden-k1-anytls-randomized-mihomo", sni = "anytls.example.com", utls = "randomized")
    }

    // ---- 已移除的手动核心值，以及仍不支持的手动 Xray
    single("k1-vmess-manual-mihomo", "VMess 保留旧手动核心值 3：核心已移除，应报 CORE_VALUE_UNKNOWN", core = CORE_MIHOMO) {
        vmess("golden-k1-vmess-mihomo").tls(sni = "vmess.example.com")
    }
    single("k1-anytls-manual-xray", "AnyTLS 手动指定 Xray：Xray 没有 AnyTLS，应报错", core = CORE_XRAY) {
        anytls("golden-k1-anytls-xray", sni = "anytls.example.com")
    }
    single("k1-trojan-manual-mihomo", "Trojan 保留旧手动核心值 3：核心已移除，应报 CORE_VALUE_UNKNOWN", core = CORE_MIHOMO) {
        trojan("golden-k1-trojan-mihomo").tls(sni = "trojan.example.com")
    }

    // ---- mux 协议族与核心
    single("k1-vmess-sb-mux-cool", "VMess 手动指定 sing-box 却用 Mux.Cool：sing-box 没有 Mux.Cool，应报错", core = CORE_SING_BOX) {
        vmess("golden-k1-sb-mux-cool").tls(sni = "vmess.example.com").mux(type = MUX_COOL)
    }
    single("k1-vless-xray-smux", "VLESS 手动指定 Xray 却用 smux：Xray 没有 sing-mux，应报错", core = CORE_XRAY) {
        vless("golden-k1-xray-smux").reality().mux(type = 1)
    }
    single("k1-trojan-xray-mux-cool", "Trojan 手动指定 Xray + Mux.Cool（D10）", core = CORE_XRAY) {
        trojan("golden-k1-trojan-xray-mux").ws().tls(sni = "cdn.example.org").mux(type = MUX_COOL, concurrency = 4)
    }

    // ---- 其它组合
    single("k1-vless-quic-utls", "VLESS quic + TLS 带 uTLS 指纹：sing-box 每次拨号都失败、Xray 没有 quic，应报错") {
        vless("golden-k1-quic-utls").transport("quic").tls(sni = "quic.example.org", utls = "chrome")
    }
    single("k1-anytls-certificates", "AnyTLS 带 certificates，自动选核优先 sing-box（两核心均固定第一张证书）") {
        anytls("golden-k1-anytls-ca", sni = "golden.example.com", utls = "firefox", certificates = Fx.CERT_PEM)
    }
    scenario("k1-selector-trojan-on-xray", "选择器：VLESS / Trojan 各种走 Xray 的成员合进一份 Xray 配置，AnyTLS 成员走 sing-box") {
        group(1, selector = true)
        node(1, vless("golden-k1-sel-vless", server = "xray-1.example.com").reality(sni = "reality-1.example.org"))
        node(2, trojan("golden-k1-sel-trojan-reality", server = "xray-2.example.com").reality(sni = "reality-2.example.org"))
        node(3, trojan("golden-k1-sel-trojan-pin", server = "xray-3.example.com").tls(sni = "trojan-3.example.org", pin = Fx.CERT_PIN))
        node(
            4, trojan("golden-k1-sel-trojan-grpc", server = "xray-4.example.com").transport("grpc", path = "golden-grpc")
                .tls(sni = "grpc-4.example.org"), core = CORE_XRAY,
        )
        node(5, anytls("golden-k1-sel-anytls", server = "anytls-5.example.com", sni = "anytls-5.example.org"))
    }
    scenario("k1-chain-trojan-xray", "链：Shadowsocks → Trojan + REALITY（Xray）出口") {
        node(2, shadowsocks("golden-k1-chain-ss"))
        node(3, trojan("golden-k1-chain-trojan").reality(sni = "reality.example.org"))
        chain(1, 2, 3)
    }
}

// BUG-001 短期预检（fmt/SingBoxValueSets.kt）：内部核心跳的枚举取值不在 sing-box 名单里时，构建前报错。
// 钉住两种语义：选择器里没选中的坏成员被 planOrSkip 跳过（只在运行模式按选择器构建），选中的坏节点整次构建失败
private fun ScenarioTable.bug001Precheck() {
    scenario("bug001-selector-bad-ss-member", "选择器：选中合法的 Shadowsocks，另一个成员的 method 不在 sing-box 名单里，被跳过") {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-ss-good"))
        node(2, shadowsocks("golden-bug001-ss-bad", server = "ss-bad.example.com", method = "not-a-cipher"))
    }
    single("bug001-main-bad-ss", "主节点是 method 不在 sing-box 名单里的 Shadowsocks：应报错") {
        shadowsocks("golden-bug001-main-bad-ss", method = "not-a-cipher")
    }
}

// BUG-001 彻底方案（逐出站试建，SingBoxTrial.kt）：夹具都过得了 Kotlin 一侧的预检，只在 sing-box 加载期才被拒。
// 钉住三件事：选择器成员 / 规则目标试建失败被跳过（类别写在 golden-jvm/expected-diagnostics.json）、选中的节点或它链上
// 的共享跳试建失败整次构建失败、libcore 对 domain_resolver 的占位改写不误杀。每个坏节点用独立、唯一的服务器域名，
// golden-jvm/singbox-trial-corpus.json 靠它找到这个节点的试建 JSON。VMess / Trojan 的坏节点手动指定 sing-box，免得自动选核换到外核（试建只管内部核心跳）；其余协议只有 sing-box 能跑
private fun ScenarioTable.bug001Trial() {
    scenario(
        "bug001-selector-bad-ss2022-key",
        "选择器：选中合法的 Shadowsocks；成员 2 的 SS2022 密钥不是 base64、成员 3 的 2022-blake3-aes-256-gcm 配 16 字节密钥，" +
            "运行模式下都被跳过（SS_KEY_BASE64、SS_KEY_LENGTH），测速与导出只建主节点",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-ss2022-good"))
        node(
            2,
            shadowsocks(
                "golden-bug001-ss2022-b64", server = "bug001-ss2022-b64.example.com",
                method = "2022-blake3-aes-128-gcm", password = Fx.SS2022_KEY_NOT_BASE64,
            ),
        )
        node(
            3,
            shadowsocks(
                "golden-bug001-ss2022-length", server = "bug001-ss2022-length.example.com",
                method = "2022-blake3-aes-256-gcm", password = Fx.SS2022_KEY,
            ),
        )
    }
    scenario(
        "bug001-selector-bad-certificate",
        "选择器：成员 2 的 Trojan 自定义证书、成员 3 的 Hysteria 2 自定义 CA 都是读不出证书的 PEM，运行模式下都被跳过" +
            "（TLS_CERTIFICATE），消息里没有证书原文",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-cert-good"))
        node(
            2,
            trojan("golden-bug001-cert-trojan", server = "bug001-cert-trojan.example.com")
                .tls(sni = "bug001-cert-trojan.example.com", certificates = Fx.CERT_PEM_BAD),
            core = CORE_SING_BOX,
        )
        node(
            3,
            hysteria2(
                "golden-bug001-cert-hy2", server = "bug001-cert-hy2.example.com", sni = "bug001-cert-hy2.example.com",
                ca = Fx.CERT_PEM_BAD,
            ),
        )
    }
    scenario(
        "bug001-selector-bad-ech",
        "选择器：成员 2 的 VMess ECH 内联配置含非 base64 字符，运行模式下被跳过（TLS_ECH_CONFIG）",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-ech-good"))
        node(
            2,
            vmess("golden-bug001-ech-vmess", server = "bug001-ech-vmess.example.com")
                .tls(sni = "bug001-ech-vmess.example.com").ech(Fx.ECH_CONFIG_BAD),
            core = CORE_SING_BOX,
        )
    }
    scenario(
        "bug001-selector-bad-ssh",
        "选择器：三个 SSH 成员，私钥读不出来 / 加密私钥没填口令 / host key 读不出来，运行模式下都被跳过" +
            "（SSH_PRIVATE_KEY、SSH_PRIVATE_KEY_PASSPHRASE、SSH_HOST_KEY）",
    ) {
        // 用户名不用默认的 golden：选择器里节点名就是 tag，golden 成了名字的子串，日志脱敏对账（GoldenLogRedactionTest）会误判
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-ssh-good"))
        node(
            2,
            ssh(
                "golden-bug001-ssh-key", server = "bug001-ssh-key.example.com", username = "golden-user",
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY, privateKey = Fx.SSH_PRIVATE_KEY_BAD,
            ),
        )
        node(
            3,
            ssh(
                "golden-bug001-ssh-passphrase", server = "bug001-ssh-passphrase.example.com", username = "golden-user",
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY, privateKey = Fx.SSH_PRIVATE_KEY, passphrase = "",
            ),
        )
        node(
            4,
            ssh(
                "golden-bug001-ssh-hostkey", server = "bug001-ssh-hostkey.example.com", username = "golden-user",
                hostKey = Fx.SSH_HOST_KEY_BAD,
            ),
        )
    }
    scenario(
        "bug001-selector-bad-wireguard",
        "选择器：成员 2 的 WireGuard 私钥只有 31 字节、成员 3 的对端公钥不是 base64，运行模式下都被跳过" +
            "（WG_PRIVATE_KEY、WG_PEER_PUBLIC_KEY）",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-wg-good"))
        node(
            2,
            wireguard(
                "golden-bug001-wg-private", server = "bug001-wg-private.example.com", privateKey = Fx.WG_PRIVATE_KEY_SHORT,
            ),
        )
        node(
            3,
            wireguard(
                "golden-bug001-wg-peer", server = "bug001-wg-peer.example.com",
                peerPublicKey = Fx.WG_PEER_PUBLIC_KEY_NOT_BASE64,
            ),
        )
    }
    scenario(
        "bug001-selector-bad-custom-json",
        "选择器：成员 2 的自定义出站 JSON 多一个 sing-box 不认识的键，运行模式下被跳过（DECODE，带字段路径）",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-json-good"))
        node(
            2,
            shadowsocks("golden-bug001-json-unknown-key", server = "bug001-json-unknown-key.example.com")
                .customOutbound("""{"golden_unknown_key":1}"""),
        )
    }
    scenario(
        "bug001-selector-custom-resolver",
        "选择器：成员 2 的自定义出站 JSON 写 domain_resolver 指向配置里的 dns-remote，不被跳过（libcore 把它改指占位 DNS 再试建，" +
            "防止误杀），运行模式下留在选择器里",
    ) {
        group(1, selector = true)
        node(1, shadowsocks("golden-bug001-resolver-good"))
        node(
            2,
            shadowsocks("golden-bug001-resolver-custom", server = "bug001-resolver-custom.example.com")
                .customOutbound("""{"domain_resolver":"dns-remote"}"""),
        )
    }
    scenario(
        "bug001-chain-member-bad",
        "选择器：成员 4 是链 [合法 Shadowsocks → 证书读不出来的 Trojan]，出口那一跳试建失败，整条链作为成员被跳过" +
            "（TLS_CERTIFICATE，诊断的原因不以成员名开头）",
    ) {
        group(1, selector = true)
        group(2)
        node(1, shadowsocks("golden-bug001-chain-good"))
        node(2, shadowsocks("golden-bug001-chain-first", server = "bug001-chain-first.example.com"), group = 2)
        node(
            3,
            trojan("golden-bug001-chain-trojan", server = "bug001-chain-trojan.example.com")
                .tls(sni = "bug001-chain-trojan.example.com", certificates = Fx.CERT_PEM_BAD),
            group = 2, core = CORE_SING_BOX,
        )
        chain(4, 2, 3, name = "golden-bug001-chain")
    }
    scenario(
        "bug001-rule-target-bad",
        "路由规则的目标节点证书读不出来（TLS_CERTIFICATE）：运行与导出模式下目标被跳过、规则按出站不存在处理，测速不带规则",
    ) {
        node(1, shadowsocks("golden-bug001-rule-main"))
        node(
            2,
            trojan("golden-bug001-rule-trojan", server = "bug001-rule-trojan.example.com")
                .tls(sni = "bug001-rule-trojan.example.com", certificates = Fx.CERT_PEM_BAD),
            core = CORE_SING_BOX,
        )
        rule(1, outbound = 2) { domains = "domain:bug001-rule.example.org" }
    }
    scenario(
        "bug001-front-proxy-bad",
        "选择器分组的前置代理是 SS2022 密钥不是 base64 的节点（SS_KEY_BASE64）：前置在每个成员的链里，选中的节点也起不来，" +
            "三种模式都整次失败",
    ) {
        group(1, selector = true, front = 10)
        group(2)
        node(1, shadowsocks("golden-bug001-front-main"))
        node(2, shadowsocks("golden-bug001-front-member", server = "bug001-front-member.example.com"))
        node(
            10,
            shadowsocks(
                "golden-bug001-front-bad", server = "bug001-front-bad.example.com",
                method = "2022-blake3-aes-128-gcm", password = Fx.SS2022_KEY_NOT_BASE64,
            ),
            group = 2,
        )
    }
    single("bug001-main-bad-certificate", "主节点的 Trojan 自定义证书读不出来：三种模式都整次失败", core = CORE_SING_BOX) {
        trojan("golden-bug001-main-bad-cert", server = "bug001-main-cert.example.com")
            .tls(sni = "bug001-main-cert.example.com", certificates = Fx.CERT_PEM_BAD)
    }
    single("bug001-main-bad-wireguard", "主节点的 WireGuard 私钥只有 31 字节：三种模式都在启动前整次失败") {
        wireguard("golden-bug001-main-bad-wg", server = "bug001-main-wg.example.com", privateKey = Fx.WG_PRIVATE_KEY_SHORT)
    }
}

// K2（XHTTP 传输）。Xray 的 run -test 在采集时校验每份合并配置，所以这里的成功场景同时验证生成的 xhttpSettings 能被内置 Xray 接受。
// 拒绝类场景（参数已丢失、手动 sing-box、Vision / Mux.Cool 冲突）在三种模式下都应整次失败，报错文本钉住能力表的用词
private fun ScenarioTable.k2Xhttp() {
    single("k2-vless-xhttp-none-empty-host", "VLESS xhttp，无 TLS、host 为空：Xray 的 xhttpSettings.host 用服务器地址补上（否则 Host 头是映射地址）") {
        vless("golden-k2-vless-none").xhttp(path = "/golden-xhttp")
    }
    single("k2-vless-xhttp-tls-extra", "VLESS xhttp + TLS，显式 host 与 mode（stream-up），extra 带 headers、xPaddingBytes、xmux") {
        vless("golden-k2-vless-tls").tls(sni = "vless.example.com", alpn = "h2")
            .xhttp(
                host = "cdn.example.org",
                path = "/golden-xhttp",
                mode = "stream-up",
                extra = """{"headers":{"X-Golden":"1"},"xPaddingBytes":"100-1000","noSSEHeader":true,""" +
                    """"xmux":{"maxConcurrency":"16-32","cMaxReuseTimes":0,"hMaxRequestTimes":"600-900"}}""",
            )
    }
    single("k2-vless-xhttp-reality-auto", "VLESS xhttp + REALITY，mode auto，走 Xray（REALITY 只由 Xray 定义）") {
        vless("golden-k2-vless-reality").reality().xhttp(path = "/golden-xhttp")
    }
    single("k2-vmess-xhttp-none", "VMess xhttp，无 TLS，自动选核走 Xray") {
        vmess("golden-k2-vmess-none").xhttp(host = "xhttp.example.org", path = "/golden-xhttp", mode = "packet-up")
    }
    single("k2-trojan-xhttp-tls", "Trojan xhttp + TLS，mode stream-one，自动选核走 Xray") {
        trojan("golden-k2-trojan-tls").tls(sni = "trojan.example.com")
            .xhttp(path = "/golden-xhttp", mode = "stream-one")
    }
    single("k2-xhttp-alpn-h3", "VLESS xhttp + TLS，ALPN 恰好是 h3：Xray 的 tlsSettings.alpn 原样为 [h3]（经回环验证后才放行）") {
        vless("golden-k2-alpn-h3").tls(sni = "vless.example.com", alpn = "h3").xhttp(path = "/golden-xhttp")
    }
    single("k2-xhttp-ipv6-none", "VLESS xhttp，无 TLS、host 为空、IPv6 服务器：host 补成带方括号的服务器地址") {
        vless("golden-k2-ipv6", server = "2001:db8::60").xhttp(path = "/golden-xhttp")
    }
    single("k2-xhttp-parameters-lost", "存量 xhttp 节点（旧版本只存了 type，path 为空）：参数已丢失，应报错（XHTTP_PARAMETERS_LOST）") {
        vless("golden-k2-lost").tls(sni = "vless.example.com").transport("xhttp")
    }
    single("k2-xhttp-manual-sing-box", "VLESS xhttp 手动指定 sing-box：sing-box 没有 XHTTP 传输，应拒绝", core = CORE_SING_BOX) {
        vless("golden-k2-manual-sb").tls(sni = "vless.example.com").xhttp(path = "/golden-xhttp")
    }
    single("k2-xhttp-vision", "VLESS xhttp + REALITY + Vision 流控：Xray 不能在 XHTTP 上跑 Vision，应拒绝（XRAY_XHTTP_VISION）") {
        vless("golden-k2-vision", flow = FLOW_VISION).reality().xhttp(path = "/golden-xhttp")
    }
    single("k2-xhttp-mux-cool", "VLESS xhttp + TLS + Mux.Cool：Xray 不能同开，应拒绝（XRAY_XHTTP_MUX_COOL）") {
        vless("golden-k2-mux-cool").tls(sni = "vless.example.com").xhttp(path = "/golden-xhttp").mux(type = MUX_COOL, concurrency = 4)
    }

    // 选择器与链里的 xhttp 节点：成员 / 跳走 Xray，合并进同一份 Xray 配置
    scenario("k2-selector-xhttp-members", "选择器：xhttp 成员（Xray）正常构建，参数已丢失的 xhttp 成员被预检跳过；选中内核成员") {
        group(1, selector = true)
        node(1, vmess("golden-k2-sel-vmess").ws())
        node(2, vless("golden-k2-sel-xhttp").tls(sni = "vless.example.com").xhttp(path = "/golden-xhttp", mode = "packet-up"))
        node(3, vmess("golden-k2-sel-lost").transport("xhttp"))
    }
    scenario("k2-selector-main-xhttp", "选择器：选中 xhttp 成员（Xray）") {
        group(1, selector = true)
        node(1, vmess("golden-k2-selmain-vmess").ws())
        node(2, vless("golden-k2-selmain-xhttp").reality().xhttp(path = "/golden-xhttp"))
        main = 2
    }
    scenario("k2-chain-xhttp-first", "链：第一跳是 xhttp（Xray），出口 sing-box") {
        node(2, vless("golden-k2-chain-xhttp").tls(sni = "vless.example.com").xhttp(path = "/golden-xhttp"))
        node(3, vmess("golden-k2-chain-exit").ws())
        chain(1, 2, 3)
    }
    scenario("k2-chain-xhttp-exit", "链：出口是 xhttp（Xray），第一跳 sing-box") {
        node(2, vmess("golden-k2-chain-first").ws())
        node(3, trojan("golden-k2-chain-xhttp-exit").tls(sni = "trojan.example.com").xhttp(path = "/golden-xhttp"))
        chain(1, 2, 3)
    }
}
