package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteriaPorts
import io.nekohasekai.sagernet.fmt.hysteria.singlePortOrNull
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.splitHostPort
import io.nekohasekai.sagernet.ktx.usableNameservers
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.plugin.PluginManager
import moe.matsuri.nb4a.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

const val TAG_MIXED = "mixed-in"

// 不映射的外核跳（hysteria 1 插件）解析服务器域名用的本机 DNS 入站，见 ConfigBuild.applyPluginDns
const val TAG_PLUGIN_DNS = "plugin-dns-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

// 本构建对外提供的 Clash API 地址。面板只会把 API 密钥交给这个确切的 host:port，
// 不会交给别处，所以两边必须读同一个常量。
const val CLASH_API_LISTEN = "$LOCALHOST:9090"

// buildConfig 自己生成的标签的形状（g-<entryId>、c-<chainId>-…）；
// 用户起的配置名若匹配这个形状，就会和生成的标签撞名。
private val GENERATED_TAG_SHAPE = Regex("g-\\d+|c-\\d+.*")

// sing-box 1.14 去掉了旧的 DNS 服务器地址格式：按 sing-box 1.13 内部升级的同样方式换成带类型的服务器。
// parseNumeric 解析数字地址字面量（不是数字地址时返回 null），由构建的平台适配对象提供
private fun makeDnsServer(address: String, tag: String, parseNumeric: (String) -> InetAddress?): DNSServerOptions {
    fun DNSServerOptions.setAuthority(authority: String) {
        val invalid = "Invalid DNS server authority"
        require(authority.isNotBlank() && authority.none { it.isWhitespace() || it in "/?#@" }) { invalid }
        val (host, portText) = authority.splitHostPort()
            ?: throw IllegalArgumentException(invalid)
        // 带方括号表示这是 IPv6 字面量；只有不带方括号的才允许 host 里保留冒号。
        if (authority.startsWith("[")) {
            require(':' in host && parseNumeric(host) != null) { invalid }
        } else {
            require(':' !in host || parseNumeric(host) != null) { invalid }
        }
        require(host.isNotBlank() && '[' !in host && ']' !in host) { invalid }
        server = host
        if (portText != null) {
            server_port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException(invalid)
        }
    }

    return DNSServerOptions().apply {
        this.tag = tag
        if (!address.contains("://")) {
            when (address) {
                "local" -> type = "local"
                else -> {
                    type = "udp"
                    setAuthority(address)
                }
            }
            return@apply
        }
        val rest = address.substringAfter("://")
        when (val scheme = address.substringBefore("://")) {
            "tcp", "udp", "tls", "quic" -> {
                type = scheme
                setAuthority(rest)
            }

            "https", "h3" -> {
                type = scheme
                setAuthority(rest.substringBefore("/"))
                if (rest.contains("/")) {
                    path = "/" + rest.substringAfter("/")
                }
            }

            // 这里特意没有 dhcp：libcore 没注册 dhcp 传输（没有 with_dhcp 标签，
            // 见 box_include.go），映射它只会把清楚的构建错误变成看不出原因的 box 启动失败
            // 地址的用户信息、主机、路径都可能带令牌：报错只给 scheme，且只在它是可显示的短值时
            else -> throw Exception("unsupported DNS server scheme: ${scheme.takeIf { SHOWABLE_VALUE.matches(it) } ?: VALUE_NOT_SHOWN}")
        }
    }
}

class ConfigBuildResult(
    var config: String,
    // 构建登记的每条链上走外核的节点与它们的运行时数据，外核运行计划只从这里得到（ExternalRunPlan.from）
    val externalChains: List<ExternalChainRecord>,
    var mainEntId: Long,
    // 流量统计关联：登记统计的出站 tag → 节点 id、各节点的初始累计、规则出站；只读，见 TrafficBindings
    val traffic: TrafficBindings,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    // "outbound[2]" / "endpoint[0]" -> 节点名，按最终配置里的位置记录；见 withBoxErrorProfileName
    val boxIndexNames: Map<String, String> = emptyMap(),
    // 节点出站 / 端点的 tag -> 节点名
    val boxTagNames: Map<String, String> = emptyMap(),
    // 构建中收集到的诊断，提示由调用方生成；见 configBuildNotices
    val diagnostics: List<ConfigBuildDiagnostic> = emptyList(),
    // 本次构建的本机 socks 凭据：sing-box 里接入站支持认证的外核的 socks 出站都带它，外核运行计划
    // （ExternalRunPlan.from）把同一个值交给这些外核的入站。没有这样的跳实例时为 null
    val localAuth: LocalSocksAuth? = null,
    // 构建时随 ConfigSettings 采集的外核设置：成员检查的试生成用的就是它，组装、启动外核也用它（运行、测速、导出）。
    // 完整配置节点不采集设置，为 null，它也没有外核跳实例
    val externalCoreSettings: ExternalCoreSettings? = null,
    // 统计关联里的节点有 hysteria faketcp（以 root 运行）：VpnService 要放行 root uid
    val needsRootUidBypass: Boolean = false,
    // 本次构建里 REALITY 且跑在 sing-box 上的节点，按提交的次序、每个节点一项；只读，见 withRealityHint
    val realityOnSingBox: List<RealityOnSingBox> = emptyList(),
    // 只含实际加入选择器的成员；路由目标可与成员共用标签，但不能成为当前节点。
    val selectorMemberTags: Map<Long, String> = emptyMap(),
) {
    // 单跳链与成员可复用同一个出站。核心只回 tag，优先保留用户已选中的别名；
    // 从外部面板切换且没有匹配别名时，取最小 id，避免依赖 HashMap 的遍历顺序。
    fun profileIdForTag(tag: String, preferredId: Long): Long? =
        preferredId.takeIf { selectorMemberTags[it] == tag }
            ?: selectorMemberTags.asSequence().filter { it.value == tag }.minOfOrNull { it.key }

    // 组装与启动外核用的设置；只在有外核跳实例时调用（那时一定有）
    fun requireExternalCoreSettings(): ExternalCoreSettings =
        checkNotNull(externalCoreSettings) { "this config build captured no external core settings" }

    // 写日志前按值遮蔽本次构建的本机 socks 凭据（与格式、键名无关）；按键名的脱敏另外照常做
    fun redactLocalAuth(text: String): String = localAuth?.redact(text) ?: text

    // 打印配置时先按值遮本机 socks 凭据，再按键名脱敏。
    fun loggableConfig(): String = Util.redactConfig(redactLocalAuth(config))
    fun loggableExternalConfig(text: String): String = Util.redactExternalConfig(redactLocalAuth(text))

    // 运行日志、启动校验与测速报错共用的脱敏：输出离开子进程时、报错存进测速结果前都走这里。先按值遮本机凭据，
    // 避免凭据恰与字段名相同时先改写键名、漏掉其值；反查密码只改了真密码的末位，也不能进入日志。
    fun externalOutputRedactor(externalConfigs: List<String>): (String) -> String {
        val values = Util.secretValueRedactor(listOf(config) + externalConfigs)
        val auth = localAuth
        val wrongPassword = auth?.withWrongPassword()?.password
        return { text ->
            val masked = if (wrongPassword == null) text else auth.redact(text.replace(wrongPassword, "***"))
            values(Util.redactSecrets(masked))
        }
    }
}

private val BOX_INDEX_ERROR = Regex("initialize ((?:outbound|endpoint)\\[\\d+])")
private val BOX_TAG_ERROR = Regex("(?:outbound|endpoint)/[^\\[\\s]+\\[")

// sing-box 报错里的出站 / 端点在界面上认不出来，换成节点名：创建阶段只报
// "initialize outbound[序号]"，启动阶段报 "start outbound/vless[g-23]" 这类内部 tag。
// 对不上的（direct / selector、自定义配置里的出站）以及 tag 本身就是节点名的原样返回
fun ConfigBuildResult.withBoxErrorProfileName(e: Exception): Exception {
    val message = e.message ?: return e
    val name = BOX_INDEX_ERROR.find(message)?.let { boxIndexNames[it.groupValues[1]] }
        ?: BOX_TAG_ERROR.find(message)?.let { match ->
            // 节点名可能含 "]"（如 "[IPLC] 香港"），不能用正则截取 tag，逐个比对已知 tag；
            // 取最长的，免得 "a" 抢走 "a]b"
            val rest = message.substring(match.range.last + 1)
            boxTagNames.entries.filter { rest.startsWith(it.key + "]") }.maxByOrNull { it.key.length }
                ?.takeIf { it.key != it.value }?.value
        }
        ?: return e
    return ProfileBuildException(name, e)
}

