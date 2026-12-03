package com.dawnyew.platform.ocr

import android.graphics.Bitmap
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.model.OCRError
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A missing reading may be recovered only from pixels immediately right of one payment-time label. */
internal object TransactionTimeRow {
    private val label = Regex("""(?:支付|交易|付款|扣款|入账|到账|收款)时间[:：]?""")
    private val numericFragment = Regex("""[\d\s年./月:：日T-]+""")
    private val calendarStart = Regex("""20\d{2}[-./年]""")

    suspend fun recover(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val anchor = blocks.singleOrNull { it.confidence in .90f..1f && label.matches(it.text.trim()) } ?: return
        if (anchor.polygon.size != 4 || anchor.polygon.any { !it.x.isFinite() || !it.y.isFinite() }) return
        val row = blocks.filter { PaymentScreenshotParser.sameRow(anchor, it) }
        if (row.any { !numericFragment.matches(it.text.trim()) }) return
        val ordinary = ReceiptTimeEvidence.collect(listOf(anchor) + row, emptySet())
        if (ordinary.any { it.date?.length == 10 && it.time?.length == 8 }) return
        // Never manufacture a field when its value is blank, cropped off, or contains only a clock.
        if (row.none { calendarStart.containsMatchIn(it.text) }) return
        val labelTop = anchor.polygon.minOf { it.y }
        val labelBottom = anchor.polygon.maxOf { it.y }
        val height = labelBottom - labelTop
        if (height !in 8f..140f) return
        val left = ceil(anchor.polygon.maxOf { it.x } + height * .12f).toInt().coerceAtLeast(0)
        val top = floor(labelTop - height * .18f).toInt().coerceAtLeast(0)
        val bottom = ceil(labelBottom + height * .18f).toInt().coerceAtMost(image.height)
        val right = ceil(row.maxOf { b -> b.polygon.maxOf { it.x } } + height * .9f).toInt().coerceAtMost(image.width)
        if (right - left !in 30..1500 || bottom - top !in 6..170) return
        val crop = Bitmap.createBitmap(image, left, top, right - left, bottom - top)
        try {
            val first = read(engine, crop, 2f) ?: return
            val second = read(engine, crop, 1.35f) ?: return
            if (first != second) return
            // Existing digits must corroborate the new result in reading order (lost separators or omitted glyphs).
            val visible = row.sortedBy { b -> b.polygon.minOf { it.x } }.joinToString("") { b -> b.text.filter(Char::isDigit) }
            val digits = first.filter(Char::isDigit)
            var matched = 0
            for (digit in digits) if (visible.getOrNull(matched) == digit) matched++
            if (visible.length < 8 || matched != visible.length) return
            val y0 = row.minOf { b -> b.polygon.minOf { it.y } }
            val y1 = row.maxOf { b -> b.polygon.maxOf { it.y } }
            val x0 = row.minOf { b -> b.polygon.minOf { it.x } }
            val x1 = row.maxOf { b -> b.polygon.maxOf { it.x } }
            blocks.removeAll(row.toSet())
            blocks += OcrTextBlock(first, minOf(anchor.confidence, .95f), listOf(OcrPoint(x0,y0), OcrPoint(x1,y0), OcrPoint(x1,y1), OcrPoint(x0,y1)), reread = true)
        } finally {
            if (crop !== image) crop.recycle()
        }
    }

    private suspend fun read(engine: PaddleOCR, crop: Bitmap, zoom: Float): String? {
        currentCoroutineContext().ensureActive()
        val scale = minOf(zoom, 1280f / crop.width)
        val enlarged = Bitmap.createScaledBitmap(crop, (crop.width * scale).roundToInt(), (crop.height * scale).roundToInt(), true)
        try {
            val parts = engine.recognize(enlarged).results.sortedBy { part -> part.box.points.minOf { it.x } }
            if (parts.size !in 1..2 || parts.any { it.confidence !in .93f..1f }) return null
            if (parts.size == 2) {
                val (a,b) = parts.map { it.box.points }
                if (a.maxOf { it.x } > b.minOf { it.x } || a.maxOf { it.y } <= b.minOf { it.y } || b.maxOf { it.y } <= a.minOf { it.y }) return null
            }
            val text = parts.joinToString(" ") { it.text }.trim().replace('：', ':')
            if (!numericFragment.matches(text)) return null
            val printed = OcrTextBlock(text, 1f, emptyList())
            val sample = ReceiptTimeEvidence.collect(listOf(printed), emptySet()).singleOrNull() ?: return null
            if (sample.date?.length != 10 || sample.time?.length != 8) return null
            return sample.value.replace('T', ' ').takeIf { it.filter(Char::isDigit) == text.filter(Char::isDigit) }
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: OCRError) {
            return null
        } finally {
            if (enlarged !== crop) enlarged.recycle()
        }
    }
}
