package com.libremobileos.sidebar.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.service.SidebarMonitorService
import com.libremobileos.sidebar.service.SidebarService
import com.libremobileos.sidebar.utils.Logger

/**
 * @author KindBrave
 * @since 2023/9/19
 */
class BootReceiver : BroadcastReceiver() {
    private val logger = Logger(TAG)

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        logger.d("Boot Completed")
        val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
        // Clear any stale temporary auto-enable state from before reboot.
        if (sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)) {
            sharedPrefs.edit().putBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false).apply()
        }

        val mainEnabled = sharedPrefs.getBoolean(SidebarService.SIDELINE, false)
        val autoEnableEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLE_SELECTED_APPS, false)

        if (mainEnabled) {
            context.startServiceAsUser(
                Intent(context, SidebarService::class.java),
                UserHandle(UserHandle.USER_CURRENT)
            )
            logger.d("Started SidebarService")
        } else if (autoEnableEnabled) {
            context.startServiceAsUser(
                Intent(context, SidebarMonitorService::class.java),
                UserHandle(UserHandle.USER_CURRENT)
            )
            logger.d("Started SidebarMonitorService")
        }
    }
}
