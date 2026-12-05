package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.ktx.isScopedIpv6Address
import moe.matsuri.nb4a.SingBoxOptions.CustomSingBoxOption
import moe.matsuri.nb4a.SingBoxOptions.SingBoxOption
import moe.matsuri.nb4a.plugin.PluginConflictReporter
import moe.matsuri.nb4a.plugin.Plugins
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.utils.Util
import java.io.File

// 配置构建里链的展开、逐跳检查与单跳规划。都是顶层函数，输入全部显式传入：数据快照、主节点所在分组、
// 设置里的全局「允许不安全」、警告回调、插件查询与 sing-box 试建；不读也不写 ConfigBuild 的状态，JVM 单测可以直接调用。
// 数据快照每次查询都给新对象，所以同一节点在不同链里（或同一条链展开两次）是不同的对象

// 按用户填写的顺序展开链（含任意层嵌套），结果首项是第一跳；不是链的节点展开成它自己。
// membersOf 对非链节点返回 null；lookup 按 id 批量取成员，取不到的交给 onMissing 后跳过，
// 其余成员照常展开。只检查递归栈：链在自己的展开过程中再次出现才算循环引用，交给 onLoop
// 抛错（已损坏的数据，避免栈溢出）；同一节点或子链出现在不同位置照常重复展开
internal fun <T> expandChainInOrder(
    root: T,
    idOf: (T) -> Long,
    membersOf: (T) -> List<Long>?,
    lookup: (List<Long>) -> Map<Long, T>,
    onMissing: (chain: T, missingId: Long) -> Unit,
    onLoop: (chain: T) -> Nothing,
): MutableList<T> {
    val result = ArrayList<T>()
    val visiting = HashSet<Long>()
    fun expand(item: T) {
        val members = membersOf(item)
        if (members == null) {
            result.add(item)
            return
        }
        val id = idOf(item)
        if (!visiting.add(id)) onLoop(item)
        val found = lookup(members)
        for (memberId in members) {
            val member = found[memberId]
            if (member == null) {
                onMissing(item, memberId)
                continue
            }
            expand(member)
        }
        visiting.remove(id)
    }
    expand(root)
    return result
}

// 展开这个节点（是链时逐层展开成员，成员从快照取），返回的列表是倒序的（末尾是第一跳）：完整展开后只在这里反转一次。
// 缺失的成员告警后跳过；循环引用、损坏的行（requireBean）报错
internal fun ProxyEntity.resolveChainInternal(data: ConfigSnapshot, warn: (String) -> Unit): MutableList<ProxyEntity> =
    expandChainInOrder(
        this,
        idOf = { it.id },
        membersOf = { (it.requireBean() as? ChainBean)?.proxies },
        lookup = { ids -> data.profiles(ids).associateBy { it.id } },
        onMissing = { chain, missingId ->
            warn("chain profile ${chain.id} references missing profile $missingId, skipped")
        },
        onLoop = { chain -> error("chain loop detected: profile ${chain.id} (${chain.requireBean().name})") },
    ).asReversed()

