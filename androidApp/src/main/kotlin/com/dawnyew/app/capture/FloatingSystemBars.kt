package com.dawnyew.app.capture

import android.graphics.Insets
import android.view.WindowInsets
import android.view.WindowManager

/** Reads bar visibility for the service's display. A small overlay's own insets describe only its window. */
internal class FloatingSystemBars(private val windows: WindowManager) {
    private var observedOrdinaryBars = false

    fun bothHidden(): Boolean {
        try {
            val insets = windows.currentWindowMetrics.windowInsets
            val status = WindowInsets.Type.statusBars()
            val navigation = WindowInsets.Type.navigationBars()
            if (insets.getInsetsIgnoringVisibility(status) == Insets.NONE ||
                insets.getInsetsIgnoringVisibility(navigation) == Insets.NONE) return false

            val statusVisible = insets.isVisible(status)
            val navigationVisible = insets.isVisible(navigation)
            if (statusVisible && navigationVisible) observedOrdinaryBars = true
            return observedOrdinaryBars && !statusVisible && !navigationVisible
        } catch (_: RuntimeException) {
            // A reconnecting display or an OEM that cannot supply these metrics keeps the ball usable.
            return false
        }
    }
}
