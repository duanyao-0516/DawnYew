package com.dawnyew.app

import com.dawnyew.presentation.FloatingNotificationKind
import com.dawnyew.presentation.FloatingBallStyle
import com.dawnyew.presentation.CapturePlatform
import com.dawnyew.presentation.CaptureSettingsUi
import kotlinx.coroutines.flow.MutableStateFlow

/** Rendering fixture: system capture permission flows have their own device tests. */
internal object PreviewCapturePlatform : CapturePlatform {
    override val state = MutableStateFlow(CaptureSettingsUi())
    override fun setAutomaticCapture(enabled: Boolean): Unit = error("Not part of rendering fixture")
    override fun requestTile(automatic: Boolean): Unit = error("Not part of rendering fixture")
    override fun openAppSettings(): Unit = error("Not part of rendering fixture")
    override fun setFloatingCapture(enabled: Boolean): Unit = error("Not part of rendering fixture")
    override fun setFloatingPaused(paused: Boolean): Unit = error("Not part of rendering fixture")
    override fun setFloatingProtection(enabled: Boolean): Unit = error("Not part of rendering fixture")
    override fun restoreFloatingStatusNotification(): Unit = error("Not part of rendering fixture")
    override fun setFloatingAutoBook(enabled: Boolean): Unit = error("Not part of rendering fixture")
    override fun updateFloatingBallStyle(change: (FloatingBallStyle) -> FloatingBallStyle): Unit = error("Not part of rendering fixture")
    override fun openFloatingNotificationSettings(kind: FloatingNotificationKind): Unit = error("Not part of rendering fixture")
    override fun requestFloatingPermissions(): Unit = error("Not part of rendering fixture")
    override fun requestDeferredReminderPermission(): Unit = error("Not part of rendering fixture")
}