// 构建里一个 REALITY 且跑在 sing-box 上的节点。xrayConflicts 是能力表对「Xray 能否完整承载它」的冲突
// （coreConflicts），空表示可以改用 Xray（手动选了 sing-box 的节点才可能为空：自动选核时 REALITY 优先 Xray）
class RealityOnSingBox(val profileId: Long, val name: String, val xrayConflicts: List<Conflict>)

// sing-box 的 REALITY 客户端在服务端没认出它时报这一句（vendored sing-box common/tls/client.go 的
// errRealityVerificationFailed，由 reality_client.go 返回；libcore 的金丝雀测试钉住）。错误外面还有 Go http.Client 等的包装，按子串匹配
private const val REALITY_VERIFICATION_FAILED = "reality verification failed"

// 带了 REALITY 提示的测速错误，cause 是原来的异常
class RealityHintException(message: String, cause: Exception) : Exception(message, cause)

// 测速报 REALITY 握手失败时补一句提示：Xray v26.9.8 起的服务端要求 X25519MLKEM768，两个核心都只在指纹模板带它时提供
// （ios、edge、qq 等不带）；sing-box 的 REALITY 客户端还固定自报 1.8.2，服务端的 minClientVer 高于它就拒绝
// （NEKO.md 的「接受上游行为」）。同一句报错也可能是公钥、shortId 填错或时间偏差，所以只说「可能」。
// Xray 自报自身版本，能完整承载的节点建议改核心；不能改用 Xray 的列出冲突字段。错误里没有出站 tag，
// 认不出是哪一跳：本次构建里有多个这样的节点时全部列出，不猜。消息不含这一句或构建里没有这样的节点时原样返回同一个对象。
// 只用于测速（TestInstance、BaseService.urlTest）；运行时的连接失败只进日志，不经过这里
fun ConfigBuildResult.withRealityHint(e: Exception): Exception {
    val message = e.message ?: return e
    if (realityOnSingBox.isEmpty() || !message.contains(REALITY_VERIFICATION_FAILED)) return e
    val cause = "the server may require X25519MLKEM768, which only fingerprints such as chrome, firefox or safari offer, " +
        "or a minClientVer above 1.8.2, the version the sing-box REALITY client reports"
    fun RealityOnSingBox.advice() = if (xrayConflicts.isEmpty()) {
        "profile \"$name\" can run on Xray, which reports its own version: set its core to Xray"
    } else {
        "profile \"$name\" cannot run on Xray: " + xrayConflicts.joinToString("; ") { it.fieldText() }
    }
    val hint = realityOnSingBox.singleOrNull()?.let { "$cause; ${it.advice()}" }
        ?: ("$cause; it is not known which of these REALITY profiles on sing-box failed: " +
            realityOnSingBox.joinToString(" | ") { it.advice() })
    return RealityHintException("$message. Hint: $hint", e)
}

// 某个节点的数据让构建失败：消息前加上节点名，否则分组里节点一多，用户看不出该改哪个
class ProfileBuildException(val profileName: String, cause: Throwable) :
    IllegalArgumentException("$profileName: ${cause.readableMessage}", cause)

// 配置无法保持语义地导出：不是坏节点，不能通过跳过成员或规则目标把导出变成成功。
// 逐跳检查仍由 withProfileName 包上节点名，planOrSkip 必须保留这个失败。
class ConfigExportException(message: String) : IllegalArgumentException(message)

// 把 block 抛出的异常包成 ProfileBuildException。已带节点名的不重复包；
// 缺插件保持原样，BaseService / 测试按类型识别它来引导安装插件；采集范围之外的输入不是节点的错，也不包
inline fun <T> withProfileName(bean: AbstractBean, block: () -> T): T = try {
    block()
} catch (e: ProfileBuildException) {
    throw e
} catch (e: PluginManager.PluginNotFoundException) {
    throw e
} catch (e: ConfigInputScopeException) {
    throw e
} catch (e: Exception) {
    throw ProfileBuildException(bean.displayName(), e)
}

// 构建的外壳：从设置、数据库与包名采集输入（captureConfigInput，见 ConfigInputAndroid.kt），连同本次构建的平台适配
// 对象交给纯构建入口；插件状态不在这里采集，由构建经平台按需查询。完整配置节点照旧先直接返回、不采集；
// 之后才检查 forTest / forExport 不能同时为真（ConfigBuildMode.of），顺序与以前一致。
// diagnostics 是诊断收集器：构建抛异常时调用方仍能从中拿到已收集的部分，
// 成功时 ConfigBuildResult.diagnostics 是同样的内容。newLocalAuth 生成本次构建的本机 socks 凭据，
// 只在第一个需要它的跳实例处调用一次（见 ConfigBuildResult.localAuth）；测试可传固定的生成方式
fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false,
    diagnostics: MutableList<ConfigBuildDiagnostic> = ArrayList(),
    newLocalAuth: () -> LocalSocksAuth = LocalSocksAuth::random,
): ConfigBuildResult {
    if (proxy.isFullConfig()) return fullConfigResult(proxy)
    val mode = ConfigBuildMode.of(forTest, forExport)
    return buildConfig(captureConfigInput(proxy, mode), diagnostics, newLocalAuth)
}

// 纯构建入口：只消费 input，不读设置、数据库、包名与插件状态，也不改调用方的对象（主节点从 input.main 新建）。
// diagnostics、newLocalAuth 同上
fun buildConfig(
    input: ConfigInput,
    diagnostics: MutableList<ConfigBuildDiagnostic> = ArrayList(),
    newLocalAuth: () -> LocalSocksAuth = LocalSocksAuth::random,
): ConfigBuildResult {
    val proxy = input.main.newEntity()
    if (proxy.isFullConfig()) return fullConfigResult(proxy)
    return ConfigBuild(input, proxy, diagnostics, newLocalAuth).build()
}

// 完整配置节点的配置原样运行，没有外核
private fun fullConfigResult(proxy: ProxyEntity) = ConfigBuildResult(
    (proxy.requireBean() as ConfigBean).config,
    listOf(),
    proxy.id, //
    trafficBindingsOf(mapOf(TAG_PROXY to listOf(proxy)), null), //
    mapOf(proxy.id to TAG_PROXY), //
    -1L,
    needsRootUidBypass = needsRootUidBypass(mapOf(TAG_PROXY to listOf(proxy))),
)

// 完整配置型自定义节点（ConfigBean.type == 0）：整份配置原样运行，只能单独使用
internal fun ProxyEntity.isFullConfig() =
    type == TYPE_CONFIG && (requireBean() as ConfigBean).type == 0

// 普通构建（运行模式）得到的 ConfigBuildResult.selectorGroupId：只取决于节点所在分组。完整配置节点同 buildConfig
// 开头的分支为 -1，其余与 ConfigBuild 同一个判断（selectorGroupOf），分组读一次数据库。
// canReloadSelector 用它判断能否原地切换，不必为此构建整份配置
fun selectorGroupIdOf(proxy: ProxyEntity): Long {
    if (proxy.isFullConfig()) return -1L
    return selectorGroupOf(SagerDatabase.groupDao.getById(proxy.groupId), ConfigBuildMode.RUN)?.id ?: -1L
}

