package com.dawnyew.app

import android.app.Notification
import android.app.NotificationManager
import com.dawnyew.app.capture.FloatingCaptureAccessibilityService
import com.dawnyew.app.capture.FloatingCapturePreferences
import com.dawnyew.app.capture.FloatingCaptureRuntime
import com.dawnyew.app.capture.FloatingReviewNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Called over the external receipt fixture. Only the authentication outcome is simulated. */
internal suspend fun verifyLockedReview(
    app: DawnYewApplication,
    tapFloatingBall: () -> Unit,
    isReviewVisible: () -> Boolean,
    cancelReview: () -> Unit,
) {
    check(app.packageName.endsWith(".validation") && !app.lockStore.enabled && !app.session.lockEnabled)
    check(app.session.authorized && FloatingCaptureRuntime.connected.value)
    val preferences = FloatingCapturePreferences(app)
    val previousAutomatic = preferences.autoBook
    val entries = app.repository.snapshot().entries
    val manager = app.getSystemService(NotificationManager::class.java)
    fun alert() = manager.activeNotifications.singleOrNull { it.id == FloatingReviewNotification.ID }?.notification
    suspend fun awaitCondition(message: String, timeoutMillis: Long = 90_000, condition: suspend () -> Boolean) {
        val reached = withTimeoutOrNull(timeoutMillis) {
            while (!condition()) delay(100)
            true
        }
        assertEquals(true, reached, message)
    }
    fun verifyPrivateAlert(notification: Notification) {
        assertEquals("账单待核对", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("在 DawnYew 解锁后核对本次账单", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(null, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(listOf("查看并修改"), notification.actions.map { it.title.toString() })
        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
    }
    try {
        withContext(Dispatchers.Main.immediate) {
            check(app.pendingFloatingAction == null)
            preferences.autoBook = false
            app.lockStore.persist(true)
            app.session.configureLock(true)
        }
        tapFloatingBall()
        awaitCondition("The real screenshot must open a protected review") { isReviewVisible() && alert() != null }
        verifyPrivateAlert(assertNotNull(alert()))
        assertEquals(entries, app.repository.snapshot().entries)

        withContext(Dispatchers.Main.immediate) { app.revokeSession() }
        assertFalse(app.session.authorized)
        awaitCondition("Revocation must withdraw the global editable fields") { !isReviewVisible() }
        verifyPrivateAlert(assertNotNull(alert()))

        val notification = assertNotNull(alert())
        val pending = assertNotNull(notification.contentIntent)
        assertEquals(app.packageName, pending.creatorPackage)
        assertEquals(pending, notification.actions.single().actionIntent)
        pending.send()
        awaitCondition("The protected PendingIntent must reach the locked MainActivity", 10_000) {
            withContext(Dispatchers.Main.immediate) { app.pendingFloatingAction?.kind == "resume" }
        }
        withContext(Dispatchers.Main.immediate) {
            val token = assertNotNull(app.pendingFloatingAction).token
            app.pendingFloatingAction = null
            assertFalse(app.session.authorized)
            assertTrue(runCatching { app.floatingCapture.resume(token) }.exceptionOrNull() is IllegalStateException)
            val attempt = app.session.beginAuthentication()
            assertTrue(app.session.finishAuthentication(attempt, foreground = true, deviceLocked = false))
            app.floatingCapture.resume(token)
            assertTrue(runCatching { app.floatingCapture.resume(token) }.exceptionOrNull() is IllegalStateException)
        }
        awaitCondition("Authentication must reopen the review for an explicit decision") { isReviewVisible() && alert() != null }
        verifyPrivateAlert(assertNotNull(alert()))
        assertEquals(entries, app.repository.snapshot().entries, "Unlocking the notification must never save the draft")
        cancelReview()
        awaitCondition("Cancel must withdraw the original notification and form") { alert() == null && !isReviewVisible() }
        assertEquals(entries, app.repository.snapshot().entries)
    } finally {
        withContext(Dispatchers.Main.immediate) {
            app.pendingFloatingAction = null
            FloatingCaptureAccessibilityService.dismissPending()
            app.lockStore.persist(false)
            app.session.configureLock(false)
            preferences.autoBook = previousAutomatic
        }
    }
}
