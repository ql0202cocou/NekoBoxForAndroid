package io.nekohasekai.sagernet.database

import androidx.room.*
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.*
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.*
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.shadowsocks.*
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.*
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ktx.app
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.neko.*
import java.io.File

// 旧版 SQLite 单条语句的参数上限；IN (:ids) 的批量查询按它分批
internal const val SQLITE_MAX_VARIABLES = 999

// 删除只需整理分组与通知，按这两列投影读取，不解码节点内容。
data class ProxyGroupRef(val id: Long, val groupId: Long)

data class TrafficClearEpoch(val id: Long, val trafficEpoch: Long)

// Fields owned by the profile editor. Room's partial-entity update keeps
// runtime columns (order, traffic and test status) written while the editor is open.
data class ProxyEditableFields(
    val id: Long,
    val type: Int,
    val core: Int,
    val socksBean: SOCKSBean?,
    val httpBean: HttpBean?,
    val ssBean: ShadowsocksBean?,
    val vmessBean: VMessBean?,
    val trojanBean: TrojanBean?,
    val trojanGoBean: TrojanGoBean?,
    val mieruBean: MieruBean?,
    val naiveBean: NaiveBean?,
    val hysteriaBean: HysteriaBean?,
    val tuicBean: TuicBean?,
    val sshBean: SSHBean?,
    val wgBean: WireGuardBean?,
    val shadowTLSBean: ShadowTLSBean?,
    val anyTLSBean: AnyTLSBean?,
    val chainBean: ChainBean?,
    val nekoBean: NekoBean?,
    val configBean: ConfigBean?,
) {
    constructor(entity: ProxyEntity) : this(
        entity.id,
        entity.type,
        entity.core,
        entity.socksBean,
        entity.httpBean,
        entity.ssBean,
        entity.vmessBean,
        entity.trojanBean,
        entity.trojanGoBean,
        entity.mieruBean,
        entity.naiveBean,
        entity.hysteriaBean,
        entity.tuicBean,
        entity.sshBean,
        entity.wgBean,
        entity.shadowTLSBean,
        entity.anyTLSBean,
        entity.chainBean,
        entity.nekoBean,
        entity.configBean,
    )
}

