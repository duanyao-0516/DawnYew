package com.dawnyew.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.provider.MediaStore
import android.content.ContentValues
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.app.UiAutomation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.capture.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.*

@RunWith(AndroidJUnit4::class)
class CaptureDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val automation by lazy {
        instrument.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        }
    }
    private val app get() = context as DawnYewApplication
    private val output get() = File(context.getExternalFilesDir(null), "capture-validation").apply { mkdirs() }
    private fun log(message: String) { File(output, "evidence.txt").appendText(message + "\n") }
    private fun waitFor(timeout: Long = 25_000, message: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false; instrument.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(100)
        }
        fail("$message\n" + nodes().joinToString("\n") { "${it.text} | ${it.contentDescription}" })
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node != null) { result += node; repeat(node.childCount) { visit(node.getChild(it)) } } }
        automation.windows.forEach { visit(it.root) }
        return result
    }
    private val consentButtons = arrayOf("立即开始", "开始", "Start now", "开始录制", "开始共享", "Share screen")
    private fun AccessibilityNodeInfo.labeled(vararg labels: String) =
        isVisibleToUser && labels.any { it.equals(text?.toString(), ignoreCase = true) || it.equals(contentDescription?.toString(), ignoreCase = true) }
    private fun click(vararg labels: String) {
        waitFor(message = "Missing ${labels.toList()}") { nodes().any { it.labeled(*labels) } }
        instrument.waitForIdleSync()
        val node = nodes().first { it.labeled(*labels) }
        val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        assertFalse(bounds.isEmpty, "Expected visible control for ${labels.toList()}")
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
    }
    private fun shell(command: String) = automation.executeShellCommand(command).use { fd ->
        java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
    }
    private fun clickCaptureTile() {
        shell("cmd statusbar expand-settings")
        click("截屏记账")
    }
    private fun prepare() {
        assertTrue(context.packageName.endsWith(".validation"))
        context.stopService(Intent(context, ScreenshotWatchService::class.java))
        instrument.runOnMainSync { CaptureRuntime.clear(context); app.pendingCapture = null; app.controller.clearEditor() }
        assertFalse(context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {
            it.notification.channelId == CaptureNotifications.RESULT_CHANNEL
        }, "The fixture must begin with no stale capture result")
    }

    @Test fun quickSettingsTileCapturesActualScreenAndRequiresFreshConsent() = runBlocking {
        prepare()
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(message = "Main initialization") { app.controller.ui.value.dataset != null && app.session.authorized }
        }
        val before = app.repository.snapshot().entries.size
        val component = "${context.packageName}/com.dawnyew.app.capture.ScreenCaptureTileService"
        shell("cmd statusbar add-tile $component")
        ActivityScenario.launch(CaptureFixtureActivity::class.java).use { fixture ->
            SystemClock.sleep(500)
            clickCaptureTile()
            waitFor(message = "Screen capture consent must be visible") { nodes().any { it.labeled(*consentButtons) } }
            click(*consentButtons)
            awaitExpenseForm("12.34")
            assertEquals(before, app.repository.snapshot().entries.size, "Recognition must not save without confirmation")
            assertNull(app.controller.editor.value, "The tile must use the cat form")
            click("取消")
            log("PASS QS tile -> consent -> offline OCR -> floating form; cancellation writes nothing")
            fixture.onActivity { it.startActivity(Intent(it, CaptureFixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
            SystemClock.sleep(400)
            clickCaptureTile()
            waitFor(message = "Second screenshot requires new consent") { nodes().any { it.labeled(*consentButtons) } }
            click("取消", "Cancel")
            SystemClock.sleep(500)
            assertNull(app.controller.editor.value)
            log("PASS second Tile click requests fresh consent; cancellation creates no draft")
        }
    }

    private fun awaitExpenseForm(amount: String) {
        waitFor(timeout = 45_000, message = "Missing floating expense form for $amount") {
            val controls = nodes()
            controls.any { it.labeled("确认这笔记账") } &&
                controls.any { it.className == "android.widget.EditText" && it.labeled(amount) }
        }
    }

    /** Opt-in pixel fixtures are supplied privately to an isolated emulator and never bundled. */
    @Test fun galleryOrdersAgreeAcrossCatTileAndProjection() = runBlocking {
        val route = InstrumentationRegistry.getArguments().getString("galleryEntry")
        org.junit.Assume.assumeTrue(route in listOf("cat", "tile", "projection"))
        check(context.packageName.endsWith(".validation") && shell("getprop ro.kernel.qemu").trim() == "1")
        prepare()
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(message = "Ledger ready") { app.controller.ui.value.dataset != null && app.session.authorized }
        }
        val baseline = app.repository.snapshot()
        val prefs = FloatingCapturePreferences(context)
        val savedStyle = prefs.style
        val oldEnabled = prefs.enabled
        val oldPaused = prefs.manuallyPaused
        val oldAutomatic = prefs.autoBook
        val serviceList = shell("settings get secure enabled_accessibility_services").trim()
        val accessibility = shell("settings get secure accessibility_enabled").trim()
        val component = "${context.packageName}/${FloatingCaptureAccessibilityService::class.java.name}"
        val notifications = context.getSystemService(NotificationManager::class.java)
        try {
            val others = serviceList.split(':').filter { it.isNotBlank() && it != "null" && it != component }
            if (others.isEmpty()) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services ${others.joinToString(":")}")
            waitFor(message = "Start with the test service disconnected") { !FloatingCaptureRuntime.connected.value }
            instrument.runOnMainSync {
                prefs.enabled = route != "projection"
                prefs.manuallyPaused = false
                prefs.autoBook = false
                prefs.style = prefs.style.copy(expandBeforeCapture = false, hideWhenFullscreen = false)
            }
            if (route != "projection") {
                shell("settings put secure enabled_accessibility_services ${(others + component).joinToString(":")}")
                shell("settings put secure accessibility_enabled 1")
                waitFor(message = "Accessibility screenshot service bound") { FloatingCaptureRuntime.connected.value }
            }
            if (route != "cat") shell("cmd statusbar add-tile ${context.packageName}/com.dawnyew.app.capture.ScreenCaptureTileService")
            for (amount in listOf("35.10", "25.86")) {
                val id = requireNotNull(InstrumentationRegistry.getArguments().getString("image" + amount.replace(".", ""))).toLong()
                val uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                shell("am force-stop com.android.gallery3d")
                check("Status: ok" in shell("am start -W -a android.intent.action.VIEW --grant-read-uri-permission -d $uri -t image/png -p com.android.gallery3d"))
                // The gallery indexes the supplied photos before this test starts. Check what is
                // actually on screen after its toolbar and the preceding heads-up banner settle.
                SystemClock.sleep(6_000)
                check(shell("dumpsys activity activities").lineSequence().any {
                    "topResumedActivity" in it && "com.android.gallery3d/" in it
                }) { "The gallery closed before capture" }
                val screen = assertNotNull(automation.takeScreenshot())
                try {
                    val sample = (3..7).flatMap { x -> (2..8).map { y -> screen.getPixel(screen.width * x / 10, screen.height * y / 10) } }
                    check(sample.count { android.graphics.Color.red(it) > 190 && android.graphics.Color.green(it) > 190 } > sample.size / 2) {
                        "The supplied order must be visibly rendered before starting capture"
                    }
                } finally { screen.recycle() }
                if (route == "cat") click("截屏记账，拖动调整位置") else clickCaptureTile()
                if (route != "cat") click(*consentButtons)
                if (amount == "35.10") {
                    waitFor(timeout = 40_000, message = "Original restaurant order") {
                        val card = notifications.activeNotifications.firstOrNull { it.notification.actions.orEmpty().any { action -> action.title in listOf("跟踪这笔订单", "核对扣款") } }
                        check(card == null) {
                            "Unexpected result: " + card!!.notification.extras.getCharSequence(Notification.EXTRA_TITLE) + " / " +
                                card.notification.extras.getCharSequence(Notification.EXTRA_TEXT) + "; existing deferred orders=" + baseline.deferredOrders.size
                        }
                        nodes().any { it.labeled("确认这笔记账") }
                    }
                    awaitExpenseForm(amount)
                    assertTrue(nodes().any { it.text?.contains("2026-11-28 18:40:53") == true }, "Original order time")
                    click("取消")
                } else {
                    fun notice() = notifications.activeNotifications.firstOrNull {
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "订单尚未扣款"
                    }?.notification
                    waitFor(message = "Deferred order notification for $route") { notice() != null }
                    val opened = assertNotNull(notice())
                    assertTrue(opened.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("25.86"))
                    assertNotNull(opened.actions.singleOrNull { it.title.toString() == "跟踪这笔订单" }).actionIntent.send()
                    waitFor(message = "Deferred order tracking form") { nodes().any { it.labeled("预计扣款金额（元）", "25.86") } }
                    click("取消")
                }
                val after = app.repository.snapshot()
                assertEquals(baseline.entries.size, after.entries.size)
                assertEquals(baseline.deferredOrders.size, after.deferredOrders.size)
                log("PASS gallery $route $amount reviewed and cancelled")
            }
        } finally {
            instrument.runOnMainSync {
                prefs.enabled = oldEnabled
                prefs.manuallyPaused = oldPaused
                prefs.autoBook = oldAutomatic
                prefs.style = savedStyle
            }
            for ((key, value) in listOf("enabled_accessibility_services" to serviceList, "accessibility_enabled" to accessibility)) {
                if (value.isEmpty() || value == "null") shell("settings delete secure $key")
                else shell("settings put secure $key $value")
            }
        }
    }

    @Test fun newScreenshotWatcherAndShareUseSameOfflineReview() = runBlocking {
        prepare()
        shell("pm grant ${context.packageName} android.permission.READ_MEDIA_IMAGES")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(message = "Main authorized") { app.session.authorized && app.controller.ui.value.dataset != null }
            scenario.onActivity { it.capturePlatform.setAutomaticCapture(true) }
            waitFor(message = "Watcher registration") { CaptureRuntime.settings.value.automaticRunning && CaptureRuntime.settings.value.message?.contains("仅监听") == true }
        }
        val before = app.repository.snapshot().entries.size
        val resultBaseline = context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.map { it.key }.toSet()
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Screenshot_DawnYew_UI_test_${System.currentTimeMillis()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png"); put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Screenshots/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })!!
        try {
            val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
            instrument.runOnMainSync { CaptureFixtureActivity.PaymentView(context, "23.45").apply { layout(0, 0, 720, 1280); draw(Canvas(bitmap)) } }
            resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            waitFor(timeout = 45_000, message = "New screenshot review notification") { manager.activeNotifications.any { it.notification.channelId == CaptureNotifications.RESULT_CHANNEL && it.key !in resultBaseline } }
            val result = manager.activeNotifications.first { it.notification.channelId == CaptureNotifications.RESULT_CHANNEL && it.key !in resultBaseline }
            result.notification.contentIntent.send()
            waitFor(message = "Watcher result opens offline editor") { app.controller.editor.value?.amount == "23.45" }
            assertEquals(before, app.repository.snapshot().entries.size)
            log("PASS new MediaStore screenshot -> watcher bounded OCR -> notification -> editable 23.45; zero automatic writes")
            val firstOperation = app.controller.editor.value!!.operationId
            instrument.runOnMainSync { app.controller.clearEditor() }
            context.startService(Intent(context, ScreenshotWatchService::class.java).setAction(ScreenshotWatchService.ACTION_STOP))
            waitFor(message = "Watcher stopped") { !CaptureRuntime.settings.value.automaticRunning }
            context.startActivity(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/png")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            waitFor(timeout = 45_000, message = "Shared image opens same review") { app.controller.editor.value?.amount == "23.45" }
            assertNotEquals(firstOperation, app.controller.editor.value!!.operationId)
            assertEquals(before, app.repository.snapshot().entries.size)
            log("PASS image sharing -> same offline review amount; watcher stopped and synthetic image cleanup only")
        } finally {
            context.stopService(Intent(context, ScreenshotWatchService::class.java)); resolver.delete(uri, null, null)
            instrument.runOnMainSync { app.controller.clearEditor() }
        }
    }
}
