package com.dawnyew.platform.ocr

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.system.Os
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class OcrFailure { MODEL_INTEGRITY, INITIALIZATION, INVALID_IMAGE, INFERENCE }
class OfflineOcrException(val failure: OcrFailure) : IllegalStateException(when (failure) {
    OcrFailure.MODEL_INTEGRITY -> "离线识别资源校验失败，请重新安装完整安装包"
    OcrFailure.INITIALIZATION -> "离线识别引擎初始化失败"
    OcrFailure.INVALID_IMAGE -> "截图尺寸或文字布局不支持，请使用单笔消费截图"
    OcrFailure.INFERENCE -> "截图识别失败，请换一张清晰截图"
})

/**
 * The application singleton owns native sessions. Call only after the application lock has opened.
 * The caller owns the Bitmap and must retain it until recognize returns (including cancellation).
 * No image, recognized text, merchant or amount is logged or written to disk by this class.
 */
class AndroidOfflineOcrEngine private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val gate = SingleFlightGate()
    private val modelLock = Mutex()
    private var engine: PaddleOCR? = null

    /** Prepare model weights without taking the screenshot/inference slot or reading any pixels. */
    suspend fun prepare() { loadedEngine() }

    private suspend fun loadedEngine(): PaddleOCR = modelLock.withLock {
        engine ?: withContext(NonCancellable + Dispatchers.IO) { createEngine().also { engine = it } }
    }

    suspend fun recognize(bitmap: Bitmap): OcrResult = gate.recognize {
        if (bitmap.isRecycled) throw OfflineOcrException(OcrFailure.INVALID_IMAGE)
        try {
            OcrResourceLimits.checkBitmap(bitmap.width, bitmap.height)
        } catch (_: IllegalArgumentException) {
            throw OfflineOcrException(OcrFailure.INVALID_IMAGE)
        }
        // Session initialization cannot be interrupted. Retain the completed sessions even if
        // cancellation arrives during load, then check cancellation before starting inference.
        val activeEngine = loadedEngine()
        currentCoroutineContext().ensureActive()
        try {
            CaptureTiming.mark("DY.fullOcrBegin")
            val blocks = activeEngine.recognize(bitmap).results.map { block ->
                OcrTextBlock(block.text, block.confidence, block.box.points.map { OcrPoint(it.x, it.y) })
            }.toMutableList()
            CaptureTiming.mark("DY.fullOcrEnd")
            // In a Chinese date, "118日" could be either Jan 18 or Nov 8. Look again at the
            // source pixels. Never insert a month boundary based on the digits themselves.
            val index = blocks.indices.singleOrNull { missingMonth.matches(compactDate(blocks[it].text)) }
            if (index != null) {
                currentCoroutineContext().ensureActive()
                CaptureTiming.mark("DY.dateReadBegin")
                rereadDateLine(activeEngine, bitmap, blocks[index])?.let { blocks[index] = it }
                CaptureTiming.mark("DY.dateReadEnd")
            }
            CaptureTiming.mark("DY.timeReadBegin")
            TransactionTimeRow.recover(activeEngine, bitmap, blocks)
            CaptureTiming.mark("DY.timeReadEnd")
            StoreTitleRow.recover(activeEngine, bitmap, blocks)
            ReceiptBranchRow.recover(activeEngine, bitmap, blocks)
            CaptureTiming.mark("DY.storeReadEnd")
            rereadTripHeading(activeEngine, bitmap, blocks)
            rereadTripFare(activeEngine, bitmap, blocks)
            PaymentTenderRow.recover(activeEngine, bitmap, blocks)
            OcrResult(blocks, ENGINE_VERSION)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            throw OfflineOcrException(OcrFailure.INVALID_IMAGE)
        } catch (_: com.paddle.ocr.model.OCRError.InvalidImage) {
            throw OfflineOcrException(OcrFailure.INVALID_IMAGE)
        } catch (_: Exception) {
            throw OfflineOcrException(OcrFailure.INFERENCE)
        }
    }

    private suspend fun rereadTripHeading(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val heading = ReceiptAmountEvidence.incompleteTripHeading(blocks) ?: return
        val height = heading.polygon.maxOf { it.y } - heading.polygon.minOf { it.y }
        if (height !in 8f..110f) return
        suspend fun recover(left: Float, stretch: Float): String? {
            val line = readOcrLine(engine, image, heading, height, leftMargin = left, verticalMargin = .28f,
                zoom = 1f, rightMargin = .3f, horizontalStretch = stretch)
            return ReceiptAmountEvidence.corroboratedTripHeading(heading.text, line)
        }
        // The wide route heading can lose different glyphs after gallery downscaling. A tighter
        // horizontal scale gives the recognizer another view of the entire line.
        val verified = recover(.5f, .75f) ?: recover(.6f, .6f) ?: return
        blocks[blocks.indexOf(heading)] = heading.copy(text = verified, reread = true)
    }

    private suspend fun rereadTripFare(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val fare = ReceiptAmountEvidence.incompleteTripFare(blocks) ?: return recoverFareRow(engine, image, blocks)
        val h = fare.polygon.maxOf { it.y } - fare.polygon.minOf { it.y }
        if (h !in 8f..140f) return
        // The small baseline-aligned unit can be missed by full-page detection. Require the
        // original digits and an explicit yuan glyph in the same local reading.
        val line = readOcrLine(engine, image, fare, h, leftMargin = .10f, verticalMargin = .09f,
            zoom = 1.45f, rightMargin = .55f, allowSmallYuanSuffix = true) ?: return recoverFareRow(engine, image, blocks)
        val verified = line.filterNot(Char::isWhitespace)
        if (verified == fare.text.trim() + "元") {
            blocks[blocks.indexOf(fare)] = fare.copy(text = verified, reread = true)
        } else recoverFareRow(engine, image, blocks)
    }

    /** Full-page detection can lose a large fare and its small unit together at gallery scale. */
    private suspend fun recoverFareRow(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val region = ReceiptAmountEvidence.tripFareRegion(blocks) ?: return
        val (heading, label) = region
        val top = label.polygon.minOf { it.y }
        val bottom = label.polygon.maxOf { it.y }
        val h = bottom - top
        if (h !in 8f..64f) return
        val x = floor(heading.polygon.minOf { it.x } - h).toInt().coerceAtLeast(0)
        val right = ceil(label.polygon.minOf { it.x }).toInt().coerceAtMost(image.width)
        if (right - x !in 24..1100) return
        suspend fun detect(padAbove: Float, padBelow: Float): List<OcrTextBlock> {
            currentCoroutineContext().ensureActive()
            val y = floor(top - h * padAbove).toInt().coerceAtLeast(0)
            val end = ceil(bottom + h * padBelow).toInt().coerceAtMost(image.height)
            if (end - y !in 12..240) return emptyList()
            val crop = Bitmap.createBitmap(image, x, y, right - x, end - y)
            return try {
                engine.recognize(crop).results.map { block ->
                    OcrTextBlock(block.text, block.confidence, block.box.points.map { OcrPoint(it.x + x, it.y + y) }, reread = true)
                }.sortedBy { block -> block.polygon.minOf { it.x } }
            } catch (_: com.paddle.ocr.model.OCRError) {
                emptyList()
            } finally {
                if (crop !== image) crop.recycle()
            }
        }
        val first = detect(2.5f, .65f)
        if (!ReceiptAmountEvidence.confirmsFareCrop(blocks, region, first)) return
        val second = detect(2.3f, .63f)
        if (ReceiptAmountEvidence.confirmsFareCrop(blocks, region, second) &&
            first.map { it.text.trim() } == second.map { it.text.trim() }) {
            blocks.removeAll(region.previous.toSet())
            blocks.addAll(first)
        }
    }

    private suspend fun rereadDateLine(engine: PaddleOCR, bitmap: Bitmap, block: OcrTextBlock): OcrTextBlock? {
        val points = block.polygon
        if (points.size != 4 || points.any { !it.x.isFinite() || !it.y.isFinite() }) return null
        val padding = ((points.maxOf { it.y } - points.minOf { it.y }) * 0.28f).roundToInt()
        val left = (floor(points.minOf { it.x }).toInt() - padding).coerceAtLeast(0)
        val top = (floor(points.minOf { it.y }).toInt() - padding).coerceAtLeast(0)
        val right = (ceil(points.maxOf { it.x }).toInt() + padding).coerceAtMost(bitmap.width)
        val bottom = (ceil(points.maxOf { it.y }).toInt() + padding).coerceAtMost(bitmap.height)
        val width = right - left
        val height = bottom - top
        if (height !in 1..width || width > 960) return null
        val crop = Bitmap.createBitmap(bitmap, left, top, width, height)
        return try {
            val scale = minOf(2f, 960f / width)
            val enlarged = Bitmap.createScaledBitmap(crop, (width * scale).roundToInt(), (height * scale).roundToInt(), true)
            try {
                val parts = try {
                    engine.recognize(enlarged).results.sortedBy { part -> part.box.points.minOf { it.x } }
                } catch (_: IllegalArgumentException) {
                    // A crop can exceed text-region limits independently of the usable full page.
                    return null
                } catch (_: com.paddle.ocr.model.OCRError) {
                    return null
                }
                if (parts.size !in 1..2 || parts.any { it.confidence !in 0.90f..1f }) return null
                if (parts.size == 2) {
                    val (date, time) = parts.map { it.box.points }
                    if (date.maxOf { it.y } <= time.minOf { it.y } || time.maxOf { it.y } <= date.minOf { it.y }) return null
                }
                val text = parts.joinToString("") { compactDate(it.text) }
                val original = compactDate(block.text)
                if (!explicitMonth.matches(text) || text.filter(Char::isDigit) != original.filter(Char::isDigit)) return null
                block.copy(text = text, confidence = minOf(block.confidence, parts.minOf { it.confidence }), reread = true)
            } finally {
                if (enlarged !== crop) enlarged.recycle()
            }
        } finally {
            if (crop !== bitmap) crop.recycle()
        }
    }

    /** Waits for any native call before closing; the next explicit recognition can reload. */
    suspend fun release() = gate.release {
        modelLock.withLock {
            val previous = engine
            engine = null
            previous?.release()
        }
    }

    private suspend fun createEngine(): PaddleOCR {
        verifyBundledAssets()
        return try {
            // Defense in depth; the shipped ORT is also compiled with --no_telemetry.
            Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
            System.loadLibrary("opencv_java4")
            val parallelLines = Runtime.getRuntime().availableProcessors() >= 4 &&
                !appContext.getSystemService(ActivityManager::class.java).isLowRamDevice
            PaddleOCR.create(
                context = appContext,
                config = PaddleOCRConfig(
                    detImgMode = "BGR", detLimitSideLen = 960, detLimitType = "max",
                    detMaxSideLimit = 1920, detMaxCandidates = OcrResourceLimits.MAX_CONTOURS,
                    recScoreThresh = 0.0f, recBatchSize = 1,
                ),
                engineConfig = EngineConfig(numThreads = 2, lineWorkers = if (parallelLines) 4 else 1),
                detModelAssetPath = "ocr/det/inference.onnx",
                recModelAssetPath = "ocr/rec/inference.onnx",
                recConfigAssetPath = "ocr/rec/inference.yml",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw OfflineOcrException(OcrFailure.INITIALIZATION)
        } catch (_: LinkageError) {
            throw OfflineOcrException(OcrFailure.INITIALIZATION)
        }
    }

    private fun verifyBundledAssets() {
        for ((path, expected) in ASSET_DIGESTS) {
            val actual = try {
                val sha = MessageDigest.getInstance("SHA-256")
                appContext.assets.open(path).use { stream ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val size = stream.read(buffer)
                        if (size < 0) break
                        sha.update(buffer, 0, size)
                    }
                }
                sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            } catch (_: Exception) {
                throw OfflineOcrException(OcrFailure.MODEL_INTEGRITY)
            }
            if (actual != expected) throw OfflineOcrException(OcrFailure.MODEL_INTEGRITY)
        }
    }

    companion object {
        const val ENGINE_VERSION = "ppocr-v5-mobile/ort-1.31.0-cpu-no-telemetry/bgr-9"
        private val missingMonth = Regex("""20\d{2}年\d{2,4}日?\d{2}:\d{2}:\d{2}""")
        private val explicitMonth = Regex("""20\d{2}年\d{1,2}月\d{1,2}日\d{2}:\d{2}:\d{2}""")
        private fun compactDate(value: String) = value.filterNot(Char::isWhitespace).replace('：', ':')
        @Volatile private var instance: AndroidOfflineOcrEngine? = null
        fun getInstance(context: Context): AndroidOfflineOcrEngine = instance ?: synchronized(this) {
            instance ?: AndroidOfflineOcrEngine(context).also { instance = it }
        }

        private val ASSET_DIGESTS = mapOf(
            "ocr/det/inference.onnx" to "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
            "ocr/det/inference.yml" to "98069072e1b6b37d727fd9d9f11725faa46d6ea0de012f2ed26caea011c37699",
            "ocr/rec/inference.onnx" to "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
            "ocr/rec/inference.yml" to "5dfeb2777f6d0db8177d8128a8acfcf6e6276dc4ac73ea3bf0dc06d6a5e85d8e",
        )
    }
}