@Entity(
    tableName = "proxy_entities", indices = [Index("groupId", name = "groupId")]
)
data class ProxyEntity(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var groupId: Long = 0L,
    var type: Int = 0,
    var userOrder: Long = 0L,
    var tx: Long = 0L,
    var rx: Long = 0L,
    var status: Int = 0,
    var ping: Int = 0,
    var uuid: String = "",
    var error: String? = null,
    // 0 = auto (by protocol), 1 = sing-box, 2 = xray；3 是已移除的 mihomo，仅供旧数据迁移
    @ColumnInfo(defaultValue = "0") var core: Int = 0,
    var socksBean: SOCKSBean? = null,
    var httpBean: HttpBean? = null,
    var ssBean: ShadowsocksBean? = null,
    var vmessBean: VMessBean? = null,
    var trojanBean: TrojanBean? = null,
    var trojanGoBean: TrojanGoBean? = null,
    var mieruBean: MieruBean? = null,
    var naiveBean: NaiveBean? = null,
    var hysteriaBean: HysteriaBean? = null,
    var tuicBean: TuicBean? = null,
    var sshBean: SSHBean? = null,
    var wgBean: WireGuardBean? = null,
    var shadowTLSBean: ShadowTLSBean? = null,
    var anyTLSBean: AnyTLSBean? = null,
    var chainBean: ChainBean? = null,
    var nekoBean: NekoBean? = null,
    var configBean: ConfigBean? = null,
    // 本库内的清零版本，不随节点备份或 Parcel 传递。
    @ColumnInfo(defaultValue = "0") var trafficEpoch: Long = 0,
) : ParcelableSerializable() {

    companion object {
        const val TYPE_SOCKS = 0
        const val TYPE_HTTP = 1
        const val TYPE_SS = 2
        const val TYPE_VMESS = 4
        const val TYPE_TROJAN = 6

        const val TYPE_SSH = 17
        const val TYPE_WG = 18

        const val TYPE_TROJAN_GO = 7
        const val TYPE_NAIVE = 9
        const val TYPE_HYSTERIA = 15
        const val TYPE_SHADOWTLS = 19
        const val TYPE_TUIC = 20
        const val TYPE_MIERU = 21
        const val TYPE_ANYTLS = 22

        const val TYPE_CONFIG = 998
        const val TYPE_NEKO = 999

        const val TYPE_CHAIN = 8

        // core selection (ProxyEntity.core)
        const val CORE_AUTO = 0
        const val CORE_SING_BOX = 1
        const val CORE_XRAY = 2
        const val CORE_MIHOMO = 3

        val chainName by lazy { app.getString(R.string.proxy_chain) }

        @JvmField
        val CREATOR = object : CREATOR<ProxyEntity>() {

            override fun newInstance(): ProxyEntity {
                return ProxyEntity()
            }

            override fun newArray(size: Int): Array<ProxyEntity?> {
                return arrayOfNulls(size)
            }
        }
    }

    @Ignore
    @Transient
    var dirty: Boolean = false

    override fun initializeDefaultValues() {
    }

    override fun serializeToBuffer(output: ByteBufferOutput) {
        output.writeInt(1)

        output.writeLong(id)
        output.writeLong(groupId)
        output.writeInt(type)
        output.writeLong(userOrder)
        output.writeLong(tx)
        output.writeLong(rx)
        output.writeInt(status)
        output.writeInt(ping)
        output.writeString(uuid)
        output.writeString(error)

        val data = KryoConverters.serialize(requireBean())
        output.writeVarInt(data.size, true)
        output.writeBytes(data)

        output.writeBoolean(dirty)
        output.writeInt(core)
    }

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        val version = input.readInt()

        id = input.readLong()
        groupId = input.readLong()
        type = input.readInt()
        userOrder = input.readLong()
        tx = input.readLong()
        rx = input.readLong()
        status = input.readInt()
        ping = input.readInt()
        uuid = input.readString()
        error = input.readString()
        putByteArray(input.readBytes(input.readVarInt(true)))

        dirty = input.readBoolean()
        if (version >= 1) {
            core = input.readInt()
        }
    }


    // 旧测速诊断可能含当时的凭据，成功的测量值仍可保留。
    internal fun clearHistoricalTestError() {
        error = null
        if (status > 1) {
            status = 0
            ping = 0
        }
    }

    fun displayName() = requireBean().displayName()
    fun displayAddress() = requireBean().displayAddress()

    fun requireBean(): AbstractBean {
        return beanForType() ?: run {
            // 链的界面名称依赖 Android 资源；损坏行在纯构建中也要能报告类型。
            val label = if (type == TYPE_CHAIN) "Chain" else displayType()
            error("Null $label profile")
        }
    }

    fun haveStandardLink(): Boolean = hasStandardLink(requireBean())

    fun toStdLink(): String = standardLink(requireBean())
    fun toUniversalShareLink(): String = universalShareLink(requireBean())

    // 导出的文本与文件名，见 exportConfigText
    fun exportConfig(): Pair<String, String> {
        val name = requireBean().displayName()
        val config = buildConfig(this, forExport = true)
        // 外核配置可能引用临时文件（hysteria 的 CA）：导出的配置保留路径，文件本身不能留在 cacheDir，
        // 组装中途抛异常时也要清掉已创建的
        val tempFiles = ArrayList<File>()
        try {
            return exportConfigText(config, name) { prefix, ext ->
                File.createTempFile(prefix + "_", ".$ext", app.externalConfigDir).also { tempFiles.add(it) }
            }
        } finally {
            tempFiles.forEach { val _ = runCatching { it.delete() } }
        }
    }

    // 能力表对这个节点的选核判定（CoreSelection.kt）：core 列为手动值时只评估那个核心，自动时按偏好取第一个能
    // 完整承载的核心。globalAllowInsecure 是全局「允许不安全」：构建取设置快照，编辑器取 DataStore 当前值
    fun coreDecision(globalAllowInsecure: Boolean): CoreDecision =
        decideCore(type, core, requireBean(), globalAllowInsecure)

    @androidx.room.Dao
    interface Dao {

        @Query("select * from proxy_entities")
        fun getAll(): List<ProxyEntity>

        @Query("SELECT id FROM proxy_entities")
        fun allIds(): List<Long>

        @Query("SELECT * FROM proxy_entities WHERE groupId = :groupId ORDER BY userOrder, id")
        fun getByGroup(groupId: Long): List<ProxyEntity>

        @Query("SELECT id FROM proxy_entities WHERE groupId = :groupId")
        fun getIdsByGroup(groupId: Long): List<Long>

        // Room 会把每个 id 展开成一个参数；按旧版 SQLite 的 999 上限（SQLITE_MAX_VARIABLES）分批，并在同一事务中读取。
        // IN 原本只返回唯一行且按主键遍历；先去重、排序再分批，保持跨批次的结果语义。
        // 链成员的顺序和重复引用由调用方按原始 id 列表重建，不能在这里展开。
        @Transaction
        fun getEntities(proxyIds: List<Long>): List<ProxyEntity> =
            proxyIds.distinct().sorted().chunked(SQLITE_MAX_VARIABLES).flatMap(::getEntitiesBatch)

        @Query("SELECT * FROM proxy_entities WHERE id IN (:proxyIds) ORDER BY id")
        fun getEntitiesBatch(proxyIds: List<Long>): List<ProxyEntity>

        @Query("SELECT COUNT(*) FROM proxy_entities WHERE groupId = :groupId")
        fun countByGroup(groupId: Long): Long

        @Query("SELECT  MAX(userOrder) + 1 FROM proxy_entities WHERE groupId = :groupId")
        fun nextOrder(groupId: Long): Long?

        @Query("SELECT * FROM proxy_entities WHERE id = :proxyId")
        fun getById(proxyId: Long): ProxyEntity?

        @Query("SELECT EXISTS(SELECT 1 FROM proxy_entities WHERE id = :proxyId)")
        fun exists(proxyId: Long): Boolean

        // 与 getEntities 相同，按 SQLITE_MAX_VARIABLES 个参数分批；结果顺序不保证，调用方按自己的 id 顺序重建。
        @Transaction
        fun getGroupRefs(proxyIds: List<Long>): List<ProxyGroupRef> =
            proxyIds.distinct().chunked(SQLITE_MAX_VARIABLES).flatMap(::getGroupRefsBatch)

        @Query("SELECT id, groupId FROM proxy_entities WHERE id IN (:proxyIds)")
        fun getGroupRefsBatch(proxyIds: List<Long>): List<ProxyGroupRef>

        @Transaction
        fun deleteByIds(proxyIds: List<Long>): Int = proxyIds.chunked(SQLITE_MAX_VARIABLES).sumOf(::deleteByIdsBatch)

        @Query("DELETE FROM proxy_entities WHERE id IN (:proxyIds)")
        fun deleteByIdsBatch(proxyIds: List<Long>): Int

        @Transaction
        fun deleteByGroup(groupIds: List<Long>): Int = groupIds.chunked(SQLITE_MAX_VARIABLES).sumOf(::deleteByGroupBatch)

        @Query("DELETE FROM proxy_entities WHERE groupId IN (:groupIds)")
        fun deleteByGroupBatch(groupIds: List<Long>): Int


        @Delete
        fun deleteProxy(proxies: List<ProxyEntity>): Int

        // 没有整行 @Update：整行写回会把快照里的排序 / 流量 / 测试状态列覆盖掉别处刚写的值。
        // 每一类列只走自己的写入口，归属见 ProxyEntityDaoContractTest
        @Update(entity = ProxyEntity::class)
        fun updateEditableFields(fields: ProxyEditableFields): Int

        // 数据库为零的节点也可能有实时流量。事务返回清零时的成员和旧值，供界面刷新并通知后台。
        @Transaction
        fun clearGroupTraffic(groupId: Long): List<ProxyEntity> {
            val profiles = getByGroup(groupId)
            resetGroupTrafficColumns(groupId)
            return profiles
        }

        @Query("UPDATE proxy_entities SET tx = 0, rx = 0, trafficEpoch = trafficEpoch + 1 WHERE groupId = :groupId")
        fun resetGroupTrafficColumns(groupId: Long)

        @Transaction
        fun getTrafficEpochs(ids: List<Long>): List<TrafficClearEpoch> =
            ids.chunked(SQLITE_MAX_VARIABLES).flatMap(::getTrafficEpochsBatch)

        @Query("SELECT id, trafficEpoch FROM proxy_entities WHERE id IN (:ids)")
        fun getTrafficEpochsBatch(ids: List<Long>): List<TrafficClearEpoch>

        // 只有同一清零版本的增量可以入账，已取走但晚于清零提交的旧增量直接失效。
        @Query("UPDATE proxy_entities SET tx = tx + :dtx, rx = rx + :drx WHERE id = :id AND trafficEpoch = :epoch")
        fun addTraffic(id: Long, dtx: Long, drx: Long, epoch: Long): Int

        @Query("UPDATE proxy_entities SET status = :status, ping = :ping, error = :error WHERE id = :id")
        fun updateStatus(id: Long, status: Int, ping: Int, error: String?)

        // userOrder only: drag-sort holds a stale snapshot, and a full-row
        // @Update would roll back tx/rx persisted meanwhile by TrafficLooper
        @Query("UPDATE proxy_entities SET userOrder = :order WHERE id = :id")
        fun updateOrder(id: Long, order: Long)

        @Query("UPDATE proxy_entities SET groupId = :groupId, userOrder = :order WHERE id = :id")
        fun updateGroupAndOrder(id: Long, groupId: Long, order: Long): Int

        @Insert
        fun addProxy(proxy: ProxyEntity): Long

        @Insert
        fun insert(proxies: List<ProxyEntity>)

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId")
        fun deleteAll(groupId: Long): Int

        @Query("DELETE FROM proxy_entities")
        fun reset()

    }

    override fun describeContents(): Int {
        return 0
    }
}
