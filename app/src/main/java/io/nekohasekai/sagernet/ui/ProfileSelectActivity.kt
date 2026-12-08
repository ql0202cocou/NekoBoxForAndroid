package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import io.nekohasekai.sagernet.R

class ProfileSelectActivity : ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    companion object {
        const val EXTRA_SELECTED_ID = "selectedId"
        const val EXTRA_SELECTED_GROUP_ID = "selectedGroupId"
        const val EXTRA_PROFILE_ID = "id"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 进程恢复时系统已按 arguments 重建了 Fragment，再 replace 会丢掉分组页状态
        if (savedInstanceState != null) return
        val selectedId = intent.getLongExtra(EXTRA_SELECTED_ID, ConfigurationFragment.NO_SELECTION)
        val selectedGroupId = intent.getLongExtra(EXTRA_SELECTED_GROUP_ID, ConfigurationFragment.NO_SELECTION)

        supportFragmentManager.beginTransaction()
            .replace(
                R.id.fragment_holder,
                ConfigurationFragment.newSelectInstance(selectedId, selectedGroupId, R.string.select_profile)
            )
            .commitAllowingStateLoss()
    }

    override fun returnProfile(profileId: Long) {
        setResult(RESULT_OK, Intent().apply {
            putExtra(EXTRA_PROFILE_ID, profileId)
        })
        finish()
    }

}