// 一个根节点（主节点、选择器成员、路由规则目标）要建的整条链，倒序（末尾是最先拨号的一跳）：它自己展开后，按它所在
// 分组接上前置（最先拨号）与落地（出口）。分组看的是根节点自己的分组，链成员所在的分组不参与。
// mainGroupId / mainGroup 是主节点所在分组与构建开头从快照读到的那一行（库里没有时为 null）：选择器分组的成员同属
// 一组，直接复用这一行；其余分组查快照
internal fun ProxyEntity.resolveChain(
    data: ConfigSnapshot,
    mainGroupId: Long,
    mainGroup: ProxyGroup?,
    warn: (String) -> Unit,
): MutableList<ProxyEntity> {
    val thisGroup = if (groupId == mainGroupId) mainGroup else data.group(groupId)
    val frontProxy = thisGroup?.frontProxy?.let { data.profile(it) }
    val landingProxy = thisGroup?.landingProxy?.let { data.profile(it) }
    if (thisGroup != null) {
        if (thisGroup.frontProxy > 0 && frontProxy == null) {
            warn("group $groupId front proxy ${thisGroup.frontProxy} no longer exists, ignored")
        }
        if (thisGroup.landingProxy > 0 && landingProxy == null) {
            warn("group $groupId landing proxy ${thisGroup.landingProxy} no longer exists, ignored")
        }
    }
    // 列表是倒序的（末尾是第一跳）。前置 / 落地代理本身是链时展开成成员，
    // 否则原样加进来的 ChainBean 会在 buildInternalOutbound 报 "can't reach"。
    // 链的成员被删光时链行仍在，分组引用不会被 resetDanglingGroupProxies 清掉；
    // 静默丢掉会让流量绕过用户设的前置 / 落地，直接报错
    fun expand(hop: ProxyEntity, role: String) = hop.resolveChainInternal(data, warn).ifEmpty {
        error("group $groupId $role proxy ${hop.id} (${hop.displayName()}) has no valid member")
    }
    val list = resolveChainInternal(data, warn)
    if (frontProxy != null) {
        list.addAll(expand(frontProxy, "front"))
    }
    if (landingProxy != null) {
        list.addAll(0, expand(landingProxy, "landing"))
    }
    return list
}

/**
 * 一跳的选核要求与判定（CoreRequirements.kt、CoreSelection.kt）。[planChain] 对链上每个跳实例只算一次，整链检查、
 * 单跳检查、内核 / 外核分支与提交时的接线都用这一份；与 [ProxyEntity.coreDecision] 的结果相同。
 */
internal class HopCoreChoice(val requirements: CoreRequirements, val decision: CoreDecision) {
    companion object {
        fun of(entity: ProxyEntity, globalAllowInsecure: Boolean): HopCoreChoice {
            val requirements = coreRequirements(entity.type, entity.requireBean(), globalAllowInsecure)
            return HopCoreChoice(requirements, decideCore(requirements, entity.core))
        }
    }
}

// 整条链的检查。profileList 是 entity 展开后的整条链（resolveChain 的结果），choices 与它一一对应
internal fun requireBuildableChain(entity: ProxyEntity, profileList: List<ProxyEntity>, choices: List<HopCoreChoice>) {
    // 成员全部悬空的链展开后什么都没有：配置里会缺少路由规则引用的出站，sing-box 只会报含糊的
    // "outbound not found"。与循环引用一样在这里明确报错
    if (profileList.isEmpty()) {
        error("chain profile ${entity.id} (${entity.requireBean().displayName()}) has no valid member")
    }
    // 同一个外部核心节点在链里出现两次（链编辑器允许重复加入，或分组前置同时
    // 是组内某条链的首跳）：映射入站 tag（<链 tag>-mapping-<节点 id>）重名，
    // sing-box 只会报 duplicate inbound tag。这里给出明确错误
    profileList.filterIndexed { index, it -> it.needExternal(choices[index].decision) }.groupBy { it.id }.values
        .firstOrNull { it.size > 1 }?.let {
            error("profile ${it[0].id} (${it[0].requireBean().displayName()}) runs on an external core and appears twice in chain ${entity.id}")
        }
}

// 单跳的检查，与节点在链里的位置无关
internal fun requireBuildableHop(proxyEntity: ProxyEntity, bean: AbstractBean, decision: CoreDecision) {
    // 能力表的判定（CoreSelection.kt）：手动指定的核心承载不了、自动选核没有能完整承载的核心、不能选核的协议带了
    // 它的核心做不到的校验（证书固定、mldsa65Verify），都在这里拒绝并列出冲突字段。静默丢掉安全校验或退化传输比
    // 报错更危险；运行 / 测速 / 导出 / 成员检查都经过这里，编辑器保存时用同一个判定提前拦下
    if (decision is CoreDecision.Rejected) error(decision.message(proxyEntity.core))
    // 完整配置型自定义节点作为链成员、前置 / 落地或路由目标时，给出明确
    // 错误，而不是让 sing-box 以 "unknown outbound type" 拒绝整份配置
    if (!proxyEntity.needExternal(decision) && proxyEntity.isFullConfig()) {
        error("a full-config profile can only run on its own")
    }
    // 自定义出站 JSON 要到 build() 末尾序列化时才解析，在这里先解析一次，
    // 出错时才能带上节点名、预检才能跳过这个成员
    if (!bean.customOutboundJson.isNullOrBlank()) {
        val overrides = HashMap<String, Any?>()
        Util.mergeJSON(overrides, bean.customOutboundJson)
        if (proxyEntity.needExternal(decision) && externalCore(bean)?.inboundAuth == true) {
            // 按合并后的顶层键检查，覆盖空值或用数组合并语法写入也会破坏本机认证。
            for (field in listOf("username", "password")) {
                require(overrides.keys.none { it.equals(field, ignoreCase = true) }) {
                    "custom outbound JSON cannot override local SOCKS authentication field: $field"
                }
            }
        }
    }
}

