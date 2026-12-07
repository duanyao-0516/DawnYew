package com.dawnyew.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.app.UiAutomation
import android.graphics.Rect
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.view.ViewGroup
import androidx.core.view.descendants
import com.dawnyew.app.capture.FloatingCatView
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.capture.FloatingCaptureAccessibilityService
import com.dawnyew.app.capture.CaptureRuntime
import com.dawnyew.app.capture.FloatingCaptureNotifications
import com.dawnyew.app.capture.FloatingReviewNotification
import com.dawnyew.app.capture.FloatingServiceNotification
import com.dawnyew.app.capture.FloatingCapturePreferences
import com.dawnyew.app.capture.FloatingCaptureRuntime
import com.dawnyew.core.Command
import com.dawnyew.core.DomainEngine
import com.dawnyew.core.EntryKind
import com.dawnyew.core.Money
import com.dawnyew.core.LedgerState
import com.dawnyew.core.OriginKind
import com.dawnyew.platform.storage.GenerationRepository
import com.dawnyew.presentation.FloatingBallStyle
import com.dawnyew.presentation.FloatingWindowState
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Requires the private external fixture from .local/floating-fixture/ on an isolated emulator.
 * Cross-UID cases use real screenshots. A separate synthetic bitmap exercises a rare high-confidence receipt.
 */
