package com.dawnyew.app.notificationbooking

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.core.Command
import com.dawnyew.core.Direction
import com.dawnyew.core.DomainEngine
import com.dawnyew.core.NotificationAction
import com.dawnyew.core.NotificationEvidence
import com.dawnyew.core.NotificationMoneyAction
import com.dawnyew.core.NotificationSource
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationEvidenceQueueTest {
    @Test fun reusedNotificationIdKeepsBothWeakPostingsAndReplayedMessagesKeepTheirIdentity() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DawnYewApplication
        val dir = File(app.cacheDir, "queue-test-" + UUID.randomUUID())
        val queue = NotificationEvidenceQueue(object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = dir
        })
        val env = app.environment
        val engine = DomainEngine(env)
        var state = engine.initialState()
        val scope = state.datasetId
        val first = NotificationEvidence("0".repeat(64), "android:0", "fixture.test", NotificationSource.SMS,
            NotificationMoneyAction.RECEIPT, Direction.INCOME, 1400, 1000L, occurrence = "12:01")
        fun receive(evidence: NotificationEvidence): NotificationEvidenceQueue.Admission {
            val (admission, file) = queue.add(scope, "pin", evidence)
            if (admission == NotificationEvidenceQueue.Admission.NEW) {
                val decoded = queue.read(file)
                assertEquals(evidence, decoded.evidence)
                state = engine.apply(state, Command.Notification(scope, NotificationAction.Ingest(decoded.evidence)),
                    env.id(), state.contentVersion).state
                queue.delivered(file)
            }
            return admission
        }
        try {
            assertEquals(NotificationEvidenceQueue.Admission.NEW, receive(first))
            assertEquals(NotificationEvidenceQueue.Admission.ALREADY_DELIVERED, receive(first))
            assertEquals(NotificationEvidenceQueue.Admission.NEW, receive(first.copy(postedAtMillis = 2000L)))
            assertEquals(2, state.notificationCandidates.size)
            val message = first.copy(eventKeyHash = "1".repeat(64), messageIdHash = "2".repeat(64))
            assertEquals(NotificationEvidenceQueue.Admission.NEW, receive(message))
            assertEquals(NotificationEvidenceQueue.Admission.ALREADY_DELIVERED, receive(message.copy(postedAtMillis = 3000L)))
            assertEquals(NotificationEvidenceQueue.Admission.NEW, receive(message.copy(messageIdHash = "3".repeat(64))))
            assertEquals(4, state.notificationCandidates.size)
            assertTrue(state.entries.isEmpty())
        } finally { dir.deleteRecursively() }
    }
}
