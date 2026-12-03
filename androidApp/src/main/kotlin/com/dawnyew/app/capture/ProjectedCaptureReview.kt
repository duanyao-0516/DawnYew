package com.dawnyew.app.capture

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.dawnyew.app.DawnYewApplication
import java.lang.ref.WeakReference
import kotlinx.coroutines.*

/** Activity window for the same review when the system has not bound the accessibility service. */
internal class ProjectedCaptureReview(
    private val activity: ComponentActivity,
    private val finished: () -> Unit = {},
) {
    private val app get() = activity.application as DawnYewApplication
    private val workflow get() = app.projectedCapture
    private val overlay by lazy { FloatingCaptureOverlay(activity, FloatingCapturePreferences(activity), {}, {}, {}) }
    private var task: Job? = null
    private var deadline: Job? = null
    private var review: FloatingCaptureReview? = null
    private var held: String? = null

    private fun available() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
        app.session.authorized && FloatingCaptureRuntime.screenAvailable(activity) && !activity.isFinishing

    fun recognize(input: CapturePayload.Pixels) {
        if (!available()) { input.bitmap.recycle(); finished(); return }
        claim()
        // Start immediately so cancelling an Activity cannot strand a bitmap before its first suspension.
        run {
            val candidate = withTimeout(60_000) { workflow.recognize(input.bitmap, input.requestId, input.capturedAt) }
            if (candidate == null || !available() || workflow.tryAutoBook(candidate)) close()
            else present(candidate)
        }
    }

    fun present(candidate: FloatingCaptureReview): Boolean {
        if (!available() || candidate.expiresAt <= SystemClock.elapsedRealtime()) { close(); return false }
        claim()
        clearForm()
        review = candidate
        val open = if (app.session.lockEnabled) {
            val token = workflow.holdReviewForUnlock(candidate)
            held = token
            FloatingCaptureNotifications.resumeIntent(activity, token, projected = true)
        } else FloatingReviewNotification.open(activity, candidate)
        overlay.showConfirmation(candidate, cancel = { close() }) { edited, submission ->
            if (!available()) { close(); return@showConfirmation }
            clearForm()
            run { workflow.save(edited, submission); close() }
        }
        FloatingReviewNotification.show(activity, candidate, open, notificationId = FloatingReviewNotification.PROJECTED_ID)
        deadline = activity.lifecycleScope.launch {
            delay((candidate.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            close()
        }
        return true
    }

    private fun claim() {
        val previous = current?.get()
        if (previous !== this) {
            previous?.close()
            current = WeakReference(this)
        }
    }

    private fun run(action: suspend () -> Unit) {
        task = activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { action() }
            catch (again: FloatingCaptureRecheck) { present(again.review) }
            catch (_: FloatingDeferredReviewOffered) { close() }
            catch (_: FloatingCaptureCommittedForReview) { close() }
            catch (timeout: TimeoutCancellationException) { workflow.notifyFailure("识别超时，请重试。"); close() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { workflow.notifyFailure(failure.message ?: "本机识别未完成，请重试。"); close() }
        }
    }

    private fun clearForm(keepProtectedNotice: Boolean = false) {
        deadline?.cancel(); deadline = null
        if (!keepProtectedNotice || held == null) {
            held?.let(workflow::discardHeldReview)
            FloatingReviewNotification.clear(activity, FloatingReviewNotification.PROJECTED_ID)
        }
        held = null
        review = null
        overlay.dismissConfirmation()
    }

    /** On a protected account only the expiring, single-use unlock notification survives a pause. */
    fun close(keepProtectedNotice: Boolean = false) {
        if (current?.get() !== this) return
        current = null
        task?.cancel(); task = null
        clearForm(keepProtectedNotice)
        finished()
    }

    companion object {
        private var current: WeakReference<ProjectedCaptureReview>? = null
        fun handleReviewAction(id: String, confirm: Boolean): Boolean {
            val host = current?.get() ?: return false
            val review = host.review ?: return false
            if (!host.available() || host.app.session.lockEnabled || id != review.requestId ||
                SystemClock.elapsedRealtime() >= review.expiresAt || !host.overlay.confirmationRegistered) return false
            return !confirm || (review.quickConfirmAllowed && host.overlay.confirmUnchangedReview(review))
        }
    }
}