@RunWith(AndroidJUnit4::class)
class FloatingCaptureDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app get() = context as DawnYewApplication
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    // The default uiAutomation accessor disables the very accessibility service being tested.
    private val automation: UiAutomation by lazy {
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        }
    }
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val evidence get() = File(context.getExternalFilesDir(null), "floating-capture-validation/evidence.txt").apply { parentFile?.mkdirs() }
    private fun log(message: String) { evidence.appendText(message + "\n") }
    private fun diagnosticFrame(name: String) {
        automation.takeScreenshot()?.let { bitmap ->
            try { File(evidence.parentFile, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            finally { bitmap.recycle() }
        }
    }
    private fun shell(command: String): String = automation.executeShellCommand(command).use { fd ->
        java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText().trim()
    }
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(message: String, timeout: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        fail("$message; connected=${FloatingCaptureRuntime.connected.value}; runtime=${FloatingCaptureRuntime.message.value}")
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            result += node
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        automation.windows.forEach { visit(it.root) }
        return result
    }
    private fun matches(node: AccessibilityNodeInfo, label: String) = node.isVisibleToUser &&
        (node.text?.toString() == label || node.contentDescription?.toString() == label)
    private fun click(label: String) {
        await("Missing visible control $label") { nodes().any { matches(it, label) } }
        var node = nodes().first { matches(it, label) }
        while (!node.isClickable && node.parent != null) node = node.parent
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK), "Click failed: $label")
    }
    private fun revealReviewControl(purpose: String, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        repeat(10) {
            nodes().firstOrNull { it.isVisibleToUser && match(it) }?.let { return it }
            nodes().firstOrNull { it.className == "android.widget.ScrollView" && it.isVisibleToUser }
                ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(220)
        }
        fail("Cannot find $purpose in floating review")
    }
    private fun chooseBillTime(stamp: String) {
        val candidate = revealReviewControl("bill time $stamp") {
            it.className == "android.widget.Button" && it.text?.toString()?.let { label ->
                label.startsWith("账单") && stamp in label
            } == true
        }
        assertTrue(candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val scrolling = nodes().firstOrNull { it.className == "android.widget.ScrollView" && it.isVisibleToUser }
        repeat(6) { if (scrolling?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == true) SystemClock.sleep(180) }
        assertTrue(nodes().any { it.className == "android.widget.EditText" && it.text.toString() == stamp },
            "The explicit candidate must retain the original transaction date and time")
    }
    private fun ballVisible(): Boolean = automation.windows.any { window ->
        window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
            window.root?.packageName?.toString() == context.packageName &&
            nodes().any { matches(it, BALL) || matches(it, EXPAND_BALL) }
    }
    private fun assertExternalForeground(packageName: String) {
        val activities = shell("dumpsys activity activities")
        assertTrue(Regex("(?:topResumedActivity|ResumedActivity)[^\\n]*${Regex.escape(packageName)}/").containsMatchIn(activities),
            "Expected foreground app $packageName")
        assertTrue(ballVisible(), "A real accessibility overlay must remain over $packageName")
    }
    private fun showFixture(sample: String) {
        shell("am start -n com.dawnyew.fixture/.PaymentActivity --es sample $sample")
        await("External fixture $sample must be rendered") {
            nodes().any { it.contentDescription?.toString() == "External screenshot fixture $sample" }
        }
        // Wait for the fixture's new pixels to reach SurfaceFlinger, not only its accessibility tree.
        SystemClock.sleep(6_000)
        assertExternalForeground("com.dawnyew.fixture")
    }
    private fun savedNotification(dataset: String, entry: String) = notifications.activeNotifications
        .firstOrNull { it.tag == "$dataset/$entry" }

    private fun checkTemporaryPause(preferences: FloatingCapturePreferences) {
        fun action(name: String) = notifications.activeNotifications.single { it.id == FloatingServiceNotification.ID }
            .notification.actions.single { it.title.toString() == name }.actionIntent
        await("Ongoing notification must be ready") { notifications.activeNotifications.any { it.id == FloatingServiceNotification.ID } }
        action("暂停悬浮球").send()
        await("Pausing must keep the service enabled and remove the window") {
            preferences.enabled && preferences.manuallyPaused && !ballVisible() &&
                CaptureRuntime.settings.value.floatingWindowState == FloatingWindowState.PAUSED
        }
        action("恢复悬浮球").send()
        await("Resuming must restore the previously enabled ball") { !preferences.manuallyPaused && ballVisible() }
    }

    private fun checkWakeRecovery() {
        val power = context.getSystemService(PowerManager::class.java)
        repeat(3) {
            shell("input keyevent KEYCODE_SLEEP")
            await("Screen off must clear the visible state") {
                !power.isInteractive && CaptureRuntime.settings.value.floatingWindowState == FloatingWindowState.LOCKED
            }
            assertFalse(ballVisible(), "The ball must leave the lock screen")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            await("Unlock must restore the actual window and the settings state") {
                ballVisible() && CaptureRuntime.settings.value.floatingWindowState == FloatingWindowState.BALL_VISIBLE
            }
        }
        main {
            val window = WindowInspector.getGlobalWindowViews().single { view ->
                (view.layoutParams as? WindowManager.LayoutParams)?.title == "DawnYew 悬浮记账"
            }
            window.context.getSystemService(WindowManager::class.java).removeViewImmediate(window)
            assertFalse(window.isAttachedToWindow)
        }
        await("A detached window must recover while its service stays connected") {
            ballVisible() && CaptureRuntime.settings.value.floatingWindowState == FloatingWindowState.BALL_VISIBLE
        }
        log("PASS three sleep/unlock cycles restored a visible ball without reopening DawnYew")
        checkRepeatedStalledRootReplacement()
    }

    private fun checkRepeatedStalledRootReplacement() {
        // Register before traversal so that the replacement also receives zero height before its first frame.
        val stalled = mutableSetOf<View>()
        lateinit var frames: Choreographer
        val inspect = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                val root = WindowInspector.getGlobalWindowViews().firstOrNull {
                    (it.layoutParams as? WindowManager.LayoutParams)?.title == "DawnYew 悬浮记账"
                }
                if (root != null && stalled.size < 2 && stalled.add(root)) {
                    val layout = root.layoutParams as WindowManager.LayoutParams
                    layout.height = 0
                    root.context.getSystemService(WindowManager::class.java).updateViewLayout(root, layout)
                }
                frames.postFrameCallback(this)
            }
        }
        main { frames = Choreographer.getInstance(); frames.postFrameCallback(inspect) }
        try {
            await("Two consecutively stalled attached windows must recover", 25_000) {
                var recovered = false
                main {
                    recovered = stalled.size == 2 && WindowInspector.getGlobalWindowViews().any {
                        (it.layoutParams as? WindowManager.LayoutParams)?.title == "DawnYew 悬浮记账" &&
                            it !in stalled && it.isAttachedToWindow && it.height > 0
                    }
                }
                recovered && ballVisible()
            }
        } finally { main { frames.removeFrameCallback(inspect) } }
        log("PASS two consecutive attached zero-height window roots replaced; third window visible")
    }

    private suspend fun checkNonBillScreen(preferences: FloatingCapturePreferences) {
        val beforeCount = preferences.missingBillCount
        val beforeEntries = app.repository.snapshot().entries
        notifications.cancel(1912)
        shell("am start -W -a android.settings.DISPLAY_SETTINGS")
        await("Android display settings must be visible") {
            nodes().any { it.packageName?.toString() == "com.android.settings" && it.isVisibleToUser }
        }
        val regionPattern = Regex("""touchableRegion=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
        fun inputBounds(label: String): Rect? {
            if (nodes().none { matches(it, label) }) return null
            // Accessibility updates the label before SurfaceFlinger publishes the new input region.
            val window = shell("dumpsys input").lineSequence().firstOrNull {
                "DawnYew 悬浮记账, id=" in it && "NOT_VISIBLE" !in it && "NOT_TOUCHABLE" !in it
            } ?: return null
            val expanded = label == BALL
            if (("WATCH_OUTSIDE_TOUCH" in window) != expanded) return null
            val (left, top, right, bottom) = regionPattern.find(window)?.destructured ?: return null
            val bounds = Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
            return bounds.takeIf { !it.isEmpty && if (expanded) it.width() == it.height() else it.width() < it.height() }
        }
        fun tapBall(label: String) {
            var bounds: Rect? = null
            await("Expected a routed touch region for $label") {
                bounds = inputBounds(label)
                bounds != null
            }
            val hit = requireNotNull(bounds)
            shell("input tap ${hit.centerX()} ${hit.centerY()}")
        }
        fun requireExpanded() {
            await("The first tap must expose the full touch window") { inputBounds(BALL) != null }
            assertTrue(notifications.activeNotifications.none { it.id == 1912 || it.id == FloatingReviewNotification.ID })
            assertEquals(beforeCount, preferences.missingBillCount)
        }
        diagnosticFrame("cat-right-docked")
        tapBall(EXPAND_BALL)
        requireExpanded()
        SystemClock.sleep(220)
        diagnosticFrame("cat-right-expanded")
        await("Idle ball must dock again", 8_000) { nodes().any { matches(it, EXPAND_BALL) } }
        tapBall(EXPAND_BALL)
        requireExpanded()
        val outsideDown = SystemClock.elapsedRealtime()
        val touchState = try {
            shell("input motionevent DOWN 200 150")
            shell("dumpsys input").substringAfter("TouchStatesByDisplay:").substringBefore("CursorStatesByDisplay:")
        } finally {
            shell("input motionevent UP 200 150")
        }
        assertTrue("com.android.settings" in touchState, "Outside pointer must reach Android Settings: $touchState")
        await("Outside touch must dock without capturing", 2_000 - (SystemClock.elapsedRealtime() - outsideDown)) {
            inputBounds(EXPAND_BALL) != null
        }
        assertEquals(beforeCount, preferences.missingBillCount)
        tapBall(EXPAND_BALL)
        requireExpanded()
        val statusTitle = "DawnYew 识别中"
        var statusFlags: Int? = null
        val statusReady = CountDownLatch(1)
        val statusBounds = Rect()
        fun currentCat(): FloatingCatView? {
            val handle = WindowInspector.getGlobalWindowViews().firstOrNull {
                (it.layoutParams as? WindowManager.LayoutParams)?.title == "DawnYew 悬浮记账"
            } as? ViewGroup ?: return null
            return handle.descendants.filterIsInstance<FloatingCatView>().singleOrNull()
        }
        fun screenBounds(cat: FloatingCatView): Rect {
            val origin = IntArray(2).also(cat::getLocationOnScreen)
            return Rect(origin[0], origin[1], origin[0] + cat.width, origin[1] + cat.height)
        }
        lateinit var originalCat: FloatingCatView
        val originalBounds = Rect()
        await("Expanded artwork must settle before comparing screen coordinates") {
            var settled = false
            main {
                val cat = currentCat()
                if (cat != null && cat.isShown && cat.alpha == 1f && cat.translationX == 0f && cat.width > 0) {
                    originalCat = cat
                    originalBounds.set(screenBounds(cat))
                    settled = true
                }
            }
            settled
        }
        var speakingCatStable = true
        lateinit var frames: Choreographer
        val observeStatus = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                val windows = WindowInspector.getGlobalWindowViews()
                val status = windows.firstOrNull { (it.layoutParams as? WindowManager.LayoutParams)?.title == statusTitle }
                if (status != null && status.isShown && status.width > 0 && status.height > 0) {
                    val cat = currentCat()
                    val handle = cat?.rootView?.layoutParams as? WindowManager.LayoutParams
                    speakingCatStable = speakingCatStable && cat != null && cat === originalCat &&
                        cat.isShown && screenBounds(cat) == originalBounds &&
                        cat.alpha == 1f && handle != null && handle.alpha == 1f &&
                        handle.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0 &&
                        status is TextView && status.text.toString() == "识别中…"
                    if (statusFlags == null) {
                        statusFlags = (status.layoutParams as WindowManager.LayoutParams).flags
                        val xy = IntArray(2).also(status::getLocationOnScreen)
                        statusBounds.set(xy[0], xy[1], xy[0] + status.width, xy[1] + status.height)
                        statusReady.countDown()
                    }
                }
                frames.postFrameCallback(this)
            }
        }
        main { frames = Choreographer.getInstance(); frames.postFrameCallback(observeStatus) }
        try {
            tapBall(BALL)
            assertTrue(statusReady.await(15, TimeUnit.SECONDS), "The recognition text must appear during the real OCR request")
            val downTime = SystemClock.uptimeMillis()
            fun pointer(action: Int) {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    statusBounds.exactCenterX(), statusBounds.exactCenterY(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(automation.injectInputEvent(event, true))
                } finally { event.recycle() }
            }
            val statusInput = try {
                pointer(MotionEvent.ACTION_DOWN)
                shell("dumpsys input")
            } finally { pointer(MotionEvent.ACTION_CANCEL) }
            assertTrue(statusInput.lineSequence().any { statusTitle in it && "NOT_TOUCHABLE" in it },
                "InputDispatcher must still see the recognition window as non-touchable during this pointer")
            val target = statusInput.substringAfter("TouchStatesByDisplay:").substringBefore("CursorStatesByDisplay:")
            assertTrue("com.android.settings" in target, "A pointer on the progress text must reach Android Settings: $target")
            await("A non-bill screen must return to the ball with a notification", 90_000) {
                preferences.missingBillCount == beforeCount + 1 && ballVisible() &&
                    notifications.activeNotifications.any { it.tag == null && it.id == 1912 }
            }
        } finally { main { frames.removeFrameCallback(observeStatus) } }
        val flags = assertNotNull(statusFlags, "Actual screenshot recognition should expose its progress")
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(speakingCatStable, "The original kitten must speak at full opacity in the same position, with touches passing through")
        main {
            assertTrue(WindowInspector.getGlobalWindowViews().none {
                (it.layoutParams as? WindowManager.LayoutParams)?.title == statusTitle
            }, "Recognition feedback must be removed once the ball returns")
        }
        log("PASS real offline OCR showed the kitten beside its message, left the pointer with Android Settings, and removed the status on completion")
        assertTrue(preferences.lastMissingBillAtMillis > 0)
        assertFalse(nodes().any { matches(it, "确认这笔记账") })
        assertTrue(notifications.activeNotifications.none { it.id == FloatingReviewNotification.ID })
        assertEquals(beforeEntries, app.repository.snapshot().entries)
        assertEquals(beforeCount + 1, preferences.missingBillCount)
        notifications.cancel(1912)
        log("PASS Android Settings -> one missing-bill event and notification, no form or ledger change")
    }

    @Test fun realGlobalScreenshotsSaveConfirmDeduplicateAndUndoWithoutForegroundApp() = runBlocking {
        assertTrue(context.packageName.endsWith(".validation"), "Never run against the user's installed app")
        assertFalse(app.lockStore.enabled, "This test covers the default unlocked ledger; it must not bypass an enabled app lock")
        val packages = shell("pm list packages -U com.dawnyew")
        fun uid(packageName: String) = Regex("package:${Regex.escape(packageName)} uid:(\\d+)")
            .find(packages)?.groupValues?.get(1)
        val fixtureUid = assertNotNull(uid("com.dawnyew.fixture"), "Install the private external fixture before running")
        assertTrue(fixtureUid != assertNotNull(uid(context.packageName)), "Fixture must belong to a different UID")
        val preferences = FloatingCapturePreferences(context)
        val oldEnabled = preferences.enabled
        val oldAutoBook = preferences.autoBook
        val oldLegacy = preferences.storage.all["confirm_before_save"] as? Boolean
        val oldStyle = preferences.style
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldAccessibility = shell("settings get secure accessibility_enabled")
        val oldKeyboardMode = shell("settings get secure show_ime_with_hard_keyboard")
        val component = "${context.packageName}/com.dawnyew.app.capture.FloatingCaptureAccessibilityService"
        var baseline: LedgerState? = null
        var testDataset: String? = null
        evidence.writeText("")
        try {
            main { preferences.enabled = false; app.floatingCapture.cancelPending() }
            // Exercise the actual switch contract before test-only shell authorization.
            val otherServices = oldServices.takeUnless { it == "null" || it.isBlank() }.orEmpty()
                .split(':').filter { it.isNotBlank() && it != component }.joinToString(":")
            if (otherServices.isBlank()) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services $otherServices")
            await("Existing test service must disconnect before the permission flow") { !FloatingCaptureRuntime.connected.value }
            shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("Authorized app initialization") { app.session.authorized && app.repository.state.value != null }
                scenario.onActivity { it.capturePlatform.setFloatingCapture(true) }
                val disclosure = context.getString(R.string.floating_capture_permission_title)
                await("Switch must explain the missing global accessibility permission") { nodes().any { matches(it, disclosure) } }
                click("前往系统授权")
                await("Permission action must open actual system Settings") {
                    Regex("(?:topResumedActivity|ResumedActivity)[^\\n]*com\\.android\\.settings/")
                        .containsMatchIn(shell("dumpsys activity activities"))
                }
                assertTrue(preferences.enabled, "The switch must preserve enable intent while awaiting system authorization")
                log("PASS real switch detects missing accessibility permission -> disclosure -> system authorization Settings")
            }
            main { preferences.enabled = false; app.floatingCapture.cancelPending() }
            baseline = app.repository.snapshot()
            val fresh = DomainEngine(app.environment).initialState()
            testDataset = fresh.datasetId
            app.repository.replace(fresh)
            shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            FloatingCaptureNotifications.ensureChannels(context)
            assertTrue(FloatingCaptureNotifications.canNotify(context), "Enable the isolated app's result channel before running")
            val enabledServices = oldServices.takeUnless { it == "null" || it.isBlank() }.orEmpty()
                .split(':').filter { it.isNotBlank() }.toMutableSet().apply { add(component) }.joinToString(":")
            shell("settings put secure enabled_accessibility_services $enabledServices")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(enabledServices, shell("settings get secure enabled_accessibility_services"))
            main { preferences.storage.edit().putBoolean("confirm_before_save", false).apply(); preferences.autoBook = false; preferences.style = FloatingBallStyle(); preferences.enabled = true }
            await("System must bind the actual accessibility service") { FloatingCaptureRuntime.connected.value && ballVisible() }

            checkWakeRecovery()
            checkTemporaryPause(preferences)
            checkNonBillScreen(preferences)
            main { preferences.style = preferences.style.copy(expandBeforeCapture = false, hideWhenFullscreen = false) }
            await("One-tap mode must update the actual ball") { nodes().any { matches(it, BALL) } }
            showFixture("1.98")
            await("Persistent shade entry") {
                notifications.activeNotifications.any { it.id == FloatingServiceNotification.ID &&
                    (it.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 }
            }
            fun ballBounds(): Rect {
                val ball = nodes().first { matches(it, BALL) }
                return Rect().also { ball.getBoundsInScreen(it) }
            }
            val right = ballBounds()
            assertTrue(kotlin.math.abs(right.width() * 2 - right.height()) <= 1, "Right dock is half a ball: $right")
            val heightDp = right.height() / context.resources.displayMetrics.density
            assertTrue(heightDp in 47f..49f, "Docked touch target height: $heightDp dp")
            fun windowAttributes(title: String) = shell("dumpsys window windows")
                .substringAfter("$title}:", "").substringBefore("Requested w=")
            val secureFlag = Regex("""\bSECURE\b""")
            val ballWindow = windowAttributes("DawnYew 悬浮记账")
            assertFalse(secureFlag.containsMatchIn(ballWindow), "The ordinary ball must allow system screenshots")
            assertTrue("alpha=0.3" in ballWindow, "WindowManager must apply the docked translucency")
            shell("input swipe ${right.centerX()} ${right.centerY()} 15 ${right.centerY() + 80} 380")
            await("Physical drag must dock at the left edge") { ballVisible() && !preferences.onRight && ballBounds().left == 0 && ballBounds().width() == right.width() }
            // Wait until WindowManager has presented the docked position before tapping its pixels.
            instrumentation.waitForIdleSync()
            val left = ballBounds()
            assertTrue(kotlin.math.abs(left.width() * 2 - left.height()) <= 1, "Left dock is half a ball: $left")
            assertTrue(app.repository.snapshot().entries.isEmpty(), "Dragging must never capture or book")
            diagnosticFrame("before-first")
            val tappedAt = SystemClock.elapsedRealtime()
            shell("input tap ${left.centerX()} ${left.centerY()}")
            await("Legacy auto-save preference must still produce review of 1.98", 90_000) {
                nodes().any { matches(it, "确认这笔记账") } && notifications.activeNotifications.any { it.id == FloatingReviewNotification.ID }
            }
            assertTrue(secureFlag.containsMatchIn(windowAttributes("DawnYew 记账确认")),
                "The review containing financial details must retain screenshot protection")
            val reviewAlert = notifications.activeNotifications.single { it.id == FloatingReviewNotification.ID }.notification
            log("First external tap to offline review and posted notification: ${SystemClock.elapsedRealtime() - tappedAt} ms")
            assertTrue(app.repository.snapshot().entries.isEmpty(), "Review precedes any write")
            assertEquals(NotificationManager.IMPORTANCE_HIGH, notifications.getNotificationChannel(reviewAlert.channelId).importance)
            val quickConfirm = reviewAlert.actions.find { it.title.toString() == "确认支出 ¥1.98" }
            assertNull(quickConfirm, "Recovered timestamp must be reviewed on the panel")
            val open = assertNotNull(reviewAlert.actions.find { it.title.toString() == "查看并修改" })
            open.actionIntent.send()
            chooseBillTime("2026-10-25 19:32:15")
            click("确认记账")

            await("Real screenshot must produce a saved 1.98 expense", 90_000) {
                app.repository.state.value?.entries?.any { it.active && it.amountMinor == 198L && it.originKind == OriginKind.OCR } == true
            }
            val first = app.repository.snapshot().entries.single()
            assertEquals(EntryKind.EXPENSE, first.kind)
            assertEquals(198L, first.amountMinor)
            assertEquals("2026-10-25T19:32:15", first.occurrence)
            assertFalse(first.captureFingerprint.isNullOrBlank())
            await("Saved result notification") { savedNotification(fresh.datasetId, first.id) != null && ballVisible() }
            val firstNotification = assertNotNull(savedNotification(fresh.datasetId, first.id))
            assertEquals("已记支出 ¥1.98", firstNotification.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertExternalForeground("com.dawnyew.fixture")
            log("PASS external UID=$fixtureUid -> real screenshot -> offline OCR -> EXPENSE 198 -> committed notification; DawnYew remained background")

            val firstUndo = assertNotNull(firstNotification.notification.actions.firstOrNull { it.title.toString() == "撤销" })
            firstUndo.actionIntent.send()
            await("Notification undo must move the exact entry to trash") { app.repository.state.value?.entries?.singleOrNull()?.active == false }
            assertEquals(first.id, app.repository.snapshot().entries.single().id)
            await("Undo result notification") { savedNotification(fresh.datasetId, first.id)?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "已撤销截图记账" }
            log("PASS actual notification undo PendingIntent -> guarded transaction -> original OCR entry moved to trash")

            // A different notification/system-bar frame is a different image. Restore the exact
            // fullscreen fixture before asserting the production exact-pixel fingerprint contract.
            notifications.cancel(firstNotification.tag, firstNotification.id)
            SystemClock.sleep(6_000)
            val receiptsBeforeDuplicate = app.repository.snapshot().receipts.size
            diagnosticFrame("before-duplicate")
            val repeated = ballBounds()
            shell("input tap ${repeated.centerX()} ${repeated.centerY()}")
            await("Repeated screen is reviewed before deduplication", 90_000) { nodes().any { matches(it, "确认这笔记账") } }
            chooseBillTime("2026-10-25 19:32:15")
            val confirmDuplicate = nodes().first { matches(it, "确认记账") }
            if (confirmDuplicate.isEnabled) {
                // An exact image can only return the existing receipt, including from trash.
                click("确认记账")
                await("Exact image must complete an idempotent transaction", 90_000) {
                    (app.repository.state.value?.receipts?.size ?: 0) > receiptsBeforeDuplicate && ballVisible()
                }
            } else {
                // A transient system surface can change the screenshot while the payment is identical.
                // The user has not identified a distinct transaction, so a single press cannot save it.
                revealReviewControl("distinct transaction acknowledgement") { matches(it, "已核对，这是另一笔交易") }
                click("取消")
                await("Cancelling a suspected duplicate restores the floating ball") { ballVisible() }
            }
            assertEquals(1, app.repository.snapshot().entries.size)
            assertFalse(app.repository.snapshot().entries.single().active, "Repeating a payment must not resurrect or clone an undone entry")
            log("PASS repeated payment cannot produce a second entry without a distinct-transaction acknowledgement")

            shell("am start -a android.settings.SETTINGS")
            await("Global ball on system Settings") { nodes().any { it.packageName?.toString() == "com.android.settings" } && ballVisible() }
            assertExternalForeground("com.android.settings")
            log("PASS real accessibility overlay remains visible over system Settings")

            main { preferences.autoBook = true }
            showFixture("35.50")
            click(BALL)
            await("One global editable confirmation must show OCR 35.50", 90_000) {
                nodes().any { matches(it, "确认这笔记账") } && nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "35.50" }
            }
            assertEquals(1, app.repository.snapshot().entries.size, "Confirmation mode must not commit before confirmation")
            chooseBillTime("2026-10-25 17:49:01")
            val amount = nodes().first { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "35.50" }
            shell("settings put secure show_ime_with_hard_keyboard 1")
            val amountBounds = Rect().also { amount.getBoundsInScreen(it) }
            shell("input tap ${amountBounds.centerX()} ${amountBounds.centerY()}")
            fun keyboardVisible() = automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            await("The software keyboard must leave the panel's save action visible") {
                keyboardVisible() && nodes().any { matches(it, "确认记账") && it.isEnabled }
            }
            assertTrue(amount.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "36.50") }))
            shell("input keyevent KEYCODE_BACK")
            await("First Back must hide the keyboard and retain the edited draft") {
                !keyboardVisible() && nodes().any { matches(it, "确认记账") } &&
                    nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "36.50" }
            }
            val originalConfirm = notifications.activeNotifications.single { it.id == FloatingReviewNotification.ID }
                .notification.actions.find { it.title.toString().startsWith("确认") }
            originalConfirm?.actionIntent?.send()
            instrumentation.waitForIdleSync()
            assertEquals(1, app.repository.snapshot().entries.size, "Stale notification cannot save over edited fields")
            val updatedAmount = nodes().first { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "36.50" }
            val updatedBounds = Rect().also { updatedAmount.getBoundsInScreen(it) }
            shell("input tap ${updatedBounds.centerX()} ${updatedBounds.centerY()}")
            await("Software keyboard must reopen before tapping the visible save button") { keyboardVisible() }
            instrumentation.waitForIdleSync()
            val saveBounds = Rect().also { bounds -> nodes().first { matches(it, "确认记账") }.getBoundsInScreen(bounds) }
            shell("input tap ${saveBounds.centerX()} ${saveBounds.centerY()}")
            await("Edited amount must commit only after global confirmation") {
                app.repository.state.value?.entries?.any { it.active && it.amountMinor == 3650L } == true
            }
            val second = app.repository.snapshot().entries.single { it.active }
            assertEquals(EntryKind.EXPENSE, second.kind)
            assertEquals(OriginKind.OCR, second.originKind)
            assertEquals("2026-10-25T17:49:01", second.occurrence)
            await("Edited capture result notification") { savedNotification(fresh.datasetId, second.id) != null && ballVisible() }
            assertExternalForeground("com.dawnyew.fixture")
            log("PASS actual second screenshot -> OCR 3550 -> global editable confirmation -> edited 3650 committed exactly once")

            // A fresh storage facade reads disk independently of the existing in-memory state flow.
            val reopened = GenerationRepository(context, app.environment) { app.session.authorized }
            try {
                reopened.initialize()
                assertEquals(second, reopened.snapshot().entries.single { it.id == second.id })
            } finally { reopened.close() }
            log("PASS saved OCR entry survives independent on-disk repository reopen")

            val staleUndo = assertNotNull(savedNotification(fresh.datasetId, second.id)?.notification?.actions?.firstOrNull { it.title.toString() == "撤销" })
            val editOperation = UUID.randomUUID().toString()
            app.repository.execute(Command.SaveEntry(second.id, second.ledgerId, second.kind, 3750L, second.categoryId,
                second.occurrence, second.note, second.revision, second.originKind, second.captureFingerprint, second.captureEngineVersion), editOperation)
            app.repository.acknowledgeOperation(editOperation)
            notifications.cancel(1912)
            staleUndo.actionIntent.send()
            await("Stale notification undo must report failure") {
                notifications.activeNotifications.any {
                    it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "截图记账未完成" &&
                        it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.contains("账单已修改") == true
                }
            }
            val edited = app.repository.snapshot().entries.single { it.id == second.id }
            assertTrue(edited.active, "Old notification must not delete a subsequently edited entry")
            assertEquals(3750L, edited.amountMinor)
            assertEquals(second.revision + 1, edited.revision)
            log("PASS stale actual notification undo rejects revised entry and preserves the edit")

            // The cross-UID screenshots above cover actual capture. This separately exercises a
            // corroborated RMB receipt through native inference, opt-in, storage and notifications.
            suspend fun recognizeReceipt(changedPixels: Boolean = false) = withContext(Dispatchers.Main.immediate) {
                val receipt = corroboratedReceiptBitmap()
                if (changedPixels) receipt.setPixel(0, 0, android.graphics.Color.LTGRAY)
                assertNotNull(app.floatingCapture.recognize(receipt,
                    UUID.randomUUID().toString(), app.environment.localNow()))
            }
            main { preferences.autoBook = false }
            val qualified = recognizeReceipt()
            assertNotNull(qualified.autoBookVersion)
            assertTrue(qualified.quickConfirmAllowed)
            assertFalse(withContext(Dispatchers.Main.immediate) { app.floatingCapture.tryAutoBook(qualified) })
            main { assertTrue(FloatingCaptureAccessibilityService.showConfirmation(qualified)) }
            await("Qualified receipt review and notification must render") {
                notifications.activeNotifications.any { it.id == FloatingReviewNotification.ID } &&
                    nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "12.34" }
            }
            val receiptAlert = notifications.activeNotifications.single { it.id == FloatingReviewNotification.ID }.notification
            val receiptAction = assertNotNull(receiptAlert.actions.find { it.title.toString() == "确认支出 ¥12.34" })
            val receiptAmount = nodes().first { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "12.34" }
            assertTrue(receiptAmount.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "12.35") }))
            receiptAction.actionIntent.send()
            instrumentation.waitForIdleSync()
            assertTrue(nodes().any { matches(it, "确认这笔记账") })
            assertTrue(app.repository.snapshot().entries.none { it.amountMinor in 1234L..1235L })
            click("取消")
            val staleReview = recognizeReceipt()
            main { assertTrue(FloatingCaptureAccessibilityService.showConfirmation(staleReview)) }
            await("Quick confirmation must be delivered") {
                notifications.activeNotifications.any { notice -> notice.id == FloatingReviewNotification.ID &&
                    notice.notification.actions.any { it.title.toString() == "确认支出 ¥12.34" } }
            }
            val staleAction = notifications.activeNotifications.single { it.id == FloatingReviewNotification.ID }.notification
                .actions.single { it.title.toString() == "确认支出 ¥12.34" }
            val change = UUID.randomUUID().toString()
            app.repository.execute(Command.SetPreference("lastLedgerId", fresh.ledgers.first().id), change)
            app.repository.acknowledgeOperation(change)
            notifications.cancel(1912)
            staleAction.actionIntent.send()
            await("Changed ledger must reject a stale quick-confirm notification") {
                notifications.activeNotifications.any { it.id == 1912 &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("重新截屏") }
            }
            assertTrue(app.repository.snapshot().entries.none { it.amountMinor == 1234L })
            val beforeQuickConfirm = app.repository.snapshot()
            val currentReview = recognizeReceipt()
            main { assertTrue(FloatingCaptureAccessibilityService.showConfirmation(currentReview)) }
            await("Current receipt has an actionable confirmation") {
                notifications.activeNotifications.any { n -> n.id == FloatingReviewNotification.ID &&
                    n.notification.actions.any { it.title.toString() == "确认支出 ¥12.34" } }
            }
            notifications.activeNotifications.single { it.id == FloatingReviewNotification.ID }.notification
                .actions.single { it.title.toString() == "确认支出 ¥12.34" }.actionIntent.send()
            await("Shade confirmation must commit and publish exactly the displayed amount") {
                app.repository.state.value?.entries?.singleOrNull { it.active && it.amountMinor == 1234L }?.let {
                    savedNotification(fresh.datasetId, it.id) != null && ballVisible()
                } == true
            }
            val quickEntry = app.repository.snapshot().entries.single { it.amountMinor == 1234L }
            assertEquals(EntryKind.EXPENSE, quickEntry.kind)
            val quickNotice = assertNotNull(savedNotification(fresh.datasetId, quickEntry.id))
            notifications.cancel(quickNotice.tag, quickNotice.id)
            app.repository.replace(beforeQuickConfirm)
            log("PASS real notification confirmation writes the displayed amount and publishes its result")
            main { preferences.autoBook = true }
            val automatic = recognizeReceipt()
            assertTrue(withContext(Dispatchers.Main.immediate) { app.floatingCapture.tryAutoBook(automatic) })
            val autoEntry = app.repository.snapshot().entries.single { it.amountMinor == 1234L }
            await("Committed automatic booking publishes its result") { savedNotification(fresh.datasetId, autoEntry.id) != null }
            val autoNotice = assertNotNull(savedNotification(fresh.datasetId, autoEntry.id))
            assertEquals(FloatingCaptureNotifications.AUTO_RESULT_CHANNEL, autoNotice.notification.channelId)
            assertEquals(NotificationManager.IMPORTANCE_HIGH, notifications.getNotificationChannel(autoNotice.notification.channelId).importance)
            assertEquals("已记支出 ¥12.34", autoNotice.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertTrue(autoNotice.notification.actions.any { it.title.toString() == "撤销" })
            val duplicate = recognizeReceipt()
            assertNull(duplicate.autoBookVersion)
            assertFalse(withContext(Dispatchers.Main.immediate) { app.floatingCapture.tryAutoBook(duplicate) })
            log("PASS synthetic RMB receipt -> native OCR -> opt-in guarded auto-save, result notification and duplicate protection")
            val similar = recognizeReceipt(changedPixels = true)
            assertFalse(similar.quickConfirmAllowed)
            assertFalse(withContext(Dispatchers.Main.immediate) { app.floatingCapture.tryAutoBook(similar) })
            main { assertTrue(FloatingCaptureAccessibilityService.showConfirmation(similar)) }
            val separatePayment = "已核对，这是另一笔交易"
            revealReviewControl("distinct transaction acknowledgement") { matches(it, separatePayment) }
            await("Same day and amount must require an extra acknowledgement on the panel") {
                nodes().any { matches(it, separatePayment) } && nodes().any { matches(it, "确认记账") && !it.isEnabled }
            }
            assertEquals(1, app.repository.snapshot().entries.count { it.amountMinor == 1234L })
            click(separatePayment)
            click("确认记账")
            await("Explicitly acknowledged distinct payment can be saved") {
                ballVisible() && app.repository.state.value?.entries?.count { it.amountMinor == 1234L } == 2
            }
            log("PASS same amount and day on a different image requires separate transaction acknowledgement")

            showFixture("35.50")
            verifyLockedReview(app, { click(BALL) }, { nodes().any { matches(it, "确认这笔记账") } }, { click("取消") })
            log("PASS app lock revocation withdraws form, redacts review notification, requires reauthentication and confirmation")

            val status = notifications.activeNotifications.single { it.id == FloatingServiceNotification.ID }.notification
            status.actions.single { it.title.toString() == "关闭悬浮球" }.actionIntent.send()
            await("Stopping from the shade clears the preference and ongoing notification") {
                !preferences.enabled && notifications.activeNotifications.none { it.id == FloatingServiceNotification.ID }
            }
            await("Disabling must remove global windows") { !ballVisible() && nodes().none { matches(it, "确认这笔记账") } }
            log("PASS feature disabled removes global overlay")
        } finally {
            main { preferences.enabled = false; app.floatingCapture.cancelPending(); FloatingCaptureAccessibilityService.dismissPending() }
            baseline?.let { app.repository.replace(it) }
            testDataset?.let { dataset -> notifications.activeNotifications.filter { it.tag?.startsWith("$dataset/") == true }.forEach { notifications.cancel(it.tag, it.id) } }
            notifications.cancel(1912)
            if (oldServices == "null" || oldServices.isBlank()) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services $oldServices")
            if (oldAccessibility == "null" || oldAccessibility.isBlank()) shell("settings delete secure accessibility_enabled")
            else shell("settings put secure accessibility_enabled $oldAccessibility")
            if (oldKeyboardMode == "null" || oldKeyboardMode.isBlank()) shell("settings delete secure show_ime_with_hard_keyboard")
            else shell("settings put secure show_ime_with_hard_keyboard $oldKeyboardMode")
            main {
                preferences.autoBook = oldAutoBook
                preferences.storage.edit().apply {
                    if (oldLegacy == null) remove("confirm_before_save") else putBoolean("confirm_before_save", oldLegacy)
                }.apply()
                preferences.style = oldStyle
                preferences.enabled = oldEnabled; FloatingCaptureRuntime.refresh(context)
            }
        }
    }

    /** Real gallery pixels, the system accessibility service, and independently labeled private receipt data. */
    @Test fun galleryRefundCanBeCancelledSavedAsIncomeOrLinkedWithoutLeavingGallery() = runBlocking {
        withRefundFixture(app) { uri, expected ->
            val prefs = FloatingCapturePreferences(context)
            check(!app.lockStore.enabled)
            val oldEnabled = prefs.enabled
            val oldStyle = prefs.style
            val oldServices = shell("settings get secure enabled_accessibility_services")
            val oldA11y = shell("settings get secure accessibility_enabled")
            val component = "${context.packageName}/com.dawnyew.app.capture.FloatingCaptureAccessibilityService"
            val others = oldServices.split(':').filter { it.isNotBlank() && it != "null" && it != component }
            val previousAutoBook = prefs.autoBook
            val amount = expected.getLong("amountMinor")
            val note = listOf("merchant", "product").map { expected.getString(it) }.distinct().joinToString(" · ")
            val time = expected.getString("preferredTime")
            val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            await("Unlocked isolated ledger") { app.session.authorized && app.repository.state.value != null }
            val before = app.repository.snapshot()
            val empty = DomainEngine(app.environment).initialState()
            val gallery = "com.android.gallery3d"
            fun openReview() {
                await("Cat restored above the gallery") { ballVisible() && nodes().any { matches(it, BALL) } }
                assertExternalForeground(gallery)
                click(BALL)
                await("Refund should open an overlay above the gallery", 60_000) {
                    nodes().any { matches(it, "确认这笔退款") }
                }
                main {
                    val panel = WindowInspector.getGlobalWindowViews().single { view ->
                        view.isShown && (view.layoutParams as? WindowManager.LayoutParams)?.title == "DawnYew 记账确认"
                    }
                    val window = panel.layoutParams as WindowManager.LayoutParams
                    assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, window.type)
                    assertTrue(window.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                }
                assertTrue(shell("dumpsys activity activities").lineSequence().any {
                    ("topResumedActivity" in it || "ResumedActivity" in it) && "$gallery/" in it
                }, "Refund must remain over the original app")
                assertNotNull(revealReviewControl("recognized refund amount") {
                    it.className == "android.widget.EditText" && it.text.toString() == Money.format(amount)
                })
            }
            try {
                // Starting instrumentation replaces the app process. Rebind the actual test service.
                if (others.isEmpty()) shell("settings delete secure enabled_accessibility_services")
                else shell("settings put secure enabled_accessibility_services ${others.joinToString(":")}")
                await("Previous accessibility binding released") { !FloatingCaptureRuntime.connected.value }
                main {
                    prefs.autoBook = true
                    prefs.enabled = true
                    prefs.style = oldStyle.copy(expandBeforeCapture = false, hideWhenFullscreen = false)
                }
                shell("settings put secure enabled_accessibility_services ${(others + component).joinToString(":")}")
                shell("settings put secure accessibility_enabled 1")
                await("Global capture service bound") { FloatingCaptureRuntime.connected.value }

                app.repository.replace(empty)
                shell("am start -W -a android.intent.action.VIEW --grant-read-uri-permission -d $uri -t image/png -p $gallery")
                await("Gallery shown with floating cat") { ballVisible() && nodes().any { it.packageName.toString() == gallery } }
                // Gallery animates into immersive mode after showing a newly imported image.
                SystemClock.sleep(4_000)

                openReview()
                val noParent = "不关联，记为收入"
                assertTrue(revealReviewControl("standalone income") { matches(it, noParent) }.isChecked)
                assertTrue(app.repository.snapshot().entries.isEmpty())
                click("取消")
                await("Cancel restores cat") { ballVisible() }
                assertTrue(app.repository.snapshot().entries.isEmpty())

                openReview()
                click("确认记账")
                await("Standalone income saved once") { ballVisible() && app.repository.state.value?.entries?.size == 1 }
                val income = app.repository.snapshot().entries.single()
                assertEquals(EntryKind.INCOME, income.kind)
                assertNull(income.parentExpenseId)
                assertEquals(OriginKind.OCR, income.originKind)
                assertEquals(amount, income.amountMinor)
                assertEquals(note, income.note)
                assertEquals(time, income.occurrence)

                // Replay the very same receipt as a new dataset, independent of its existing fingerprint.
                val second = DomainEngine(app.environment).initialState()
                app.repository.replace(second)
                val expense = refundFixtureExpense(second, expected)
                val operation = app.environment.id()
                val parent = app.repository.execute(expense, operation).single()
                app.repository.acknowledgeOperation(operation)
                openReview()
                val row = revealReviewControl("original payment") { it.text?.contains(expense.note) == true }
                click(row.text.toString())
                assertEquals(listOf(parent), app.repository.snapshot().entries.map { it.id })
                click("确认记账")
                await("Linked refund saved once") { ballVisible() && app.repository.state.value?.entries?.size == 2 }
                val refund = app.repository.snapshot().entries.single { it.id != parent }
                assertEquals(EntryKind.REFUND, refund.kind)
                assertEquals(parent, refund.parentExpenseId)
                assertEquals(expense.categoryId, refund.categoryId)
                assertEquals(expense.ledgerId, refund.ledgerId)
                assertEquals(OriginKind.OCR, refund.originKind)
                assertEquals(amount, refund.amountMinor)
                assertEquals(time, refund.occurrence)
                assertEquals(note, refund.note)
            } finally {
                main {
                    FloatingCaptureAccessibilityService.dismissPending()
                    prefs.enabled = oldEnabled
                    prefs.style = oldStyle
                    prefs.autoBook = previousAutoBook
                    activity.finish()
                }
                for ((key, value) in listOf("enabled_accessibility_services" to oldServices, "accessibility_enabled" to oldA11y)) {
                    if (value == "null" || value.isBlank()) shell("settings delete secure $key")
                    else shell("settings put secure $key $value")
                }
                app.repository.replace(before)
            }
        }
    }

    private companion object {
        const val BALL = "截屏记账，拖动调整位置"
        const val EXPAND_BALL = "展开悬浮球，拖动调整位置"
    }
}
