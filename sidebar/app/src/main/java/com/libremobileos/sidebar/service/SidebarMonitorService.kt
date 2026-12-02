/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-FileCopyrightText: 2026 The ExpressiveOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.service

import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.Service
import android.app.TaskStackListener
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.UserHandle
import android.view.Display
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.ui.sidebar.SidebarPerAppConfigFragment
import com.libremobileos.sidebar.utils.Logger

/**
 * Event-driven service that monitors foreground app transitions via TaskStackListener
 * and automatically enables/disables the sidebar for user-selected apps.
 * Only active when auto-enable is ON, main sidebar is OFF, and the screen is interactive.
 */
class SidebarMonitorService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val logger = Logger("SidebarMonitorService")

    private lateinit var sharedPrefs: SharedPreferences
    private lateinit var powerManager: PowerManager
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile
    private var isTaskListenerRegistered = false
    private var isScreenReceiverRegistered = false

    @Volatile
    private var lastForegroundApp = ""
    @Volatile
    private var lastSidebarState = false

    private val checkFocusedTaskRunnable = Runnable {
        checkFocusedTask()
    }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo?) {
            if (taskInfo == null || taskInfo.displayId != Display.DEFAULT_DISPLAY) return
            val pkg = taskInfo.topActivity?.packageName ?: return
            workerHandler?.let { h ->
                h.removeCallbacks(checkFocusedTaskRunnable)
                h.post { evaluatePackage(pkg) }
            }
        }

        override fun onTaskStackChanged() {
            workerHandler?.let { h ->
                h.removeCallbacks(checkFocusedTaskRunnable)
                h.post(checkFocusedTaskRunnable)
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    logger.d("Screen off: pausing task stack listener")
                    unregisterTaskStackListener()
                    workerHandler?.removeCallbacks(checkFocusedTaskRunnable)
                }
                Intent.ACTION_SCREEN_ON -> {
                    logger.d("Screen on: resuming task stack listener if needed")
                    updateMonitoringState()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        logger.d("onCreate")

        sharedPrefs = applicationContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
        powerManager = getSystemService(PowerManager::class.java)!!
        workerThread = HandlerThread("SidebarMonitor").apply { start() }
        workerHandler = Handler(workerThread!!.looper)

        sharedPrefs.registerOnSharedPreferenceChangeListener(this)
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        isScreenReceiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        logger.d("onStartCommand")
        if (!shouldMonitor()) {
            logger.d("Monitoring not required (masterEnabled or autoEnable off), stopping")
            clearAutoEnabledState()
            stopSelf()
            return START_NOT_STICKY
        }
        updateMonitoringState()
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        logger.d("onDestroy")
        unregisterTaskStackListener()
        if (isScreenReceiverRegistered) {
            isScreenReceiverRegistered = false
            runCatching { unregisterReceiver(screenReceiver) }
        }
        if (::sharedPrefs.isInitialized) {
            sharedPrefs.unregisterOnSharedPreferenceChangeListener(this)
            clearAutoEnabledState()
        }
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerHandler = null
        workerThread = null
        super.onDestroy()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        when (key) {
            SidebarService.SIDELINE, KEY_AUTO_ENABLE_SELECTED_APPS -> {
                if (!shouldMonitor()) {
                    unregisterTaskStackListener()
                    clearAutoEnabledState()
                    stopSelf()
                } else {
                    updateMonitoringState()
                }
            }
            SidebarPerAppConfigFragment.PREF_AUTO_APPS -> {
                if (shouldMonitor() && powerManager.isInteractive) {
                    workerHandler?.post {
                        lastForegroundApp = ""
                        checkFocusedTask()
                    }
                }
            }
        }
    }

    private fun shouldMonitor(): Boolean {
        val masterEnabled = sharedPrefs.getBoolean(SidebarService.SIDELINE, false)
        val autoEnableEnabled = sharedPrefs.getBoolean(KEY_AUTO_ENABLE_SELECTED_APPS, false)
        return autoEnableEnabled && !masterEnabled
    }

    private fun updateMonitoringState() {
        if (!shouldMonitor()) {
            unregisterTaskStackListener()
            clearAutoEnabledState()
            stopSelf()
            return
        }
        if (powerManager.isInteractive) {
            registerTaskStackListener()
            workerHandler?.let { h ->
                h.removeCallbacks(checkFocusedTaskRunnable)
                h.post(checkFocusedTaskRunnable)
            }
        } else {
            unregisterTaskStackListener()
        }
    }

    private fun registerTaskStackListener() {
        if (isTaskListenerRegistered) return
        runCatching {
            ActivityTaskManager.getService().registerTaskStackListener(taskStackListener)
            isTaskListenerRegistered = true
            logger.d("Registered TaskStackListener")
        }.onFailure { e ->
            logger.e("Failed to register TaskStackListener", e)
        }
    }

    private fun unregisterTaskStackListener() {
        if (!isTaskListenerRegistered) return
        isTaskListenerRegistered = false
        runCatching {
            ActivityTaskManager.getService().unregisterTaskStackListener(taskStackListener)
            logger.d("Unregistered TaskStackListener")
        }.onFailure { e ->
            logger.e("Failed to unregister TaskStackListener", e)
        }
    }

    private fun checkFocusedTask() {
        if (!shouldMonitor() || !powerManager.isInteractive) return
        val pkg = runCatching {
            val info = ActivityTaskManager.getService().focusedRootTaskInfo
            if (info != null && info.displayId == Display.DEFAULT_DISPLAY) {
                info.topActivity?.packageName
            } else {
                null
            }
        }.onFailure { e ->
            logger.e("Error querying focused root task", e)
        }.getOrNull()

        if (!pkg.isNullOrEmpty()) {
            evaluatePackage(pkg)
        }
    }

    private fun evaluatePackage(foregroundPackage: String) {
        if (!shouldMonitor()) {
            if (lastSidebarState) {
                lastSidebarState = false
                stopSidebarService()
            }
            return
        }
        if (foregroundPackage == lastForegroundApp) return

        val autoApps = sharedPrefs.getStringSet(
            SidebarPerAppConfigFragment.PREF_AUTO_APPS,
            emptySet()
        ) ?: emptySet()
        val shouldShow = autoApps.contains(foregroundPackage)
        logger.d("Foreground app: $foregroundPackage -> shouldShow=$shouldShow")

        if (shouldShow && !lastSidebarState) {
            lastSidebarState = true
            startSidebarService()
        } else if (!shouldShow && lastSidebarState) {
            lastSidebarState = false
            stopSidebarService()
        }
        lastForegroundApp = foregroundPackage
    }

    private fun startSidebarService() {
        logger.d("Starting sidebar service for auto-enable")
        try {
            sharedPrefs.edit().putBoolean(KEY_AUTO_ENABLED_TEMP, true).apply()
            startServiceAsUser(
                Intent(this, SidebarService::class.java),
                UserHandle(UserHandle.USER_CURRENT)
            )
        } catch (e: Exception) {
            logger.e("Error starting sidebar service", e)
        }
    }

    private fun stopSidebarService() {
        logger.d("Stopping sidebar service for auto-enable")
        try {
            sharedPrefs.edit().putBoolean(KEY_AUTO_ENABLED_TEMP, false).apply()
        } catch (e: Exception) {
            logger.e("Error stopping sidebar service", e)
        }
    }

    private fun clearAutoEnabledState() {
        workerHandler?.removeCallbacksAndMessages(null)
        lastSidebarState = false
        lastForegroundApp = ""
        if (sharedPrefs.getBoolean(KEY_AUTO_ENABLED_TEMP, false)) {
            sharedPrefs.edit().putBoolean(KEY_AUTO_ENABLED_TEMP, false).apply()
        }
    }

    companion object {
        const val KEY_AUTO_ENABLE_SELECTED_APPS = "sidebar_auto_enable_selected_apps"
        const val KEY_AUTO_ENABLED_TEMP = "sidebar_auto_enabled_temp"
    }
}
