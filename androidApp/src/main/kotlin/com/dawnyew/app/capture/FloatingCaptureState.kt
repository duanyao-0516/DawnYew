package com.dawnyew.app.capture

import com.dawnyew.presentation.FloatingWindowState
import kotlin.math.roundToInt

internal fun floatingWindowState(screenReady: Boolean, busy: Boolean, reviewing: Boolean,
                                ballVisible: Boolean, panelVisible: Boolean): FloatingWindowState = when {
    !screenReady -> FloatingWindowState.LOCKED
    reviewing -> if (panelVisible) FloatingWindowState.REVIEW_VISIBLE else FloatingWindowState.WAITING_FOR_WINDOW
    busy -> FloatingWindowState.PROCESSING
    ballVisible -> FloatingWindowState.BALL_VISIBLE
    else -> FloatingWindowState.WAITING_FOR_WINDOW
}

/** Screenshots may arrive after cancellation, or twice; every stage belongs to one request. */
internal class FloatingCaptureRequestGate {
    private var sequence = 0L
    private var current: Long? = null
    private var screenshotClaimed = false

    @Synchronized fun begin(): Long? {
        if (current != null) return null
        return (++sequence).also { current = it; screenshotClaimed = false }
    }
    @Synchronized fun hasActiveRequest(): Boolean = current != null
    @Synchronized fun isCurrent(id: Long): Boolean = current == id
    // Delivery and cleanup run on the service main thread. An obsolete callback cannot finish a newer capture.
    fun deliverable(id: Long, validContext: Boolean, discard: (Long) -> Unit): Boolean {
        if (!isCurrent(id)) return false
        if (!validContext) discard(id)
        return validContext
    }
    @Synchronized fun claimScreenshot(id: Long): Boolean {
        if (current != id || screenshotClaimed) return false
        screenshotClaimed = true
        return true
    }
    @Synchronized fun finish(id: Long): Boolean {
        if (current != id) return false
        current = null
        return true
    }
    @Synchronized fun cancel() { current = null }
}

/** Main-thread callbacks for one transparent frame. Some API 35 builds omit presentation callbacks. */
internal class FloatingFramePresentation(
    private val schedule: (Runnable, Long) -> Unit,
    private val unschedule: (Runnable) -> Unit,
    private val ready: () -> Unit,
) {
    private var pending = true
    private var waitingAfterCommit = false
    private val afterGrace = Runnable { presented() }

    fun committed() {
        if (!pending || waitingAfterCommit) return
        waitingAfterCommit = true
        schedule(afterGrace, 120L)
    }

    fun presented() {
        if (!pending) return
        cancel()
        ready()
    }

    fun cancel() {
        pending = false
        if (waitingAfterCommit) unschedule(afterGrace)
        waitingAfterCommit = false
    }
}

/** Replacing a root that never drew must not permanently exhaust recovery, or spin on every tick. */
internal class FloatingWindowRetry {
    private var nextAttempt = 0L
    private var interval = 1_000L

    fun shouldReplace(now: Long): Boolean {
        if (now < nextAttempt) return false
        nextAttempt = now + interval
        interval = (interval * 2).coerceAtMost(8_000)
        return true
    }

    fun reset() { nextAttempt = 0; interval = 1_000 }
}

/** Window transitions may temporarily mark both bars hidden before the next app draws. */
internal class FloatingFullscreenHysteresis {
    private var hiddenSince: Long? = null

    fun hidden(bothHidden: Boolean, now: Long): Boolean {
        if (!bothHidden) { hiddenSince = null; return false }
        val since = hiddenSince ?: now.also { hiddenSince = it }
        return now - since >= 400
    }

    fun nextCheckIn(now: Long): Long {
        val since = hiddenSince ?: return 1_000
        val remaining = 400 - (now - since)
        return if (remaining > 0) remaining else 1_000
    }
}

internal data class FloatingBallPosition(val x: Int, val y: Int)

internal enum class BallTap { NONE, EXPAND, CAPTURE }
internal enum class BallRelease { NONE, TAP, DROP }

internal class FloatingBallInteraction {
    var expanded = false
        private set
    var dragging = false
        private set
    var tracking = false
        private set

    fun down() { tracking = true; dragging = false }

    fun startDrag(): Boolean {
        if (!tracking || dragging) return false
        dragging = true
        return true
    }

    fun up(): BallRelease {
        if (!tracking) return BallRelease.NONE
        tracking = false
        if (!dragging) return BallRelease.TAP
        reset()
        return BallRelease.DROP
    }

    fun click(expandFirst: Boolean): BallTap {
        if (tracking) return BallTap.NONE
        if (!expanded && expandFirst) { expanded = true; return BallTap.EXPAND }
        reset()
        return BallTap.CAPTURE
    }

    fun collapseIfIdle(): Boolean {
        if (!expanded || tracking) return false
        reset()
        return true
    }

    fun reset() { tracking = false; dragging = false; expanded = false }
}

internal object FloatingBallGeometry {
    fun dockedWidth(size: Int, diameter: Int = size, visibleFraction: Float = .5f) =
        ((size - diameter) / 2f + diameter * visibleFraction).roundToInt().coerceIn(1, size)

    /** Keep at least half of the 48 dp handle touchable, independent of the artwork's crop. */
    data class Dock(val contentWidth: Int, val inputWidth: Int) {
        fun contentOffset(size: Int, onRight: Boolean) = if (onRight) inputWidth - contentWidth else contentWidth - size
    }
    fun dock(size: Int, diameter: Int, visibleFraction: Float): Dock {
        val contentWidth = dockedWidth(size, diameter, visibleFraction)
        return Dock(contentWidth, maxOf((size + 1) / 2, contentWidth))
    }

    fun position(width: Int, height: Int, size: Int, top: Int, bottom: Int, right: Boolean, fraction: Float,
                 docked: Int = dockedWidth(size)): FloatingBallPosition {
        val safeTop = top.coerceIn(0, (height - size).coerceAtLeast(0))
        val travel = (height - safeTop - bottom - size).coerceAtLeast(0)
        val normalized = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else .5f
        return FloatingBallPosition(if (right) (width - docked).coerceAtLeast(0) else 0,
            safeTop + (travel * normalized).toInt())
    }

    /** A pointer remains over the same part of the circle when its clipped half is revealed. */
    fun dragPosition(start: FloatingBallPosition, fromRight: Boolean, dx: Int, dy: Int, size: Int,
                     left: Int, top: Int, right: Int, bottom: Int, startedDocked: Boolean = true,
                     docked: Int = dockedWidth(size)): FloatingBallPosition {
        val fullX = if (startedDocked && !fromRight) start.x - (size - docked) else start.x
        return FloatingBallPosition(
            (fullX + dx).coerceIn(left, (right - size).coerceAtLeast(left)),
            (start.y + dy).coerceIn(top, (bottom - size).coerceAtLeast(top)),
        )
    }
    fun verticalFraction(y: Int, height: Int, size: Int, top: Int, bottom: Int): Float {
        val travel = (height - top - bottom - size).coerceAtLeast(0)
        return if (travel == 0) .5f else ((y - top).toFloat() / travel).coerceIn(0f, 1f)
    }
}
