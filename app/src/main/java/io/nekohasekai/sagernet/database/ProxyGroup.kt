package io.nekohasekai.sagernet.database

import androidx.room.*
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.GroupOrder
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.ParcelableSerializable
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.applyDefaultValues

@Entity(tableName = "proxy_groups")
data class ProxyGroup(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var userOrder: Long = 0L,
    var ungrouped: Boolean = false,
    var name: String? = null,
    var type: Int = GroupType.BASIC,
    var subscription: SubscriptionBean? = null,
    var order: Int = GroupOrder.ORIGIN,
    var isSelector: Boolean = false,
    var frontProxy: Long = -1L,
    var landingProxy: Long = -1L,
    // DNS server used to resolve the node server domains of this group
    @ColumnInfo(defaultValue = "") var proxyServerNameserver: String = ""
) : ParcelableSerializable() {

    @Transient
    var export = false

    override fun initializeDefaultValues() {
        subscription?.applyDefaultValues()
    }

    override fun serializeToBuffer(output: ByteBufferOutput) {
        if (export) {

            output.writeInt(2)
            output.writeString(name)
            output.writeInt(type)
            // a corrupted backup restore can leave a subscription group without one
            val subscription = subscription ?: SubscriptionBean().applyDefaultValues()
            subscription.serializeForShare(output)
            // version 1: portable DoH address used to resolve the group's node domains
            output.writeString(proxyServerNameserver)
            // version 2: selector flag; frontProxy/landingProxy are local row ids
            // and stay unexported
            output.writeBoolean(isSelector)

        } else {
            output.writeInt(2)
            output.writeLong(id)
            output.writeLong(userOrder)
            output.writeBoolean(ungrouped)
            output.writeString(name)
            output.writeInt(type)

            if (type == GroupType.SUBSCRIPTION) {
                // a corrupted backup restore can leave a subscription group without one
                val subscription = subscription ?: SubscriptionBean().applyDefaultValues()
                subscription.serializeToBuffer(output)
            }
            output.writeInt(order)
            output.writeString(proxyServerNameserver)
            output.writeBoolean(isSelector)
            output.writeLong(frontProxy)
            output.writeLong(landingProxy)
        }
    }

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        if (export) {
            val version = input.readInt()

            name = input.readString()
            type = input.readInt()
            val subscription = SubscriptionBean()
            this.subscription = subscription

            subscription.deserializeFromShare(input)
            if (version >= 1) {
                proxyServerNameserver = input.readString()
            }
            if (version >= 2) {
                isSelector = input.readBoolean()
            }
        } else {
            val version = input.readInt()

            id = input.readLong()
            userOrder = input.readLong()
            ungrouped = input.readBoolean()
            name = input.readString()
            type = input.readInt()

            if (type == GroupType.SUBSCRIPTION) {
                val subscription = SubscriptionBean()
                this.subscription = subscription

                subscription.deserializeFromBuffer(input)
            }
            order = input.readInt()
            if (version >= 1) {
                proxyServerNameserver = input.readString()
            }
            if (version >= 2) {
                isSelector = input.readBoolean()
                frontProxy = input.readLong()
                landingProxy = input.readLong()
            }
        }
    }

    fun displayName(): String {
        return name.takeIf { !it.isNullOrBlank() } ?: app.getString(R.string.group_default)
    }

    @androidx.room.Dao
    interface Dao {

        @Query("SELECT * FROM proxy_groups ORDER BY userOrder, id")
        fun allGroups(): List<ProxyGroup>

        @Query("SELECT * FROM proxy_groups WHERE type = ${GroupType.SUBSCRIPTION}")
        suspend fun subscriptions(): List<ProxyGroup>

        @Query("SELECT MAX(userOrder) + 1 FROM proxy_groups")
        fun nextOrder(): Long?

        @Query("SELECT * FROM proxy_groups WHERE id = :groupId")
        fun getById(groupId: Long): ProxyGroup?

        @Query("DELETE FROM proxy_groups WHERE id = :groupId")
        fun deleteById(groupId: Long): Int

        @Delete
        fun deleteGroup(groupList: List<ProxyGroup>)

        @Insert
        fun createGroup(group: ProxyGroup): Long

        @Update
        fun updateGroup(group: ProxyGroup)

        @Query("UPDATE proxy_groups SET userOrder = :order WHERE id = :id")
        fun updateUserOrder(id: Long, order: Long)

        @Query("UPDATE proxy_groups SET `order` = :order WHERE id = :id")
        fun updateSortOrder(id: Long, order: Int): Int

        @Query(
            "UPDATE proxy_groups SET frontProxy = -1 " +
                    "WHERE frontProxy > 0 AND NOT EXISTS " +
                    "(SELECT 1 FROM proxy_entities WHERE id = proxy_groups.frontProxy)"
        )
        fun resetDanglingFrontProxies(): Int

        @Query(
            "UPDATE proxy_groups SET landingProxy = -1 " +
                    "WHERE landingProxy > 0 AND NOT EXISTS " +
                    "(SELECT 1 FROM proxy_entities WHERE id = proxy_groups.landingProxy)"
        )
        fun resetDanglingLandingProxies(): Int

        @Query("DELETE FROM proxy_groups")
        fun reset()

        @Insert
        fun insert(groupList: List<ProxyGroup>)

    }

    companion object {
        @JvmField
        val CREATOR = object : ParcelableSerializable.CREATOR<ProxyGroup>() {

            override fun newInstance(): ProxyGroup {
                return ProxyGroup()
            }

            override fun newArray(size: Int): Array<ProxyGroup?> {
                return arrayOfNulls(size)
            }
        }
    }

}

// 前置 / 落地指向不存在的节点时改成空值（-1），与删节点时的 SQL 清理（resetDangling*）同一规则。返回改动处数
internal fun ProxyGroup.dropMissingProxies(exists: (Long) -> Boolean): Int {
    var cleared = 0
    if (frontProxy > 0 && !exists(frontProxy)) {
        frontProxy = -1
        cleared++
    }
    if (landingProxy > 0 && !exists(landingProxy)) {
        landingProxy = -1
        cleared++
    }
    return cleared
}
