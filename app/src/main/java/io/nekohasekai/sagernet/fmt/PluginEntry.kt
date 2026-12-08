package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet

enum class PluginEntry(
    val pluginId: String,
    val displayName: String,
    /** 插件包托管的 GitHub Releases 页面 */
    val downloadLink: String,
) {
    TrojanGo(
        "trojan-go-plugin",
        SagerNet.application.getString(R.string.action_trojan_go),
        "https://github.com/SagerNet/SagerNet/releases?q=trojan-go-plugin"
    ),
    MieruProxy(
        "mieru-plugin",
        SagerNet.application.getString(R.string.action_mieru),
        "https://github.com/MatsuriDayo/plugins/releases?q=mieru"
    ),
    NaiveProxy(
        "naive-plugin",
        SagerNet.application.getString(R.string.action_naive),
        "https://github.com/MatsuriDayo/plugins/releases?q=naive"
    ),
    Hysteria(
        "hysteria-plugin",
        SagerNet.application.getString(R.string.action_hysteria),
        "https://github.com/MatsuriDayo/plugins/releases?q=Hysteria"
    ),
    ;

    companion object {
        fun find(name: String): PluginEntry? = entries.firstOrNull { it.pluginId == name }
    }

}
