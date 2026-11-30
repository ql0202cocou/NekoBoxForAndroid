package io.nekohasekai.sagernet.database.preference

import androidx.preference.PreferenceDataStore
import java.util.concurrent.CopyOnWriteArraySet

@Suppress("MemberVisibilityCanBePrivate", "unused")
open class RoomPreferenceDataStore(private val kvPairDao: KeyValuePair.Dao) :
    PreferenceDataStore() {

    fun getBoolean(key: String) = kvPairDao[key]?.boolean
    fun getFloat(key: String) = kvPairDao[key]?.float
    fun getInt(key: String) = kvPairDao[key]?.long?.toInt()
    fun getLong(key: String) = kvPairDao[key]?.long
    fun getString(key: String) = kvPairDao[key]?.string
    fun getStringSet(key: String) = kvPairDao[key]?.stringSet

    // 读出原始记录，供 replaceLongIf 比对
    fun getPair(key: String) = kvPairDao[key]

    // 键的内容仍与 expected 相同时才写入 value，返回是否写入：读出与写入之间别的进程改过这个键时不覆盖
    fun replaceLongIf(key: String, expected: KeyValuePair, value: Long): Boolean {
        val replacement = KeyValuePair(key).put(value)
        val written = kvPairDao.replaceIf(key, expected.valueType, expected.value, replacement.valueType, replacement.value) > 0
        if (written) fireChangeListener(key)
        return written
    }
    fun reset() = kvPairDao.reset()

    override fun getBoolean(key: String, defValue: Boolean) = getBoolean(key) ?: defValue
    override fun getFloat(key: String, defValue: Float) = getFloat(key) ?: defValue
    override fun getInt(key: String, defValue: Int) = getInt(key) ?: defValue
    override fun getLong(key: String, defValue: Long) = getLong(key) ?: defValue
    override fun getString(key: String, defValue: String?) = getString(key) ?: defValue
    override fun getStringSet(key: String, defValue: MutableSet<String>?) =
        getStringSet(key) ?: defValue

    fun putBoolean(key: String, value: Boolean?) =
        if (value == null) remove(key) else putBoolean(key, value)

    fun putFloat(key: String, value: Float?) =
        if (value == null) remove(key) else putFloat(key, value)

    fun putInt(key: String, value: Int?) =
        if (value == null) remove(key) else putLong(key, value.toLong())

    fun putLong(key: String, value: Long?) = if (value == null) remove(key) else putLong(key, value)
    override fun putBoolean(key: String, value: Boolean) {
        kvPairDao.put(KeyValuePair(key).put(value))
        fireChangeListener(key)
    }

    override fun putFloat(key: String, value: Float) {
        kvPairDao.put(KeyValuePair(key).put(value))
        fireChangeListener(key)
    }

    override fun putInt(key: String, value: Int) {
        kvPairDao.put(KeyValuePair(key).put(value.toLong()))
        fireChangeListener(key)
    }

    override fun putLong(key: String, value: Long) {
        kvPairDao.put(KeyValuePair(key).put(value))
        fireChangeListener(key)
    }

    override fun putString(key: String, value: String?) = if (value == null) remove(key) else {
        kvPairDao.put(KeyValuePair(key).put(value))
        fireChangeListener(key)
    }

    override fun putStringSet(key: String, values: MutableSet<String>?) =
        if (values == null) remove(key) else {
            kvPairDao.put(KeyValuePair(key).put(values))
            fireChangeListener(key)
        }

    // Room 批量插入共用一个事务；提交后再通知，监听器能读到成对的新设置。
    fun putAll(values: List<KeyValuePair>) {
        kvPairDao.putAll(values)
        values.forEach { fireChangeListener(it.key) }
    }

    fun remove(key: String) {
        kvPairDao.delete(key)
        fireChangeListener(key)
    }

    // copy-on-write: iteration walks a snapshot, so a listener may register or
    // unregister while being notified
    private val listeners = CopyOnWriteArraySet<OnPreferenceDataStoreChangeListener>()
    private fun fireChangeListener(key: String) {
        for (listener in listeners) listener.onPreferenceDataStoreChanged(this, key)
    }

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        listeners.add(listener)
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        listeners.remove(listener)
    }
}
