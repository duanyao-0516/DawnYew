package com.dawnyew.app.capture

import com.dawnyew.platform.ocr.CaptureTiming
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.dawnyew.core.Money
import com.dawnyew.core.isValidOccurrence
import com.dawnyew.platform.files.ImageInputService
import com.dawnyew.platform.files.LocalDocumentAccess
import com.dawnyew.platform.ocr.AndroidOfflineOcrEngine
import com.dawnyew.platform.ocr.CaptureDisposition
import com.dawnyew.platform.ocr.PaymentCaptureCandidate
import com.dawnyew.platform.ocr.PaymentScreenshotParser
import com.dawnyew.presentation.DeferredCaptureDraft
import com.dawnyew.presentation.CaptureDraftUi
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class CaptureRecognition(val draft: CaptureDraftUi?, val explanation: String, val hasBillEvidence: Boolean,
    val deferred: DeferredCaptureDraft? = null, val reviewLedgerId: String? = null, val reviewCategoryId: String? = null)

/** All image entry points use the same decoder, native inference and candidate rules. */
internal object CaptureRecognizer {
    suspend fun fromUri(context: Context, uri: Uri): CaptureRecognition = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val image = ImageInputService(context, LocalDocumentAccess(context)) { job.ensureActive() }.decode(uri)
        try { recognize(context, image.bitmap, image.fingerprint) } finally { image.bitmap.recycle() }
    }

    /** Takes ownership of the bitmap, including cancellation and failures. */
    suspend fun fromBitmap(context: Context, bitmap: Bitmap): CaptureRecognition = try {
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            job.ensureActive()
            // Both operations read the same immutable screenshot. Structured concurrency retains
            // ownership until both readers finish, including timeout and cancellation.
            val fingerprint = async {
                CaptureTiming.mark("DY.fingerprintBegin")
                pngFingerprint(bitmap).also { CaptureTiming.mark("DY.fingerprintEnd") }
            }
            CaptureTiming.mark("DY.ocrBegin")
            val result = AndroidOfflineOcrEngine.getInstance(context).recognize(bitmap)
            CaptureTiming.mark("DY.ocrEnd")
            job.ensureActive()
            CaptureTiming.mark("DY.parseBegin")
            val candidate = PaymentScreenshotParser.parse(result)
            CaptureTiming.mark("DY.parseEnd")
            val digest = fingerprint.await()
            CaptureTiming.mark("DY.joined")
            reviewCandidate(candidate, result.engineVersion, digest).also { CaptureTiming.mark("DY.draftReady") }
        }
    } finally { bitmap.recycle() }

    private suspend fun pngFingerprint(bitmap: Bitmap): String {
        val job = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(value: Int) { digest.update(value.toByte()) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                job.ensureActive()
                digest.update(bytes, offset, length)
            }
        }
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, sink)) { "截屏编码失败，请重试" }
        return digest.digest().toHexString()
    }

    private suspend fun recognize(context: Context, bitmap: Bitmap, fingerprint: String): CaptureRecognition {
        currentCoroutineContext().ensureActive()
        val result = AndroidOfflineOcrEngine.getInstance(context).recognize(bitmap)
        currentCoroutineContext().ensureActive()
        return reviewCandidate(PaymentScreenshotParser.parse(result), result.engineVersion, fingerprint)
    }

    internal fun reviewCandidate(value: PaymentCaptureCandidate, engineVersion: String, fingerprint: String): CaptureRecognition {
        if (value.disposition == CaptureDisposition.DEFERRED || value.disposition == CaptureDisposition.UNSUPPORTED)
            return CaptureRecognition(null, value.messages.joinToString("\n"), false,
                deferred = value.deferred?.let { DeferredCaptureDraft(fingerprint, it.expectedMinor, it.merchant,
                    it.orderReference, it.platform, it.accountScope, it.countdown, it.dueDate, it.orderedDate) })
        val day = value.localDate
        val clock = value.localTime
        val occurrence = when {
            day == null -> ""
            clock == null -> day
            value.preferredTime?.receiptMinute == true -> "${day}T$clock:00"
            else -> "${day}T$clock"
        }
        val complete = isValidOccurrence(occurrence)
        val incompleteTime = if (complete) null else "请对照原图补全交易日期和时间（含秒）后保存。"
        return CaptureRecognition(CaptureDraftUi(
            amount = value.amountMinor?.let(Money::format).orEmpty(), occurrence = occurrence,
            note = listOfNotNull(value.merchant, value.product).distinct().joinToString(" · "),
            merchant = value.merchant, warnings = value.messages + listOfNotNull(
                incompleteTime,
                if (value.amountCandidates.isNotEmpty() && (value.amountMinor == null || value.amountCandidates.size > 1)) "候选金额：" + value.amountCandidates.joinToString { Money.format(it) } else null,
            ), engineVersion = engineVersion, fingerprint = fingerprint, direction = value.direction,
            autoBookEligible = value.autoBookEligible && complete, timeCandidates = value.timeCandidates,
            preferredTime = value.preferredTime, needsTimeChoice = value.preferredTime == null && value.timeCandidates.isNotEmpty(),
            categoryHint = value.categoryHint, timeWarnings = value.timeWarnings + listOfNotNull(incompleteTime),
            isRefund = value.settlementState == com.dawnyew.platform.ocr.ReceiptSettlementState.REFUNDED,
        ), value.missingBillExplanation, value.hasBillEvidence)
    }
}
