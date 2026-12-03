package com.dawnyew.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.capture.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FloatingProtectionDeviceTest {
    @Test fun protectionReusesTheVisibleStatusAndSwipingItEndsOnlyProtection() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        check(app.packageName.endsWith(".validation"))
        val instrument = InstrumentationRegistry.getInstrumentation()
        val auto = instrument.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(auto.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun waitFor(check: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!check() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            assertTrue(check())
        }
        val prefs = FloatingCapturePreferences(app)
        val enabled = shell("settings get secure enabled_accessibility_services")
        val global = shell("settings get secure accessibility_enabled")
        val before = prefs.storage.all.toMap()
        val manager = app.getSystemService(NotificationManager::class.java)
        fun notice() = manager.activeNotifications.singleOrNull { it.id == FloatingServiceNotification.ID }?.notification
        try {
            if (Build.VERSION.SDK_INT >= 33) auto.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
            val own = ComponentName(app, FloatingCaptureAccessibilityService::class.java).flattenToString()
            val services = (enabled.split(':').filter { it.isNotBlank() && it != "null" } + own).distinct().joinToString(":")
            shell("settings put secure enabled_accessibility_services $services")
            shell("settings put secure accessibility_enabled 1")
            waitFor { FloatingCaptureRuntime.connected.value }
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { prefs.enabled = false; prefs.enabled = true; FloatingProtectionService.setEnabled(it, true) }
                waitFor { notice()?.let { it.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 } == true }
                assertEquals(1, manager.activeNotifications.count { it.notification.channelId == FloatingServiceNotification.CHANNEL })
                activity.onActivity { prefs.manuallyPaused = true }
                waitFor { !FloatingProtectionService.running && notice()?.let { it.flags and Notification.FLAG_FOREGROUND_SERVICE == 0 } == true }
                activity.onActivity { prefs.manuallyPaused = false; FloatingProtectionService.resume(it) }
                waitFor { FloatingProtectionService.running && notice()?.let { it.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 } == true }
                requireNotNull(notice()).deleteIntent.send()
                waitFor { !prefs.backgroundProtection && !FloatingProtectionService.running && notice() == null }
                assertTrue(prefs.enabled)
            }
        } finally {
            instrument.runOnMainSync {
                FloatingProtectionService.setEnabled(app, false)
                val edit = prefs.storage.edit().clear()
                for ((key, value) in before) when (value) {
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Long -> edit.putLong(key, value)
                    is Int -> edit.putInt(key, value)
                    is Float -> edit.putFloat(key, value)
                }
                edit.commit()
            }
            for ((key, value) in listOf("enabled_accessibility_services" to enabled, "accessibility_enabled" to global))
                shell(if (value == "null" || value.isBlank()) "settings delete secure $key" else "settings put secure $key $value")
        }
    }
}
