package com.dawnyew.app

import android.app.Application
import android.app.KeyguardManager
import com.dawnyew.app.notificationbooking.NotificationBookingHost
import com.dawnyew.app.notificationbooking.NotificationBookingListener
import com.dawnyew.core.NotificationEvidence
import com.dawnyew.core.NotificationCandidateStatus
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.SystemClock
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.dawnyew.platform.AndroidEnvironment
import com.dawnyew.platform.security.AppLockStore
import com.dawnyew.platform.security.SessionCoordinator
import com.dawnyew.platform.storage.GenerationRepository
import com.dawnyew.presentation.AppController
import com.dawnyew.presentation.PersonalityDataScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import com.dawnyew.app.capture.CaptureRuntime
import com.dawnyew.app.capture.ScreenCaptureService
import com.dawnyew.app.capture.FloatingCaptureAccessibilityService
import com.dawnyew.app.capture.FloatingCaptureNotifications
import com.dawnyew.app.capture.FloatingReviewNotification
import com.dawnyew.app.capture.FloatingCaptureWorkflow

/** A picker continuation is process-only and contains no Activity or view references. */
data class PendingExternal(val type: String, val lease: SessionCoordinator.Lease, val databaseEpoch: Long, val file: File? = null,
    val password: CharArray = charArrayOf(), var returnedUri: Uri? = null, var resultReceived: Boolean = false, val targetLedgerId: String? = null)
data class PendingCaptureDelivery(val token: String, val sessionEpoch: Long)

