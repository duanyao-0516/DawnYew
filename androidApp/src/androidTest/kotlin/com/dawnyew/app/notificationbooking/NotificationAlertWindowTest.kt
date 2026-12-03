package com.dawnyew.app.notificationbooking

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationAlertWindowTest {
    @Test fun fixedIntervalSurvivesRestartAndClockChangesAndIsScopedToConsentAndDataset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "batch-test-" + UUID.randomUUID()
        fun window() = NotificationAlertWindow(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        try {
            assertTrue(window().elapsed("A", 3, 1000, 1_000_000))
            assertTrue(window().record("A", 3, 1000, 1_000_000))
            assertFalse(window().elapsed("A", 3, 120_999, 10_000_000))
            assertTrue(window().elapsed("A", 3, 121_000, 700_000))
            assertFalse(window().elapsed("A", 4, 500, 1_119_999))
            assertTrue(window().elapsed("A", 4, 500, 1_120_000))
            assertFalse(window().elapsed("A", 4, 3000, 700_000))
            assertTrue(window().elapsed("A", 4, 120_000, 700_000))
            assertTrue(window().elapsed("B", 3, 1001, 1_000_001))
        } finally { context.deleteSharedPreferences(name) }
    }
}
