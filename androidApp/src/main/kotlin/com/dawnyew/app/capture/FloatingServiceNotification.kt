package com.dawnyew.app.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.dawnyew.app.MainActivity
import com.dawnyew.app.R

internal object FloatingServiceNotification {
    const val CHANNEL = "floating-capture-service"
    const val ID = 1913
    private const val GENERATION = "com.dawnyew.status.GENERATION"
    private const val PROTECTING = "com.dawnyew.status.PROTECTING"
    private val main = Handler(Looper.getMainLooper())
    private var pendingRead: Runnable? = null

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "悬浮球运行状态", NotificationManager.IMPORTANCE_LOW))
    }

    fun allowed(context: Context): Boolean {
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        return CapturePermissions.hasNotificationRuntimePermission(context) && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
    }

    fun active(context: Context): Notification? = context.getSystemService(NotificationManager::class.java)
        .activeNotifications.firstOrNull { it.id == ID && it.tag == null }?.notification

    /** notify/cancel enqueue work in system_server. Re-read the system's result after that work settles. */
    private fun refreshAfterChange(context: Context) {
        val app = context.applicationContext
        pendingRead?.let(main::removeCallbacks)
        val refresh = object : Runnable {
            var remaining = 3
            override fun run() {
                FloatingCaptureRuntime.refresh(app)
                if (--remaining > 0) main.postDelayed(this, 350) else pendingRead = null
            }
        }
        pendingRead = refresh
        main.postDelayed(refresh, 100)
    }

    fun restore(context: Context) {
        if (!allowed(context) || !FloatingCapturePreferences(context).restoreStatusNotice()) return
        sync(context, true, waitingForSystem = !FloatingCaptureRuntime.connected.value)
        FloatingCaptureRuntime.refresh(context)
    }

    fun sync(context: Context, enabled: Boolean, waitingForSystem: Boolean = false, force: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val prefs = FloatingCapturePreferences(context)
        val previous = active(context)
        if (!enabled || !prefs.enabled || prefs.statusNoticeHidden || !allowed(context)) {
            // Cancel even if an earlier notify is still queued and not yet in activeNotifications.
            manager.cancel(ID)
            if (previous != null) refreshAfterChange(context)
            return
        }
        val token = prefs.statusNoticeToken() ?: return
        val paused = prefs.manuallyPaused
        val title = when { paused -> "悬浮球已暂停"; waitingForSystem -> "悬浮球等待系统连接"; else -> "悬浮记账已开启" }
        val protecting = FloatingProtectionService.running
        if (!force && previous?.extras?.getString(GENERATION) == token && previous.extras.getCharSequence(Notification.EXTRA_TITLE) == title &&
            previous.extras.getBoolean(PROTECTING) == protecting) return
        val notification = build(context, token, paused, waitingForSystem, title, protecting)
        try { manager.notify(ID, notification) } catch (_: SecurityException) { /* Permission changed. */ }
        refreshAfterChange(context)
    }

    fun forProtection(context: Context, token: String): Notification {
        val waiting = !FloatingCaptureRuntime.connected.value
        return build(context, token, paused = false, waiting, if (waiting) "悬浮球等待系统连接" else "悬浮记账已开启", protecting = true)
    }

    private fun build(context: Context, token: String, paused: Boolean, waitingForSystem: Boolean, title: String, protecting: Boolean): Notification {
        val open = Intent(context, MainActivity::class.java).setAction(AndroidCaptureController.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val manage = PendingIntent.getActivity(context, ID, open, flags)
        // Intent identity includes data; a delayed swipe on a previous notice keeps its old generation.
        fun operation(action: String): PendingIntent = PendingIntent.getBroadcast(context, ID,
            Intent(context, FloatingServiceReceiver::class.java).setAction(action)
                .setData(Uri.Builder().scheme("dawnyew").authority("floating-status").appendPath(token).build()), flags)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_capture_shortcut).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(Build.VERSION.SDK_INT >= 34).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentTitle(title)
            .setContentText(when { paused -> "需要记账时可在此恢复"; waitingForSystem -> "点此检查无障碍授权与后台运行设置"; protecting -> "后台保护运行中 · 点此管理悬浮球"; else -> "点此管理悬浮球设置" })
            .setContentIntent(manage).setDeleteIntent(operation(FloatingServiceReceiver.DISMISS))
            .addExtras(Bundle().apply { putString(GENERATION, token); putBoolean(PROTECTING, protecting) })
            .addAction(0, if (paused) "恢复悬浮球" else "暂停悬浮球",
                operation(if (paused) FloatingServiceReceiver.RESUME else FloatingServiceReceiver.PAUSE))
            .addAction(0, "关闭悬浮球", operation(FloatingServiceReceiver.STOP)).build()
    }
}

class FloatingServiceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val preferences = FloatingCapturePreferences(context)
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            FloatingProtectionService.resume(context)
            if (preferences.enabled) FloatingServiceNotification.sync(context, true, waitingForSystem = !FloatingCaptureRuntime.connected.value)
            return
        }
        val token = intent.data?.lastPathSegment ?: return
        if (token != preferences.statusNoticeToken()) return
        when (action) {
            DISMISS -> if (!preferences.dismissStatusNotice(token)) return
            PAUSE, RESUME -> if (!preferences.statusNoticeHidden) preferences.manuallyPaused = action == PAUSE else return
            STOP -> {
                if (preferences.statusNoticeHidden) return
                preferences.enabled = false
                FloatingCaptureAccessibilityService.dismissPending()
            }
            else -> return
        }
        if (action == RESUME) FloatingProtectionService.resume(context)
        FloatingServiceNotification.sync(context, preferences.enabled, waitingForSystem = !FloatingCaptureRuntime.connected.value)
        FloatingCaptureRuntime.refresh(context)
    }

    companion object {
        internal const val STOP = "com.dawnyew.action.STOP_FLOATING"
        internal const val PAUSE = "com.dawnyew.action.PAUSE_FLOATING"
        internal const val RESUME = "com.dawnyew.action.RESUME_FLOATING"
        internal const val DISMISS = "com.dawnyew.action.DISMISS_FLOATING_STATUS"
    }
}
