package com.dawnyew.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.app.capture.FloatingCapturePreferences
import com.dawnyew.presentation.FloatingBallStyle
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FloatingBallSettingsDeviceTest {
    @Test fun legacyDragValuesYieldToTheNewDefaultOnlyUntilFirstAdjustment() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val file = "floating-style-test-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = app.getSharedPreferences(file, mode)
        }
        try {
            val prefs = FloatingCapturePreferences(isolated)
            prefs.storage.edit().putBoolean("on_right", false).putFloat("vertical_fraction", .15f).apply()
            val initial = prefs.style
            assertEquals(FloatingBallStyle(), initial)
            assertEquals(12f, initial.radiusDp)
            assertEquals(.30f, initial.opacity)
            assertEquals(.469f, initial.verticalFraction)
            assertTrue(initial.onRight && initial.expandBeforeCapture && initial.hideWhenFullscreen)
            assertEquals(.5f, initial.visibleFraction)
            assertEquals(48, initial.touchSizeDp)
            val edited = initial.copy(radiusDp = 19.5f, opacity = .65f, onRight = false, verticalFraction = .72f,
                expandBeforeCapture = false, hideWhenFullscreen = false, visibleFraction = .8f)
            prefs.style = edited
            val reopened = FloatingCapturePreferences(isolated)
            assertEquals(edited, reopened.style)
            reopened.setPosition(true, .2f)
            assertEquals(edited.copy(onRight = true, verticalFraction = .2f), prefs.style)
            reopened.style = edited.copy(radiusDp = -1f, opacity = Float.NaN, verticalFraction = 4f)
            assertEquals(FloatingBallStyle.MIN_RADIUS_DP, prefs.style.radiusDp)
            assertEquals(initial.opacity, prefs.style.opacity)
            assertEquals(1f, prefs.style.verticalFraction)
            assertFalse(prefs.style.expandBeforeCapture)
            reopened.style = edited.copy(radiusDp = 4.49f, opacity = 0f, verticalFraction = .46895f)
            assertEquals(4.5f, prefs.style.radiusDp)
            assertEquals(0f, prefs.style.opacity)
            assertEquals(.469f, prefs.style.verticalFraction)
        } finally { app.deleteSharedPreferences(file) }
    }

    @Test fun settingsPreviewChangesTheActualSavedStyle() {
        val ui = PersonalityDeviceDriver("floating-style-validation")
        val prefs = FloatingCapturePreferences(ui.app)
        val old = prefs.style
        val wasEnabled = prefs.enabled
        try {
            ui.instrumentation.runOnMainSync { prefs.enabled = false; prefs.style = FloatingBallStyle() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ui.await { ui.app.session.authorized && ui.app.repository.state.value != null }
                scenario.onActivity { ui.app.controller.finance.open("自动") }
                val previewLabel = "悬浮球位置预览，右侧，距顶部46.9%"
                // Bring the lower edge of the preview on screen. The accessibility bounds can
                // still be top-clipped by the scroll container, so drag toward the visible bottom.
                ui.reveal("停靠方向")
                ui.reveal(previewLabel)
                ui.capture(scenario, "default")
                val preview = ui.nodes().first { it.contentDescription?.toString() == previewLabel }
                val bounds = Rect().also(preview::getBoundsInScreen)
                val endX = bounds.left + bounds.width() / 4
                val endY = bounds.bottom - bounds.height() / 10
                ui.instrumentation.uiAutomation.executeShellCommand("input swipe ${bounds.centerX()} ${bounds.centerY()} $endX $endY 350")
                    .use { fd -> java.io.FileInputStream(fd.fileDescriptor).readBytes() }
                ui.await { !prefs.style.onRight && prefs.style.verticalFraction > .5f }
                fun setSlider(label: String, value: Float) {
                    // Forward-search starts above the controls, even after a previous drag
                    // scrolled the radius or opacity slider beyond the top clipping edge.
                    val back = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id
                    ui.awaitUi {
                        val scroll = ui.nodes().firstOrNull { it.isScrollable && it.actionList.any { a -> a.id == back } }
                        scroll == null || !scroll.performAction(back)
                    }
                    ui.reveal(label)
                    val named = ui.nodes().first { it.contentDescription?.toString() == label }
                    val slider = generateSequence(named) { it.parent }.first {
                        it.rangeInfo != null && it.actionList.any { action -> action.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id }
                    }
                    assertTrue(slider.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }))
                }
                setSlider("半径", 18.5f)
                ui.await { prefs.style.radiusDp == 18.5f }
                setSlider("停靠高度", .469f)
                ui.await { prefs.style.verticalFraction == .469f }
                ui.capture(scenario, "adjusted")
                setSlider("贴边不透明度", 0f)
                ui.await { prefs.style.opacity == 0f }
                setSlider("贴边不透明度", .31f)
                ui.await { prefs.style.opacity == .31f }
                setSlider("贴边展示比例", .75f)
                ui.await { FloatingCapturePreferences(ui.app).style.visibleFraction == .75f }
                ui.click("右侧")
                ui.await { prefs.style.onRight }
                ui.click("点两次截屏")
                ui.await { !prefs.style.expandBeforeCapture }
                ui.click("沉浸式全屏时隐藏")
                ui.await { !prefs.style.hideWhenFullscreen }
                scenario.onActivity { assertEquals(prefs.style, it.capturePlatform.state.value.floatingBallStyle) }
            }
        } finally {
            ui.instrumentation.runOnMainSync { prefs.style = old; prefs.enabled = wasEnabled }
        }
    }
}
