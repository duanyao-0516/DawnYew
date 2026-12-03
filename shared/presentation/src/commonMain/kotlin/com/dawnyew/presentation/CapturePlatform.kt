package com.dawnyew.presentation

import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

enum class FloatingNotificationKind { SERVICE, REVIEW, AUTOMATIC_RESULTS }
enum class FloatingWindowState { OFF, PERMISSION_REQUIRED, WAITING_FOR_SERVICE, LOCKED, PAUSED, FULLSCREEN_HIDDEN, WAITING_FOR_WINDOW, BALL_VISIBLE, PROCESSING, REVIEW_VISIBLE }

data class FloatingBallStyle(
    val radiusDp: Float = 12f,
    val opacity: Float = .30f,
    val onRight: Boolean = true,
    val verticalFraction: Float = .469f,
    val expandBeforeCapture: Boolean = true,
    val hideWhenFullscreen: Boolean = true,
    val visibleFraction: Float = .5f,
) {
    val touchSizeDp: Int get() = 48

    fun bounded() = copy(
        radiusDp = if (radiusDp.isFinite()) (radiusDp.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP) * 2).roundToInt() / 2f else 12f,
        opacity = if (opacity.isFinite()) (opacity.coerceIn(0f, 1f) * 100).roundToInt() / 100f else .30f,
        verticalFraction = if (verticalFraction.isFinite()) (verticalFraction.coerceIn(0f, 1f) * 1000).roundToInt() / 1000f else .469f,
        visibleFraction = if (visibleFraction.isFinite()) (visibleFraction.coerceIn(MIN_VISIBLE_FRACTION, 1f) * 100).roundToInt() / 100f else .5f,
    )

    companion object {
        const val MIN_RADIUS_DP = 4f
        const val MAX_RADIUS_DP = 24f
        const val MIN_VISIBLE_FRACTION = .25f
    }
}

data class CaptureSettingsUi(
    val automaticRunning: Boolean = false,
    val automaticPaused: Boolean = false,
    val mediaPermission: Boolean = false,
    val notificationPermission: Boolean = false,
    val screenTileAdded: Boolean = false,
    val automaticTileAdded: Boolean = false,
    val message: String? = null,
    val floatingEnabled: Boolean = false,
    val floatingConnected: Boolean = false,
    val floatingAlertStatus: String = "去设置",
    val floatingAutoBook: Boolean = false,
    val floatingAutoResultStatus: String = "去设置",
    val floatingStatusNotificationAllowed: Boolean = false,
    val floatingStatusNotificationPosted: Boolean = false,
    val floatingStatusNotificationHidden: Boolean = false,
    val floatingMessage: String? = null,
    val floatingWindowState: FloatingWindowState = FloatingWindowState.OFF,
    val floatingBallStyle: FloatingBallStyle = FloatingBallStyle(),
    val deferredReminderAllowed: Boolean = false,
    val floatingProtectionEnabled: Boolean = false,
    val floatingProtectionRunning: Boolean = false,
    val floatingProtectionNeedsResume: Boolean = false,
)

/** Platform capabilities only. User confirmation stays in the active capture session. */
interface CapturePlatform {
    val state: StateFlow<CaptureSettingsUi>
    fun setAutomaticCapture(enabled: Boolean)
    fun requestTile(automatic: Boolean)
    fun openAppSettings()
    fun setFloatingCapture(enabled: Boolean)
    fun setFloatingPaused(paused: Boolean)
    fun setFloatingProtection(enabled: Boolean)
    fun restoreFloatingStatusNotification()
    fun setFloatingAutoBook(enabled: Boolean)
    fun updateFloatingBallStyle(change: (FloatingBallStyle) -> FloatingBallStyle)
    fun openFloatingNotificationSettings(kind: FloatingNotificationKind)
    fun checkFloatingConnection() = requestFloatingPermissions()
    fun requestFloatingPermissions()
    fun requestDeferredReminderPermission()
}
