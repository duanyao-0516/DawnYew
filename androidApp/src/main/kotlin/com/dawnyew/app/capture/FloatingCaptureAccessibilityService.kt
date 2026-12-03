package com.dawnyew.app.capture

import com.dawnyew.platform.ocr.CaptureTiming
import android.accessibilityservice.AccessibilityService
import android.hardware.display.DisplayManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.view.Choreographer
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.presentation.FloatingWindowState
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** The system binds this service. It never reads accessibility nodes or triggers captures from events. */
class FloatingCaptureAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = FloatingCaptureRequestGate()
    private val immersive = FloatingFullscreenHysteresis()
    private var warmupEligible = false
    private var warmup: Job? = null
    private var warmed = false
    private val app get() = application as DawnYewApplication
    private lateinit var preferences: FloatingCapturePreferences
    private lateinit var overlay: FloatingCaptureOverlay
    private val systemBars by lazy { FloatingSystemBars(getSystemService(WindowManager::class.java)) }
    @Volatile private var attached = false
    private var observedEnabled = false
    private var task: Job? = null
    private var activeReview: FloatingCaptureReview? = null
    private var clearingProjectionBall = false
    private var reviewResumeToken: String? = null
    private var reviewDeadline: Runnable? = null
    private var islandUpdate: Job? = null
    private var screenshotTimeout: Runnable? = null
    private var frameCallback: Choreographer.FrameCallback? = null
    // Unlock broadcasts, keyguard release and display readiness can arrive in any order.
    private var wakeRecoveryUntil = 0L
    private var settleAfterScreenOff = 0L
    private val reconcile = Runnable { if (attached && current === this) reconcileWindow() }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) scheduleReconcile() }
        override fun onDisplayRemoved(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) scheduleReconcile() }
        override fun onDisplayChanged(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) scheduleReconcile() }
    }

    private fun scheduleReconcile(delay: Long = 0) {
        handler.removeCallbacks(reconcile)
        if (attached && current === this && preferences.enabled) handler.postDelayed(reconcile, delay)
    }

    private val preferencesChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val enabled = preferences.enabled
        // Drag coordinates share these preferences but must never reconstruct the overlay mid-gesture.
        if (observedEnabled != enabled) {
            observedEnabled = enabled
            if (!attached || current !== this) return@OnSharedPreferenceChangeListener
            cancelPending()
            FloatingCaptureRuntime.message.value = null
            updateAvailability()
        } else if (attached && current === this) {
            when {
                key == FloatingCapturePreferences.PAUSED_KEY -> {
                    if (preferences.manuallyPaused) cancelPending()
                    FloatingCaptureRuntime.message.value = null
                    updateAvailability()
                }
                FloatingCapturePreferences.isStyleKey(key) -> {
                    overlay.styleChanged()
                    reconcileWindow()
                }
            }
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!attached || current !== this@FloatingCaptureAccessibilityService || !preferences.enabled) return
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                // Some ROMs deliver the broadcast before display and keyguard state have settled.
                settleAfterScreenOff = SystemClock.elapsedRealtime() + 750
                cancelPending()
                FloatingCaptureRuntime.message.value = null
            } else {
                settleAfterScreenOff = 0
                wakeRecoveryUntil = SystemClock.elapsedRealtime() + 12_000
            }
            reconcileWindow()
            FloatingCaptureRuntime.refresh(this@FloatingCaptureAccessibilityService)
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = FloatingCapturePreferences(this)
        observedEnabled = preferences.enabled
        overlay = FloatingCaptureOverlay(this, preferences, ::capture, ::prepareRecognizer) { scheduleReconcile() }
        preferences.storage.registerOnSharedPreferenceChangeListener(preferencesChanged)
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, handler)
        scope.launch {
            var datasetEpoch = app.repository.epoch
            app.repository.state.collect {
                if (datasetEpoch != app.repository.epoch) {
                    datasetEpoch = app.repository.epoch
                    if (attached && current === this@FloatingCaptureAccessibilityService) { cancelPending(); updateAvailability() }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (attached && current === this) { updateAvailability(); return }
        current?.takeIf { it !== this }?.detach()
        FloatingReviewNotification.clear(this)
        attached = true; current = this
        FloatingCaptureRuntime.connected.value = true
        FloatingCaptureRuntime.message.value = null
        updateAvailability()
    }

    /** Polling and preference notifications may observe the same state many times. */
    private fun updateWarmupEligibility(eligible: Boolean) {
        if (warmupEligible == eligible) return
        warmupEligible = eligible
        if (eligible) prepareRecognizer() else warmup?.cancel()
    }

    private fun prepareRecognizer() {
        if (warmed || warmup?.isActive == true || !available() || !app.session.authorized) return
        warmup = scope.launch {
            try {
                warmed = app.floatingCapture.prepareRecognizer()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A later explicit interaction can retry. A failed warm-up never starts a screenshot.
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() { if (attached && current === this) { cancelPending(); updateAvailability() } }

    private fun screenAvailable() = SystemClock.elapsedRealtime() >= settleAfterScreenOff && FloatingCaptureRuntime.screenAvailable(this)
    private fun available() = attached && current === this && preferences.enabled && !preferences.manuallyPaused && screenAvailable()

    private fun reconcileWindow() {
        if (!attached || current !== this) return
        val running = preferences.enabled && !preferences.manuallyPaused
        val ready = running && screenAvailable()
        updateWarmupEligibility(ready && app.session.authorized)
        if (!running) {
            handler.removeCallbacks(reconcile)
            overlay.hideAll()
            FloatingCaptureRuntime.report(if (preferences.enabled) FloatingWindowState.PAUSED else FloatingWindowState.OFF)
            return
        }
        // A projection may already own this frame when the system binds a previously disconnected
        // accessibility service. Keep its first ball off the display until the clean pixels arrive.
        if (ready && ScreenCaptureSession.acquiring && !requests.hasActiveRequest()) {
            if (!clearingProjectionBall) overlay.hideBall()
            scheduleReconcile(250)
            return
        }
        val watchBars = ready && !requests.hasActiveRequest() && preferences.style.hideWhenFullscreen
        val now = SystemClock.uptimeMillis()
        val fullscreen = immersive.hidden(watchBars && systemBars.bothHidden(), now)
        if (!ready) {
            if (requests.hasActiveRequest() || reviewResumeToken != null) cancelPending() else overlay.hideAll()
        } else if (fullscreen) {
            overlay.hideBall()
        } else {
            // An externally detached confirmation can no longer submit or keep a notification action alive.
            if (activeReview != null && !overlay.confirmationRegistered) {
                cancelPending()
                FloatingCaptureRuntime.message.value = "确认窗口已关闭，请重新截屏。"
                FloatingCaptureRuntime.refresh(this)
            }
            if (!requests.hasActiveRequest()) try { overlay.showBall() } catch (_: RuntimeException) {
                // A display/window token may be temporarily unavailable while the service reconnects.
            }
        }
        val state = if (fullscreen) FloatingWindowState.FULLSCREEN_HIDDEN else
            floatingWindowState(ready, requests.hasActiveRequest(), activeReview != null, overlay.ballVisible, overlay.confirmationVisible)
        FloatingCaptureRuntime.report(state)
        // Handler uses uptime and never wakes a sleeping phone. No notification/channel work here.
        scheduleReconcile(when {
            (state == FloatingWindowState.LOCKED || state == FloatingWindowState.WAITING_FOR_WINDOW) &&
                SystemClock.elapsedRealtime() < wakeRecoveryUntil -> 250
            watchBars -> immersive.nextCheckIn(now)
            state == FloatingWindowState.WAITING_FOR_WINDOW -> 1_000
            state == FloatingWindowState.LOCKED && getSystemService(PowerManager::class.java).isInteractive -> 1_000
            else -> 30_000
        })
    }

    private fun updateAvailability() {
        if (!attached || current !== this) return
        reconcileWindow()
        FloatingServiceNotification.sync(this, preferences.enabled)
        FloatingCaptureRuntime.refresh(this)
    }

    private fun capture() {
        CaptureTiming.mark("DY.capture")
        if (!available() || immersive.hidden(preferences.style.hideWhenFullscreen && systemBars.bothHidden(), SystemClock.uptimeMillis())) { updateAvailability(); return }
        if (!FloatingCaptureNotifications.canNotify(this)) {
            failMessage("通知未开启，请先回到 DawnYew 的截屏记账设置开启通知，以便查看、修改或撤销记账结果。")
            return
        }
        val id = requests.begin() ?: return
        if (reviewResumeToken != null && activeReview == null) clearReview()
        val datasetEpoch = app.repository.epoch
        val requestId = UUID.randomUUID().toString()
        val capturedAt = app.environment.localNow()
        FloatingCaptureRuntime.reportMessage("正在识别当前页面…")
        screenshotTimeout = Runnable {
            if (requests.isCurrent(id)) { failMessage("截屏超时，请回到目标页面再点一次悬浮球。"); cancelPending(); updateAvailability() }
        }.also { handler.postDelayed(it, 10_000) }
        CaptureTiming.mark("DY.hideBegin")
        overlay.clearBallForCapture { submitted ->
            if (!requests.isCurrent(id)) return@clearBallForCapture
            CaptureTiming.mark("DY.hideEnd")
            if (!submitted || !available()) { finish(id); return@clearBallForCapture }
            requestAfterPresentation(id, datasetEpoch, requestId, capturedAt)
        }
        reconcileWindow()
    }

    private fun requestAfterPresentation(id: Long, datasetEpoch: Long, requestId: String, capturedAt: String) {
        // A committed buffer is queued, not necessarily displayed. Leave a presentation between frames.
        val firstFrame = Choreographer.FrameCallback {
            CaptureTiming.mark("DY.firstFrame")
            if (requests.isCurrent(id) && available()) {
                val secondFrame = Choreographer.FrameCallback {
                    CaptureTiming.mark("DY.secondFrame")
                    frameCallback = null
                    if (requests.isCurrent(id) && available()) requestScreenshot(id, datasetEpoch, requestId, capturedAt)
                    else finish(id)
                }
                frameCallback = secondFrame; Choreographer.getInstance().postFrameCallback(secondFrame)
            } else { frameCallback = null; finish(id) }
        }
        frameCallback = firstFrame; Choreographer.getInstance().postFrameCallback(firstFrame)
    }

    private fun requestScreenshot(id: Long, datasetEpoch: Long, requestId: String, capturedAt: String) {
        try {
            CaptureTiming.mark("DY.requestScreenshot")
            takeScreenshot(Display.DEFAULT_DISPLAY, pixels, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    CaptureTiming.mark("DY.screenshotCallback")
                    var bitmap: Bitmap? = null
                    try {
                        screenshot.hardwareBuffer.use { buffer ->
                            if (!requests.claimScreenshot(id)) return
                            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?: throw IllegalStateException("无法读取截屏像素")
                            try {
                                CaptureTiming.mark("DY.copyBegin")
                                val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
                                    ?: throw IllegalStateException("无法复制截屏像素")
                                CaptureTiming.mark("DY.copyEnd")
                                bitmap = CaptureScreenPixels.forRecognition(software)
                            } finally { hardware.recycle() }
                        }
                        CaptureTiming.mark("DY.pixelsReady")
                        val owned = bitmap ?: throw IllegalStateException("截屏为空")
                        if (!handler.post { receivePixels(id, datasetEpoch, requestId, capturedAt, owned) }) owned.recycle()
                        bitmap = null
                    } catch (failure: Throwable) {
                        bitmap?.recycle()
                        handler.post {
                            if (requests.isCurrent(id)) {
                                failMessage("无法读取截屏，请确认目标页面允许截图。"); finish(id)
                            }
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    handler.post {
                        if (requests.claimScreenshot(id)) { failMessage(screenshotError(errorCode)); finish(id) }
                    }
                }
            })
        } catch (_: RuntimeException) {
            failMessage("截屏服务暂不可用，请在系统无障碍设置中重新启用。"); finish(id)
        }
    }

    private fun receivePixels(id: Long, datasetEpoch: Long, requestId: String, capturedAt: String, bitmap: Bitmap) {
        CaptureTiming.mark("DY.mainPixels")
        if (!requests.isCurrent(id) || !available() || app.repository.epoch != datasetEpoch) {
            bitmap.recycle(); finish(id); return
        }
        screenshotTimeout?.let(handler::removeCallbacks); screenshotTimeout = null
        // UNDISPATCHED enters recognize before another main-thread cancellation can strand ownership.
        task = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                CaptureTiming.mark("DY.recognitionBegin")
                val review = withTimeout(60_000) { app.floatingCapture.recognize(bitmap, requestId, capturedAt) }
                CaptureTiming.mark("DY.reviewReady")
                if (!requests.deliverable(id, available() && app.repository.epoch == datasetEpoch, ::finish)) return@launch
                if (review == null) {
                    finish(id); return@launch
                }
                if (app.floatingCapture.tryAutoBook(review)) {
                    FloatingCaptureRuntime.message.value = "已自动记账，可通过通知查看、修改或撤销。"
                    finish(id)
                } else showReview(id, review)
            } catch (_: FloatingDeferredReviewOffered) {
                finish(id)
            } catch (_: FloatingCaptureCommittedForReview) {
                FloatingCaptureRuntime.message.value = "请打开结果通知核对账单。"
                finish(id)
            } catch (recheck: FloatingCaptureRecheck) {
                showReview(id, recheck.review)
            } catch (cancelled: CancellationException) {
                if (requests.isCurrent(id) && available()) failMessage("识别已取消或超时，请重试。")
                finish(id)
            } catch (failure: Exception) {
                if (requests.isCurrent(id)) failMessage(failure.message ?: "本机识别未完成，请重试。")
                finish(id)
            }
        }
        // Recognition has taken ownership of the pixels and can run while WindowManager adds the hint.
        // The unlock and synchronous failure paths may already have finished this request.
        if (task?.isActive == true && requests.isCurrent(id) && activeReview == null && app.session.authorized) {
            CaptureTiming.mark("DY.processingBegin")
            try { overlay.showProcessing() } catch (_: RuntimeException) { }
            CaptureTiming.mark("DY.processingEnd")
        }
    }

    private fun showReview(id: Long, review: FloatingCaptureReview) {
        if (!requests.isCurrent(id) || !available()) { finish(id); return }
        if (!app.session.authorized) {
            try {
                app.floatingCapture.requestUnlockForReview(review)
                FloatingCaptureRuntime.message.value = "请从通知解锁，再次核对账单。"
            } catch (failure: Exception) { failMessage(failure.message ?: "请解锁后重新截屏。") }
            finish(id)
            return
        }
        if (review.expiresAt <= SystemClock.elapsedRealtime()) { failMessage("截图核对已过期，请重新截屏。"); finish(id); return }
        try {
            activeReview = review
            // The shade action returns through the main looper, after this same call installs the form.
            val open = if (app.session.lockEnabled) {
                val token = app.floatingCapture.holdReviewForUnlock(review)
                reviewResumeToken = token
                FloatingCaptureNotifications.resumeIntent(this, token)
            } else FloatingReviewNotification.open(this, review)
            CaptureTiming.mark("DY.noticeBegin")
            FloatingReviewNotification.show(this, review, open)
            CaptureTiming.mark("DY.noticeEnd")
            overlay.showConfirmation(review, cancel = {
                FloatingCaptureRuntime.message.value = "已取消此次记账。"
                finish(id)
            }, save = { edited, submission ->
                if (requests.isCurrent(id) && available()) {
                    clearReview()
                    overlay.dismissConfirmation()
                    task = scope.launch { save(id, edited, submission) }
                } else finish(id)
            })
            CaptureTiming.mark("DY.formRegistered")
            reviewDeadline = Runnable {
                if (requests.isCurrent(id)) {
                    FloatingCaptureRuntime.message.value = "核对已过期，请重新截屏。"
                    finish(id)
                }
            }.also { handler.postDelayed(it, (review.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)) }
            FloatingCaptureRuntime.reportMessage("请核对全局确认面板中的账单。")
            islandUpdate = scope.launch {
                val extras = XiaomiCaptureIsland.pendingReviewExtras(this@FloatingCaptureAccessibilityService, open)
                if (extras != null && requests.isCurrent(id) && activeReview === review && available())
                    FloatingReviewNotification.show(this@FloatingCaptureAccessibilityService, review, open, extras)
            }
        } catch (_: RuntimeException) {
            finish(id)
            failMessage("无法显示确认面板，请重新启用悬浮球后重试。")
        }
    }

    private suspend fun save(id: Long, review: FloatingCaptureReview, submission: FloatingCaptureSubmission) {
        var rechecking = false
        try {
            if (!requests.isCurrent(id) || !available()) return
            val outcome = app.floatingCapture.save(review, submission)
            if (requests.isCurrent(id)) {
                FloatingCaptureRuntime.message.value = when {
                    outcome == null -> "请通过通知解锁 DawnYew，继续处理这笔记账。"
                    !outcome.active -> "这张截图的账单已在回收站，没有重复记账。"
                    !outcome.created -> "这张截图已记账，可通过通知查看或修改。"
                    else -> "已记账，可通过通知查看、修改或撤销。"
                }
            }
        } catch (_: FloatingDeferredReviewOffered) {
            // The actionable notification opens the ledger-bound settlement editor.
        } catch (again: FloatingCaptureRecheck) {
            rechecking = true
            showReview(id, again.review)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (requests.isCurrent(id)) failMessage(failure.message ?: "记账未完成，请重试。")
        } finally { if (!rechecking) finish(id) }
    }

    private fun clearReview() {
        activeReview = null
        reviewResumeToken?.let(app.floatingCapture::discardHeldReview)
        reviewResumeToken = null
        reviewDeadline?.let(handler::removeCallbacks)
        reviewDeadline = null
        islandUpdate?.cancel()
        islandUpdate = null
        FloatingReviewNotification.clear(this)
    }

    /** Remove protected fields synchronously when Activity authorization is lost. A generic
     * notification may still open the original draft after authentication and before its deadline. */
    private fun withdrawLockedReview() {
        if (app.session.authorized) return
        updateWarmupEligibility(false)
        overlay.hideProcessing()
        val review = activeReview ?: return
        requests.cancel()
        activeReview = null
        islandUpdate?.cancel(); islandUpdate = null
        reviewDeadline?.let(handler::removeCallbacks)
        val token = reviewResumeToken?.takeIf {
            FloatingReviewNotification.importance(this) != android.app.NotificationManager.IMPORTANCE_NONE
        }
        if (token != null) {
            reviewDeadline = Runnable {
                if (reviewResumeToken == token && activeReview == null) clearReview()
            }.also { handler.postDelayed(it, (review.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)) }
        } else clearReview()
        overlay.dismissConfirmation()
        FloatingCaptureRuntime.message.value = if (token != null) "请从通知解锁，再次核对账单。"
            else "应用已锁定，请解锁后重新截屏。"
        updateAvailability()
    }

    private fun finish(id: Long) {
        if (!requests.finish(id)) return
        overlay.finishProcessing(restoreBall = available())
        clearReview()
        screenshotTimeout?.let(handler::removeCallbacks); screenshotTimeout = null
        overlay.dismissConfirmation()
        reconcileWindow()
        FloatingCaptureRuntime.refresh(this)
    }

    private fun failMessage(message: String) {
        FloatingCaptureRuntime.message.value = message
        app.floatingCapture.notifyFailure(message)
        FloatingCaptureRuntime.refresh(this)
    }

    private fun cancelPending() {
        requests.cancel(); task?.cancel(); task = null
        clearReview()
        app.floatingCapture.cancelPending()
        screenshotTimeout?.let(handler::removeCallbacks); screenshotTimeout = null
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }; frameCallback = null
        overlay.hideAll()
    }

    private fun offerReview(review: FloatingCaptureReview): Boolean {
        if (!available()) return false
        val id = requests.begin() ?: return false
        if (reviewResumeToken != null && activeReview == null) clearReview()
        showReview(id, review)
        return requests.isCurrent(id)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (available()) runCatching { overlay.configurationChanged() }.onFailure { cancelPending() }
        if (attached && current === this) reconcileWindow()
    }

    private fun detach() {
        handler.removeCallbacks(reconcile)
        updateWarmupEligibility(false)
        attached = false
        if (current !== this) return
        current = null
        FloatingCaptureRuntime.connected.value = false
        cancelPending()
        FloatingCaptureRuntime.message.value = null
        FloatingServiceNotification.sync(this, preferences.enabled, waitingForSystem = true)
        FloatingCaptureRuntime.refresh(this)
    }
    override fun onUnbind(intent: Intent?): Boolean { detach(); return super.onUnbind(intent) }
    override fun onDestroy() {
        detach()
        preferences.storage.unregisterOnSharedPreferenceChangeListener(preferencesChanged)
        unregisterReceiver(screenReceiver)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        scope.cancel(); super.onDestroy()
    }

    companion object {
        @Volatile private var current: FloatingCaptureAccessibilityService? = null
        // A process-scoped executor accepts late callbacks after service teardown so buffers close.
        private val pixels = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "floating-capture-pixels").apply { isDaemon = true } }
        /** Projection has reserved the display. Suppress the current cat and reconnects until it releases it. */
        internal fun clearForProjection(ready: (Boolean) -> Unit) {
            val service = current?.takeIf { it.available() }
            if (service == null) { ready(true); return }
            if (service.requests.hasActiveRequest()) { ready(false); return }
            service.clearingProjectionBall = true
            service.overlay.clearBallForCapture(allowAbsent = true) { submitted ->
                service.clearingProjectionBall = false
                service.overlay.hideBall()
                service.scheduleReconcile()
                ready(submitted)
            }
        }

        internal fun showConfirmation(review: FloatingCaptureReview): Boolean {
            val service = current ?: return false
            if (Looper.myLooper() == Looper.getMainLooper()) return service.offerReview(review)
            if (!service.attached) return false
            return service.handler.post {
                if (!service.attached || current !== service) return@post
                if (!service.offerReview(review)) service.failMessage("悬浮确认暂不可用，请返回 DawnYew 继续处理。")
            }
        }
        internal fun handleReviewAction(requestId: String, confirm: Boolean): Boolean {
            val service = current ?: return false
            val review = service.activeReview ?: return false
            if (!service.available() || service.app.session.lockEnabled || !service.app.session.authorized || review.requestId != requestId ||
                SystemClock.elapsedRealtime() >= review.expiresAt) return false
            if (!service.overlay.confirmationRegistered) return false
            return !confirm || (review.quickConfirmAllowed && service.overlay.confirmUnchangedReview(review))
        }

        internal fun refreshStatus() {
            val service = current ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) service.updateAvailability()
            else service.handler.post { service.updateAvailability() }
        }
        internal fun onAppLocked() {
            val service = current ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) service.withdrawLockedReview()
            else service.handler.postAtFrontOfQueue {
                if (service.attached && current === service) service.withdrawLockedReview()
            }
        }

        fun dismissPending() {
            val service = current ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) { service.cancelPending(); service.updateAvailability() }
            else service.handler.post {
                if (service.attached && current === service) { service.cancelPending(); service.updateAvailability() }
            }
        }
        internal fun screenshotError(code: Int): String = when (code) {
            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "点击太快，请稍等片刻后重试。"
            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无障碍截屏授权已失效，请在系统设置中重新启用。"
            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY, ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "目标画面已变化，请回到目标页面重试。"
            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "该页面包含受保护内容，系统不允许截图。"
            else -> "系统暂时无法截图，请确认目标页面允许截图后重试。"
        }
    }
}
