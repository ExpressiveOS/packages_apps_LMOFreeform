package com.libremobileos.sidebar.bean

import android.graphics.drawable.Drawable

data class AppInfo(
    val label: String,
    val icon: Drawable,
    val packageName: String,
    val activityName: String,
    val userId: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppInfo) return false
        return packageName == other.packageName &&
            activityName == other.activityName &&
            userId == other.userId
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + activityName.hashCode()
        result = 31 * result + userId
        return result
    }
}
