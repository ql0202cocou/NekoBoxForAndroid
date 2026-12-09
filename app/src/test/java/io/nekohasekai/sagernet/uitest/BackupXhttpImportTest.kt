package io.nekohasekai.sagernet.uitest

import android.net.Uri
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.BackupIntegrity
import io.nekohasekai.sagernet.database.BackupIntegrityException
import io.nekohasekai.sagernet.database.BackupRestore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.xhttpParametersLost
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.io.File

// 备份页的真实 Parcel / Base64 解码入口验证写库前的校验；末尾几例从备份页走完整导入（提交、停服务、重启），
// 检查跳过无效记录时的提示与重启时机。
class BackupXhttpImportTest : UiTestBase() {
    private fun profile(id: Long, bean: StandardV2RayBean = VMessBean(), edit: StandardV2RayBean.() -> Unit = {}) =
        ProxyEntity(id = id, groupId = 1).putBean(bean.apply {
            type = "xhttp"
            path = "/xh"
            serverAddress = "example.com"
            serverPort = 443
            initializeDefaultValues()
            edit()
        })

    private fun decode(profiles: List<ProxyEntity>, group: ProxyGroup = ProxyGroup(id = 1)) =
        BackupRestore.decode(
            JSONObject()
                .put("profiles", JSONArray(profiles.map(::encodedParcelable)))
                .put("groups", JSONArray(listOf(encodedParcelable(group)))),
            profile = true, rule = false, setting = false,
        )

    @Test
    fun importingOldTestErrorsKeepsSuccessfulMeasurements() {
        val result = decode(listOf(
            profile(1).apply { status = 3; ping = 56; error = "historic diagnostic" },
            profile(2).apply { status = 1; ping = 42; error = "stale diagnostic" },
        )).profiles!!
        assertEquals(listOf(null, null), result.map { it.error })
        assertEquals(listOf(0, 1), result.map { it.status })
        assertEquals(listOf(0, 42), result.map { it.ping })
    }

    @Test
    fun invalidRoutePortsSkipOnlyThatRule() {
        fun restore(port: String, source: String) = BackupRestore.decode(
            JSONObject().put("rules", JSONArray(listOf(
                encodedParcelable(RuleEntity(id = 1, port = "443")),
                encodedParcelable(RuleEntity(id = 2, port = port, sourcePort = source)),
            ))), false, true, false,
        )
        // 端口写坏的规则按损坏记录跳过并计数，其余规则照常恢复
        for (bad in listOf("65536", "-1", ", ,", "443:80", "1:2:3", ":abc", "80,443x")) {
            for (decoded in listOf(restore(bad, ""), restore("", bad))) {
                assertEquals(1, decoded.skipped)
                assertEquals(listOf(1L), decoded.rules!!.map { it.id })
            }
        }
        val ports = "0, 80, 00100:200, :1024, 65535:, :"
        assertEquals(ports, restore(ports, "443\n8080").rules!!.last().port)
    }

    @Test
    fun backupNormalizesXhttpBeforeReturningProfiles() {
        val profiles = listOf(VMessBean(), VMessBean().apply { alterId = -1 }, TrojanBean()).mapIndexed { index, bean ->
            profile(index + 1L, bean) {
                xhttpMode = " STREAM-UP "
                xhttpExtra = """{"noSSEHeader":true,"XPADDINGBYTES":"500-100"}"""
            }.apply { core = ProxyEntity.CORE_XRAY }
        }
        val result = decode(profiles)
        assertEquals(0, result.skipped)
        assertEquals(listOf(1L, 2L, 3L), result.profiles!!.map { it.id })
        for (entity in result.profiles) {
            assertEquals(ProxyEntity.CORE_XRAY, entity.core)
            val bean = entity.requireBean() as StandardV2RayBean
            assertEquals("stream-up", bean.xhttpMode)
            assertEquals("""{"xPaddingBytes":"100-500","noSSEHeader":true}""", bean.xhttpExtra)
        }
    }

