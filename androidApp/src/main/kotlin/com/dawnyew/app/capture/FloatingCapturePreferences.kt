package com.dawnyew.app.capture

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID
import com.dawnyew.presentation.FloatingBallStyle

/** Local controls and aggregate diagnostics. Screenshots and authorization tokens stay in memory. */
internal class FloatingCapturePreferences(context: Context) {
    val storage: SharedPreferences = context.getSharedPreferences("floating_capture", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = storage.getBoolean("enabled", false)
        set(value) {
            synchronized(noticeLock) {
                if (value == enabled) return
                val edit = storage.edit().putBoolean("enabled", value).remove(NOTICE_HIDDEN)
                if (value) edit.putString(NOTICE_TOKEN, UUID.randomUUID().toString())
                else edit.remove(NOTICE_TOKEN).remove(PAUSED_KEY).remove(PROTECTION_SINCE).remove(PROTECTION_HELD)
                edit.apply()
            }
        }
    var manuallyPaused: Boolean
        get() = storage.getBoolean(PAUSED_KEY, false)
        set(value) { storage.edit().putBoolean(PAUSED_KEY, value).apply() }
    val statusNoticeHidden: Boolean get() = storage.getBoolean(NOTICE_HIDDEN, false)
    val protectionSince: Long get() = storage.getLong(PROTECTION_SINCE, 0)
    var backgroundProtection: Boolean
        get() = protectionSince > 0
        set(value) {
            val edit = storage.edit()
            if (value) edit.putLong(PROTECTION_SINCE, System.currentTimeMillis()) else edit.remove(PROTECTION_SINCE)
            edit.remove(PROTECTION_HELD).apply()
        }
    val protectionNeedsResume: Boolean get() = backgroundProtection && storage.getBoolean(PROTECTION_HELD, false)
    fun holdProtection() { if (!protectionNeedsResume) storage.edit().putBoolean(PROTECTION_HELD, true).apply() }

    /** Existing opt-ins gain a generation on their first sync after updating. */
    fun statusNoticeToken(): String? = synchronized(noticeLock) {
        if (!enabled) return null
        storage.getString(NOTICE_TOKEN, null) ?: UUID.randomUUID().toString().also {
            storage.edit().putString(NOTICE_TOKEN, it).apply()
        }
    }

    fun dismissStatusNotice(token: String?): Boolean = synchronized(noticeLock) {
        if (token == null || !enabled || storage.getString(NOTICE_TOKEN, null) != token) return false
        // Finish persisting the swipe before the broadcast receiver returns.
        storage.edit().putBoolean(NOTICE_HIDDEN, true).remove(PROTECTION_SINCE).remove(PROTECTION_HELD).commit()
    }

    fun restoreStatusNotice(): Boolean = synchronized(noticeLock) {
        if (!enabled) return false
        storage.edit().remove(NOTICE_HIDDEN).putString(NOTICE_TOKEN, UUID.randomUUID().toString()).commit()
    }

    // A new opt-in. A legacy 'confirm_before_save=false' never enables unattended writes.
    var autoBook: Boolean
        get() = storage.getBoolean("high_confidence_auto_book", false)
        set(value) { storage.edit().putBoolean("high_confidence_auto_book", value).apply() }
    var style: FloatingBallStyle
        get() = FloatingBallStyle(
            radiusDp = storage.getFloat(RADIUS, storage.getInt("ball_radius_dp", defaults.radiusDp.toInt()).toFloat()),
            opacity = storage.getFloat(OPACITY, defaults.opacity),
            onRight = storage.getBoolean(SIDE, defaults.onRight), verticalFraction = storage.getFloat(HEIGHT, defaults.verticalFraction),
            expandBeforeCapture = storage.getBoolean(EXPAND, defaults.expandBeforeCapture),
            hideWhenFullscreen = storage.getBoolean(HIDE_FULLSCREEN, defaults.hideWhenFullscreen),
            visibleFraction = storage.getFloat(VISIBLE_FRACTION, defaults.visibleFraction),
        ).bounded()
        set(value) {
            val next = value.bounded()
            storage.edit().putFloat(RADIUS, next.radiusDp).putFloat(OPACITY, next.opacity)
                .putFloat(VISIBLE_FRACTION, next.visibleFraction)
                .putBoolean(SIDE, next.onRight).putFloat(HEIGHT, next.verticalFraction)
                .putBoolean(EXPAND, next.expandBeforeCapture).putBoolean(HIDE_FULLSCREEN, next.hideWhenFullscreen).apply()
        }

    var onRight: Boolean
        get() = style.onRight
        set(value) { setPosition(value, verticalFraction) }
    var verticalFraction: Float
        get() = style.verticalFraction
        set(value) { setPosition(onRight, value) }

    fun setPosition(onRight: Boolean, verticalFraction: Float) {
        val next = FloatingBallStyle(onRight = onRight, verticalFraction = verticalFraction).bounded()
        storage.edit().putBoolean(SIDE, next.onRight).putFloat(HEIGHT, next.verticalFraction).apply()
    }

    val missingBillCount: Long get() = storage.getLong("missing_bill_count", 0)
    val lastMissingBillAtMillis: Long get() = storage.getLong("last_missing_bill_at", 0)

    fun recordMissingBill() {
        // The workflow records one completed recognition attempt on the main thread.
        storage.edit().putLong("missing_bill_count", missingBillCount + 1)
            .putLong("last_missing_bill_at", System.currentTimeMillis()).apply()
    }

    companion object {
        private val noticeLock = Any()
        private const val NOTICE_TOKEN = "status_notice_generation"
        private const val NOTICE_HIDDEN = "status_notice_hidden"
        const val PAUSED_KEY = "floating_manually_paused"
        internal const val PROTECTION_SINCE = "floating_protection_since"
        private const val PROTECTION_HELD = "floating_protection_waiting_for_user"
        private val defaults = FloatingBallStyle()
        private const val RADIUS = "ball_visual_radius_dp"
        private const val OPACITY = "ball_docked_opacity"
        private const val VISIBLE_FRACTION = "ball_docked_visible_fraction"
        // The old on_right / vertical_fraction were captured against a different sized window.
        // New position keys adopt the requested starting position once and retain subsequent moves.
        private const val SIDE = "ball_dock_right"
        private const val HEIGHT = "ball_dock_height"
        private const val EXPAND = "ball_expand_before_capture"
        private const val HIDE_FULLSCREEN = "ball_hide_fullscreen"
        private val styleKeys = setOf(RADIUS, OPACITY, VISIBLE_FRACTION, SIDE, HEIGHT, EXPAND, HIDE_FULLSCREEN)
        fun isStyleKey(key: String?): Boolean = key == null || key in styleKeys
    }
}