// 一次配置构建。下面的状态由 build() 依次运行的各段共用；每段原是以前单个 buildConfig 函数里的一截，
// 函数体保持原样，只是捕获的局部变量变成了属性。填 sing-box 选项的段写成 MyOptions 的扩展，读起来与在原来的
// MyOptions().apply 里一样。输入只来自 input（设置、数据快照、包名 UID、平台能力），不读 DataStore、DAO、
// PackageCache、插件，也不改调用方的对象；proxy 是从 input.main 新建的主节点，整次构建只此一份。
// 不碰 Android 运行环境，有两处例外，在 Android 上的行为与以前相同，只是不在「JVM 上可执行」的保证之内：
// 损坏数据的报错消息（类型是链而 bean 为空的行，requireBean 的消息经 displayType 取界面字符串）；
// NekoBean 的反序列化（用 org.json，JSON 损坏时调 Logs）
private class ConfigBuild(
    input: ConfigInput,
    val proxy: ProxyEntity,
    val diagnostics: MutableList<ConfigBuildDiagnostic>,
    val newLocalAuth: () -> LocalSocksAuth,
) {

    val settings = input.settings
    val data = input.data
    val platform = input.platform
    val packageUids = input.packageUids
    val forTest = input.mode == ConfigBuildMode.TEST
    val forExport = input.mode == ConfigBuildMode.EXPORT

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    private val trafficMappingInbounds = LinkedHashSet<String>()
    val tagMap = LinkedHashMap<Long, String>()
    private var selectorMemberTags: Map<Long, String> = emptyMap()
    val globalOutbounds = HashMap<Long, String>()
    val selectorNames = HashSet<String>()
    // 配置名若和内置出站标签同名，就会撞名
    val reservedSelectorTags = setOf(TAG_PROXY, TAG_DIRECT, TAG_BYPASS, TAG_BLOCK)
    // 全局「允许不安全」：影响 sing-box 出站的 TLS 与选核（needExternal 等）
    val globalAllowInsecure = settings.globalAllowInsecure
    val group = data.group(proxy.groupId)

    // 警告只记日志
    private val warn: (String) -> Unit = { platform.warn(it) }

    // 一次构建的插件查询，按插件记住结果（见 PluginQueries）
    private val plugins = PluginQueries(platform, diagnostics::recordPluginConflict)

    // 一次构建的 sing-box 试建，按（种类，JSON）记住结论（见 SingBoxTrials）
    private val trials = SingBoxTrials(platform)

    fun selectorName(name_: String): String {
        // 配置名若和自动生成的标签（g-<entryId>、c-<chainId>-…）同名，就会撞名；
        // 要先破坏这个形状——只追加 "-N" 的话，"c-<数字>" 前缀永远还在
        val base = if (name_.matches(GENERATED_TAG_SHAPE)) "p-$name_" else name_
        var name = base
        var count = 0
        while (selectorNames.contains(name) || name in reservedSelectorTags) {
            count++
            name = "$base-$count"
        }
        selectorNames.add(name)
        return name
    }

    // 规划链用的输入（见 planChain）：快照、主分组、设置里的全局「允许不安全」、本次构建的插件查询、sing-box 试建与警告
    private val planContext = ChainPlanContext(data, proxy.groupId, group, globalAllowInsecure, plugins, trials, warn, forExport, platform::interfaceIndex)

    val extraRules = if (forTest) listOf() else data.enabledRules()

    // 按快照记下的数据源顺序建规则目标的出站
    val extraProxies =
        if (forTest) mapOf() else data.ruleTargets(ruleTargetIds(extraRules, proxy.id)).associateBy { it.id }
    // 成员建成 selector 出站的分组；为 null 时建单条链（测速与导出总是这样）。判断见 selectorGroupOf
    val selectorGroup = selectorGroupOf(group, input.mode)
    val buildSelector = selectorGroup != null
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    // 分组级 nameserver：用它解析本分组节点的服务器域名，
    // 多个地址（一行一个）按顺序使用，前一个失败才退到下一个。
    // forTest 也遵从它：伪造的节点域名可能只能通过它解析。
    val groupNameservers = group?.proxyServerNameserver.usableNameservers(platform::parseNumericAddress)
    val groupNsDomains = LinkedHashSet<String>()
    // 一开始就解析一次：下面的 DNS 服务器 / 规则与提交各跳时绑定的出站 domain_resolver（commitHop）都只能
    // 引用解析成功的服务器。makeDnsServer 解析不了的地址不能拖垮整次构建，跳过它、保留其余的。
    // （日志只记异常类名：DoH 路径里可能带 token）
    val groupDnsServers = groupNameservers.mapIndexedNotNull { index, address ->
        runCatching {
            makeDnsServer(address, "dns-group-$index", platform::parseNumericAddress).apply {
                // 同样不设 detour（见 dns-direct）：1.14 默认直接拨号，
                // 而绕到空的 direct 出站会让 box 启动时就挂掉
                domain_resolver = "dns-local"
            }
        }.getOrElse {
            platform.warn(
                "Skip unsupported group nameserver at index $index: ${it.javaClass.simpleName}"
            )
            null
        }
    }
    // 仅 libcore 有的 neko-sequential 传输：把分组 nameserver 按顺序串起来，
    // 以 dns-direct 作最后兜底
    val groupSequentialTag = "dns-node-${proxy.groupId}"
    val isVPN = settings.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && settings.allowAccess) "0.0.0.0" else LOCALHOST
    // 每行一个 DNS 服务器，跳过空行和 # 注释
    fun dnsLines(text: String) = text.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val remoteDns = dnsLines(settings.remoteDns)
    val directDNS = dnsLines(settings.directDns)
    val enableDnsRouting = settings.enableDnsRouting
    val useFakeDns = settings.enableFakeDns && !forTest
    val needSniff = settings.trafficSniffing > 0
    val externalChains = ArrayList<ExternalChainRecord>()
    // 本次构建的本机 socks 凭据，第一个需要它的跳实例处生成，之后共用；见 ConfigBuildResult.localAuth
    var localAuth: LocalSocksAuth? = null
    // 本机 DNS 入站（applyPluginDns）的端口，第一个需要它的跳实例处分配，之后共用；没有这样的跳实例时为 null
    var pluginDnsPort: Int? = null
    // 经本机 DNS 入站解析、且该走分组 DNS 的服务器域名（本组的域名节点，见 resolvesThroughGroupDns）
    val pluginDnsGroupDomains = LinkedHashSet<String>()
    // 每个节点出站 / 端点的 tag -> 节点名，build() 末尾按最终配置换算成 boxIndexNames
    val hopNames = HashMap<String, String>()
    // 节点 id -> REALITY 且跑在 sing-box 上的节点，提交链时从各跳的选核判定登记；见 ConfigBuildResult.realityOnSingBox
    val realityOnSingBox = LinkedHashMap<Long, RealityOnSingBox>()
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else settings.ipv6Mode

    // IPv6 模式对应的 sing-box domain strategy；模式值越界时为 null
    val ipv6Strategy = when (ipv6Mode) {
        IPv6Mode.DISABLE -> "ipv4_only"
        IPv6Mode.ENABLE -> "prefer_ipv4"
        IPv6Mode.PREFER -> "prefer_ipv6"
        IPv6Mode.ONLY -> "ipv6_only"
        else -> null
    }

    // DNS 服务器没单独设置 strategy 时按 IPv6 模式取
    fun autoDnsDomainStrategy(s: String): String? = s.ifEmpty { null } ?: ipv6Strategy

    // sing-box 1.14 没有服务器级别的 strategy（旧 DNS 格式已移除）：
    // final 服务器的 strategy 成为 DNS 默认值（见下文），其余的
    // 由路由到各服务器的规则动作携带。
    val directStrategy = autoDnsDomainStrategy(settings.domainStrategy("dns-direct"))
    val remoteStrategy = autoDnsDomainStrategy(settings.domainStrategy("dns-remote"))
    val defaultServerDomainStrategy = settings.domainStrategy("server")

    fun build(): ConfigBuildResult {
        val options = MyOptions().apply {
            applyLogAndClashApi()
            dns = DNSOptions().apply {
                servers = mutableListOf()
                rules = mutableListOf()
            }
            buildInbounds()
            initRoute()
            buildOutbounds()
            applyUserRules()
            buildDns()
            applyBuiltinRules()
            applyGroupNameserver()
            applyPluginDns()
            // 与 applyLogAndClashApi 排除 secret 同理：导出配置会被分享，
            // 不能混入本机全局自定义配置
            if (!forTest && !forExport) _hack_custom_config = settings.globalCustomConfig
        }
        val configMap = options.asMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson)
        return ConfigBuildResult(
            gson.toJson(configMap),
            externalChains,
            proxy.id,
            trafficBindingsOf(trafficMap, configMap, trafficMappingInbounds),
            tagMap,
            selectorGroup?.id ?: -1L,
            boxIndexNames(configMap),
            hopNames,
            diagnostics.toList(),
            localAuth,
            settings.externalCore,
            needsRootUidBypass = needsRootUidBypass(trafficMap),
            realityOnSingBox = realityOnSingBox.values.toList(),
            selectorMemberTags = selectorMemberTags,
        )
    }

    // 必须在自定义配置合并之后取位置：合并可能增删出站，sing-box 报的是最终配置里的序号
    private fun boxIndexNames(configMap: Map<String, Any?>): Map<String, String> {
        val names = HashMap<String, String>()
        for (kind in arrayOf("outbound", "endpoint")) {
            (configMap["${kind}s"] as? List<*>)?.forEachIndexed { index, item ->
                val tag = (item as? Map<*, *>)?.get("tag") as? String ?: return@forEachIndexed
                hopNames[tag]?.let { names["$kind[$index]"] = it }
            }
        }
        return names
    }

    private fun MyOptions.applyLogAndClashApi() {
        // 导出不写控制接口：导出的配置会被分享，不能带本机的 secret，而 sing-box 的 Clash API 遇到空 secret 不做认证
        //（experimental/clashapi/server.go），原样运行时本机任何进程都能经回环端口读连接列表、切换节点
        if (!forTest && !forExport && settings.enableClashAPI) experimental = ExperimentalOptions().apply {
            clash_api = ClashAPIOptions().apply {
                external_controller = CLASH_API_LISTEN
                external_ui = "../files/yacd"
                // secret 由外壳在运行模式开了 Clash API 时取得（为空时生成并写回）
                secret = checkNotNull(settings.clashApiSecret) { "clash api secret was not captured" }
            }
        }

        log = LogOptions().apply {
            level = when (settings.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }
    }

    private fun MyOptions.buildInbounds() {
        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                stack = when (settings.tunImplementation) {
                    TunImplementation.GVISOR -> "gvisor"
                    TunImplementation.SYSTEM -> "system"
                    else -> "mixed"
                }
                endpoint_independent_nat = true
                mtu = settings.mtu
                address = when (ipv6Mode) {
                    IPv6Mode.DISABLE -> listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                    IPv6Mode.ONLY -> listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    else -> listOf(
                        VpnService.PRIVATE_VLAN4_CLIENT + "/28",
                        VpnService.PRIVATE_VLAN6_CLIENT + "/126"
                    )
                }
            })
            inbounds.add(Inbound_MixedOptions().apply {
                type = "mixed"
                tag = TAG_MIXED
                listen = bind
                listen_port = settings.mixedPort
            })
        }
    }

    private fun MyOptions.initRoute() {
        outbounds = mutableListOf()
        endpoints = mutableListOf()

        // 初始化路由对象
        route = RouteOptions().apply {
            auto_detect_interface = true
            // 默认出口显式指向 proxy，不依赖出站顺序（sing-box 未指定时取首个普通出站，端点不在其中）。
            // 节点与全局自定义 JSON 在之后合并，自带 route.final 时以它为准；
            // 用 "+outbounds" 前插的出站不会因此成为默认出口
            final_ = TAG_PROXY
            rules = mutableListOf()
            rule_set = mutableListOf()
            // 给所有没有显式解析器的拨号方（跨分组的链成员、endpoint、自定义 JSON 出站）兜底，
            // 取代 sing-box 以后可能移除的、已弃用的「经 DNS 规则解析」路径。
            // 导出时特意不加：原版 sing-box 1.14 对没有解析器的出站仍会走保留下来的
            // DNS 规则，这样分组 nameserver 的回退得以保留。
            if (!forExport) default_domain_resolver = DomainResolveOptions().apply {
                server = "dns-direct"
                if (!forTest) strategy = defaultServerDomainStrategy
            }
        }
    }

    // 提交一条链时一跳交给下一跳的状态。
    //
    // 隐含不变量：linkHop 在 index > 0 分支读 pastOutbound /
    // pastMappingInbound，其安全依赖「commitHop 因 linkHop 返回 null
    // 而提前返回（needGlobal 命中已构建的全局 outbound）只可能发生在
    // index == profileList.lastIndex 那一跳」——lastIndex 之后没有下一跳，
    // 这些字段不会再被读取；中间跳若提前返回，下一跳读到的是上一跳的状态
    // 或直接未初始化。修改 needGlobal 的置真条件时必须保住这条不变量
    // （commitChain 也据此只对最后一跳判断复用、不给它分端口）。
    private class ChainState(val chainId: Long, val entity: ProxyEntity, val profileList: List<ProxyEntity>) {
        val chainTag = "c-$chainId"
        // 这条链出口的 tag，linkHop 在 index 0 处定
        var chainTagOut = ""
        // 这条链上走外核的节点，按跳的顺序登记
        val externalHops = ArrayList<ExternalHopRecord>()
        lateinit var pastOutbound: SingBoxOption
        var pastEntity: ProxyEntity? = null
        // 上一跳的映射入站 tag；上一跳没有映射入站（内部核心、不能映射的外核）时为 null，经 detour 接
        var pastMappingInbound: String? = null
    }

    // 经映射的外核跳：映射入站的端口与它转去的服务器
    private class MappedPort(val mapping: HopMapping, val port: Int)

    // 外核跳在提交开头分到的本机 socks 端口与凭据（核心的入站不认证时为 null），经映射的另有映射端口，
    // 不映射、自己解析服务器域名的另有解析服务器（本机 DNS 入站，见 needsPluginDns）
    private class HopSockets(
        val localPort: Int,
        val localAuth: LocalSocksAuth?,
        val mapped: MappedPort?,
        val serverResolver: ExternalServerResolver?,
    )

    // 提交一条规划好的链（两段式的第二段，见 planChain）。先按跳的顺序把端口与凭据要齐：每跳先本机 socks 端口、
    // 后本机 DNS 入站端口或映射端口（见 allocateSockets），复用已建全局出站的那一跳（只可能是最后一跳）不要；之后才写：
    // 定 tag、接线（linkHop），写出站 / 入站 / 路由规则，登记外核跳数据与 trafficMap。分端口（platform.newPort）与生成
    // 凭据是这里仅有的会失败的调用，都在第一处写入之前：失败时这条链什么都没写。例外是本次构建共用的凭据与本机 DNS
    // 入站端口：同一条链里前面的跳已经要到并记下它、后面的跳才分端口失败时，它留在构建状态里（整次构建随即失败，没有后果）
    private fun MyOptions.commitChain(chainId: Long, plan: ChainPlan): String {
        val entity = plan.entity
        val profileList = plan.hops.map { it.entity }
        val chainTrafficList = plan.trafficList()

        // 与 linkHop 里 existing 的判断相同：全局出站只在最后一跳登记，这条链写到最后一跳之前不会改它
        val reusesLast = globalOutbounds[profileList.last().id] != null
        val sockets = plan.hops.mapIndexed { index, hop ->
            if (index == plan.hops.lastIndex && reusesLast) null else allocateSockets(hop)
        }

        val chain = ChainState(chainId, entity, profileList)
        plan.hops.forEachIndexed { index, hop -> commitHop(chain, index, hop, sockets[index]) }
        // 每条链登记一条（没有外核节点的也是），序号即链在全部已建链里的序号
        externalChains.add(ExternalChainRecord(chain.externalHops.toList()))
        plan.hops.forEach(::recordRealityOnSingBox)

        trafficMap[chain.chainTagOut] = chainTrafficList
        return chain.chainTagOut
    }

    // 选核判定选中 sing-box 的 REALITY 跳（同一节点在几条链里只记第一次）；复用的最后一跳在第一次提交时已记过
    private fun recordRealityOnSingBox(hop: HopPlan) {
        val decision = hop.choice.decision
        val requirements = hop.choice.requirements
        if (decision !is CoreDecision.Selected || decision.core != DialCore.SING_BOX) return
        if (requirements.tls != TlsMode.REALITY) return
        realityOnSingBox.getOrPut(hop.entity.id) {
            RealityOnSingBox(hop.entity.id, hop.bean.displayName(), coreConflicts(DialCore.XRAY, requirements))
        }
    }

    // 外核跳的端口与凭据，内部核心跳为 null。凭据与本机 DNS 入站的端口整次构建只各要一次，在第一个需要它的跳实例处；
    // 出错时同以前一样包上这一跳的节点名。一跳之内的次序：本机 socks 端口 → 凭据 → 本机 DNS 入站端口 → 映射端口
    //（后两者不会同在一跳）
    private fun allocateSockets(hop: HopPlan): HopSockets? {
        val core = hop.core as? HopCore.External ?: return null
        return withProfileName(hop.bean) {
            val localPort = platform.newPort()
            // 外核的入站要求认证时带上本次构建的凭据；外核一侧由运行计划从登记里取同一个值
            val auth = if (core.needsLocalAuth) {
                localAuth ?: newLocalAuth().also { localAuth = it }
            } else null
            val resolver = if (needsPluginDns(hop.bean, core)) {
                ExternalServerResolver("udp", LOCALHOST, pluginDnsPort ?: platform.newPort().also { pluginDnsPort = it })
            } else null
            HopSockets(localPort, auth, core.mapping?.let { MappedPort(it, platform.newPort()) }, resolver)
        }
    }

    // 不映射、服务器写域名的外核跳，核心声明配置里写构建给的解析服务器（hysteria 1 插件）：插件自己的默认解析在 Android 上
    // 解析不了，改经 sing-box 的本机 DNS 入站（applyPluginDns）。导出不用：导出的插件配置拿到别处运行，用那里的系统解析
    private fun needsPluginDns(bean: AbstractBean, core: HopCore.External) =
        !forExport && core.takesServerResolver && bean.serverAddress.isNotBlank() && !bean.serverAddress.isIpAddress()

    // 写一跳：只有写入与不会失败的计算，会失败的都已在规划里做过，端口与凭据在 sockets 里
    private fun MyOptions.commitHop(chain: ChainState, index: Int, hop: HopPlan, sockets: HopSockets?) {
        val proxyEntity = hop.entity
        val bean = hop.bean

        // 只收本组自己的节点：resolveChain() 还会带进分组的前置 / 落地与跨分组的链成员，
        // 这些节点的域名不该拿去问本组（常是私有、分区解析的）DNS
        if (groupNameservers.isNotEmpty() &&
            proxyEntity.groupId == proxy.groupId &&
            bean.serverAddress.isNotBlank() && !bean.serverAddress.isIpAddress()
        ) {
            groupNsDomains += bean.serverAddress
        }

        val tagOut = linkHop(chain, index, proxyEntity) ?: return
        // 外核跳的端口在 commitChain 开头已分好；没分的只有复用的最后一跳，它在上面 linkHop 处已返回
        val core = hop.core
        val currentOutbound = when (core) {
            // 外核：sing-box 经本机 socks 出站连它
            is HopCore.External -> localSocksOutbound(checkNotNull(sockets))
            // 内部核心：出站已在规划时建好；一条链里只有第一个开了多路复用的内部核心跳带 multiplex（规划时已定）
            is HopCore.Internal -> core.outbound.apply {
                if (core.multiplex != null) _hack_config_map["multiplex"] = core.multiplex
            }
        }

        // 内部与外核共用
        currentOutbound.apply {
            if (hop.udpOverTcp) {
                _hack_config_map["udp_over_tcp"] = udpOverTcpOption(hop.bean)
            }

            chain.pastEntity?.requireBean()?.apply {
                // 上一跳的服务器域名直连解析，免得解析请求经它自己绕回来
                if (defaultServerDomainStrategy != "" && !serverAddress.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$serverAddress")
                }
            }
            // 内部核心跳在自己的出站上绑分组 DNS（resolvesThroughGroupDns）。外核跳的本机 socks 出站拨的是
            // 127.0.0.1，服务器域名经映射时在映射入站上解析（addMappingInbound），不映射时由外核经本机 DNS 入站解析
            //（下面登记的 serverResolver）。用户的自定义 JSON 在这之后合并，自带 domain_resolver 时以它为准
            if (core is HopCore.Internal && resolvesThroughGroupDns(proxyEntity, bean)) {
                _hack_config_map["domain_resolver"] = DomainResolveOptions().apply {
                    server = groupSequentialTag
                    if (!forTest) strategy = defaultServerDomainStrategy
                }
            }

            _hack_config_map["tag"] = tagOut

            _hack_custom_config = bean.customOutboundJson
        }

        var mappingInbound: String? = null
        if (core is HopCore.External) {
            val socks = checkNotNull(sockets)
            // 拨号目标：经映射的加映射入站；不映射的（不能映射的节点、hysteria 1 免映射的最先拨号的一跳）外核自己拨服务器
            val target = socks.mapped?.let {
                mappingInbound = addMappingInbound(chain, index, proxyEntity, bean, it)
                ExternalDialTarget.Mapped(it.port)
            } ?: ExternalDialTarget.Direct
            // 不映射的跳由外核经本机 DNS 入站解析服务器域名，本组域名节点的查询在那里走分组 DNS（applyPluginDns）
            if (socks.serverResolver != null && resolvesThroughGroupDns(proxyEntity, bean)) {
                pluginDnsGroupDomains += bean.serverAddress
            }
            chain.externalHops += ExternalHopRecord(
                proxyEntity.id, bean, core.core, socks.localPort, target, socks.localAuth, socks.serverResolver,
            )
        }

        hopNames[tagOut] = bean.displayName()
        // sing-box 1.13 起 wireguard 是端点，它的 tag 照样能当出站引用
        if (currentOutbound is SingBoxOptions.Endpoint) {
            endpoints.add(currentOutbound)
        } else {
            outbounds.add(currentOutbound)
        }
        chain.pastOutbound = currentOutbound
        chain.pastEntity = proxyEntity
        chain.pastMappingInbound = mappingInbound
    }

    // sing-box 连外核本机 socks 入站的出站，外核的入站要求认证时带上本次构建的凭据
    private fun localSocksOutbound(socks: HopSockets) = Outbound_SocksOptions().apply {
        type = "socks"
        server = LOCALHOST
        server_port = socks.localPort
        socks.localAuth?.let { auth ->
            username = auth.username
            password = auth.password
        }
    }

    // 域名解析：本组自己的域名节点经分组 DNS 的有序链（neko-sequential 传输）解析，其余拨号器都回落到
    // route.default_domain_resolver。导出不用：neko-sequential 只有 libcore 有，原版 sing-box 1.14
    // 仍经保留下来的 dns-group-N 规则解析出站与映射入站的目标
    private fun resolvesThroughGroupDns(proxyEntity: ProxyEntity, bean: AbstractBean) =
        !forExport && groupDnsServers.isNotEmpty() && proxyEntity.groupId == proxy.groupId &&
            bean.serverAddress.isNotBlank() && !bean.serverAddress.isIpAddress()

    // 经映射的外核跳的映射入站：外核的流量要经它出去，才能用已 protect 的 socket。返回入站的 tag
    private fun MyOptions.addMappingInbound(
        chain: ChainState, index: Int, proxyEntity: ProxyEntity, bean: AbstractBean, mapped: MappedPort,
    ): String {
        val inboundTag = "${chain.chainTag}-mapping-${proxyEntity.id}"
        // 映射入站只转发到一个端口：Hysteria 1 的端口跳跃在这一跳不生效，提示用户（同一节点在几条链里只记一次）
        if (bean is HysteriaBean && parseHysteriaPorts(bean.serverPorts).singlePortOrNull() == null &&
            diagnostics.none { it is ConfigBuildDiagnostic.PortHoppingOff && it.profileId == proxyEntity.id }
        ) {
            diagnostics += ConfigBuildDiagnostic.PortHoppingOff(proxyEntity.id, bean.displayName())
        }
        inbounds.add(Inbound_DirectOptions().apply {
            type = "direct"
            listen = LOCALHOST
            listen_port = mapped.port
            tag = inboundTag

            override_address = mapped.mapping.address
            override_port = mapped.mapping.port

            // 本组域名节点的服务器域名在这里经分组 DNS 解析。resolve 不终止匹配，必须排在把入站交出去的规则之前
            //（下面的 direct 规则，或下一跳 linkHop 加的链规则）；之后交给 direct 还是链上的下一跳都按解析出的
            // IP 拨号，与内部核心跳绑 domain_resolver 一致（有 detour 也先在本机解析）
            if (resolvesThroughGroupDns(proxyEntity, bean)) {
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = listOf(tag)
                    action = "resolve"
                    _hack_config_map["server"] = groupSequentialTag
                    if (!forTest) _hack_config_map["strategy"] = defaultServerDomainStrategy
                })
            }

            // 最先拨号的一跳没有链规则接到它、它也不是出站，入站要显式路由到 direct
            if (index == chain.profileList.lastIndex) {
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = listOf(tag)
                    outbound = TAG_DIRECT
                })
            }
        })
        trafficMappingInbounds += inboundTag
        return inboundTag
    }

    // 确定这一跳的出站标签，并把上一跳接到它上面；若这一跳是更早已构建的
    // 全局出站则返回 null，没有东西需要再构建。
    private fun MyOptions.linkHop(chain: ChainState, index: Int, proxyEntity: ProxyEntity): String? {
        val profileList = chain.profileList
        val chainTag = chain.chainTag
        // tagOut：某个配置对应的 v2ray 出站标签
        // profile2（入口）（全局）  标签 g-(id)
        // profile1                  标签 (chainTag)-(id)
        // profile0（出口）          标签 (chainTag)-(id) / 单节点："proxy"
        var tagOut = "$chainTag-${proxyEntity.id}"

        // 同一节点在链中出现两次时，保留基础名的两跳会生成同名 outbound，
        // sing-box 直接拒绝整个配置；给第二次起的出现追加序号。首尾跳随后
        // 会被改名（proxy / selector 显示名 / g-(id)），不受此影响
        if (profileList.subList(0, index).any { it.id == proxyEntity.id }) {
            tagOut += "-$index"
        }

        // needGlobal：是否只能有一个（全局出站）？
        var needGlobal = false

        // 第一个配置（链的入口）设为全局
        if (index == profileList.lastIndex) {
            needGlobal = true
            tagOut = "g-" + proxyEntity.id
            bypassDNSBeans += proxyEntity.requireBean()
        }

        // 最后一个配置（链的出口）设为 "proxy"
        if (chain.chainId == 0L && index == 0) {
            tagOut = TAG_PROXY
        }

        // selector 的可读名称：用正在构建的那个配置，
        // 而不是 profileList[0]（设了落地代理时它是分组的落地代理）
        if (buildSelector && index == 0) {
            tagOut = selectorName(chain.entity.requireBean().displayName())
        }

        // 更早构建过的入口跳保留它已有的全局标签（主配置是 "proxy"，
        // selector 成员是显示名）：必须在下面的链规则之前先解析出来，
        // 否则上一跳会 detour 到一个永远不会输出的 g-<id>，
        // sing-box 因 "dependency[g-N] not found" 拒绝启动
        val existing = if (needGlobal) globalOutbounds[proxyEntity.id] else null
        if (existing != null) tagOut = existing

        // 链规则
        if (index > 0) {
            // 上一跳有映射入站的经路由规则接过来，其余（内部核心、不能映射的外核）经 detour
            val pastMappingInbound = chain.pastMappingInbound
            if (pastMappingInbound != null) {
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = listOf(pastMappingInbound)
                    outbound = tagOut
                })
            } else {
                // 自 sing-box 1.13 起 wireguard 是 endpoint，但 endpoint 选项内嵌了
                // DialerOptions，所以 detour 的用法和出站一样
                // （构建器从不设置 listen_port，设了的话 sing-box 会拒绝带 detour 的配置）
                chain.pastOutbound._hack_config_map["detour"] = tagOut
            }
        } else {
            // index == 0 表示链里最后一个配置 / 不是链
            chain.chainTagOut = tagOut
        }

        // 到这里 tagOut 已确定；更早构建过的跳不会再输出一次
        if (existing != null) return null
        if (needGlobal) globalOutbounds[proxyEntity.id] = tagOut
        return tagOut
    }

    // 选择器成员 / 路由规则目标规划每一跳之后另做的检查（主节点不做）：外核节点经运行时同一个组装入口试生成一次
    // 配置（probeExternalHop），再确认插件可用（导出不需要装插件）。NekoBean 没有 ExternalCore，与 BoxInstance.init
    // 一样跳过
    private fun checkMemberHop(hop: HopPlan) {
        val external = hop.core as? HopCore.External ?: return
        val core = external.core ?: return
        val mapped = external.mapping != null
        val probed = Triple(hop.entity.id, core.pluginId, mapped)
        if (probed !in probedHops) {
            probeExternalHop(hop, core, mapped, needsPluginDns(hop.bean, external), settings.externalCore, platform::createTempFile)
            probedHops += probed
        }
        if (!forExport) plugins.requireAvailable(core.pluginId)
    }

    // 试生成通过的外核跳（节点 id、插件、是否映射）。结果只取决于节点、外核与本次构建的设置，而分组的前置 / 落地节点出现在
    // 每个成员的链里，不必逐条重复生成；失败的不记，每次照常报
    private val probedHops = HashSet<Triple<Long, String, Boolean>>()

    // 规划一个根节点的链。选择器成员 / 路由规则目标每跳另做 checkMemberHop，规划失败时跳过并告警、记诊断，返回 null，
    // 不拖垮整份配置；规划不写任何输出，跳过的成员什么都不留下。用户选中的节点不另做检查、出错照常整次失败——
    // 那是用户明确要用的。采集缺漏与配置导出限制都不能靠跳过节点处理，整次构建失败
    private fun planOrSkip(entity: ProxyEntity): ChainPlan? {
        if (entity.id == proxy.id) return planChain(entity, planContext)
        return try {
            planChain(entity, planContext, ::checkMemberHop)
        } catch (e: ConfigInputScopeException) {
            throw e
        } catch (e: Exception) {
            if (e is ConfigExportException || e is ProfileBuildException && e.cause is ConfigExportException) throw e
            platform.warn("profile ${entity.id} skipped", e)
            // bean 损坏时取名字也会抛（可能正是跳过的原因），退回节点 id，跳过与诊断照常进行
            val name = try {
                entity.requireBean().displayName()
            } catch (_: IllegalStateException) {
                "profile ${entity.id}"
            }
            // 出错的就是这个成员本身时，消息已以它的名字开头；链成员里出错的另有其名
            diagnostics += ConfigBuildDiagnostic.ProfileSkipped(
                entity.id, name, e.readableMessage, e is ProfileBuildException && e.profileName == name
            )
            null
        }
    }

    // 已作为别的链里最先拨号的一跳建过全局 outbound（globalOutbounds 在
    // profileList.lastIndex 处填入）的节点：只在它单独成链（所在分组没有前置 /
    // 落地）时直接复用那个 g-<id>，重建会让 outbound/inbound tag 重复、sing-box
    // 拒绝整份配置。有前置 / 落地时裸的 g-<id> 不经过它们，要提交整条链：
    // linkHop 会复用已建的 g-<id>，并在外面接上前置 / 落地。链有几跳取规划的结果
    private fun MyOptions.reuseOrCommitChain(id: Long, plan: ChainPlan): String {
        val reused = globalOutbounds[id]?.takeIf { plan.hops.size == 1 } ?: return commitChain(id, plan)
        // 中间跳成为规则目标或选择器成员时，也需要统计直接路由到它的用户流量。
        // 映射回流由 tracker 按本次生成的入站集合排除，不会因此重复计数。
        trafficMap.putIfAbsent(reused, plan.trafficList())
        return reused
    }

    // 链上登记流量的节点。按 id 去重并保持顺序：HashSet<ProxyEntity> 会把两个完全相同的实体并成一个
    // （被并掉的节点的流量写不回数据库），遍历顺序也不定
    private fun ChainPlan.trafficList() = (hops.map { it.entity } + entity).distinctBy { it.id }

    private fun MyOptions.buildOutbounds() {
        // 构建出站
        val selectorGroup = selectorGroup
        if (selectorGroup != null) {
            val list = data.profilesByGroup(selectorGroup.id)
            list.forEach {
                // 完整配置型成员不是出站，塞进来会让整份配置被拒；选中它时
                // selectorGroupIdOf 为 -1，走重启、由 buildConfig 开头单独运行
                // 缺失的自定义 bean 交给 planOrSkip，与其它损坏成员走相同诊断。
                if (it.configBean != null && it.isFullConfig()) return@forEach
                val plan = planOrSkip(it) ?: return@forEach
                // 每个成员都要记进 tagMap：profileTagMap 驱动选择器切换，缺了它
                // 连接中选这个成员会解析成空 tag、什么都不做。中间跳只有链内 tag，
                // 照常单独建一个全局 outbound，让它仍可选、可被路由规则引用
                tagMap[it.id] = reuseOrCommitChain(it.id, plan)
            }
            selectorMemberTags = tagMap.toMap()
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = selectorMemberTags[proxy.id]
                // 出口节点同时也是分组成员的链，经 globalOutbounds 去重后映射到
                // 该成员的标签——只列一次
                outbounds = selectorMemberTags.values.distinct()
            })
        } else {
            commitChain(0, planChain(proxy, planContext))
        }
        // 路由规则目标的出站
        extraProxies.forEach { (key, p) ->
            // 已作为选择器成员建过的先查 tagMap：重建会让前置多跳链的中间跳
            // 重名，sing-box 拒绝整份配置；tagMap 也会被改成不在选择器里的 tag，
            // 连接中选它不生效。中间跳没有可复用的全局 tag，单独建一个，不能丢掉
            // 这条路由规则
            if (tagMap[key] != null) return@forEach
            // 规划失败的目标跳过：规则随之落入「出站不存在」告警
            val plan = planOrSkip(p) ?: return@forEach
            tagMap[key] = reuseOrCommitChain(key, plan)
        }

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds.add(Outbound().apply {
            tag = freedom
            type = "direct"
        })
    }

    private fun MyOptions.applyUserRules() {
        for (rule in extraRules) applyUserRule(rule)

        // 对 rule_set tag 去重
        if (route.rule_set != null) {
            route.rule_set = route.rule_set.distinctBy { it.tag }
        }
    }

    private fun MyOptions.applyUserRule(rule: RuleEntity) {
        // UID 由外壳在读取事务之后解析好（PackageCache），这里只查表；没解析过的包名是采集的缺漏，整次构建失败
        val uidList = rule.packages.map {
            if (it !in packageUids) throw ConfigInputScopeException("package $it is not in the config input")
            packageUids[it]?.takeIf { uid -> uid >= 1000 }
        }.toHashSet().filterNotNull()
        // 填了应用却一个 uid 都解析不到（已卸载 / 无效包名）时整条跳过：下面只在
        // uidList 非空时写 user_id，带 domain / ip 等其他条件的规则（及其 DNS 规则）
        // 会扩大到所有应用。先于下面「需要 VPN」的诊断判断，一条规则最多一条诊断
        if (rule.packages.isNotEmpty() && uidList.isEmpty()) {
            platform.warn("rule ${rule.displayName()}: none of its apps are installed, skipped")
            diagnostics += ConfigBuildDiagnostic.RuleAppsNotInstalled(rule.id, rule.displayName())
            return
        }
        // 每条规则记一次，不按包名逐个记
        if (!isVPN && rule.packages.isNotEmpty()) {
            diagnostics += ConfigBuildDiagnostic.RuleNeedsVpn(rule.id, rule.displayName())
        }
        val ruleSets = mutableListOf<RuleSet>()

        val ruleObj = Rule_DefaultOptions().apply {
            if (uidList.isNotEmpty()) user_id = uidList
            var domainList: List<String>? = null
            if (rule.domains.isNotBlank()) {
                domainList = rule.domains.listByLineOrComma()
                makeSingBoxRule(domainList, false)
            }
            if (rule.ip.isNotBlank()) {
                makeSingBoxRule(rule.ip.listByLineOrComma(), true)
            }

            if (rule_set != null) generateRuleSet(rule_set, ruleSets)

            fun parsePorts(text: String, what: String) = parseRulePorts(text)
                ?: error("invalid $what port in rule ${rule.displayName()}")
            if (rule.port.isNotBlank()) {
                parsePorts(rule.port, "dst").let { (p, r) -> port = p; port_range = r }
            }
            if (rule.sourcePort.isNotBlank()) {
                parsePorts(rule.sourcePort, "src").let { (p, r) -> source_port = p; source_port_range = r }
            }
            if (rule.network.isNotBlank()) {
                network = listOf(rule.network)
            }
            if (rule.source.isNotBlank()) {
                source_ip_cidr = rule.source.listByLineOrComma()
            }
            if (rule.protocol.isNotBlank()) {
                protocol = rule.protocol.listByLineOrComma()
            }

            fun makeDnsRuleObj(): DNSRule_DefaultOptions {
                return DNSRule_DefaultOptions().apply {
                    if (uidList.isNotEmpty()) user_id = uidList
                    domainList?.let { makeSingBoxRule(it) }
                }
            }

            when (rule.outbound) {
                -1L -> {
                    userDNSRuleList += makeDnsRuleObj().apply {
                        server = "dns-direct"
                        strategy = directStrategy
                    }
                }

                0L -> {
                    if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                        server = "dns-fake"
                        strategy = "ipv4_only"
                        inbound = listOf("tun-in")
                    }
                    userDNSRuleList += makeDnsRuleObj().apply {
                        server = "dns-remote"
                        strategy = remoteStrategy
                    }
                }

                -2L -> {
                    userDNSRuleList += makeDnsRuleObj().apply {
                        action = "predefined"
                        rcode = "NOERROR"
                    }
                }
            }

            outbound = when (val outId = rule.outbound) {
                0L -> TAG_PROXY
                -1L -> TAG_BYPASS
                -2L -> TAG_BLOCK
                // 选中的节点只在单条链时就是 proxy；选择器模式下 proxy 是选择器本身，切换后会换成别的成员，
                // 指向这个节点的规则要用它作为成员的 tag
                else -> if (outId == proxy.id && !buildSelector) TAG_PROXY else tagMap[outId] ?: ""
            }

            _hack_custom_config = rule.config
        }

        if (!ruleObj.checkEmpty()) {
            if (ruleObj.outbound.isNullOrBlank()) {
                diagnostics += ConfigBuildDiagnostic.RuleOutboundMissing(rule.id, rule.displayName(), rule.outbound)
            } else {
                // block 改用新的写法
                if (ruleObj.outbound == TAG_BLOCK) {
                    ruleObj.outbound = null
                    ruleObj.action = "reject"
                }
                route.rules.add(ruleObj)
                route.rule_set.addAll(ruleSets)
            }
        }
    }

    private fun MyOptions.buildDns() {
        // 为链入口的配置做绕过查找（Bypass Lookup）
        bypassDNSBeans.forEach {
            var serverAddr = it.serverAddress

            if (it is ConfigBean) {
                var config = mutableMapOf<String, Any>()
                config = gson.fromJson(it.config, config.javaClass)
                config["server"]?.apply {
                    serverAddr = toString()
                }
            }

            if (!serverAddr.isIpAddress()) {
                domainListDNSDirectForce.add("full:${serverAddr}")
            }
        }

        remoteDns.forEach {
            var address = it
            if (address.contains("://")) {
                address = address.substringAfter("://")
            }
            "https://$address".toHttpUrlOrNull()?.apply {
                if (!host.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$host")
                }
            }
        }

        dns.servers.add(DNSServerOptions().apply {
            type = "local"
            tag = "dns-local"
            detour = TAG_DIRECT
        })

        dns.servers.add(makeDnsServer(
            directDNS.firstOrNull() ?: throw Exception("No direct DNS, check your settings!"),
            "dns-direct", platform::parseNumericAddress
        ).apply {
            // sing-box 1.14：不设 detour 的 typed DNS 服务器用自己的 dialer
            // 直连，正是这里要的；显式 detour 到空的 direct 出站反而会让整个
            // box 启动失败（"detour to an empty direct outbound makes no sense"）
            domain_resolver = "dns-local"
        })

        // urlTest 一律使用直连 DNS
        if (!forTest) dns.servers.add(makeDnsServer(
            remoteDns.firstOrNull() ?: throw Exception("No remote DNS, check your settings!"),
            "dns-remote", platform::parseNumericAddress
        ).apply {
            // 远程 DNS 必须经隧道出去，同 1.14 之前走默认出站的行为：1.14 会让它
            // 直连（见 dns-direct），所以 detour 到代理出站。代理出站不会是空的
            // direct 出站，上面那条启动时检查不受影响
            detour = TAG_PROXY
            domain_resolver = "dns-direct"
        })

        dns.final_ = if (forTest) "dns-direct" else "dns-remote"
        // final 服务器的 strategy 成为 DNS 默认值（见 directStrategy）
        dns.strategy = if (forTest) directStrategy else remoteStrategy

        // dns 对象里的用户规则
        if (enableDnsRouting) {
            userDNSRuleList.forEach {
                if (!it.checkEmpty()) dns.rules.add(it)
            }
        }
    }

    private fun MyOptions.applyBuiltinRules() {
        if (forTest) {
            dns.rules = mutableListOf()
        } else {
            // 内置 DNS 规则，排在映射入站的规则之后：映射入站把目的地改写成外核跳的服务器再路由
            //（direct 入站的 override），服务端口为 53 时会被当成 DNS 截走。
            // 那些规则由 buildOutbounds 先加，此时正好是列表开头、只按映射入站匹配的一段
            val mappingRules = route.rules.takeWhile { rule ->
                val inbound = (rule as? Rule_DefaultOptions)?.inbound
                !inbound.isNullOrEmpty() && inbound.all { it in trafficMappingInbounds }
            }.size
            route.rules.add(mappingRules, Rule_DefaultOptions().apply {
                protocol = listOf("dns")
                action = "hijack-dns"
            })
            route.rules.add(mappingRules, Rule_DefaultOptions().apply {
                port = listOf(53)
                action = "hijack-dns"
            })
            // 旧的入站字段在 sing-box 1.13 已移除：
            // sniff / domain_strategy 迁移成置顶的规则动作。
            // 「解析目标地址」同样排在映射入站的规则之后：映射入站的目的地是外核跳的服务器，要与内部核心跳一样按
            // 服务器地址策略（及分组 DNS）解析，不能先按 IPv6 模式查一次——resolve 失败会直接拒绝连接
            if (settings.resolveDestination) route.rules.add(mappingRules, Rule_DefaultOptions().apply {
                action = "resolve"
                // 越界的 IPv6 模式按默认的 prefer_ipv4
                _hack_config_map["strategy"] = ipv6Strategy ?: "prefer_ipv4"
            })
            if (needSniff) route.rules.add(0, Rule_DefaultOptions().apply {
                action = "sniff"
            })
            if (settings.bypassLanInCore) {
                route.rules.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            }
            // 同一条 default 规则里的源地址与目的地址条件是「且」的关系。
            // 所以拆成独立的规则，才能拒绝任一方向的组播 / 保留地址流量。
            route.rules.add(Rule_DefaultOptions().apply {
                ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                action = "reject"
            })
            route.rules.add(Rule_DefaultOptions().apply {
                source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                action = "reject"
            })
            // FakeDNS 对象
            if (useFakeDns) {
                dns.servers.add(DNSServerOptions().apply {
                    type = "fakeip"
                    tag = "dns-fake"
                    inet4_range = "198.18.0.0/15"
                    inet6_range = "fc00::/18"
                })
                dns.rules.add(DNSRule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    server = "dns-fake"
                    strategy = "ipv4_only"
                    disable_cache = true
                })
            }
            // 避免回环：有了 route.default_domain_resolver 之后，拨号方的解析
            // 不再走 DNS 规则，所以这条规则在应用内已经是死规则。
            // 导出时保留它：原版 sing-box 1.14 仍通过 DNS 规则解析出站。
            if (forExport) dns.rules.add(0, DNSRule_DefaultOptions().apply {
                outbound = mutableListOf("any")
                server = "dns-direct"
                strategy = directStrategy
            })
            // 强制绕过（始终是最靠前的 DNS 规则）
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns.rules.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                    strategy = directStrategy
                })
            }
        }
    }

    private fun MyOptions.applyGroupNameserver() {
        // 分组的节点解析 DNS：本组节点的服务器域名用它解析，多台按顺序尝试。
        // 用户被劫持的查询走下面的 DNS 规则（neko 规则 fallback）；出站解析则绑定
        // neko-sequential 传输（见 commitHop）。forTest 同样保留：节点域名
        // 解析不了测试就拨不出去。解析不了的地址在 groupDnsServers 里已跳过
        if (groupDnsServers.isNotEmpty() && groupNsDomains.isNotEmpty()) {
            dns.servers.addAll(groupDnsServers)
            if (!forExport) dns.servers.add(DNSServerOptions().apply {
                type = "neko-sequential"
                tag = groupSequentialTag
                servers = groupDnsServers.map { it.tag } + "dns-direct"
            })
            val groupRules = groupDnsServers.map { dnsServer ->
                DNSRule_DefaultOptions().apply {
                    domain = groupNsDomains.toList()
                    server = dnsServer.tag
                    strategy = autoDnsDomainStrategy(settings.domainStrategy(dnsServer.tag))
                    // fallback 是 neko 补丁专有字段（原版 sing-box 对 DNS 规则
                    // 禁未知字段，解析即硬错误），导出配置不能携带
                    if (!forExport) fallback = true
                }
            }
            // 最高优先级的 DNS 规则，按服务器顺序
            dns.rules.addAll(0, groupRules)
        }
    }

    // 不映射的外核跳（hysteria 1 插件）解析服务器域名用的本机 DNS 入站：插件配置的 resolver 指向它（needsPluginDns），
    // 查询交给 sing-box 的 DNS。本组域名节点走分组 DNS 的有序链（同内部核心跳绑的 domain_resolver），其余走 dns-direct
    //（同 route.default_domain_resolver）；分组 DNS 的各种格式、顺序回退都由 sing-box 做，插件本身只认一个地址。
    // 路由规则与 DNS 规则都插在最前面：不能让别的规则先接住这些查询（用户 DNS 规则把域名交给经代理的 dns-remote，
    // 查询就绕回插件自己）。只听 127.0.0.1、只收 UDP（resolver 写的是 udp://）。测速同样要：测速没有 tun，插件的查询
    // 到不了 sing-box 的 DNS 劫持
    private fun MyOptions.applyPluginDns() {
        val port = pluginDnsPort ?: return
        inbounds.add(Inbound_DirectOptions().apply {
            type = "direct"
            tag = TAG_PLUGIN_DNS
            listen = LOCALHOST
            listen_port = port
            network = "udp"
        })
        route.rules.add(0, Rule_DefaultOptions().apply {
            inbound = listOf(TAG_PLUGIN_DNS)
            action = "hijack-dns"
        })
        dns.rules.add(0, DNSRule_DefaultOptions().apply {
            inbound = listOf(TAG_PLUGIN_DNS)
            server = "dns-direct"
            if (!forTest) strategy = defaultServerDomainStrategy
        })
        if (pluginDnsGroupDomains.isNotEmpty()) dns.rules.add(0, DNSRule_DefaultOptions().apply {
            inbound = listOf(TAG_PLUGIN_DNS)
            domain = pluginDnsGroupDomains.toList()
            server = groupSequentialTag
            if (!forTest) strategy = defaultServerDomainStrategy
        })
    }
}