// 内部核心出站。ConfigBean（type 1）的 JSON 同理提前解析
internal fun buildInternalOutbound(bean: AbstractBean, globalAllowInsecure: Boolean): SingBoxOption =
    buildSingBoxOutbound(bean, globalAllowInsecure).also { if (it is CustomSingBoxOption) it.getBasicMap() }

/**
 * 一次构建的插件查询：ConfigPlatform 的两种查询（外部插件 app、插件可用性）按插件分别记住结果，查不到的也记下。
 * 同一次构建里每个插件每种查询只做一次（在 Android 上每次都是一轮 IPC）；次数与次序由 GoldenJvmPluginStateTest 核对。
 */
internal class PluginQueries(
    private val platform: ConfigPlatform,
    private val onConflict: PluginConflictReporter = { _, _ -> },
) {
    private val authorities = HashMap<String, String?>()
    private val errors = HashMap<String, Exception?>()

    /** 外部插件 app 的 provider authority，没有外部插件 app 时为 null。 */
    fun externalAuthority(pluginId: String): String? {
        if (pluginId !in authorities) authorities[pluginId] = platform.pluginExternalAuthority(pluginId, onConflict)
        return authorities[pluginId]
    }

    /** 插件不可用时抛出平台给的原因（同一个插件每次抛同一个异常对象）。 */
    fun requireAvailable(pluginId: String) {
        if (pluginId !in errors) errors[pluginId] = platform.pluginError(pluginId, onConflict)
        errors[pluginId]?.let { throw it }
    }
}

// 链上最先拨号的一跳是否免映射：只有 hysteria 走 Matsuri exe 免映射（没装外部插件 app 时用内置的也算）；
// 装的是别的外部插件 app 时报不受支持。其余协议为否，不查插件
internal fun hysteriaSkipsMapping(bean: AbstractBean, plugins: PluginQueries): Boolean {
    if (bean !is HysteriaBean) return false
    val pluginId = externalCore(bean)!!.pluginId
    val authority = plugins.externalAuthority(pluginId)
    if (authority == null || authority.startsWith(Plugins.AUTHORITIES_PREFIX_NEKO_EXE)) return true
    throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
}

/** 外核跳经 sing-box 的映射入站拨号时，入站转去的服务器地址与端口（hysteria 取 serverPorts 的第一个）。 */
internal class HopMapping(val address: String, val port: Int)

/** 一跳由谁拨号，以及构建要写进配置的、只取决于节点本身的部分。 */
internal sealed interface HopCore {
    /**
     * 内部核心：outbound 是 sing-box 的出站 / 端点（tag、解析等由构建再填）；multiplex 是这一跳要带的多路复用选项，
     * 一条链里只有第一个开了多路复用的内部核心跳才有（见 [planHop] 的 muxApplied）。
     */
    class Internal(val outbound: SingBoxOption, val multiplex: Map<String, Any?>?) : HopCore

