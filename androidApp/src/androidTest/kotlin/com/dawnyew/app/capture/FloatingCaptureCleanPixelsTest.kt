package com.dawnyew.app.capture

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.presentation.FloatingBallStyle
import java.io.FileInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Compare the digest of the actual captured pixels to an invisible-ball reference, without writing a bill. */
@RunWith(AndroidJUnit4::class)
class FloatingCaptureCleanPixelsTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val ui by lazy { test.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES) }
    private fun shell(command: String) = ui.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun <T : Any> awaitMain(read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 35_000
        while (SystemClock.uptimeMillis() < deadline) {
            var result: T? = null
            test.runOnMainSync { result = read() }
            result?.let { return it }
            SystemClock.sleep(40)
        }
        error("Synthetic capture window did not reach the expected state")
    }

    private fun root(title: String) = WindowInspector.getGlobalWindowViews().firstOrNull {
        (it.layoutParams as? WindowManager.LayoutParams)?.title == title && it.isAttachedToWindow
    }
    private fun ball() = root("DawnYew 悬浮记账")?.takeIf { it.isEnabled && it.isShown && it.width > 0 }
    private fun form() = (root("DawnYew 记账确认") as? ViewGroup)?.getChildAt(0) as? FloatingReviewForm

    /** The external synthetic receipt is solid white below the text and at the chosen screen edge. */
    private fun awaitFixturePixels(expectedWhite: Boolean, region: (Bitmap) -> Rect) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val raw = ui.takeScreenshot()
            val screenshot = if (raw?.config == Bitmap.Config.HARDWARE) {
                try { raw.copy(Bitmap.Config.ARGB_8888, false) } finally { raw.recycle() }
            } else raw
            if (screenshot != null) try {
                val rect = region(screenshot)
                val pixels = IntArray(rect.width() * rect.height())
                screenshot.getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
                if (pixels.all { it == Color.WHITE } == expectedWhite) return
            } finally { screenshot.recycle() }
            SystemClock.sleep(65)
        }
        error("Synthetic fixture did not present the expected pixels")
    }

    private fun referenceBitmap(service: AccessibilityService): Bitmap {
        val pixels = CompletableFuture<Bitmap>()
        service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) { pixels.completeExceptionally(AssertionError("Reference capture error $errorCode")) }
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                try {
                    screenshot.hardwareBuffer.use { buffer ->
                        val hardware = requireNotNull(Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace))
                        val software = try { requireNotNull(hardware.copy(Bitmap.Config.ARGB_8888, false)) } finally { hardware.recycle() }
                        val scale = (1920.0 / maxOf(software.width, software.height)).coerceAtMost(1.0)
                        if (scale == 1.0) pixels.complete(software)
                        else try {
                            pixels.complete(Bitmap.createScaledBitmap(software, (software.width * scale).toInt().coerceAtLeast(1),
                                (software.height * scale).toInt().coerceAtLeast(1), true))
                        } finally { software.recycle() }
                    }
                } catch (error: Throwable) { pixels.completeExceptionally(error) }
            }
        })
        return pixels.get(10, TimeUnit.SECONDS)
    }

    @Test fun liveSingleTapAndExpandedCatLeaveNoPixelsInTheSyntheticReceipt() = runBlocking {
        val app = test.targetContext.applicationContext as DawnYewApplication
        assumeTrue(app.packageName.endsWith(".validation") && shell("getprop ro.kernel.qemu") == "1")
        val prefs = FloatingCapturePreferences(app)
        val oldStyle = prefs.style
        val enabled = prefs.enabled
        val paused = prefs.manuallyPaused
        val automatic = prefs.autoBook
        val services = shell("settings get secure enabled_accessibility_services")
        val accessibility = shell("settings get secure accessibility_enabled")
        val component = "${app.packageName}/${FloatingCaptureAccessibilityService::class.java.name}"
        val fixture = "${test.context.packageName}/com.dawnyew.app.benchmark.CaptureLatencyFixture"
        try {
            shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
            // Instrumentation force-stops its target. Explicitly unbind an old test service before rebinding.
            val others = services.split(':').filter { it.isNotBlank() && it != "null" && it != component }
            shell(if (others.isEmpty()) "settings delete secure enabled_accessibility_services"
                else "settings put secure enabled_accessibility_services ${others.joinToString(":")}")
            val disconnectBy = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < disconnectBy && shell("dumpsys accessibility").lineSequence().any {
                    ("Enabled services:" in it || "Crashed services:" in it) && component in it }) SystemClock.sleep(75)
            shell("settings put secure enabled_accessibility_services ${(others + component).joinToString(":")}")
            shell("settings put secure accessibility_enabled 1")
            test.runOnMainSync {
                prefs.enabled = true
                prefs.manuallyPaused = false
                prefs.autoBook = false
                prefs.style = FloatingBallStyle(opacity = 0f, expandBeforeCapture = false, hideWhenFullscreen = false)
            }
            check(shell("am start -W -n $fixture --ez stablePixels true").contains("Status: ok"))
            check(app.session.authorized)
            val service = awaitMain {
                ball()?.let { view -> generateSequence<Context>(view.context) { (it as? ContextWrapper)?.baseContext }
                    .filterIsInstance<AccessibilityService>().firstOrNull() }
            }
            check(shell("dumpsys activity activities").lineSequence().any { "topResumedActivity" in it && test.context.packageName in it })
            // Insets report "hidden" at the start of the navigation buttons' fade. A nonwhite
            // baseline taken mid-animation cannot serve as a stable whole-display fingerprint.
            awaitFixturePixels(expectedWhite = true) { Rect(0, it.height * 9 / 10, it.width, it.height) }
            val expected = assertNotNull(CaptureRecognizer.fromBitmap(app, referenceBitmap(service)).draft)
            var lastCapture = SystemClock.elapsedRealtime()
            assertEquals("1.98", expected.amount)
            assertTrue(expected.fingerprint?.matches(Regex("[0-9a-f]{64}")) == true)
            for (double in listOf(false, true)) {
                test.runOnMainSync { prefs.style = prefs.style.copy(opacity = .30f, expandBeforeCapture = double) }
                val window = awaitMain { ball() }
                if (double) {
                    test.runOnMainSync { assertTrue(window.performClick()) }
                    SystemClock.sleep(250)
                }
                val catArea = awaitMain {
                    val pos = IntArray(2).also(window::getLocationOnScreen)
                    Rect(pos[0], pos[1], pos[0] + window.width, pos[1] + window.height)
                }
                awaitFixturePixels(expectedWhite = false) { catArea }
                // The reference and both user taps share Android's per-service screenshot limit.
                // Compare pixels outside that cooldown; rate limiting is not an OCR failure.
                SystemClock.sleep((1_000 - (SystemClock.elapsedRealtime() - lastCapture)).coerceAtLeast(0))
                test.runOnMainSync {
                    assertTrue(window.performClick())
                    assertFalse(window.isEnabled)
                    val flags = (window.layoutParams as WindowManager.LayoutParams).flags
                    assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                }
                val actual = awaitMain { form()?.takeIf { it.isShown && it.width > 0 } }
                lastCapture = SystemClock.elapsedRealtime()
                test.runOnMainSync {
                    val draft = actual.snapshot().draft
                    assertEquals(expected.fingerprint, draft.fingerprint, "The cat must leave zero changed pixels")
                    assertEquals(expected.amount, draft.amount)
                    assertEquals(expected.occurrence, draft.occurrence)
                    actual.back()
                }
                awaitMain { ball() }
                // Let the preceding HIGH notification finish exiting before comparing another static reference.
                if (!double) SystemClock.sleep(6_000)
            }
        } finally {
            test.runOnMainSync {
                FloatingCaptureAccessibilityService.dismissPending()
                prefs.style = oldStyle; prefs.autoBook = automatic; prefs.manuallyPaused = paused; prefs.enabled = enabled
            }
            for ((key, value) in listOf("enabled_accessibility_services" to services, "accessibility_enabled" to accessibility)) {
                shell(if (value == "null") "settings delete secure $key" else "settings put secure $key $value")
            }
        }
    }
}