class DawnYewApplication : Application(), NotificationBookingHost {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var environment: AndroidEnvironment; private set
    lateinit var lockStore: AppLockStore; private set
    lateinit var repository: GenerationRepository; private set
    lateinit var controller: AppController; private set
    lateinit var session: SessionCoordinator; private set
    internal val floatingCapture by lazy { FloatingCaptureWorkflow(this) }
    internal val projectedCapture by lazy { FloatingCaptureWorkflow(this, requiresBall = false) }
    private var externalExpiry: Job? = null
    var pendingExternal: PendingExternal? = null
        set(value) {
            externalExpiry?.cancel();field = value
            if (value != null) externalExpiry = applicationScope.launch {
                delay((value.lease.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 1)
                if (pendingExternal === value) revokeSession()
            }
        }
    val sessionRevocations = MutableStateFlow(0L)
    val startupError = MutableStateFlow<String?>(null)
    internal var pendingDeferredReminder: String? = null
    var pendingCapture: PendingCaptureDelivery? = null
    internal var pendingFloatingAction: com.dawnyew.app.capture.FloatingCaptureAction? = null
    private var initializing = false
    private var startupStagingNeedsCleanup = false
    override fun onCreate() {
        super.onCreate(); environment = AndroidEnvironment(); lockStore = AppLockStore(this)
        session = SessionCoordinator(SystemClock::elapsedRealtime,onRevoked={
            if(::controller.isInitialized) {
                NotificationBookingListener.refreshSummary(this@DawnYewApplication)
                if (!session.authorized) FloatingCaptureAccessibilityService.onAppLocked()
                controller.recurring.updateAccess(com.dawnyew.presentation.ForegroundAccess(false,session.epoch,repository.epoch))
                controller.resetTransientState();discardExternal();sessionRevocations.value++
            }
        }).also { it.configureLock(lockStore.enabled) }
        // Review tokens are process-only. A surviving shade card cannot reopen its old draft.
        FloatingReviewNotification.clear(this)
        FloatingReviewNotification.clear(this, FloatingReviewNotification.PROJECTED_ID)
        if (session.lockEnabled) FloatingCaptureNotifications.removeUnprotectedResults(this)
        // Secrets, provider leases and continuations are deliberately absent from saved state.
        val staging = File(noBackupFilesDir, "staging")
        if (staging.exists() && !staging.deleteRecursively()) {startupStagingNeedsCleanup = true;startupError.value = "上次操作的暂存文件未能清理，请重试后继续。"}
        repository = GenerationRepository(this, environment) { session.authorized }
        controller = AppController(repository, environment, applicationScope) {
            repository.state.value?.let { PersonalityDataScope(it.datasetId, repository.epoch) }
        }
        applicationScope.launch {
            repository.state.map { data -> data?.let { repository.activeGenerationId } }.distinctUntilChanged().collect { identity ->
                // The initial null means the database has not yet opened after process start.
                if (identity != null || repository.epoch > 0) NotificationBookingListener.bindDataset(this@DawnYewApplication, identity)
            }
        }
        applicationScope.launch {
            repository.state.map { data -> data?.notificationCandidates?.count { it.status == NotificationCandidateStatus.PENDING } }
                .distinctUntilChanged().collect { NotificationBookingListener.refreshSummary(this@DawnYewApplication) }
        }
        applicationScope.launch {
            repository.state.collect { com.dawnyew.app.capture.DeferredReminders.refresh(this@DawnYewApplication) }
        }
        applicationScope.launch { repository.failureReason.collect { if (it != null) startupError.value = it } }
        ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                NotificationBookingListener.refreshSummary(this@DawnYewApplication)
                com.dawnyew.app.capture.CaptureActionRuntime.clear()
                CaptureRuntime.clear(this@DawnYewApplication); pendingCapture = null; pendingFloatingAction = null
                floatingCapture.cancelPending()
                projectedCapture.cancelPending()
                FloatingCaptureAccessibilityService.dismissPending()
                stopService(Intent(this@DawnYewApplication, ScreenCaptureService::class.java))
                revokeSession()
            } }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun discardExternal() {
        pendingExternal?.let { operation ->
            session.cancelExternal(operation.lease);operation.password.fill('\u0000')
            if (operation.file?.exists() == true && !operation.file.delete()) controller.notify("暂存文件清理失败，将在下次启动时重试")
            if (operation.type == "export" && operation.returnedUri != null) applicationScope.launch {
                val removed = withContext(Dispatchers.IO) { com.dawnyew.platform.files.LocalDocumentAccess(this@DawnYewApplication).deleteCreated(operation.returnedUri!!) }
                if (!removed) controller.notify("已取消导出；所选位置可能残留空文件，请手动检查：${operation.returnedUri}")
            }
        }
        pendingExternal = null
    }
    fun revokeSession() { session.revoke() }
    fun initialize() {
        if (initializing || (repository.state.value != null && !startupStagingNeedsCleanup)) return
        initializing = true
        applicationScope.launch {
            try {
                if (startupStagingNeedsCleanup) {
                    withContext(Dispatchers.IO) { val staging = File(noBackupFilesDir, "staging"); if (staging.exists() && !staging.deleteRecursively()) throw java.io.IOException("暂存文件仍无法清理") }
                    startupStagingNeedsCleanup = false
                }
                repository.initialize(); startupError.value = null
            }
            catch (e: Exception) { startupError.value = "本地数据暂时无法打开。为保护数据，未创建空账本覆盖。${e.message.orEmpty()}" }
            finally { initializing = false }
        }
    }
    /** Background callers obey the same startup protection boundary as the Activity. */
    internal suspend fun awaitReady() {
        check(!startupStagingNeedsCleanup && startupError.value == null) {
            "本地数据需要恢复检查，请打开 DawnYew 按提示重试"
        }
        repository.initialize()
        check(!startupStagingNeedsCleanup && startupError.value == null) { "本地数据暂不可用，请打开 DawnYew 重试" }
    }
    override fun notificationBookingEpoch(): Long? =
        if (session.authorized && !getSystemService(KeyguardManager::class.java).isDeviceLocked) repository.epoch else null

    override fun notificationPendingCount(physicalDataset: String): Int? {
        if (notificationBookingEpoch() == null || physicalDataset != repository.activeGenerationId ||
            !getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        return repository.state.value?.notificationCandidates?.count { it.status == NotificationCandidateStatus.PENDING }
    }

    override suspend fun ingestNotificationEvidence(epoch: Long, evidence: NotificationEvidence, stillAllowed: () -> Boolean): Boolean {
        val authorizedSession = session.epoch
        fun permitted() = notificationBookingEpoch() == epoch && session.epoch == authorizedSession && stillAllowed()
        if (!permitted()) throw com.dawnyew.core.DomainException(com.dawnyew.core.ErrorCode.LOCKED, "请解锁后核对通知")
        awaitReady()
        if (!permitted()) throw com.dawnyew.core.DomainException(com.dawnyew.core.ErrorCode.LOCKED, "通知接收会话已变化")
        NotificationBookingListener.bindDataset(this, repository.activeGenerationId)
        return repository.ingestNotification(epoch, evidence, ::permitted)
    }

    fun recovered() { if (!startupStagingNeedsCleanup) startupError.value = null }
}
