package io.nekohasekai.sagernet.fmt.trojan

import io.nekohasekai.sagernet.fmt.isLinkFlagTrue
import io.nekohasekai.sagernet.fmt.v2ray.parseDuckSoft
import io.nekohasekai.sagernet.ktx.withHttpScheme
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun parseTrojan(server: String): TrojanBean {

    val link = server.withHttpScheme().toHttpUrlOrNull()
        ?: error("invalid trojan link")

    return TrojanBean().apply {
        parseDuckSoft(link)
        link.queryParameter("allowInsecure")
            ?.apply { if (isLinkFlagTrue()) allowInsecure = true }
        link.queryParameter("peer")?.apply { if (this.isNotBlank()) sni = this }
    }

}
