package com.dawnyew.app

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.app.notificationbooking.NotificationBookingAlerts
import com.dawnyew.core.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationReviewDeviceTest {
    @Test fun bankAndSmsConfirmInOneInboxAndReplayAfterDeleteStaysDeleted() = runBlocking {
        val ui = PersonalityDeviceDriver("notification-validation")
        val app = ui.app
        val intent = Intent(app, MainActivity::class.java).setAction(NotificationBookingAlerts.ACTION_OPEN_INBOX)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        // Consumption clears the intent action. ActivityScenario matches callbacks by the original
        // action and would ignore this Activity's real RESUMED lifecycle event.
        val activity = ui.instrumentation.startActivitySync(intent)
        try {
            ui.await { app.controller.navigation.value.page == "通知账单" && app.repository.state.value != null }
            val seed = Sha256.hex(app.environment.id().encodeToByteArray())
            val amount = 100L + seed.take(5).toLong(16)
            val first = NotificationEvidence(seed, "android:0", "example.bank", NotificationSource.BANK,
                NotificationMoneyAction.RECEIPT, Direction.INCOME, amount, System.currentTimeMillis(),
                occurrence = "2026-01-05T12:30:15", accountTail = "4321")
            val second = first.copy(eventKeyHash = Sha256.hex(("sms" + seed).encodeToByteArray()),
                sourcePackage = "example.sms", source = NotificationSource.SMS)
            val epoch = app.repository.epoch
            assertTrue(app.repository.ingestNotification(epoch, first) { true })
            assertTrue(app.repository.ingestNotification(epoch, second) { true })
            assertFalse(app.repository.ingestNotification(epoch, second) { true })
            val count = app.repository.snapshot().entries.size
            ui.click("到账　¥${Money.format(amount)}")
            ui.click("同一笔")
            ui.await { app.repository.state.value?.notificationCandidates?.any { c -> c.evidence.containsAll(listOf(first, second)) } == true }
            ui.click("确认入账")
            ui.await { app.repository.state.value?.entries?.size == count + 1 && !app.controller.ui.value.busy }
            val booked = app.repository.snapshot()
            val candidate = booked.notificationCandidates.single { c -> first in c.evidence }
            val entry = booked.entries.single { e -> e.id == candidate.entryId }
            assertEquals(EntryKind.INCOME, entry.kind)
            assertEquals(OriginKind.NOTIFICATION, entry.originKind)
            assertEquals(first.occurrence, entry.occurrence)
            assertEquals(amount, entry.amountMinor)
            val operation = app.environment.id()
            app.repository.execute(Command.SoftDelete(entry.id), operation)
            app.repository.acknowledgeOperation(operation)
            assertFalse(app.repository.ingestNotification(epoch, second) { true })
            assertTrue(app.repository.snapshot().entries.none { e -> e.id == entry.id && e.active })
        } finally { ui.instrumentation.runOnMainSync { activity.finish() } }
    }
}
