package com.dawnyew.app

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.app.notificationbooking.*
import com.dawnyew.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.*

/** Run on the isolated validation emulator with the local synthetic default-SMS publisher installed. */
@RunWith(AndroidJUnit4::class)
class NotificationSummaryDeviceTest {
    @Test fun realSummaryTracksReviewOperationsAndSwipeLeavesIndependentSourcesInTheInbox() = runBlocking {
        val ui = PersonalityDeviceDriver("notification-summary-validation")
        val app = ui.app
        val manager = app.getSystemService(NotificationManager::class.java)
        val sources = NotificationBookingSources(app)
        val component = ComponentName(app, NotificationBookingListener::class.java).flattenToString()
        val sms = "test.dawn.smsbill"
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
        check(shell("getprop ro.boot.qemu") == "1")
        check(shell("cmd role get-role-holders android.app.role.SMS") == sms) { "Install and select the synthetic SMS fixture on the validation emulator" }
        fun alert() = manager.activeNotifications.singleOrNull { it.id == 1932 && it.notification.channelId == NotificationBookingAlerts.CHANNEL_ID }?.notification
        fun await(message: String, timeout: Long = 12_000L, test: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + timeout
            while (SystemClock.elapsedRealtime() < end) {
                if (test()) return
                SystemClock.sleep(65)
            }
            fail("$message; system summary number=${alert()?.number}, ledger pending=${app.repository.state.value?.notificationCandidates?.count { it.status == NotificationCandidateStatus.PENDING }}")
        }
        fun count(n: Int) {
            await("Expected $n pending in the ledger and the real Android notification") {
                val pending = app.repository.state.value?.notificationCandidates?.count { it.status == NotificationCandidateStatus.PENDING }
                val notification = alert()
                pending == n && if (n == 0) notification == null else
                    notification?.number == n && notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.contains("$n 笔") == true
            }
        }
        fun post(id: Int, amount: String) {
            shell("am broadcast -n $sms/sample.Publish -a test.LOCAL --ei id $id --es amount $amount")
        }
        val oldAccess = sources.listenerGranted()
        val oldEnabled = sources.enabled
        val oldSelected = sources.choices().any { it.packageName == sms && it.selected }
        shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        shell("cmd notification allow_listener $component")
        val activity = ui.instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            ui.await { app.controller.ui.value.dataset != null && app.session.authorized }
            val baseline = app.repository.snapshot()
            try {
                app.repository.replace(DomainEngine(app.environment).initialState())
                sources.setEnabled(true)
                assertTrue(sources.bind(sources.choices().single { it.packageName == sms }))
                await("System notification listener did not bind") { sources.listenerGranted() && NotificationBookingSignals.connected.value }
                post(191, "135.71")
                count(1)
                val first = app.repository.snapshot().notificationCandidates.single().evidence.single()
                assertEquals(NotificationSource.SMS, first.source)
                val bank = first.copy(eventKeyHash = Sha256.hex(app.environment.id().encodeToByteArray()), sourcePackage = "test.dawn.bank",
                    source = NotificationSource.BANK, messageIdHash = null)
                assertTrue(app.repository.ingestNotification(app.repository.epoch, bank) { true })
                post(192, "246.82")
                count(3)
                assertEquals(2, app.repository.snapshot().notificationCandidates.count { it.evidence.single().amountMinor == 13571L })

                shell("cmd statusbar expand-notifications")
                await("SystemUI did not expose the dismiss action for this summary row") {
                    val title = ui.nodes().firstOrNull {
                        it.isVisibleToUser && it.packageName == "com.android.systemui" && it.text?.toString() == "交易通知待核对"
                    }
                    generateSequence(title) { it.parent }.firstOrNull { row ->
                        row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }
                    }?.performAction(AccessibilityNodeInfo.ACTION_DISMISS) == true
                }
                await("Dismissing the actual Android summary should remove it") { alert() == null }
                shell("cmd statusbar collapse")
                app.startActivity(Intent(app, MainActivity::class.java).setAction(NotificationBookingAlerts.ACTION_OPEN_INBOX)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                ui.await { app.controller.navigation.value.page == "通知账单" }
                ui.reveal("待核对 · 3")
                // A new render of the same count must respect the swipe.
                assertNull(alert())
                assertTrue(app.repository.snapshot().notificationCandidates.all { it.status == NotificationCandidateStatus.PENDING && it.evidence.size == 1 })
                post(193, "387.93")
                count(4)
                // Stay in the inbox while the summary is visible, so each review must update its number.
                ui.click("到账　¥135.71")
                ui.click("同一笔")
                count(3)
                assertEquals(setOf(NotificationSource.SMS, NotificationSource.BANK), app.repository.snapshot().notificationCandidates.single { it.evidence.size == 2 }.evidence.map { it.source }.toSet())
                ui.click("确认入账")
                count(2)
                assertEquals(13571L, app.repository.snapshot().entries.single().amountMinor)
                for ((index, amount) in listOf("246.82", "387.93").withIndex()) {
                    ui.click("到账　¥$amount")
                    ui.click("忽略这条通知")
                    ui.click("确定忽略")
                    count(1 - index)
                }
                post(194, "498.04")
                count(1)
                assertNotNull(alert()).contentIntent.send()
                await("Opening a reminder should dismiss its card without consuming the candidate") { alert() == null }
                ui.reveal("待核对 · 1")
                ui.click("到账　¥498.04")
                ui.click("忽略这条通知")
                ui.click("确定忽略")
                count(0)
                val final = app.repository.snapshot()
                assertEquals(3, final.notificationCandidates.count { it.status == NotificationCandidateStatus.IGNORED })
                assertEquals(1, final.entries.size)
            } finally {
                for (id in 191..194) shell("am broadcast -n $sms/sample.Publish -a test.LOCAL --ei id $id --ez remove true")
                if (!oldSelected) sources.remove(sms)
                sources.setEnabled(oldEnabled)
                if (!oldAccess) shell("cmd notification disallow_listener $component")
                app.repository.replace(baseline)
                manager.cancel(1932)
            }
        } finally { ui.instrumentation.runOnMainSync { activity.finish() } }
    }
}