    @Test
    fun invalidXhttpRecordsAreSkippedWithoutLosingValidRecords() {
        val result = decode(listOf(
            profile(1),
            profile(2) { xhttpExtra = """{"downloadSettings":{"address":"test-secret"}}""" },
            profile(3, TrojanBean()) { xhttpMode = "invalid-mode" },
            profile(4) { xhttpExtra = """{"unknownKey":true}""" },
            profile(5) { xhttpExtra = "not-json" },
        ))
        assertEquals(4, result.skipped)
        assertEquals(listOf(1L), result.profiles!!.map { it.id })
    }

    @Test
    fun invalidXhttpCannotLeaveBrokenReferencesOrAnEmptyRestore() {
        val invalid = profile(2) { xhttpExtra = """{"downloadSettings":{}}""" }
        assertThrows(IllegalArgumentException::class.java) { decode(listOf(invalid)) }
        val error = assertThrows(BackupIntegrityException::class.java) {
            decode(listOf(profile(1), invalid), ProxyGroup(id = 1, frontProxy = 2))
        }
        assertEquals(BackupIntegrity.Kind.GROUP_FRONT_PROXY, error.breaks.single().kind)
        assertEquals(1, error.breaks.single().count)
    }

    @Test
    fun staleGroupProxiesAreClearedWhenNoRecordWasLost() {
        // 旧版分组编辑页会写回已删节点的 id；没丢记录时照常恢复，失效的前置 / 落地改成空值
        val decoded = decode(listOf(profile(1)), ProxyGroup(id = 1, frontProxy = 77, landingProxy = 1))
        val group = decoded.groups!!.single()
        assertEquals(-1L, group.frontProxy)
        assertEquals(1L, group.landingProxy)
    }

    @Test
    fun skippedProfileOnlyBreaksReferencesToItsOwnIdWhenKnown() {
        val invalid = profile(2) { xhttpMode = "invalid-mode" }
        fun restore(target: Long, unknown: Boolean = false): BackupRestore.Decoded {
            val chain = ProxyEntity(id = 3, groupId = 1).putBean(ChainBean().apply {
                initializeDefaultValues()
                proxies = listOf(1L, target)
            })
            val nodes = JSONArray(listOf(profile(1), invalid, chain).map(::encodedParcelable))
            if (unknown) nodes.put(JSONObject.NULL)
            val backup = JSONObject()
                .put("profiles", nodes)
                .put("groups", JSONArray(listOf(encodedParcelable(ProxyGroup(id = 1)))))
                .put("rules", JSONArray(listOf(encodedParcelable(RuleEntity(id = 1, outbound = target)))))
            return BackupRestore.decode(backup, true, true, false)
        }
        val decoded = restore(99)
        assertEquals(1, decoded.skipped)
        assertEquals(listOf(1L, 99L), decoded.profiles!!.last().chainBean!!.proxies)
        assertEquals(99L, decoded.rules!!.single().outbound)
        for (attempt in listOf({ restore(2) }, { restore(99, unknown = true) })) {
            val error = assertThrows(BackupIntegrityException::class.java) { val _ = attempt() }
            assertEquals(listOf(BackupIntegrity.Kind.CHAIN_MEMBER, BackupIntegrity.Kind.RULE_OUTBOUND), error.breaks.map { it.kind })
        }
    }

    @Test
    fun restoringLostParametersKeepsTheMarkerInsteadOfInventingAPath() {
        val result = decode(listOf(profile(1) { path = "" }))
        assertEquals(0, result.skipped)
        assertTrue((result.profiles!!.single().requireBean() as StandardV2RayBean).xhttpParametersLost())
    }

    // ------------------------------------------------------ 备份页导入：跳过无效记录的提示

    private enum class Close { OK, BACK, PAGE_DESTROYED }

    @Test fun skippedNoticeClosedWithOk() = importWithSkippedRecord(Close.OK)
    @Test fun skippedNoticeClosedWithBack() = importWithSkippedRecord(Close.BACK)
    @Test fun skippedNoticeGoneWithThePage() = importWithSkippedRecord(Close.PAGE_DESTROYED)

