package io.nekohasekai.sagernet.ui

import android.os.Bundle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher

class SwitchActivity : ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    override val isDialog = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 同 ProfileSelectActivity：进程恢复时 Fragment 已按 arguments 重建
        if (savedInstanceState != null) return
        supportFragmentManager.beginTransaction()
            .replace(
                R.id.fragment_holder,
                ConfigurationFragment.newSelectInstance(
                    ConfigurationFragment.NO_SELECTION, ConfigurationFragment.NO_SELECTION, R.string.action_switch
                )
            )
            .commitAllowingStateLoss()
    }

    override fun returnProfile(profileId: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = profileId
        // 刷新要重读行，放到后台；进程级：finish() 之后照常完成，不碰界面
        runOnDefaultDispatcher { ProfileRepository.postSelectionChanged(old, profileId) }
        SagerNet.reloadService()
        finish()
    }
}