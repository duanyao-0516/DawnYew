package com.dawnyew.app

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.provider.MediaStore
import android.content.Intent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.app.capture.*
import com.dawnyew.core.*
import com.dawnyew.platform.ocr.PaymentScreenshotParser
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import kotlin.test.*

/** Exercises the real shade, MainActivity authentication gate, tracking dialog, database and offline reminder. */
@RunWith(AndroidJUnit4::class)
class DeferredCaptureDeviceTest {
    @Test fun privateDeferredOrderShowsUpcomingAmountWithoutRelativeDateOrActualExpense() = runBlocking {
        val app = PersonalityDeviceDriver("deferred-reminders").app
        val file = java.io.File(app.filesDir, "deferred-ocr-test/relative-order.png")
        org.junit.Assume.assumeTrue("Private original is opt-in and supplied only to the validation package", file.isFile)
        val resolver = app.contentResolver
        val uri = assertNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "deferred-validation-${app.environment.id()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        val recognition = try {
            assertNotNull(resolver.openOutputStream(uri)).use { output -> file.inputStream().use { it.copyTo(output) } }
            CaptureRecognizer.fromUri(app, uri)
        } finally { resolver.delete(uri, null, null) }
        val draft = assertNotNull(recognition.deferred)
        assertEquals(2586L, draft.expectedMinor)
        assertEquals("9天19时后", draft.countdown)
        assertNull(draft.dueDate)
        assertFalse(recognition.hasBillEvidence)
        assertNull(recognition.draft)
    }

    @Test fun realNotificationsOpenTrackThenRemindAndCannotReopenClosedOrder() = runBlocking {
        val ui = PersonalityDeviceDriver("deferred-reminders")
        val app = ui.app
        val system = app.getSystemService(NotificationManager::class.java)
        fun shell(cmd: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.instrumentation.uiAutomation.executeShellCommand(cmd)).use { it.readBytes() }
        }
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        val activity = ui.instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            ui.await { app.repository.state.value != null && app.session.authorized }
            val baseline = app.repository.snapshot()
            val yesterday = LocalDate.now().minusDays(1)
            val seed = Sha256.hex(app.environment.id().encodeToByteArray())
            val lines = listOf("正在享受先用后付服务", "预计扣款金额：¥25.86", "下单日期：${yesterday.minusDays(1)}",
                "预计扣款日期：$yesterday", "店铺名称：测试商家", "实付款￥0")
            val recognition = CaptureRecognizer.reviewCandidate(PaymentScreenshotParser.parse(OcrResult(
                lines.map { OcrTextBlock(it, .99f, emptyList()) }, "device-test")), "device-test", seed)
            assertEquals(2586L, recognition.deferred?.expectedMinor)
            val token = assertNotNull(CaptureRuntime.offer(app, CapturePayload.Recognized(recognition), app.repository.epoch,
                CaptureRuntime.deliveryEpoch(), floating = true))
            ui.await { system.activeNotifications.any { it.tag == token && it.notification.contentIntent != null } }
            val offer = system.activeNotifications.single { it.tag == token }.notification
            assertEquals("跟踪这笔订单", offer.actions.single().title)
            assertEquals(Notification.VISIBILITY_SECRET, offer.visibility)
            shell("cmd statusbar expand-notifications")
            ui.click("订单尚未扣款")
            ui.await { app.controller.deferred.capture.value?.fingerprint == seed }
            assertEquals(baseline.deferredOrders.size, app.repository.snapshot().deferredOrders.size)
            assertEquals(baseline.entries.size, app.repository.snapshot().entries.size)
            ui.click("到期提醒开关")
            ui.click("跟踪这笔订单")
            ui.await { app.repository.state.value?.deferredOrders?.any { it.fingerprint == seed && it.remind } == true }
            val tracked = app.repository.snapshot().deferredOrders.single { it.fingerprint == seed }
            val generation = assertNotNull(app.repository.activeGenerationId)
            val key = DeferredReminderKey(generation, tracked.id, yesterday)
            fun card() = system.activeNotifications.singleOrNull { it.tag == key.ticket }
            ui.await { card() != null }
            val posted = assertNotNull(card())
            assertEquals(DeferredReminders.CHANNEL_ID, posted.notification.channelId)
            assertEquals("点开核对是否已扣款", posted.notification.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertFalse(posted.notification.extras.toString().contains("测试商家"))
            DeferredReminders.refresh(app, force = true)
            assertEquals(posted.postTime, card()?.postTime)
            // Prove the shade actually navigates to this particular order rather than remaining on its detail.
            ui.instrumentation.runOnMainSync { app.controller.finance.open("待扣款") }
            ui.await { app.controller.finance.navigation.value.id == null }
            shell("cmd statusbar expand-notifications")
            ui.click("待扣订单到期提醒")
            ui.await { app.controller.finance.navigation.value.id == tracked.id }
            // Rescheduling invalidates the first ticket. Keep the new real card in the shade while cancelling in-app.
            val revision = app.repository.snapshot()
            val amended = key.copy(date = yesterday.minusDays(1))
            val operation = app.environment.id()
            app.repository.execute(Command.Deferred(revision.datasetId, DeferredAction.SetReminder(tracked.id, amended.date.toString(), true)),
                operation, revision.contentVersion)
            app.repository.acknowledgeOperation(operation)
            ui.await { system.activeNotifications.any { it.tag == amended.ticket } }
            assertNull(DeferredReminders.resolve(app, key.ticket))
            ui.click("关闭剩余待扣")
            ui.click("确认关闭")
            ui.await { app.repository.state.value?.deferredOrders?.singleOrNull { it.id == tracked.id }?.cancelledOn != null }
            ui.await { system.activeNotifications.none { it.tag == amended.ticket } }
            assertNull(DeferredReminders.resolve(app, amended.ticket))
            DeferredReminders.refresh(app, force = true)
            assertNull(card())
            assertEquals(baseline.entries.size, app.repository.snapshot().entries.size)
        } finally {
            shell("cmd statusbar collapse")
            ui.instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
