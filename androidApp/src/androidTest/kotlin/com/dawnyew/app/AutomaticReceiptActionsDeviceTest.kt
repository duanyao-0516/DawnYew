package com.dawnyew.app

import android.app.NotificationManager
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.capture.*
import com.dawnyew.core.DomainEngine
import com.dawnyew.core.OriginKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.*

@RunWith(AndroidJUnit4::class)
class AutomaticReceiptActionsDeviceTest {
    @Test fun actualOcrAutoBookingReceiptOpensSavedEntryAndUndoMovesOnlyThatEntryToTrash() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<DawnYewApplication>()
        val instrument = InstrumentationRegistry.getInstrumentation()
        val automation = instrument.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        check(app.packageName.endsWith(".validation") && shell("getprop ro.boot.qemu") == "1")
        fun await(message: String, predicate: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 15_000
            while (SystemClock.elapsedRealtime() < end) {
                if (predicate()) return
                SystemClock.sleep(65)
            }
            fail(message)
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val preferences = FloatingCapturePreferences(app)
        val oldEnabled = preferences.enabled
        val oldPaused = preferences.manuallyPaused
        val oldAutoBook = preferences.autoBook
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldAccessibility = shell("settings get secure accessibility_enabled")
        val activity = instrument.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("Initial ledger was not published") { app.session.authorized && app.repository.state.value != null }
        val baseline = app.repository.snapshot()
        val isolated = DomainEngine(app.environment).initialState()
        try {
            app.repository.replace(isolated)
            shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
            FloatingCaptureNotifications.ensureChannels(app)
            val service = ComponentName(app, FloatingCaptureAccessibilityService::class.java).flattenToString()
            val list = oldServices.takeUnless { it == "null" }.orEmpty().split(':').filter { it.isNotBlank() }
            shell("settings put secure enabled_accessibility_services ${(list + service).distinct().joinToString(":")}")
            shell("settings put secure accessibility_enabled 1")
            preferences.enabled = true
            preferences.manuallyPaused = false
            preferences.autoBook = true
            await("System did not connect the floating capture service") { FloatingCaptureRuntime.connected.value }
            val review = withContext(Dispatchers.Main.immediate) {
                assertNotNull(app.floatingCapture.recognize(corroboratedReceiptBitmap(), app.environment.id(), app.environment.localNow()))
            }
            assertNotNull(review.autoBookVersion)
            assertTrue(withContext(Dispatchers.Main.immediate) { app.floatingCapture.tryAutoBook(review) })
            val entry = app.repository.snapshot().entries.single()
            assertEquals(OriginKind.OCR, entry.originKind)
            assertEquals(1234L, entry.amountMinor)
            fun receipt() = manager.activeNotifications.singleOrNull { n -> n.tag == "${isolated.datasetId}/${entry.id}" }?.notification
            await("The automatic write needs its own actionable result notification") { receipt()?.channelId == FloatingCaptureNotifications.AUTO_RESULT_CHANNEL }
            val notice = assertNotNull(receipt())
            val undo = assertNotNull(notice.actions.singleOrNull { it.title.toString() == "撤销" }?.actionIntent)
            notice.contentIntent.send()
            await("Receipt did not navigate to the saved OCR entry") {
                app.controller.navigation.value.let { it.page == "账单详情" && it.selectedEntryId == entry.id }
            }
            assertTrue(app.repository.snapshot().entries.single().active)
            undo.send()
            await("Actual undo PendingIntent did not move the OCR entry to the recycle bin") {
                app.repository.state.value?.entries?.singleOrNull()?.let { it.id == entry.id && !it.active } == true
            }
            assertEquals(entry.revision + 1, app.repository.snapshot().entries.single().revision)
        } finally {
            preferences.enabled = oldEnabled
            preferences.manuallyPaused = oldPaused
            preferences.autoBook = oldAutoBook
            if (oldServices == "null" || oldServices.isBlank()) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services $oldServices")
            if (oldAccessibility == "null" || oldAccessibility.isBlank()) shell("settings delete secure accessibility_enabled")
            else shell("settings put secure accessibility_enabled $oldAccessibility")
            manager.activeNotifications.filter { it.tag?.startsWith("${isolated.datasetId}/") == true }.forEach { manager.cancel(it.tag, it.id) }
            app.repository.replace(baseline)
            instrument.runOnMainSync { activity.finish() }
        }
    }
}
