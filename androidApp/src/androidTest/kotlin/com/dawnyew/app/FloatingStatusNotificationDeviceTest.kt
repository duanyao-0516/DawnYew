package com.dawnyew.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.capture.CaptureRuntime
import com.dawnyew.app.capture.FloatingCapturePreferences
import com.dawnyew.app.capture.FloatingCaptureRuntime
import com.dawnyew.app.capture.FloatingServiceNotification
import com.dawnyew.app.capture.FloatingServiceReceiver
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FloatingStatusNotificationDeviceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private fun main(run: () -> Unit) = instrument.runOnMainSync(run)
    private fun visible() = manager.activeNotifications.singleOrNull { it.id == FloatingServiceNotification.ID }?.notification
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(80)
        assertTrue("Notification state did not settle", condition())
    }

    @Test fun dismissalSurvivesSyncRebootAndUpdateWhileStaleActionsCannotHideTheNextNotice() {
        val prefs = FloatingCapturePreferences(context)
        val wasEnabled = prefs.enabled
        val wasPaused = prefs.manuallyPaused
        val wasHidden = prefs.statusNoticeHidden
        if (Build.VERSION.SDK_INT >= 33) instrument.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        fun sync() = main { FloatingServiceNotification.sync(context, prefs.enabled) }
        try {
            main { prefs.enabled = false; prefs.enabled = true }
            sync()
            await { visible() != null }
            val original = requireNotNull(visible())
            assertEquals(Build.VERSION.SDK_INT >= 34, original.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(FloatingServiceNotification.CHANNEL).importance)
            assertNotNull("A swipe must reach the running configuration", original.deleteIntent)
            original.deleteIntent.send()
            await { prefs.statusNoticeHidden && visible() == null }
            assertTrue(prefs.enabled)
            for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
                main { FloatingServiceReceiver().onReceive(context, Intent(action)) }
                sync()
                assertTrue(FloatingCapturePreferences(context).statusNoticeHidden)
                assertNull(visible())
            }
            val recreated = FloatingCapturePreferences(context)
            main { recreated.manuallyPaused = true; recreated.manuallyPaused = false }
            sync()
            assertNull(visible())
            main { FloatingServiceNotification.restore(context) }
            await { !prefs.statusNoticeHidden && visible() != null }
            original.deleteIntent.send()
            instrument.waitForIdleSync()
            assertFalse(prefs.statusNoticeHidden)
            val restored = requireNotNull(visible()).deleteIntent
            main { prefs.enabled = false }
            sync()
            await { visible() == null }
            main { prefs.enabled = true }
            sync()
            await { visible() != null }
            restored.send()
            instrument.waitForIdleSync()
            assertFalse(prefs.statusNoticeHidden)
            assertTrue(prefs.enabled)
            main { FloatingCaptureRuntime.refresh(context) }
            await { CaptureRuntime.settings.value.floatingStatusNotificationPosted }
            manager.cancel(FloatingServiceNotification.ID)
            await { visible() == null }
            main { FloatingCaptureRuntime.refresh(context) }
            assertFalse(CaptureRuntime.settings.value.floatingStatusNotificationPosted)
            assertTrue(CaptureRuntime.settings.value.floatingStatusNotificationAllowed)
            assertFalse(prefs.statusNoticeHidden)
        } finally {
            main {
                prefs.enabled = false
                if (wasEnabled) {
                    prefs.enabled = true
                    prefs.manuallyPaused = wasPaused
                    if (wasHidden) prefs.dismissStatusNotice(prefs.statusNoticeToken())
                }
                FloatingServiceNotification.sync(context, wasEnabled)
                FloatingCaptureRuntime.refresh(context)
            }
        }
    }
}
