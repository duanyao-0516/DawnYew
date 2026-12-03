package com.dawnyew.app.capture

import android.graphics.Bitmap
import android.os.SystemClock
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.core.*
import com.dawnyew.platform.ocr.AndroidOfflineOcrEngine
import com.dawnyew.presentation.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The database returned an entry ID and a generic result notification was attempted. */
internal class FloatingCaptureCommittedForReview : Exception()
internal class FloatingDeferredReviewOffered : Exception()

/** Owns only user-triggered requests. Pixels and unlock continuations never reach disk. */
internal class FloatingCaptureWorkflow(private val app: DawnYewApplication, private val requiresBall: Boolean = true) {
    private data class Lease(val generation: Long, val databaseEpoch: Long, val deadline: Long)
    private sealed interface Pending {
        data class Pixels(val bitmap: Bitmap, val requestId: String, val capturedAt: String) : Pending
        data class Review(val review: FloatingCaptureReview) : Pending
        data class Undo(val target: FloatingCaptureUndo) : Pending
    }
    private val preferences = FloatingCapturePreferences(app)
    private val commitGate = Mutex()
    private val leases = mutableMapOf<String, Lease>()
    private var generation = 0L
    private val pending = CaptureInbox<Pending>(SystemClock::elapsedRealtime, { UUID.randomUUID().toString() }, {
        if (it is Pending.Pixels && !it.bitmap.isRecycled) it.bitmap.recycle()
    })

    private fun screenAvailable() = FloatingCaptureRuntime.screenAvailable(app)
    private fun available() = screenAvailable() && (!requiresBall ||
        (preferences.enabled && !preferences.manuallyPaused && FloatingCaptureRuntime.connected.value))
    suspend fun prepareRecognizer(): Boolean {
        if (!available() || !app.session.authorized) return false
        AndroidOfflineOcrEngine.getInstance(app).prepare()
        return true
    }
    private fun requireCurrent(requestId: String): Lease {
        val lease = leases[requestId] ?: error("这次截图已过期，请重新截屏")
        check(available() && lease.generation == generation && lease.databaseEpoch == app.repository.epoch &&
            SystemClock.elapsedRealtime() < lease.deadline) { "截图已过期或账本数据已切换，请重新截屏" }
        return lease
    }
    private fun queue(value: Pending) {
        pending.clear()
        FloatingReviewNotification.clear(app, if (requiresBall) FloatingReviewNotification.ID else FloatingReviewNotification.PROJECTED_ID)
        FloatingCaptureNotifications.clearPending(app, projected = !requiresBall)
        val token = pending.put(value, "unlock", generation)
        if (!FloatingCaptureNotifications.unlock(app, token, projected = !requiresBall)) {
            pending.discard(token)
            error("通知权限已关闭，请在 DawnYew 的悬浮记账设置中开启通知后重试")
        }
        app.applicationScope.launch { delay(120_001); pending.prune(); FloatingCaptureNotifications.dismissPending(app, token) }
    }

