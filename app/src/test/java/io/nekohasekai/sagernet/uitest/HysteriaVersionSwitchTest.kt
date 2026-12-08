package io.nekohasekai.sagernet.uitest

import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.EditorCache
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.ui.profile.HysteriaSettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hysteria 编辑页切换版本：切到 1 时为 0 / 空的带宽补成 v1 缺省值，其余情况不改值。真实编辑器与 Room */
class HysteriaVersionSwitchTest : UiTestBase() {

    @Test
    fun `新节点切到版本 1 补上缺省带宽并可保存`() {
        val group = installGroup()
        val editor = ui.launchEditor<HysteriaSettingsActivity>(0)
        try {
            val page = editor.get()
            assertEquals(2, EditorCache.protocolVersion)
            page.assertBandwidth("0", "0")
            page.child!!.findPreference<EditTextPreference>(Key.SERVER_ADDRESS)!!.text = "hy.example.com"
            page.selectVersion(1)
            page.assertBandwidth(
                "${HysteriaBean.HY1_DEFAULT_UPLOAD_MBPS}", "${HysteriaBean.HY1_DEFAULT_DOWNLOAD_MBPS}",
            )
            saveEditor(page)
            assertTrue(page.isFinishing)
            val saved = ui.bg { ProfileRepository.getProfilesByGroup(group.id).single() }.hysteriaBean!!
            assertEquals(1, saved.protocolVersion)
            assertEquals(10, saved.uploadMbps)
            assertEquals(50, saved.downloadMbps)
        } finally {
            ui.destroyNow(editor)
        }
    }

    @Test
    fun `已有的非 0 值切换版本时不动`() {
        installGroup()
        val editor = ui.launchEditor<HysteriaSettingsActivity>(0)
        try {
            val page = editor.get()
            // 只填了上行：切到 1 时只补下行
            page.child!!.findPreference<EditTextPreference>(Key.SERVER_UPLOAD_SPEED)!!.text = "30"
            page.selectVersion(1)
            page.assertBandwidth("30", "50")
            // 切回 2 不改值
            page.selectVersion(2)
            page.assertBandwidth("30", "50")
            // 空值按 0 处理
            page.child!!.findPreference<EditTextPreference>(Key.SERVER_UPLOAD_SPEED)!!.text = ""
            page.child!!.findPreference<EditTextPreference>(Key.SERVER_DOWNLOAD_SPEED)!!.text = "70"
            page.selectVersion(1)
            page.assertBandwidth("10", "70")
        } finally {
            ui.destroyNow(editor)
        }
    }

    @Test
    fun `已有的 v2 节点切到 1 保留原带宽`() {
        val node = install(version = 2, upload = 100, download = 200)
        val editor = ui.launchEditor<HysteriaSettingsActivity>(node.id)
        try {
            editor.get().selectVersion(1)
            editor.get().assertBandwidth("100", "200")
        } finally {
            ui.destroyNow(editor)
        }
    }

    @Test
    fun `打开已有的 v1 节点不改值`() {
        for ((upload, download) in listOf(20 to 80, 0 to 0)) {
            // 第二组是不合规的旧数据（v1 带宽为 0）：只有用户切换版本时才补，打开页面不改写
            val node = install(version = 1, upload = upload, download = download)
            val editor = ui.launchEditor<HysteriaSettingsActivity>(node.id)
            try {
                assertEquals(1, EditorCache.protocolVersion)
                editor.get().assertBandwidth("$upload", "$download")
            } finally {
                ui.destroyNow(editor)
            }
        }
    }

    private fun installGroup(): ProxyGroup = ui.bg {
        GroupRepository.createGroup(ProxyGroup(name = "Hysteria test")).also {
            DataStore.selectedGroup = it.id
            DataStore.rulesFirstCreate = true
        }
    }

    private fun install(version: Int, upload: Int, download: Int): ProxyEntity {
        val group = installGroup()
        return ui.bg {
            ProfileRepository.createProfile(group.id, HysteriaBean().apply {
                name = "Hysteria fixture"
                serverAddress = "hy.example.com"
                protocolVersion = version
                uploadMbps = upload
                downloadMbps = download
            })
        }
    }

    private fun HysteriaSettingsActivity.selectVersion(version: Int) {
        val pref = child!!.findPreference<ListPreference>(Key.PROTOCOL_VERSION)!!
        assertTrue(pref.callChangeListener(version.toString()))
        pref.value = version.toString()
        UiSettle.settle()
        assertEquals(version, EditorCache.protocolVersion)
    }

    // 输入框文字、摘要与 EditorCache 三处一致
    private fun HysteriaSettingsActivity.assertBandwidth(upload: String, download: String) {
        for ((key, expected) in listOf(Key.SERVER_UPLOAD_SPEED to upload, Key.SERVER_DOWNLOAD_SPEED to download)) {
            val pref = child!!.findPreference<EditTextPreference>(key)!!
            assertEquals(key, expected, pref.text)
            assertEquals(key, expected, pref.summary?.toString())
            assertEquals(key, expected, EditorCache.profileCacheStore.getString(key))
        }
    }
}
