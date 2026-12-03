package com.dawnyew.app.capture

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Coordinates restoration of the user's visible floating controls. Only Android binds accessibility. */
internal class FloatingProtectionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { FloatingCapturePreferences(this) }
    private var foreground = false
    private var stopping = false
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("enabled", FloatingCapturePreferences.PAUSED_KEY, FloatingCapturePreferences.PROTECTION_SINCE)) reconcile()
    }
    private val access = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = reconcile()
    }
    private val device = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = reconcile()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs.storage.registerOnSharedPreferenceChangeListener(changes)
        contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, access)
        contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, access)
        val events = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
        }
        // The listed system actions are protected, and every callback rechecks current settings.
        ContextCompat.registerReceiver(this, device, events, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        checkSystemStop(this, prefs)
        if (!eligible(this, prefs)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val token = prefs.statusNoticeToken() ?: run { stopSelf(startId); return START_NOT_STICKY }
        try {
            ServiceCompat.startForeground(this, FloatingServiceNotification.ID, FloatingServiceNotification.forProtection(this, token),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (_: IllegalStateException) {
            failStart()
            return START_NOT_STICKY
        } catch (_: SecurityException) {
            failStart()
            return START_NOT_STICKY
        }
        foreground = true
        stopping = false
        reconcile()
        return START_STICKY
    }

    private fun failStart() {
        prefs.backgroundProtection = false
        FloatingCaptureRuntime.reportMessage("系统暂未允许启动后台保护，可返回记账设置重试。")
        stopSelf()
    }

    private fun reconcile() {
        if (!eligible(this, prefs)) {
            stopping = true
            if (prefs.backgroundProtection && (!FloatingServiceNotification.allowed(this) || !FloatingCaptureRuntime.accessibilityEnabled(this))) {
                prefs.backgroundProtection = false
            }
            stopSelf()
        } else if (foreground) {
            FloatingCaptureAccessibilityService.refreshStatus()
            FloatingServiceNotification.sync(this, true, !FloatingCaptureRuntime.connected.value)
        }
        FloatingCaptureRuntime.refresh(this)
    }

    override fun onDestroy() {
        prefs.storage.unregisterOnSharedPreferenceChangeListener(changes)
        contentResolver.unregisterContentObserver(access)
        unregisterReceiver(device)
        if (instance === this) {
            instance = null
            if (foreground) {
                stopForeground(STOP_FOREGROUND_DETACH)
                foreground = false
                // Return the same ID to the ordinary status card when it is still requested.
                FloatingServiceNotification.sync(this, prefs.enabled, !FloatingCaptureRuntime.connected.value, force = true)
            }
            FloatingCaptureRuntime.refresh(this)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private var instance: FloatingProtectionService? = null
        val running get() = instance?.let { it.foreground && !it.stopping } == true

        private fun eligible(context: Context, prefs: FloatingCapturePreferences) = prefs.backgroundProtection && !prefs.protectionNeedsResume && prefs.enabled &&
            !prefs.manuallyPaused && !prefs.statusNoticeHidden && FloatingServiceNotification.allowed(context) &&
            FloatingCaptureRuntime.accessibilityEnabled(context)

        private fun checkSystemStop(context: Context, prefs: FloatingCapturePreferences) {
            if (running || !prefs.backgroundProtection || prefs.protectionNeedsResume) return
            val exit = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .firstOrNull { it.processName == context.applicationInfo.processName } ?: return
            // Older releases share this reason between user stops and updates. Keep the user's
            // preference, and let a touch restore it when Android's reason is ambiguous.
            if (exit.reason == ApplicationExitInfo.REASON_USER_REQUESTED && exit.timestamp >= prefs.protectionSince) prefs.holdProtection()
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            val prefs = FloatingCapturePreferences(context)
            if (!enabled) {
                prefs.backgroundProtection = false
                context.stopService(Intent(context, FloatingProtectionService::class.java))
            } else if (!prefs.enabled || prefs.manuallyPaused || !FloatingCaptureRuntime.accessibilityEnabled(context)) {
                FloatingCaptureRuntime.reportMessage("请先启用并授权悬浮球，恢复悬浮显示后再开启后台保护。")
            } else if (!FloatingServiceNotification.allowed(context)) {
                FloatingCaptureRuntime.reportMessage("请先允许「悬浮球运行状态」通知，再开启后台保护。")
            } else {
                if (prefs.statusNoticeHidden) prefs.restoreStatusNotice()
                prefs.backgroundProtection = true
                resume(context)
            }
            FloatingCaptureRuntime.refresh(context)
        }

        /** Called only for an explicit foreground/control action or the system boot/update exemptions. */
        fun resume(context: Context) {
            val prefs = FloatingCapturePreferences(context)
            if (!prefs.backgroundProtection) return
            checkSystemStop(context, prefs)
            if (prefs.protectionNeedsResume) { FloatingCaptureRuntime.refresh(context); return }
            if (!FloatingServiceNotification.allowed(context) || !FloatingCaptureRuntime.accessibilityEnabled(context)) {
                prefs.backgroundProtection = false
                return
            }
            if (!eligible(context, prefs) || running) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, FloatingProtectionService::class.java))
            } catch (_: IllegalStateException) {
                prefs.backgroundProtection = false
                FloatingCaptureRuntime.reportMessage("系统暂未允许恢复后台保护，可返回记账设置重试。")
            } catch (_: SecurityException) {
                prefs.backgroundProtection = false
                FloatingCaptureRuntime.reportMessage("后台保护权限已变化，请检查通知和悬浮球授权。")
            }
        }
    }
}
