/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2017 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package io.nekohasekai.sagernet

import android.content.Intent
import android.os.Bundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.stateOrStopped
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.ServiceShortcutActivity

@Suppress("DEPRECATION")
class QuickToggleShortcut : ServiceShortcutActivity() {
    private var profileId = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_CREATE_SHORTCUT) {
            setResult(RESULT_OK, ShortcutManagerCompat.createShortcutResultIntent(this,
                ShortcutInfoCompat.Builder(this, "toggle")
                    .setIntent(Intent(this,
                        QuickToggleShortcut::class.java).setAction(Intent.ACTION_MAIN))
                    .setIcon(IconCompat.createWithResource(this,
                        R.drawable.ic_qu_shadowsocks_launcher))
                    .setShortLabel(getString(R.string.quick_toggle))
                    .build()))
            finish()
        } else {
            // The exported creator alias only handles ACTION_CREATE_SHORTCUT.
            // Actual toggle intents target this non-exported activity.
            if (intent.component?.className != QuickToggleShortcut::class.java.name) {
                finish()
                return
            }
            profileId = intent.getLongExtra("profile", -1L)
            if (!connectOrFinish()) return
            if (profileId >= 0 && profileId != DataStore.selectedProxy &&
                ShortcutManagerCompat.getShortcuts(this, ShortcutManagerCompat.FLAG_MATCH_PINNED)
                    .none { it.id == "shortcut-profile-$profileId" }
            ) {
                profileId = -1L
            }
            reportShortcutUsed(if (profileId >= 0) "shortcut-profile-$profileId" else "toggle")
        }
    }

    override fun onServiceConnected(service: ISagerNetService) {
        val state = service.stateOrStopped
        val previous = DataStore.selectedProxy
        when {
            state.canStop -> {
                if (profileId == previous || profileId == -1L) {
                    SagerNet.stopService()
                } else {
                    DataStore.selectedProxy = profileId
                    SagerNet.reloadService()
                }
            }
            state == BaseService.State.Stopped -> {
                if (profileId >= 0L) DataStore.selectedProxy = profileId
                SagerNet.startService()
            }
        }
        // 与列表里点选同样刷新新旧两行：主界面还在后台时，选中标记不能停在旧节点。进程级，finish() 之后照常完成
        if (profileId >= 0L && profileId != previous) {
            runOnDefaultDispatcher { ProfileRepository.postSelectionChanged(previous, profileId) }
        }
        finish()
    }
}
