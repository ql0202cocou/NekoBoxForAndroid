package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean

// 按 id 造节点实体的共用夹具：name、地址、端口都由 id 推出，用例的断言依赖这些取值，改动前先查各调用点。
// userOrder 默认等于 id；groupId 默认 1
object EntityFixtures {

    fun socks(id: Long, groupId: Long = 1, userOrder: Long = id) =
        ProxyEntity(id = id, groupId = groupId, userOrder = userOrder).putBean(SOCKSBean().apply {
            name = "socks-$id"
            serverAddress = "192.0.2.$id"
            serverPort = 1080
            initializeDefaultValues()
        })

    // VLESS + TLS，没有证书指纹；core 为 null 时自动选核。reality 为真时带 REALITY（自动选核走 Xray），
    // 为假时是普通 TLS（自动选核走 sing-box）
    fun vless(
        id: Long,
        groupId: Long = 1,
        core: Int? = null,
        reality: Boolean = true,
        userOrder: Long = id,
        port: Int = 443,
    ) = ProxyEntity(id = id, groupId = groupId, userOrder = userOrder)
        .apply { if (core != null) this.core = core }
        .putBean(VMessBean().apply {
            name = "vless-$id"
            serverAddress = "x$id.example.com"
            serverPort = port
            uuid = "00000000-0000-0000-0000-0000000000%02x".format(id)
            alterId = -1
            initializeDefaultValues()
            security = "tls"
            sni = "x$id.example.com"
            if (reality) {
                realityPubKey = CoreTestNodes.REALITY_KEY
                realityShortId = CoreTestNodes.SHORT_ID
            }
        })

    // hysteria 1 的微信视频伪装走插件核心（sing-box 不支持）；withCa 为真时带 CA，试生成配置要写 CA 临时文件
    fun hysteria(id: Long, groupId: Long = 1, ports: String = "8443", withCa: Boolean = false) =
        ProxyEntity(id = id, groupId = groupId, userOrder = id).putBean(HysteriaBean().apply {
            name = "hy1-$id"
            protocolVersion = 1
            serverAddress = "hy$id.example.com"
            serverPorts = ports
            initializeDefaultValues()
            protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
            if (withCa) caText = "-----BEGIN CERTIFICATE-----\nfake-$id\n-----END CERTIFICATE-----"
        })

    fun trojanGo(id: Long, groupId: Long = 1, port: Int = 4443) =
        ProxyEntity(id = id, groupId = groupId, userOrder = id).putBean(TrojanGoBean().apply {
            name = "trojan-go-$id"
            serverAddress = "t$id.example.org"
            serverPort = port
            password = "fake-password"
            initializeDefaultValues()
        })

    // members 按用户填写的顺序：首个是最先拨号的一跳
    fun chain(id: Long, vararg members: Long, groupId: Long = 1, userOrder: Long = id) =
        ProxyEntity(id = id, groupId = groupId, userOrder = userOrder).putBean(ChainBean().apply {
            name = "chain-$id"
            proxies = members.toList()
            initializeDefaultValues()
        })

    fun rule(id: Long, outbound: Long) =
        RuleEntity(id = id, name = "rule-$id", userOrder = id, enabled = true, domains = "r$id.example.com", outbound = outbound)
}
