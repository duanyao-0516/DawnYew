package com.dawnyew.app.capture

import android.app.NotificationManager
import android.app.KeyguardManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityManager
import com.dawnyew.presentation.FloatingWindowState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Connection status is process-local; an enabled preference is not proof of a live service. */
internal object FloatingCaptureRuntime {
    val connected = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun accessibilityEnabled(context: Context): Boolean {
        val service = ComponentName(context, FloatingCaptureAccessibilityService::class.java)
        val enabled = try { Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }
            catch (_: SecurityException) { null }
        if (enabled.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }) return true
        return context.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.let { info -> ComponentName(info.packageName, info.name) == service } }
    }

    fun screenAvailable(context: Context): Boolean {
        val guard = context.getSystemService(KeyguardManager::class.java)
        return context.getSystemService(PowerManager::class.java).isInteractive &&
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
            !guard.isKeyguardLocked && !guard.isDeviceLocked
    }

    fun reportMessage(text: String) {
        message.value = text
        CaptureRuntime.settings.update { it.copy(floatingMessage = text) }
    }

    fun report(window: FloatingWindowState) {
        CaptureRuntime.settings.update { it.copy(floatingWindowState = window) }
    }

    fun refresh(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val app = context.applicationContext
            main.post { refresh(app) }
            return
        }
        val preferences = FloatingCapturePreferences(context)
        val disconnected = when {
            !preferences.enabled -> FloatingWindowState.OFF
            preferences.manuallyPaused -> FloatingWindowState.PAUSED
            connected.value -> null
            accessibilityEnabled(context) -> FloatingWindowState.WAITING_FOR_SERVICE
            else -> FloatingWindowState.PERMISSION_REQUIRED
        }
        val status = if (!preferences.enabled) null else message.value ?: when {
            !FloatingCaptureNotifications.canNotify(context) -> "通知未开启，请在记账设置中开启通知，以便查看、修改或撤销记账结果。"
            else -> null
        }
        CaptureRuntime.settings.update { it.copy(
            floatingEnabled = preferences.enabled,
            floatingProtectionEnabled = preferences.backgroundProtection,
            floatingProtectionRunning = FloatingProtectionService.running,
            floatingProtectionNeedsResume = preferences.protectionNeedsResume,
            floatingBallStyle = preferences.style,
            floatingConnected = connected.value,
            floatingWindowState = disconnected ?: it.floatingWindowState,
            floatingAlertStatus = importanceLabel(FloatingReviewNotification.importance(context)),
            floatingAutoResultStatus = importanceLabel(FloatingCaptureNotifications.autoResultImportance(context)),
            floatingAutoBook = preferences.autoBook,
            floatingStatusNotificationAllowed = FloatingServiceNotification.allowed(context),
            floatingStatusNotificationPosted = FloatingServiceNotification.active(context) != null,
            floatingStatusNotificationHidden = preferences.statusNoticeHidden,
            floatingMessage = status,
        ) }
    }

    private fun importanceLabel(importance: Int) = when (importance) {
        NotificationManager.IMPORTANCE_HIGH, NotificationManager.IMPORTANCE_MAX -> "高重要性"
        NotificationManager.IMPORTANCE_NONE -> "已关闭"
        else -> "普通提醒"
    }
}