    // 有跳过的记录：数据已提交、进度框已关，提示框挡在重启之前；提示框以任何方式消失后才重启
    private fun importWithSkippedRecord(close: Close) {
        val before = stopRequests()
        val main = importRules(RuleEntity(id = 1, port = "443"), RuleEntity(id = 2, port = "65536"))
        try {
            // 导入前停服务的那一次
            assertEquals(before + 1, stopRequests())
            assertEquals(listOf(1L), ui.offMain { SagerDatabase.rulesDao.allRules().map { it.id } })
            val showing = ShadowDialog.getShownDialogs().filter { it.isShowing }
            val notice = showing.singleOrNull() as? AlertDialog
                ?: error("应只剩跳过提示一个对话框（进度框已关），实际 ${showing.size} 个")
            assertEquals(
                app.getString(R.string.backup_import_skipped, 1),
                notice.findViewById<TextView>(android.R.id.message)!!.text.toString(),
            )
            // 提示框开着时等过重启的延迟：重启还没开始
            waitRestartDelay()
            assertEquals("提示框关闭之前就开始重启", before + 1, stopRequests())
            when (close) {
                Close.OK -> notice.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                Close.BACK -> notice.cancel()
                Close.PAGE_DESTROYED -> ui.destroyNow(main)
            }
            shadowOf(Looper.getMainLooper()).idle()
            UiSettle.settle()
            assertFalse(notice.isShowing)
            waitRestartDelay()
            assertEquals("提示框关闭后没有重启", before + 2, stopRequests())
        } finally {
            SagerConnection.restartingApp = false
        }
    }

    @Test
    fun importWithoutSkippedRecordsRestartsWithoutNotice() {
        val before = stopRequests()
        importRules(RuleEntity(id = 1, port = "443"))
        try {
            assertEquals(listOf(1L), ui.offMain { SagerDatabase.rulesDao.allRules().map { it.id } })
            assertEquals(0, ShadowDialog.getShownDialogs().count { it.isShowing })
            waitRestartDelay()
            // 导入前停服务一次，紧接着重启又停一次
            assertEquals(before + 2, stopRequests())
        } finally {
            SagerConnection.restartingApp = false
        }
    }

    // 主界面上放一个备份页，导入只含这几条规则的备份并点确认；返回时恢复已提交（或停在提示框上）
    private fun importRules(vararg rules: RuleEntity): ActivityController<MainActivity> {
        UiFixtures.install()
        val main = ui.launch<MainActivity>()
        val fragment = BackupFragment()
        main.get().supportFragmentManager.beginTransaction().add(R.id.fragment_holder, fragment).commitNow()
        UiSettle.settle()
        val backup = File(app.cacheDir, "skipped_backup.json")
        backup.writeText(
            JSONObject().put("version", 1).put("rules", JSONArray(rules.map(::encodedParcelable))).toString()
        )
        try {
            fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) { fragment.startImport(Uri.fromFile(backup)) }
            UiSettle.settle()
            val confirm = (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)
            assertTrue("前置条件：导入确认框不可点", confirm.isEnabled)
            confirm.performClick()
            // AlertController 把按钮点击转成消息投给主 looper：空转一次，确认框的监听器才真正执行
            shadowOf(Looper.getMainLooper()).idle()
            UiSettle.settle()
        } finally {
            backup.delete()
        }
        return main
    }

    // 测试里绑不上 :bg（ShadowNoBindContextImpl），重启的绑定立即失败并复位 restartingApp，看不出是否重启过；
    // 改看 SagerNet.stopService 发出的 CLOSE 广播：导入前停服务一次，triggerFullRestart 开头再停一次
    private fun stopRequests() = shadowOf(app).broadcastIntents.count { it.action == Action.CLOSE }

    // triggerFullRestart 在 appScope 里 delay(500) 之后才去连 :bg：真实时间等它走完，不连累别的用例
    private fun waitRestartDelay() {
        Thread.sleep(800)
        UiSettle.settle()
    }
}
