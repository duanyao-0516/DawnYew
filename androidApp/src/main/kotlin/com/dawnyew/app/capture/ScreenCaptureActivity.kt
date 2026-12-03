package com.dawnyew.app.capture

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dawnyew.app.DawnYewApplication
import java.util.UUID
import com.dawnyew.app.capture.TileCaptureStage as Stage
import kotlinx.coroutines.launch

/** Transparent System UI handoff. Only a user gesture can start a single capture. */
class ScreenCaptureActivity : ComponentActivity() {
    private var stage = Stage.COLLAPSING
    private var requestId = ""
    private var grant: Intent? = null
    private var ticket: String? = null
    private var settlingFocus = false
    private var foreground = false
    private val lostFocus = Runnable {
        if (stage.waitingForTarget && !window.decorView.hasWindowFocus()) abandonGesture()
    }
    private val app get() = application as DawnYewApplication
    private val review by lazy { ProjectedCaptureReview(this) { finish() } }
    private val ready = Runnable {
        if (!foreground || !window.decorView.hasWindowFocus() || isFinishing) return@Runnable
        if (!FloatingCaptureRuntime.screenAvailable(this)) { finish(); return@Runnable }
        if (!stage.waitingForTarget) return@Runnable
        val purpose = if (stage == Stage.COLLAPSING) CaptureAction.SCREEN_TILE else CaptureAction.SCREEN_CONSENT
        if (ticket?.let { CaptureActionRuntime.consume(it, purpose) } != true) {
            showFailure("这次截屏请求已过期，请回到目标页面重新点击。")
            return@Runnable
        }
        ticket = null
        settlingFocus = false
        if (!FloatingCaptureNotifications.canNotify(this)) {
            showFailure("请先开启 DawnYew 的记账结果通知，再回到目标页面截屏。")
        } else if (stage == Stage.COLLAPSING) {
            ticket = CaptureActionRuntime.issue(CaptureAction.SCREEN_CONSENT)
            stage = Stage.CONSENT
            val manager = getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else manager.createScreenCaptureIntent()
            permission.launch(intent)
        } else if (stage == Stage.GRANTED) {
            val consent = grant ?: return@Runnable
            if (!ScreenCaptureSession.reserve(requestId)) {
                showFailure("上一笔截屏仍在进行，请稍后再试。")
                return@Runnable
            }
            stage = Stage.CAPTURING
            grant = null
            FloatingCaptureAccessibilityService.clearForProjection { cleared ->
                if (!cleared || !foreground || isFinishing || stage != Stage.CAPTURING || !FloatingCaptureRuntime.screenAvailable(this)) {
                    ScreenCaptureSession.forget(requestId)
                    if (!isFinishing) showFailure("截屏已取消，请返回原页面重试。")
                } else try {
                    ContextCompat.startForegroundService(this, Intent(this, ScreenCaptureService::class.java)
                        .putExtra(ScreenCaptureService.EXTRA_REQUEST, requestId)
                        .putExtra(ScreenCaptureService.EXTRA_GRANT, consent))
                } catch (_: RuntimeException) {
                    ScreenCaptureSession.forget(requestId)
                    showFailure("系统未允许开始截屏，请返回原页面重试。")
                }
            }
        }
    }
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (isFinishing || stage != Stage.CONSENT || result.resultCode != Activity.RESULT_OK || result.data == null) { finish(); return@registerForActivityResult }
        stage = Stage.GRANTED
        grant = result.data
        afterSystemUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = savedInstanceState?.getString("capture-request") ?: UUID.randomUUID().toString()
        ticket = if (savedInstanceState == null) intent.getStringExtra(AndroidCaptureController.EXTRA_ACTION_TOKEN) else null
        intent.removeExtra(AndroidCaptureController.EXTRA_ACTION_TOKEN)
        stage = savedInstanceState?.getString("capture-stage")?.let(Stage::valueOf) ?: Stage.COLLAPSING
        lifecycleScope.launch { ScreenCaptureSession.state.collect { consumeCompletion() } }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { stopCapture(); review.close(); finish() }
        })
        // A recreated host may receive an already acquired frame, never authorize a new one.
        if (savedInstanceState != null && !stage.canRestore(requestId in ScreenCaptureSession.state.value)) {
            showFailure("截屏已中断，请重新点击截屏记账。")
        }
    }

    // Some OEMs yield input focus while their shade/consent exit is still animating.
    // Abandon this gesture if the target loses focus during that transition.
    private fun afterSystemUi() {
        window.decorView.removeCallbacks(ready)
        if (foreground && window.decorView.hasWindowFocus() && stage.waitingForTarget) {
            settlingFocus = true
            window.decorView.postDelayed(ready, 350)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        window.decorView.removeCallbacks(lostFocus)
        if (!hasFocus && settlingFocus && stage.waitingForTarget) {
            // System UI can take focus for one more frame at the end of its collapse animation.
            // Stop the shutter immediately. Only a fresh, settled focus can arm it again.
            window.decorView.removeCallbacks(ready)
            window.decorView.postDelayed(lostFocus, 350)
        } else afterSystemUi()
    }
    override fun onResume() { super.onResume(); foreground = true; consumeCompletion(); afterSystemUi() }
    override fun onPause() {
        foreground = false
        window.decorView.removeCallbacks(ready)
        if (stage.waitingForTarget) abandonGesture()
        super.onPause()
    }
    private fun abandonGesture() {
        ticket?.let { CaptureActionRuntime.consume(it, if (stage == Stage.COLLAPSING) CaptureAction.SCREEN_TILE else CaptureAction.SCREEN_CONSENT) }
        grant = null
        ticket = null
        stage = Stage.DONE
        finish()
    }
    override fun onStop() {
        if (!isChangingConfigurations && stage == Stage.CAPTURING) { stopCapture(); finish() }
        if (stage == Stage.REVIEWING) review.close()
        super.onStop()
    }
    override fun onDestroy() {
        window.decorView.removeCallbacks(lostFocus)
        window.decorView.removeCallbacks(ready)
        if (isFinishing) ScreenCaptureSession.forget(requestId)
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("capture-request", requestId)
        outState.putString("capture-stage", stage.name)
        super.onSaveInstanceState(outState)
    }
    private fun stopCapture() {
        if (stage == Stage.CAPTURING) startService(Intent(this, ScreenCaptureService::class.java)
            .setAction(ScreenCaptureService.ACTION_STOP).putExtra(ScreenCaptureService.EXTRA_REQUEST, requestId))
    }

    private fun consumeCompletion() {
        val result = ScreenCaptureSession.state.value[requestId] ?: return
        if (stage != Stage.CAPTURING || !foreground || !result.complete) return
        ScreenCaptureSession.forget(requestId)
        val token = result.token ?: return showFailure(result.error ?: "截屏已取消")
        if (!FloatingCaptureRuntime.screenAvailable(this)) {
            CaptureRuntime.discard(this, token); finish(); return
        }
        if (app.session.lockEnabled || !app.session.authorized) {
            stage = Stage.DONE
            startActivity(CaptureRuntime.reviewIntent(this, token))
            finish()
            return
        }
        val input = CaptureRuntime.take(this, token, app.repository.epoch) as? CapturePayload.Pixels
            ?: return showFailure("截屏已过期，请重新点击截屏记账。")
        stage = Stage.REVIEWING
        review.recognize(input)
    }

    private fun showFailure(message: String) {
        stage = Stage.DONE
        AlertDialog.Builder(this).setTitle("截屏记账").setMessage(message)
            .setPositiveButton("知道了") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }
}