    /**
     * 外核（needExternal）：sing-box 经本机 socks 出站连它。core 为 null 的节点（NekoBean）没有外核条目，运行计划跳过它。
     * mapping 不为 null 时外核经 sing-box 的映射入站拨号；为 null 时不映射，外核自己拨服务器（节点不能映射，或链上
     * 最先拨号的 hysteria 免映射）。
     */
    class External(val core: ExternalCore?, val mapping: HopMapping?) : HopCore {
        /** 本机 socks 入站要求本次构建的凭据（核心声明的，见 [ExternalCore.inboundAuth]）。 */
        val needsLocalAuth: Boolean get() = core?.inboundAuth == true

        /** 不映射、自己拨服务器，配置里写构建给的解析服务器（核心声明的，见 [ExternalCore.acceptsServerResolver]）。 */
        val takesServerResolver: Boolean get() = mapping == null && core?.acceptsServerResolver == true
    }
}

/** 一跳的规划：会失败的计算都已做完；端口、凭据与 tag 留给构建。entity / bean 是构建用的那一份。 */
internal class HopPlan(
    val entity: ProxyEntity,
    val bean: AbstractBean,
    /** 这一跳的选核要求与判定，core 由它定。 */
    val choice: HopCoreChoice,
    val core: HopCore,
    /** sing-box 出站带 udp_over_tcp。 */
    val udpOverTcp: Boolean,
)

/**
 * 规划一跳：choice 是这一跳已算好的选核要求与判定（[HopCoreChoice]）。先做单跳检查（[requireBuildableHop]），再按核心分两支——内部核心建好 sing-box 出站并按 muxApplied
 * 定多路复用，最后交给 sing-box 试建（经 trials，同一份 JSON 一次构建只试一次）；外核定是否经映射。firstDialing
 * 表示这一跳是链上最先拨号的一跳（倒序列表的末项）：只有它可能免映射，免映射的判断要查外部插件 app（经 plugins，
 * 按插件记住结果）；也只有它的试建 JSON 不带 detour。muxApplied 表示链上在它之前的内部核心跳已带了多路复用。
 *
 * 不分配端口、不生成凭据、不定 tag，不写任何构建状态（插件查询与 sing-box 试建的记忆表、ConfigBuilder.probedHops 除外，三者只做记忆、不进输出；试建只解析与构造，不监听、不拨号）；出错时抛出的异常不带节点名，调用方
 * 经 withProfileName 包上。会抛出的检查依次是：选核判定的拒绝、完整配置节点、自定义出站 JSON（以上见
 * [requireBuildableHop]），然后内部核心建出站（[buildInternalOutbound] 的各种拒绝）、内部核心出站的 sing-box 试建
 * （[SingBoxTrials]，抛 [SingBoxTrialException]），或外核最先拨号的 hysteria 装的不是 Matsuri exe 的插件，或不经映射的外核跳
 * 不在最先拨号的位置。外核跳不试建。
 * 内核还是外核由选核判定决定（needExternal），外核用哪个由 bean 的类决定（externalCore）。
 */
internal fun planHop(
    entity: ProxyEntity,
    bean: AbstractBean,
    choice: HopCoreChoice,
    firstDialing: Boolean,
    muxApplied: Boolean,
    globalAllowInsecure: Boolean,
    plugins: PluginQueries,
    trials: SingBoxTrials,
): HopPlan {
    requireBuildableHop(entity, bean, choice.decision)
    val core = if (entity.needExternal(choice.decision)) {
        // 外核的流量要经 sing-box 的映射入站出去，才能用已 protect 的 socket；自带 protect 的插件不用映射
        val mapped = bean.canMapping() && !(firstDialing && hysteriaSkipsMapping(bean, plugins))
        // 不经映射的外核自己直连服务器，接不到前一跳后面：本机 SOCKS 出站带 detour 时前一跳会去连它自己的 127.0.0.1，
        // 配置不可用。去掉 detour 又会悄悄改掉路由，所以整跳拒绝
        if (!mapped && !firstDialing) {
            error("this external core cannot be dialed through another hop; it must be the first hop to dial in a chain")
        }
        HopCore.External(externalCore(bean), if (mapped) HopMapping(bean.serverAddress, effectiveServerPort(bean)) else null)
    } else {
        val outbound = buildInternalOutbound(bean, globalAllowInsecure)
        // 链上已有内部核心跳带了多路复用时不再取这一跳的选项；singMux 只在这一跳开了 mux 时才不为 null
        val multiplex = (if (muxApplied) null else entity.singMux())?.asMap()
        // sing-box 加载期才做的格式类校验（BUG-001）：试建与提交后写进配置的同一份出站（只差占位的 tag / detour 与
        // 构建绑的 domain_resolver，见 singBoxTrialJson），不过就抛 SingBoxTrialException
        trials.require(SingBoxTrialKind.of(outbound), singBoxTrialJson(outbound, multiplex, bean, firstDialing))
        HopCore.Internal(outbound, multiplex)
    }
    return HopPlan(entity, bean, choice, core, udpOverTcp(bean))
}

