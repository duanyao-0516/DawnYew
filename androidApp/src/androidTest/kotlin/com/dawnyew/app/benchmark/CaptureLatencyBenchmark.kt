package com.dawnyew.app.benchmark

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.app.capture.FloatingCapturePreferences
import com.dawnyew.platform.ocr.CaptureTiming
import java.io.FileInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run via scripts/measure-capture.py, which scopes tracing and system grants to a disposable AVD. */
@RunWith(AndroidJUnit4::class)
class CaptureLatencyBenchmark {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val ui by lazy {
        test.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        }
    }

    private fun shell(cmd: String): String = ui.executeShellCommand(cmd).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText().trim() }
    }

    private fun find(root: AccessibilityNodeInfo?, condition: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.isVisibleToUser && root.isEnabled && condition(root)) return root
        for (index in 0 until root.childCount) find(root.getChild(index), condition)?.let { return it }
        return null
    }

    private fun waitNode(window: String, condition: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            val root = ui.windows.firstOrNull { it.title?.toString() == window }?.root
            find(root, condition)?.let { return it }
            SystemClock.sleep(75)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for benchmark control in $window")
    }

    /** During OCR the probe sleeps. Only added windows or target-app content changes wake it;
     * querying an unrelated window never traverses its accessibility tree. */
    private fun awaitForm(events: LinkedBlockingQueue<Int>, form: String): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + 12_000
        var formId: Int? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val signal = events.poll((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
                ?: break
            if (signal != NEW_WINDOW && signal != formId) continue
            val window = ui.windows.firstOrNull { it.title?.toString() == form } ?: continue
            formId = window.id
            val root = window.root ?: continue
            var editable = false
            var cancel: AccessibilityNodeInfo? = null
            fun visit(node: AccessibilityNodeInfo?) {
                if (node == null || (editable && cancel != null)) return
                if (node.isEnabled && node.isVisibleToUser) {
                    if (node.isEditable) editable = true
                    if (node.isClickable && node.text?.toString() == "取消") cancel = node
                }
                for (i in 0 until node.childCount) visit(node.getChild(i))
            }
            visit(root)
            if (editable && cancel != null) return cancel
        }
        return null
    }

    private fun tap(node: AccessibilityNodeInfo) {
        val rect = Rect().also(node::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(ui.injectInputEvent(event, false)) } finally { event.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(12)
        }
    }

    // SurfaceFlinger reports the actual present fence in column 2, in CLOCK_MONOTONIC ns.
    // Query after both UI observation and a settle interval so this work is outside the interval.
    private fun presentAfter(start: Long): Long? {
        val now = System.nanoTime()
        val layers = shell("dumpsys SurfaceFlinger --list").lineSequence().filter {
            "DawnYew 记账确认" in it && "'" !in it && it.length < 300
        }
        return layers.flatMap { name ->
            shell("dumpsys SurfaceFlinger --latency '$name'").lineSequence().mapNotNull { line ->
                val cols = line.trim().split(Regex("\\s+"))
                if (cols.size == 3) cols[1].toLongOrNull()?.takeIf { it in start..now } else null
            }
        }.minOrNull()?.minus(start)
    }

    @Test fun measureSingleTap() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("captureLatency") == "1")
        check(test.targetContext.packageName == "com.dawnyew.app.validation" &&
            shell("getprop ro.boot.qemu.avd_name") == "DawnYewValidationApi36")
        check(CaptureTiming.enabled) { "Enable atrace for the validation package before instrumentation." }
        val app = test.targetContext.applicationContext as DawnYewApplication
        val prefs = FloatingCapturePreferences(app)
        val oldEnabled = prefs.enabled
        val oldStyle = prefs.style
        val oldPause = prefs.manuallyPaused
        val oldAuto = prefs.autoBook
        val sample = args.getString("fixture") ?: "synthetic"
        val target = when (sample) {
            "synthetic" -> test.context.packageName + "/com.dawnyew.app.benchmark.CaptureLatencyFixture"
            "1.98", "order" -> "com.dawnyew.fixture/.PaymentActivity"
            else -> error("Unknown test fixture")
        }
        try {
            // Android force-stops the instrumented app on entry. Enable this test service after
            // that stop, once UiAutomation is already running without suppressing other services.
            val service = app.packageName + "/com.dawnyew.app.capture.FloatingCaptureAccessibilityService"
            val current = shell("settings get secure enabled_accessibility_services")
                .split(':').filter { it.isNotBlank() && it != "null" && it != service }
            shell("settings put secure enabled_accessibility_services " + (current + service).joinToString(":"))
            shell("settings put secure accessibility_enabled 1")
            test.runOnMainSync {
                prefs.autoBook = false
                prefs.manuallyPaused = false
                prefs.style = oldStyle.copy(expandBeforeCapture = false, hideWhenFullscreen = false)
                prefs.enabled = true
            }
            check(shell("am start -W -n $target --es sample $sample").contains("Status: ok"))
            check(app.session.authorized)
            val ballWindow = "DawnYew 悬浮记账"
            val formWindow = "DawnYew 记账确认"
            val events = LinkedBlockingQueue<Int>()
            ui.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                    event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_ADDED != 0) events.offer(NEW_WINDOW)
                else if (event.packageName?.toString() == app.packageName &&
                    (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) events.offer(event.windowId)
            }
            repeat((args.getString("samples") ?: "4").toInt().also { require(it in 1..40) }) {
                val ball = waitNode(ballWindow) { it.contentDescription?.toString() == "截屏记账，拖动调整位置" }
                check(shell("dumpsys activity activities").lineSequence().any {
                    ("topResumedActivity" in it || "mResumedActivity" in it) && target.substringBefore('/') + "/" in it
                }) {
                    "Benchmark needs its own fixture in the foreground."
                }
                events.clear()
                val inputNanos = System.nanoTime()
                CaptureTiming.mark("DY.input")
                tap(ball)
                val cancel = awaitForm(events, formWindow)
                if (cancel == null) {
                    CaptureTiming.mark("DY.timeout")
                    CaptureTiming.mark("DY.sampleEnd")
                    test.sendStatus(0, Bundle().apply { putString("stagePresent", "$it -1") })
                    return@repeat
                }
                CaptureTiming.mark("DY.interactive")
                // Let SystemUI and the render thread finish delivering this same sample. No polling
                // or dumpsys calls compete with native OCR before the measured endpoint.
                SystemClock.sleep(350)
                val present = presentAfter(inputNanos)
                test.sendStatus(0, Bundle().apply { putString("stagePresent", "$it ${present ?: -1}") })
                check(cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                SystemClock.sleep(650)
                CaptureTiming.mark("DY.sampleEnd")
            }
        } finally {
            ui.setOnAccessibilityEventListener(null)
            test.runOnMainSync {
                prefs.enabled = oldEnabled
                prefs.manuallyPaused = oldPause
                prefs.style = oldStyle
                prefs.autoBook = oldAuto
            }
        }
    }
    companion object {
        private const val NEW_WINDOW = -100
    }
}