    /** Only the opaque token leaves the process. A returning user must recheck the original draft. */
    fun holdReviewForUnlock(review: FloatingCaptureReview): String {
        requireCurrent(review.requestId)
        pending.clear()
        FloatingCaptureNotifications.clearPending(app, projected = !requiresBall)
        val restored = review.copy(quickConfirmAllowed = false, autoBookAllowed = false, acknowledgedDuplicate = null, draft = review.draft.copy(
            warnings = (review.draft.warnings + "已恢复原始识别结果，请重新核对后保存。").distinct()))
        val token = pending.put(Pending.Review(restored), "unlock", generation)
        app.applicationScope.launch {
            delay((review.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 1)
            pending.discard(token)
        }
        return token
    }

    fun discardHeldReview(token: String) { pending.discard(token) }

    fun requestUnlockForReview(review: FloatingCaptureReview) {
        requireCurrent(review.requestId)
        queue(Pending.Review(review.copy(quickConfirmAllowed = false, autoBookAllowed = false, acknowledgedDuplicate = null)))
    }

    /** Takes bitmap ownership synchronously, including cancellation before IO dispatch. */
    suspend fun recognize(bitmap: Bitmap, requestId: String, capturedAt: String): FloatingCaptureReview? {
        var transferred = false
        try {
            check(available()) { "悬浮记账已关闭或屏幕已锁定" }
            leases.entries.removeAll { SystemClock.elapsedRealtime() >= it.value.deadline }
            val lease = leases.getOrPut(requestId) { Lease(generation, app.repository.epoch, SystemClock.elapsedRealtime() + 120_000) }
            if (!app.session.authorized) {
                queue(Pending.Pixels(bitmap, requestId, capturedAt))
                transferred = true
                FloatingCaptureRuntime.message.value = "请通过通知解锁 DawnYew，继续处理这笔记账。"
                return null
            }
            app.awaitReady()
            requireCurrent(requestId)
            val epoch = app.session.epoch
            val deliveryEpoch = CaptureRuntime.deliveryEpoch()
            transferred = true
            val recognition = CaptureRecognizer.fromBitmap(app, bitmap)
            requireCurrent(requestId)
            check(app.session.authorized && epoch == app.session.epoch) { "账本授权已变化，请重新截屏" }
            if (!recognition.hasBillEvidence) {
                leases.remove(requestId)
                if (recognition.deferred != null) {
                    offerDeferredReview(recognition, lease, deliveryEpoch)
                } else {
                    preferences.recordMissingBill()
                    notifyFailure(recognition.explanation.ifBlank { "未识别到可信的账单字段，本次未记账。请打开单笔交易详情后重试。" }, alertEachAttempt = true)
                }
                return null
            }
            val draft = recognition.draft ?: error(recognition.explanation.ifBlank { "未识别出金额，请重新截屏" })
            // The repository publishes a complete immutable state on each commit. Saving below
            // still checks the bound generation, dataset, version and duplicates inside the write path.
            val data = requireNotNull(app.repository.state.value) { "账本暂未就绪，请重试" }
            val review = data.floatingReview(draft, requestId, capturedAt, lease.deadline)
            if (review.needsDeferredSelection(data)) {
                offerDeferredReview(review.deferredSelection(), lease, deliveryEpoch)
                leases.remove(requestId)
                return null
            }
            return review
        } finally {
            if (!transferred && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun offerDeferredReview(result: CaptureRecognition, lease: Lease, deliveryEpoch: Long) {
        check(CaptureRuntime.offer(app, CapturePayload.Recognized(result), lease.databaseEpoch, deliveryEpoch, floating = true, cancelWithBall = requiresBall) != null) {
            "无法显示核对通知，请开启悬浮记账结果通知，或在应用内选择这张截图。"
        }
        FloatingCaptureRuntime.reportMessage(if (result.deferred != null) "订单尚未扣款，可通过通知跟踪。" else "请通过通知核对扣款与待扣订单。")
    }

    private fun FloatingCaptureReview.deferredSelection() = CaptureRecognition(draft.copy(autoBookEligible = false),
        "", true, reviewLedgerId = ledgerId, reviewCategoryId = categoryId)

    suspend fun tryAutoBook(review: FloatingCaptureReview): Boolean {
        if (!review.autoBookAllowed) return false
        if (!preferences.autoBook || !app.session.authorized || !FloatingCaptureNotifications.canNotifyAutomatic(app)) return false
        return try {
            save(review, FloatingCaptureSubmission.AUTOMATIC) != null
        } catch (failure: DomainException) {
            if (failure.code == ErrorCode.VALIDATION) false else throw failure
        }
    }

    suspend fun save(review: FloatingCaptureReview, submission: FloatingCaptureSubmission): CaptureBookingOutcome? {
        val lease = requireCurrent(review.requestId)
        if (!app.session.authorized) {
            if (submission != FloatingCaptureSubmission.AUTOMATIC) requestUnlockForReview(review)
            return null
        }
        val sessionEpoch = app.session.epoch
        val outcome = commitGate.withLock {
            requireCurrent(review.requestId)
            check(app.session.authorized && app.session.epoch == sessionEpoch) { "账本授权已变化，请重新截屏" }
            if (submission == FloatingCaptureSubmission.AUTOMATIC &&
                (!review.autoBookAllowed || !preferences.autoBook || !FloatingCaptureNotifications.canNotifyAutomatic(app))) {
                return null
            }
            if (submission == FloatingCaptureSubmission.NOTIFICATION && !review.quickConfirmAllowed)
                error("请打开面板核对账单后确认")
            check(review.acceptsTimeChoice(submission)) { "请先选择或填写实际交易时间" }
            val request = CaptureBookingRequest(
                operationId = review.requestId, amountMinor = Money.parse(review.draft.amount),
                direction = requireNotNull(review.draft.direction) { "请选择收入或支出" },
                capturedAt = review.capturedAt,
                fingerprint = requireNotNull(review.draft.fingerprint) { "截图指纹已失效，请重新截屏" },
                engineVersion = requireNotNull(review.draft.engineVersion) { "识别引擎版本缺失，请重新截屏" },
                occurrence = review.draft.occurrence, note = noteWithDefaults(review),
                ledgerId = review.ledgerId, categoryId = review.categoryId,
                duplicateReviewVersion = review.acknowledgedDuplicate?.takeIf { submission == FloatingCaptureSubmission.PANEL }?.contentVersion,
            )
            val repository = app.repository.inGeneration(lease.databaseEpoch)
            val checked = repository.snapshot()
            requireCurrent(review.requestId)
            if (checked.datasetId != review.datasetId) conflict("截图所属账本数据已切换，请重新截屏")
            if (review.needsDeferredSelection(checked)) {
                offerDeferredReview(review.deferredSelection(), lease, CaptureRuntime.deliveryEpoch())
                leases.remove(review.requestId)
                throw FloatingDeferredReviewOffered()
            }
            val duplicate = checked.floatingDuplicate(request.fingerprint, request.amountMinor, review.draft.occurrence)
            if (!review.hasCurrentFiling(checked) || !review.permitsDuplicate(submission, duplicate)) throw FloatingCaptureRecheck(review.forRecheck(checked, duplicate))
            check(app.session.authorized && app.session.epoch == sessionEpoch) { "账本授权已变化，请重新截屏" }
            val expectedVersion = review.expectedVersion(submission, checked.contentVersion)
            val automatic = submission == FloatingCaptureSubmission.AUTOMATIC
            val submittingJob = currentCoroutineContext().job
            fun sameDataset() = app.repository.epoch == lease.databaseEpoch && app.repository.state.value?.datasetId == review.datasetId
            fun currentSession() = available() && generation == lease.generation && app.session.authorized && app.session.epoch == sessionEpoch
            try {
                // Reject cancellation before writing. Once the database has started the write,
                // finish receipt handling even if screen-off or service teardown cancels its UI.
                withContext(NonCancellable) {
                    var writtenId: String? = null
                    val outcome = try {
                        CaptureBookingCoordinator(repository).record(request, review.datasetId, expectedVersion,
                            beforeWrite = {
                                submittingJob.ensureActive()
                                requireCurrent(review.requestId)
                                check(currentSession()) { "账本授权已变化，请重新截屏" }
                                if (automatic && (!preferences.autoBook || !FloatingCaptureNotifications.canNotifyAutomatic(app)))
                                    invalid("请开启高重要性的自动入账结果通知，或在面板核对后保存")
                            }, onWriteReturned = { writtenId = it })
                    } catch (failure: Exception) {
                        val id = writtenId
                        if (automatic && id != null && sameDataset()) {
                            FloatingCaptureNotifications.automaticResultForReview(app, review.datasetId, id)
                            leases.remove(review.requestId)
                            throw FloatingCaptureCommittedForReview()
                        }
                        throw failure
                    }
                    val visible = currentSession()
                    if (sameDataset() && (visible || automatic))
                        FloatingCaptureNotifications.saved(app, outcome, automatic = automatic, redact = !visible)
                    outcome
                }
            } catch (failure: DomainException) {
                if (failure.code == ErrorCode.CONFLICT) {
                    val latest = repository.snapshot()
                    requireCurrent(review.requestId)
                    if (latest.datasetId == review.datasetId && latest.contentVersion != expectedVersion) {
                        val updated = latest.floatingDuplicate(request.fingerprint, request.amountMinor, review.draft.occurrence)
                        if (submission == FloatingCaptureSubmission.PANEL || updated is FloatingCaptureDuplicate.SameDayAmount)
                            throw FloatingCaptureRecheck(review.forRecheck(latest, updated))
                    }
                }
                if (submission != FloatingCaptureSubmission.PANEL && failure.code == ErrorCode.CONFLICT)
                    throw DomainException(ErrorCode.CONFLICT, "账本或待处理操作已变化，请核对最新账单后重新截屏。")
                throw failure
            }
        }
        leases.remove(review.requestId)
        return outcome
    }

    private fun noteWithDefaults(review: FloatingCaptureReview): String {
        val decisions = buildList {
            if (review.ledgerId == review.defaultLedgerId) review.ledgers.firstOrNull { it.id == review.ledgerId }?.let { add("默认账本：${it.name}") }
            if (review.categoryId != null && review.categoryId == review.defaultCategoryId)
                review.categories.firstOrNull { it.id == review.categoryId }?.let { add("默认分类：${it.name}") }
        }
        if (decisions.isEmpty()) return review.draft.note
        val suffix = "[截图记账：${decisions.joinToString("；")}]"
        // Reserve room for provenance instead of allowing a long merchant string to truncate it.
        val note = review.draft.note.codePoints().limit((499 - suffix.codePointCount(0, suffix.length)).toLong()).toArray()
        val source = String(note, 0, note.size)
        return listOf(source, suffix).filter { it.isNotBlank() }.joinToString("\n")
    }

    suspend fun resume(token: String, present: (FloatingCaptureReview) -> Boolean = FloatingCaptureAccessibilityService::showConfirmation) {
        check(app.session.authorized && screenAvailable()) { "请解锁账本后重试" }
        val action = pending.take(token, "unlock", generation)
        FloatingCaptureNotifications.dismissPending(app, token)
        when (action) {
            is Pending.Pixels -> {
                // Preserve the original TTL/database binding while renewing only the app authorization.
                try { requireCurrent(action.requestId) } catch (error: Exception) { action.bitmap.recycle(); throw error }
                val review = recognize(action.bitmap, action.requestId, action.capturedAt)
                if (review != null) continueReview(review, present)
            }
            is Pending.Review -> continueReview(action.review, present)
            is Pending.Undo -> undo(action.target)
            null -> error("待处理截图已过期，请回到目标页面重新截屏")
        }
    }

    private fun continueReview(review: FloatingCaptureReview, present: (FloatingCaptureReview) -> Boolean) {
        requireCurrent(review.requestId)
        check(present(review)) { "悬浮服务未连接，请重新启用后截屏" }
    }

    suspend fun undo(target: FloatingCaptureUndo) {
        check(screenAvailable()) { "请先解锁屏幕，再撤销这笔记账" }
        if (!app.session.authorized) { queue(Pending.Undo(target)); return }
        app.awaitReady()
        val databaseEpoch = app.repository.epoch
        val sessionEpoch = app.session.epoch
        commitGate.withLock {
            check(screenAvailable() && app.session.authorized && app.session.epoch == sessionEpoch) { "授权已变化，请解锁后重新撤销" }
            CaptureBookingCoordinator(app.repository.inGeneration(databaseEpoch))
                .undo(target.datasetId, target.entryId, target.creationOperationId, target.revision, target.operationId)
        }
        if (app.repository.epoch == databaseEpoch && app.session.authorized && app.session.epoch == sessionEpoch)
            FloatingCaptureNotifications.undone(app, target)
    }

    fun cancelPending() {
        generation++; pending.clear(); leases.clear()
        if (requiresBall) CaptureRuntime.discardFloating(app)
        FloatingCaptureNotifications.clearPending(app, projected = !requiresBall)
    }
    fun notifyFailure(message: String, alertEachAttempt: Boolean = false) {
        FloatingCaptureRuntime.message.value = message
        FloatingCaptureRuntime.refresh(app)
        FloatingCaptureNotifications.showStatus(app, "截图记账未完成", message, alertEachAttempt)
    }
}