// 两段式构建：每条链先规划（planChain，下面），通过之后才提交（ConfigBuild.commitChain：先按跳的顺序要齐
// 端口与凭据，再定 tag、接线，写出站 / 入站 / 路由规则，登记外核跳数据与 trafficMap）。会失败的计算都在规划里，
// 规划失败的链不留下任何输出；成员或规则目标的节点错误整条跳过，导出限制则使整次导出失败。
// 提交用的就是通过的那份规划

/** 规划一条链用的输入：都取自本次构建，规划只读它们（插件查询与 sing-box 试建的记忆表、probedHops 除外，三者只做记忆、不进输出）。 */
internal class ChainPlanContext(
    val data: ConfigSnapshot,
    /** 主节点所在分组的 id 与构建开头从快照读到的那一行（库里没有时为 null），见 [resolveChain]。 */
    val mainGroupId: Long,
    val mainGroup: ProxyGroup?,
    /** 设置里的全局「允许不安全」：影响选核、sing-box 出站的 TLS 与单跳检查。 */
    val globalAllowInsecure: Boolean,
    val plugins: PluginQueries,
    /** 内部核心出站的 sing-box 试建，按（种类，JSON）记住结论（见 [SingBoxTrials]）。 */
    val trials: SingBoxTrials,
    /** 展开链时的警告（缺失的成员、失效的前置 / 落地），只记日志。 */
    val warn: (String) -> Unit,
    val forExport: Boolean,
    val interfaceIndex: (String) -> Int?,
)

/** 一条链的规划：entity 是根节点；hops 与 [resolveChain] 一样是倒序（首项是出口，末项是最先拨号的一跳），不为空。 */
internal class ChainPlan(val entity: ProxyEntity, val hops: List<HopPlan>)

/**
 * 规划一条链：只展开一次链（[resolveChain]），做整链检查（[requireBuildableChain]），再按跳的顺序（从出口起）逐跳
 * 规划（[planHop]，内部核心跳在其中试建）。对构建状态是纯的：不分配端口、不生成凭据、不定 tag，不写任何输出（插件查询与 sing-box 试建的记忆表、probedHops 除外，三者只做记忆、不进输出）。
 *
 * 检查类报错的次序与以前相同：展开链（含前置 / 落地）、整链检查，然后逐跳，每跳先 planHop、再 checkHop；逐跳的
 * 报错经 withProfileName 包上该跳的节点名。分端口与生成凭据不在此列：它们在提交里，整条链规划通过之后才做，所以
 * 一条链里既有检查不过的跳、分端口或生成凭据又会失败时，现在报的是检查。checkHop 是选择器成员与路由规则目标
 * 另做的检查（试生成外核配置、确认插件可用），在每跳规划之后、下一跳之前调用；主节点不传。
 *
 * 最后一跳（最先拨号）已作为全局出站建过时，提交会复用它、不再写它，这里照样规划与检查。选择器成员与路由规则目标
 * 以前的预检也检查它；主节点的链复用的那一跳与第一次建它时出自快照里同一条记录，检查只取决于节点内容、设置与记住的
 * 插件查询、试建结论，第一次已经通过，结果相同。
 */
