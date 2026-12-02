/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.service.SidebarMonitorService
import com.libremobileos.sidebar.service.SidebarService
import com.libremobileos.sidebar.utils.Logger

class GameSpaceReceiver : BroadcastReceiver() {
    private val logger = Logger(TAG)

    companion object {
        private const val TAG = "GameSpaceReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != SidebarService.ACTION_GAME_START && action != SidebarService.ACTION_GAME_STOP) {
            return
        }
        val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
        val mainEnabled = sharedPrefs.getBoolean(SidebarService.SIDELINE, false)
        val autoEnabledTemp = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val autoEnableEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLE_SELECTED_APPS, false)
        if (!mainEnabled && !autoEnabledTemp && !autoEnableEnabled) {
            logger.d("Ignoring $action because sidebar is disabled")
            return
        }

        logger.d("onReceive: $action")
        val serviceIntent = Intent(context, SidebarService::class.java).apply {
            this.action = action
        }
        context.startServiceAsUser(serviceIntent, UserHandle.CURRENT)
    }
}
