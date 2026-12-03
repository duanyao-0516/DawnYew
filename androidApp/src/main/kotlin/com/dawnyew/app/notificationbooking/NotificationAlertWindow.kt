package com.dawnyew.app.notificationbooking

import android.content.SharedPreferences

internal class NotificationAlertWindow(private val prefs: SharedPreferences) {
    fun elapsed(scope: String, boot: Int, uptime: Long, wall: Long): Boolean {
        if (prefs.getString("scope", null) != scope) return true
        val lastUptime = prefs.getLong("uptime", 0L)
        val since = if (boot >= 0 && boot == prefs.getInt("boot", -1) && uptime >= lastUptime) {
            uptime - lastUptime
        } else {
            // Reboot resets elapsedRealtime. If the wall clock moved backward, wait at most one window after boot.
            (wall - prefs.getLong("wall", wall)).takeIf { it >= 0 } ?: uptime
        }
        return since >= WINDOW_MILLIS
    }

    fun record(scope: String, boot: Int, uptime: Long, wall: Long): Boolean =
        prefs.edit().putString("scope", scope).putInt("boot", boot).putLong("uptime", uptime).putLong("wall", wall).commit()

    companion object { const val WINDOW_MILLIS = 120_000L }
}
