package com.dawnyew.app.capture

import com.dawnyew.platform.ocr.CaptureTiming
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.SurfaceControl
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.doOnPreDraw
import com.dawnyew.app.DawnYewApplication
import kotlin.math.roundToInt

/** Real accessibility windows, independent of any Activity or Compose view tree. */
internal class FloatingCaptureOverlay(
    private val serviceContext: Context,
    private val preferences: FloatingCapturePreferences,
    private val capture: () -> Unit,
    private val prepare: () -> Unit,
    private val windowChanged: () -> Unit,
) {
    private val windows = serviceContext.getSystemService(WindowManager::class.java)
    private open inner class ObservedFrame(context: Context) : FrameLayout(context) {
        private val created = SystemClock.uptimeMillis()
        private var attachedOnce = false
        private var drawn = false
        private var requestedLayoutAt: Long? = null
        val registered get() = isAttachedToWindow || (!attachedOnce && parent != null && SystemClock.uptimeMillis() - created < 2_000)
        val visibleOnScreen get() = drawn && isAttachedToWindow && windowVisibility == View.VISIBLE && isShown &&
            width > 0 && height > 0 && getGlobalVisibleRect(Rect())
        fun layoutStillStalled(): Boolean {
            if (!isAttachedToWindow || windowVisibility != View.VISIBLE || !isShown ||
                (drawn && width > 0 && height > 0 && getGlobalVisibleRect(Rect()))) return false
            val now = SystemClock.uptimeMillis()
            if (now - created < 1_500) return false
            val requested = requestedLayoutAt
            if (requested != null) return now - requested >= 2_000
            requestedLayoutAt = now
            requestLayout()
            invalidate()
            return false
        }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); attachedOnce = true; windowChanged() }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); windowChanged() }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility != View.VISIBLE) { drawn = false; requestedLayoutAt = null }
            windowChanged()
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); windowChanged() }
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (!drawn && width > 0 && height > 0) { drawn = true; requestedLayoutAt = null; windowChanged() }
        }
    }
    private var ball: BallWindow? = null
    private var confirmation: ObservedFrame? = null
    private val stalledBallRetry = FloatingWindowRetry()
    private var processing: View? = null
    private var preparedControls: FloatingReviewForm.Controls? = null
    private var preparedDark = false
    val ballVisible get() = ball?.visibleOnScreen == true
    val confirmationVisible get() = confirmation?.visibleOnScreen == true
    val confirmationRegistered get() = confirmation?.registered == true
    private var confirmationLayout: WindowManager.LayoutParams? = null
    private var restyleConfirmation: (() -> Unit)? = null
    private var submitUnchanged: ((FloatingCaptureReview) -> Boolean)? = null
    private var confirmationDark = false
    private var backCallback: OnBackInvokedCallback? = null

    private fun darkTheme(): Boolean {
        val app = serviceContext.applicationContext as DawnYewApplication
        val mode = if (app.session.authorized) app.repository.state.value?.preferences?.find { it.key == "theme" }?.value else null
        return when (mode) {
            "light" -> false
            "dark" -> true
            else -> serviceContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun themedContext(dark: Boolean) = ContextThemeWrapper(serviceContext,
        if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)

    private data class Screen(val width: Int, val height: Int, val left: Int, val right: Int, val top: Int, val bottom: Int)
    private fun screen(): Screen {
        val metrics = windows.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return Screen(metrics.bounds.width(), metrics.bounds.height(), insets.left, insets.right, insets.top, insets.bottom)
    }

    private fun dp(value: Int) = (value * serviceContext.resources.displayMetrics.density + .5f).toInt()
    private fun background(color: Int, radius: Int = 14, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    fun showBall() {
        if (confirmation?.registered == true || processing != null) return
        ball?.takeIf { it.registered }?.let {
            if (it.visibleOnScreen) { stalledBallRetry.reset(); return }
            if (!it.layoutStillStalled() || !stalledBallRetry.shouldReplace(SystemClock.uptimeMillis())) return
        }
        hideBall()
        val view = BallWindow(darkTheme())
        windows.addView(view, view.parameters)
        ball = view
    }

    fun styleChanged() { ball?.applyPreferences() }

    fun clearBallForCapture(allowAbsent: Boolean = false, result: (Boolean) -> Unit) {
        val window = ball
        if (window == null || !window.isAttachedToWindow) result(allowAbsent) else window.clearForCapture(result)
    }

    private inner class BallWindow(dark: Boolean) : ObservedFrame(themedContext(dark)) {
        private var style = preferences.style
        val onRight get() = style.onRight
        private val gesture = FloatingBallInteraction()
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var start = FloatingBallPosition(0, 0)
        private var startedDocked = true
        private var writingPosition = false
        private var size = 1
        private var dockGeometry = FloatingBallGeometry.Dock(1, 1)
        private var docked = true
        private var reveal: ValueAnimator? = null
        private var clearedFrame: ((Boolean) -> Unit)? = null
        private var softwareFramePending = false
        private val frameCommitted = Runnable { finishClear(true) }
        private var presentation: FloatingFramePresentation? = null

        // This persistent handle contains no financial data and may appear in ordinary system screenshots.
        val parameters = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
            title = "DawnYew 悬浮记账"
        }
        private val touchArea = FrameLayout(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        private val cat = FloatingCatView(context)
        private val collapse = Runnable {
            if (ball === this && gesture.collapseIfIdle()) dock()
        }

        init {
            clipChildren = true
            isClickable = true
            isFocusable = true
            addView(touchArea)
            touchArea.addView(cat)
            addOnLayoutChangeListener { root, left, top, right, bottom, _, _, _, _ ->
                root.systemGestureExclusionRects = listOf(Rect(0, 0, right - left, bottom - top))
            }
            setOnClickListener {
                if (ball !== this || !visibleOnScreen) return@setOnClickListener
                when (gesture.click(style.expandBeforeCapture)) {
                    BallTap.EXPAND -> {
                        val bounds = screen()
                        parameters.x = if (style.onRight) bounds.width - bounds.right - size else bounds.left
                        full(watchOutside = true)
                        updateWindow()
                        animateReveal()
                        prepare()
                        postDelayed(collapse, 4_000)
                    }
                    BallTap.CAPTURE -> {
                        removeCallbacks(collapse)
                        capture()
                        // A successful capture keeps this exact geometry until the pixels are acquired.
                        if (ball === this && isEnabled && parameters.width == size) dock()
                    }
                    BallTap.NONE -> Unit
                }
            }
            resize()
            dock()
        }

        private fun resize() {
            val bounds = screen()
            size = minOf(dp(style.touchSizeDp), bounds.width - bounds.left - bounds.right,
                bounds.height - bounds.top - bounds.bottom).coerceAtLeast(1)
            val diameter = dp((style.radiusDp * 2).roundToInt()).coerceIn(1, size)
            dockGeometry = FloatingBallGeometry.dock(size, diameter, style.visibleFraction)
            parameters.height = size
            touchArea.layoutParams = LayoutParams(size, size, Gravity.LEFT or Gravity.TOP)
            cat.layoutParams = LayoutParams(diameter, diameter, Gravity.CENTER)
            cat.onRight = style.onRight
        }

        private fun dock() {
            removeCallbacks(collapse)
            stopReveal()
            docked = true
            val bounds = screen()
            val position = FloatingBallGeometry.position(bounds.width - bounds.left - bounds.right, bounds.height,
                size, bounds.top, bounds.bottom, style.onRight, style.verticalFraction, dockGeometry.inputWidth)
            parameters.width = dockGeometry.inputWidth
            // Keep the input window eligible for touches even when the disc is fully transparent.
            parameters.alpha = if (style.opacity == 0f) 1f else style.opacity
            cat.alpha = if (style.opacity == 0f) 0f else 1f
            parameters.flags = parameters.flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
            parameters.x = bounds.left + position.x
            parameters.y = position.y
            touchArea.translationX = dockGeometry.contentOffset(size, style.onRight).toFloat()
            cat.onRight = style.onRight
            contentDescription = if (style.expandBeforeCapture) "展开悬浮球，拖动调整位置" else "截屏记账，拖动调整位置"
            updateWindow()
        }

        private fun full(watchOutside: Boolean) {
            stopReveal()
            docked = false
            parameters.width = size
            parameters.alpha = 1f
            val flag = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            parameters.flags = if (watchOutside) parameters.flags or flag else parameters.flags and flag.inv()
            touchArea.translationX = 0f
            contentDescription = "截屏记账，拖动调整位置"
        }

        private fun animateReveal() {
            if (!ValueAnimator.areAnimatorsEnabled()) return
            // Only the artwork moves. The complete touch window and outside-touch routing are
            // already in place, so a second tap can capture at any point during the animation.
            val startX = (if (style.onRight) 1 else -1) * (size - dockGeometry.contentWidth).toFloat()
            val initialOpacity = style.opacity
            cat.translationX = startX
            cat.alpha = initialOpacity
            reveal = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 160
                interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
                addUpdateListener {
                    val progress = it.animatedFraction
                    cat.translationX = startX * (1f - progress)
                    cat.alpha = initialOpacity + (1f - initialOpacity) * progress
                }
                start()
            }
        }

        private fun stopReveal() {
            reveal?.cancel()
            reveal = null
            cat.translationX = 0f
            cat.alpha = 1f
        }

        /** Submit transparent pixels through the existing surface before WMS can animate its removal. */
        fun clearForCapture(result: (Boolean) -> Unit) {
            removeCallbacks(collapse)
            // A quick second tap may arrive during reveal. Freeze the current pose until the
            // captured pixels arrive so the returning cat occupies exactly the tapped position.
            reveal?.cancel()
            reveal = null
            gesture.reset()
            isEnabled = false
            isClickable = false
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            parameters.flags = (parameters.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) and
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
            updateWindow()
            cat.visibility = View.INVISIBLE
            clearedFrame = result
            if (!isHardwareAccelerated) softwareFramePending = true
            else if (!awaitCompositor()) viewTreeObserver.registerFrameCommitCallback(frameCommitted)
            invalidate()
        }

        fun speak(): Rect {
            parameters.alpha = 1f
            cat.alpha = 1f
            cat.visibility = View.VISIBLE
            updateWindow()
            val origin = IntArray(2).also(cat::getLocationOnScreen)
            return Rect(origin[0], origin[1], origin[0] + cat.width, origin[1] + cat.height)
        }

        fun silence() { if (!isEnabled) cat.visibility = View.INVISIBLE }

        fun restoreAfterCapture() {
            style = preferences.style
            isEnabled = true
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            parameters.flags = parameters.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            cat.visibility = View.VISIBLE
            resize()
            dock()
        }

        fun refitDuringCapture() {
            val wasDocked = docked
            resize()
            dock()
            if (!wasDocked) {
                val bounds = screen()
                parameters.x = if (style.onRight) bounds.width - bounds.right - size else bounds.left
                full(watchOutside = false)
            }
            contentDescription = null
            updateWindow()
        }

        private fun awaitCompositor(): Boolean {
            if (Build.VERSION.SDK_INT < 33) return false
            val root = rootSurfaceControl ?: return false
            return SurfaceControl.Transaction().use { transaction ->
                if (Build.VERSION.SDK_INT >= 35) {
                    val frame = FloatingFramePresentation({ task, delay -> postDelayed(task, delay) },
                        { removeCallbacks(it) }) { finishClear(true) }
                    presentation = frame
                    transaction.addTransactionCompletedListener(context.mainExecutor) { frame.presented() }
                    // Some Android builds silently skip the completed listener. Only a committed
                    // transaction can start the grace period; both paths go through the same frame gate.
                    transaction.addTransactionCommittedListener(context.mainExecutor) { frame.committed() }
                } else {
                    transaction.addTransactionCommittedListener(context.mainExecutor) { frameCommitted.run() }
                }
                root.applyTransactionOnDraw(transaction).also { applied ->
                    if (!applied) { presentation?.cancel(); presentation = null }
                }
            }
        }

        private fun finishClear(submitted: Boolean) {
            val result = clearedFrame ?: return
            clearedFrame = null
            presentation?.cancel()
            presentation = null
            softwareFramePending = false
            result(submitted && ball === this && isAttachedToWindow)
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (softwareFramePending) {
                softwareFramePending = false
                // The software renderer unlocks and posts its Canvas when this traversal returns.
                post(frameCommitted)
            }
        }

        private fun updateWindow() {
            if (isAttachedToWindow && ball === this) windows.updateViewLayout(this, parameters)
        }

        fun applyPreferences() {
            if (writingPosition || ball !== this || !isEnabled) return
            val next = preferences.style
            if (next == style) return
            style = next
            gesture.reset()
            resize()
            dock()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (ball === this && gesture.collapseIfIdle()) dock()
                return true
            }
            return super.dispatchTouchEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (ball !== this || !isAttachedToWindow) return false
            if (clearedFrame != null) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(collapse)
                    downX = event.rawX
                    downY = event.rawY
                    val touchInset = if (docked && style.onRight) dockGeometry.inputWidth - dockGeometry.contentWidth else 0
                    start = FloatingBallPosition(parameters.x + touchInset, parameters.y)
                    startedDocked = !gesture.expanded
                    gesture.down()
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    gesture.reset()
                    dock()
                }
                MotionEvent.ACTION_MOVE -> move(event)
                MotionEvent.ACTION_UP -> {
                    move(event)
                    when (gesture.up()) {
                        BallRelease.TAP -> performClick()
                        BallRelease.DROP -> {
                            val bounds = screen()
                            val onRight = parameters.x + size / 2 >= (bounds.left + bounds.width - bounds.right) / 2
                            val height = FloatingBallGeometry.verticalFraction(parameters.y, bounds.height, size, bounds.top, bounds.bottom)
                            writingPosition = true
                            try { preferences.setPosition(onRight, height) } finally { writingPosition = false }
                            style = preferences.style
                            dock()
                        }
                        BallRelease.NONE -> Unit
                    }
                }
            }
            return true
        }

        private fun move(event: MotionEvent) {
            if (!gesture.tracking) return
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (dx * dx + dy * dy > slop * slop && gesture.startDrag()) full(watchOutside = false)
            if (!gesture.dragging) return
            val bounds = screen()
            val pos = FloatingBallGeometry.dragPosition(start, style.onRight, dx.toInt(), dy.toInt(),
                size, bounds.left, bounds.top, bounds.width - bounds.right, bounds.height - bounds.bottom, startedDocked, dockGeometry.contentWidth)
            parameters.x = pos.x
            parameters.y = pos.y
            updateWindow()
        }

        override fun onDetachedFromWindow() {
            if (clearedFrame != null) {
                presentation?.cancel()
                viewTreeObserver.unregisterFrameCommitCallback(frameCommitted)
                removeCallbacks(frameCommitted)
                // Do not re-enter WindowManager while it is detaching this root.
                context.mainExecutor.execute { finishClear(false) }
            }
            removeCallbacks(collapse)
            stopReveal()
            gesture.reset()
            super.onDetachedFromWindow()
        }
    }

    private fun removeWindow(view: View) {
        // addView registers the root before its first attachment callback can run.
        try { windows.removeViewImmediate(view) } catch (_: IllegalArgumentException) { /* Already removed by WindowManager. */ }
    }

    fun hideBall() {
        val previous = ball
        ball = null
        previous?.let(::removeWindow)
    }

    /** Show only after screenshot pixels have left the display. This status never receives input. */
    fun showProcessing() {
        if (processing != null) return
        val handle = ball?.takeIf { it.isAttachedToWindow && !it.isEnabled } ?: return
        val speaker = handle.speak()
        val dark = darkTheme()
        val context = themedContext(dark)
        val label = TextView(context).apply {
            text = "识别中…"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (dark) Color.WHITE else Color.rgb(40, 51, 46))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            val round = dp(12).toFloat()
            val near = dp(3).toFloat()
            background = GradientDrawable().apply {
                setColor(if (dark) Color.rgb(44, 43, 40) else Color.rgb(255, 249, 237))
                val left = if (handle.onRight) round else near
                val right = if (handle.onRight) near else round
                cornerRadii = floatArrayOf(round, round, round, round, right, right, left, left)
            }
        }
        val bounds = screen()
        val width = (bounds.width - bounds.left - bounds.right).coerceAtLeast(1)
        label.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val params = WindowManager.LayoutParams(label.measuredWidth, label.measuredHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            val start = if (handle.onRight) speaker.left - dp(2) - label.measuredWidth else speaker.right + dp(2)
            x = start.coerceIn(bounds.left, (bounds.width - bounds.right - label.measuredWidth).coerceAtLeast(bounds.left))
            y = (speaker.centerY() - label.measuredHeight / 2).coerceIn(bounds.top,
                (bounds.height - bounds.bottom - label.measuredHeight).coerceAtLeast(bounds.top))
            setFitInsetsTypes(0)
            title = "DawnYew 识别中"
        }
        windows.addView(label, params)
        processing = label
        // Give the generic status its first draw. Inflate empty widgets during OCR rather than
        // making the first receipt pay the framework's EditText and button initialization cost.
        label.doOnPreDraw {
            label.post {
                if (processing === label) {
                    CaptureTiming.mark("DY.controlsBegin")
                    preparedControls = try { FloatingReviewForm.Controls(context) } catch (_: RuntimeException) { null }
                    CaptureTiming.mark("DY.controlsEnd")
                    preparedDark = dark
                }
            }
        }
    }

    fun hideProcessing() {
        ball?.silence()
        val previous = processing
        processing = null
        preparedControls = null
        previous?.let(::removeWindow)
    }

    fun finishProcessing(restoreBall: Boolean) {
        hideProcessing()
        if (restoreBall && ball?.isAttachedToWindow == true) ball?.restoreAfterCapture() else hideBall()
    }

    fun dismissConfirmation() {
        confirmation?.let {
            if (Build.VERSION.SDK_INT >= 33) backCallback?.let { callback -> it.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback) }
            removeWindow(it)
        }
        backCallback = null
        restyleConfirmation = null
        submitUnchanged = null
        confirmation = null; confirmationLayout = null
    }

    fun hideAll() { stalledBallRetry.reset(); hideBall(); hideProcessing(); dismissConfirmation() }

    /** Called on the main thread by the notification action for this review. */
    fun confirmUnchangedReview(original: FloatingCaptureReview): Boolean = submitUnchanged?.invoke(original) == true

    fun configurationChanged() {
        ball?.let {
            if (it.isEnabled) {
                hideBall()
                showBall()
            } else {
                val previous = processing
                it.refitDuringCapture()
                if (previous != null) it.doOnPreDraw { handle ->
                    if (ball === handle && processing === previous) { hideProcessing(); showProcessing() }
                }
            }
        }
        if (restyleConfirmation != null && confirmationDark != darkTheme()) {
            restyleConfirmation?.invoke()
            return
        }
        confirmation?.let { view -> confirmationLayout?.let { layout ->
            val bounds = screen(); layout.width = (bounds.width - bounds.left - bounds.right - dp(24)).coerceIn(1, dp(480))
            windows.updateViewLayout(view, layout)
        } }
    }

    fun showConfirmation(review: FloatingCaptureReview, cancel: () -> Unit,
                         save: (FloatingCaptureReview, FloatingCaptureSubmission) -> Unit) {
        val dark = darkTheme()
        val controls = preparedControls?.takeIf { preparedDark == dark }
        hideAll()
        confirmationDark = dark
        val context = controls?.context ?: themedContext(dark)
        val app = serviceContext.applicationContext as DawnYewApplication
        CaptureTiming.mark("DY.formBuildBegin")
        val card = FloatingReviewForm(context, review, dark, app.environment::localNow, cancel,
            controls ?: FloatingReviewForm.Controls(context), save)
        CaptureTiming.mark("DY.formBuildEnd")
        // Keep the host's frame stable. Fit the content to the actual IME overlap ourselves;
        // fitting the window frame to the IME on its own can clip a landscape surface while
        // its native children still have their previous height.
        val host = object : ObservedFrame(context) {
            var keyboardOverlap = 0
            private var firstDraw = true

            override fun dispatchDraw(canvas: Canvas) {
                if (firstDraw && CaptureTiming.enabled && isHardwareAccelerated) {
                    viewTreeObserver.registerFrameCommitCallback { CaptureTiming.mark("DY.formFrameCommitted") }
                }
                super.dispatchDraw(canvas)
                if (firstDraw) {
                    firstDraw = false
                    CaptureTiming.mark("DY.formDrawn")
                }
            }

            fun applyIme(insets: WindowInsets) {
                val overlap = insets.getInsets(WindowInsets.Type.ime()).bottom
                if (keyboardOverlap != overlap) {
                    keyboardOverlap = overlap
                    requestLayout()
                }
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = MeasureSpec.getSize(heightMeasureSpec)
                val available = (height - keyboardOverlap).coerceAtLeast(1)
                val compact = available < dp(240)
                val margin = if (compact) 0 else dp(8)
                setPadding(0, margin, 0, (height - available) + margin)
                card.fit(compact)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        host.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        host.setOnApplyWindowInsetsListener { _, insets -> host.applyIme(insets); insets }
        host.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(
            WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onProgress(insets: WindowInsets, runningAnimations: MutableList<WindowInsetsAnimation>): WindowInsets {
                host.applyIme(insets)
                return insets
            }
        })
        val bounds = screen()
        val layout = WindowManager.LayoutParams((bounds.width - bounds.left - bounds.right - dp(24)).coerceIn(1, dp(480)),
            WindowManager.LayoutParams.MATCH_PARENT,
            if (serviceContext is android.app.Activity) WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_SECURE, PixelFormat.TRANSLUCENT).apply {
            if (serviceContext is android.app.Activity) token = serviceContext.window.decorView.windowToken
            gravity = Gravity.CENTER; dimAmount = .24f
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "DawnYew 记账确认"
        }
        restyleConfirmation = { showConfirmation(card.snapshot(), cancel, save) }
        CaptureTiming.mark("DY.addFormBegin")
        windows.addView(host, layout); confirmation = host; confirmationLayout = layout; card.requestFocus()
        submitUnchanged = card::submit
        if (Build.VERSION.SDK_INT >= 33) {
            val callback = OnBackInvokedCallback { card.back() }
            backCallback = callback
            card.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }
    }
}

internal fun FloatingCaptureReview.matchesNotification(original: FloatingCaptureReview): Boolean =
    requestId == original.requestId && datasetId == original.datasetId && contentVersion == original.contentVersion &&
        ledgerId == original.ledgerId && categoryId == original.categoryId &&
        refundParentId == original.refundParentId &&
        draft.direction == original.draft.direction && draft.amount == original.draft.amount &&
        draft.occurrence == original.draft.occurrence && draft.note == original.draft.note
