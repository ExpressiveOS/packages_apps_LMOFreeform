package com.libremobileos.sidebar.ui.all_app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_PROFILE_AVAILABLE
import android.content.Intent.ACTION_PROFILE_UNAVAILABLE
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.UserHandle
import android.os.UserManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.getBadgedIcon
import com.libremobileos.sidebar.utils.getSidebarFilteredUsers
import com.libremobileos.sidebar.utils.isResizeableActivity
import com.libremobileos.sidebar.utils.isSidebarUserAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Collections

/**
 * @author KindBrave
 * @since 2023/10/25
 */
class AllAppViewModel(private val application: Application) : AndroidViewModel(application) {
    private val logger = Logger("AllAppViewModel")
    private val listLock = Any()
    val appListFlow: StateFlow<List<AppInfo>>
        get() = _appList.asStateFlow()
    private val _appList = MutableStateFlow<List<AppInfo>>(emptyList())
    private val _isLoading = MutableStateFlow(true)
    val isLoadingFlow: StateFlow<Boolean>
        get() = _isLoading.asStateFlow()
    private val appComparator = AppComparator()

    private val appContext = application.applicationContext
    private val userManager = application.getSystemService(Context.USER_SERVICE) as UserManager
    private val launcherApps = application.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps

    private val userProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            logger.d("userProfileReceiver received ${intent.action}")
            initAllAppList()
        }
    }

    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            logger.d("onPackageRemoved: $packageName")
            val userId = user.identifier
            viewModelScope.launch(Dispatchers.IO) {
                synchronized(listLock) {
                    _appList.value = _appList.value.filterNot {
                        it.packageName == packageName && it.userId == userId
                    }
                }
                _isLoading.value = false
            }
        }

        override fun onPackageAdded(packageName: String, user: UserHandle) {
            logger.d("onPackageAdded: $packageName")
            viewModelScope.launch(Dispatchers.IO) {
                val userId = user.identifier
                val newEntry = try {
                    if (!userManager.isSidebarUserAllowed(userId)) {
                        logger.d("onPackageAdded: $packageName userId=$userId not allowed")
                        null
                    } else {
                        val info = application.packageManager.getApplicationInfo(
                            packageName,
                            PackageManager.GET_ACTIVITIES
                        )
                        val launchIntent = application.packageManager.getLaunchIntentForPackage(packageName)
                        val component = launchIntent?.component
                        if (component == null) {
                            null
                        } else if (!application.isResizeableActivity(component)) {
                            logger.d("onPackageAdded: activity not resizeable, skipped $component")
                            null
                        } else {
                            AppInfo(
                                info.loadLabel(application.packageManager).toString(),
                                application.getBadgedIcon(info, user),
                                info.packageName,
                                component.className,
                                userId
                            )
                        }
                    }
                } catch (_: PackageManager.NameNotFoundException) {
                    logger.d("onPackageAdded: package disappeared $packageName")
                    null
                } catch (e: Exception) {
                    logger.e("onPackageAdded: error in $packageName", e)
                    null
                }

                synchronized(listLock) {
                    val updated = _appList.value
                        .filterNot { it.packageName == packageName && it.userId == userId }
                        .toMutableList()
                    if (newEntry != null) {
                        updated.add(newEntry)
                        Collections.sort(updated, appComparator)
                    }
                    _appList.value = updated.toList()
                }
                _isLoading.value = false
            }
        }

        override fun onPackageChanged(packageName: String, user: UserHandle) {
            logger.d("onPackageChanged: $packageName")
            try {
                val appInfo = application.packageManager.getApplicationInfo(packageName, 0)
                if (!appInfo.enabled) {
                    onPackageRemoved(packageName, user)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                onPackageRemoved(packageName, user)
            } catch (e: Exception) {
                logger.e("onPackageChanged: error in $packageName", e)
            }
        }

        override fun onPackagesAvailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) {
        }

        override fun onPackagesUnavailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) {
        }
    }

    init {
        logger.d("init")
        initAllAppList()
        launcherApps.registerCallback(launcherAppsCallback)
        appContext.registerReceiverAsUser(
            userProfileReceiver,
            UserHandle.CURRENT,
            IntentFilter().apply {
                addAction(ACTION_PROFILE_AVAILABLE)
                addAction(ACTION_PROFILE_UNAVAILABLE)
            },
            null,
            null
        )
    }

    override fun onCleared() {
        logger.d("onCleared")
        runCatching { launcherApps.unregisterCallback(launcherAppsCallback) }
        runCatching { appContext.unregisterReceiver(userProfileReceiver) }
    }

    private fun initAllAppList() {
        viewModelScope.launch(Dispatchers.IO) {
            val loadedList = ArrayList<AppInfo>()
            userManager.getSidebarFilteredUsers().forEach { userInfo ->
                val list = launcherApps.getActivityList(null, userInfo.userHandle)
                list.forEach { info ->
                    val component = info.componentName
                    if (!application.isResizeableActivity(component)) {
                        logger.d("activity not resizeable, skipped $component")
                    } else {
                        loadedList.add(
                            AppInfo(
                                info.label.toString(),
                                info.getBadgedIcon(0),
                                component.packageName,
                                component.className,
                                userInfo.userId
                            )
                        )
                    }
                }
            }
            Collections.sort(loadedList, appComparator)
            synchronized(listLock) {
                _appList.value = loadedList.toList()
            }
            _isLoading.value = false
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                AllAppViewModel(
                    this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]!!
                )
            }
        }
    }

    private inner class AppComparator : Comparator<AppInfo> {
        override fun compare(p0: AppInfo, p1: AppInfo): Int {
            return Collator.getInstance().compare(p0.label, p1.label)
        }
    }
}