internal fun planChain(entity: ProxyEntity, context: ChainPlanContext, checkHop: (HopPlan) -> Unit = {}): ChainPlan {
    val globalAllowInsecure = context.globalAllowInsecure
    val profileList = entity.resolveChain(context.data, context.mainGroupId, context.mainGroup, context.warn)
    // 每个跳实例的选核判定只算这一次；算的次序与以前整链检查里逐个判断外核的次序相同
    val choices = profileList.map { HopCoreChoice.of(it, globalAllowInsecure) }
    requireBuildableChain(entity, profileList, choices)
    // 链上已有内部核心跳带了多路复用（见 planHop）
    var muxApplied = false
    val hops = profileList.mapIndexed { index, hopEntity ->
        val firstDialing = index == profileList.lastIndex
        val stored = hopEntity.requireBean()
        val bean = if (firstDialing && !context.forExport) stored.withLocalScope(context.interfaceIndex) else stored
        withProfileName(bean) {
            val hop = planHop(
                hopEntity, bean, choices[index], firstDialing, muxApplied, globalAllowInsecure,
                context.plugins, context.trials,
            )
            if ((hop.core as? HopCore.Internal)?.multiplex != null) muxApplied = true
            checkHop(hop)
            hop
        }
    }
    // 只有能纳入运行配置的整条链才检查可移植性；坏成员与坏规则目标仍按原检查原因跳过。
    if (context.forExport) {
        val privateHop = hops.firstOrNull {
            it.bean is AnyTLSBean && !it.choice.requirements.nativeAnyTlsOverrides
        }
        if (privateHop != null) withProfileName(privateHop.bean) {
            throw ConfigExportException("sing-box AnyTLS uses a NekoBox extension and cannot be exported as a portable configuration")
        }
    }
    return ChainPlan(entity, hops)
}

// Android 应用进程中的 Go 网络栈不一定能枚举接口。只在本机实际拨号的跳上换成当前索引，
// 保留快照里的原名，供分享、导出以及可能在另一端拨号的同一节点使用。
private fun AbstractBean.withLocalScope(interfaceIndex: (String) -> Int?): AbstractBean {
    val address = serverAddress ?: return this
    if (!address.isScopedIpv6Address()) return this
    val host = address.removeSurrounding("[", "]")
    val zone = host.substringAfter('%')
    if (zone.all { it in '0'..'9' }) return this
    val index = interfaceIndex(zone) ?: return this
    return clone().also { it.serverAddress = host.substringBefore('%') + "%" + index }
}

// 试生成外核配置用的占位端口与占位凭据，生成的配置随即丢弃；不为它消耗随机数
private const val PRECHECK_PORT = 1080
private val PRECHECK_AUTH = LocalSocksAuth("u" + "0".repeat(16), "p" + "0".repeat(32))

/**
 * 试生成一个外核跳的配置（选择器成员 / 路由规则目标的规划检查之一）：经运行时同一个组装入口，给只有这一个跳实例的
 * 计划生成一次，生成的配置丢弃。按本跳实际映射及 DNS 角色试建，端口与凭据均用占位值。hysteria 1 会写 CA 临时文件（createTempFile），用完删掉。
 */
internal fun probeExternalHop(
    hop: HopPlan,
    core: ExternalCore,
    mapped: Boolean,
    needsResolver: Boolean,
    settings: ExternalCoreSettings,
    createTempFile: (String, String) -> File,
) {
    val tempFiles = ArrayList<File>()
    try {
        val probe = ExternalHop(
            0, 0, hop.entity.id, hop.bean, PRECHECK_PORT,
            if (mapped) ExternalDialTarget.Mapped(PRECHECK_PORT + 1) else ExternalDialTarget.Direct, core,
            PRECHECK_AUTH.takeIf { core.inboundAuth },
            if (needsResolver) ExternalServerResolver("udp", LOCALHOST, PRECHECK_PORT + 2) else null,
        )
        ExternalRunPlan(listOf(probe)).assemble({ prefix, ext ->
            createTempFile(prefix, ext).also { tempFiles.add(it) }
        }, settings)
    } finally {
        tempFiles.forEach { runCatching { it.delete() } }
    }
}
