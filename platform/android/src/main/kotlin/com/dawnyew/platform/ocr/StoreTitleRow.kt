package com.dawnyew.platform.ocr

import android.graphics.Bitmap
import android.graphics.Color
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.model.OCRError
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A narrow initial glyph can fall just left of the detector's box. Read the original line again. */
internal object StoreTitleRow {
    private val branchGap = Regex("""[ \u3000]+(?=[（(])""")

    suspend fun recover(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        RetailPaymentEvidence.clippedShopHeading(blocks)?.let { recoverShop(engine, image, blocks, it) }
        val title = StoreOrderEvidence.merchantTitle(blocks) ?: return
        val h = title.polygon.maxOf { it.y } - title.polygon.minOf { it.y }
        if (h !in 8f..110f) return
        // A separated branch can be detected as two boxes. A tighter, enlarged reading and
        // a wider, reduced reading let the recognizer also see them together as a single line.
        val split = branchGap.containsMatchIn(title.text)
        val first = readOcrLine(engine, image, title, h, 1.2f, .20f, if (split) 1.8f else 1.35f)
        val second = readOcrLine(engine, image, title, h, 2.1f, .45f, if (split) .85f else 1f)
        corroboratedTitle(title.text, first, second)?.let { confirmed ->
            blocks[blocks.indexOf(title)] = title.copy(text = confirmed, reread = true)
        }
    }

    private suspend fun recoverShop(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>, title: OcrTextBlock) {
        val points = title.polygon
        if (image.config == Bitmap.Config.HARDWARE || points.size != 4 || points.any { !it.x.isFinite() || !it.y.isFinite() }) return
        val top = floor(points.minOf { it.y }).toInt().coerceAtLeast(0)
        val bottom = ceil(points.maxOf { it.y }).toInt().coerceAtMost(image.height)
        val left = floor(points.minOf { it.x }).toInt().coerceAtLeast(0)
        val right = ceil(points.maxOf { it.x }).toInt().coerceAtMost(image.width)
        val height = bottom - top
        val width = right - left
        if (height !in 8..110 || width !in (height * 3)..1100) return
        // A colored badge can be joined to black shop text by the full-page detector.
        // Locate its physical edge before rereading, without estimating a width per glyph.
        val scanWidth = width * 2 / 3
        val pixels = IntArray(scanWidth * height)
        image.getPixels(pixels, 0, scanWidth, left, top, scanWidth, height)
        var run = 0
        var badgeEnd = -1
        for (x in 0 until scanWidth) {
            val colored = (0 until height).count { y ->
                val pixel = pixels[y * scanWidth + x]
                maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) -
                    minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) >= 70
            }
            if (colored >= height / 5) {
                run++
                if (run >= height / 3) badgeEnd = x
            } else run = 0
        }
        if (badgeEnd < 0 || badgeEnd >= scanWidth - 1) return
        val start = (left + badgeEnd + 2).toFloat()
        val line = title.copy(polygon = listOf(OcrPoint(start, top.toFloat()), OcrPoint(right.toFloat(), top.toFloat()),
            OcrPoint(right.toFloat(), bottom.toFloat()), OcrPoint(start, bottom.toFloat())))
        val first = readOcrLine(engine, image, line, height.toFloat(), 0f, .24f, 1.35f)
        val second = readOcrLine(engine, image, line, height.toFloat(), 0f, .12f, 2f)
        RetailPaymentEvidence.corroboratedShop(title.text, first, second)?.let { name ->
            blocks[blocks.indexOf(title)] = title.copy(text = name, reread = true)
        }
    }

    internal fun corroboratedTitle(initial: String, firstRead: String?, secondRead: String?): String? {
        if (firstRead == null || secondRead == null) return null
        val original = canonical(initial)
        val first = canonical(firstRead)
        if (first != canonical(secondRead)) return null
        val name = original.substringBefore('（')
        val full = first.substringBefore('（')
        if (name.length < 2 || original.substringAfter('（', "") != first.substringAfter('（', "")) return null
        val start = full.indexOf(name)
        if (start < 0 || full.length - name.length !in 0..3) return null
        // The branch and all original name glyphs must survive intact and in order. Only accept
        // additional Han glyphs printed at either edge, where the full-page box can clip them.
        val added = full.take(start) + full.drop(start + name.length)
        return first.takeIf { added.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } }
    }

    private fun canonical(text: String) = text.trim().replace(branchGap, "").replace('(', '（').replace(')', '）')
}

internal suspend fun readOcrLine(engine: PaddleOCR, image: Bitmap, title: OcrTextBlock, h: Float,
    leftMargin: Float, verticalMargin: Float, zoom: Float, rightMargin: Float = .4f, horizontalStretch: Float = 1f,
    allowSmallYuanSuffix: Boolean = false): String? {
    currentCoroutineContext().ensureActive()
    val points = title.polygon
    val left = floor(points.minOf { it.x } - h * leftMargin).toInt().coerceAtLeast(0)
    val right = ceil(points.maxOf { it.x } + h * rightMargin).toInt().coerceAtMost(image.width)
    val top = floor(points.minOf { it.y } - h * verticalMargin).toInt().coerceAtLeast(0)
    val bottom = ceil(points.maxOf { it.y } + h * verticalMargin).toInt().coerceAtMost(image.height)
    val width = right - left
    val height = bottom - top
    if (width !in 20..1100 || height !in 6..185 || width < height) return null
    val crop = Bitmap.createBitmap(image, left, top, width, height)
    return try {
        val scale = minOf(zoom, 1400f / (width * horizontalStretch))
        val view = Bitmap.createScaledBitmap(crop, (width * scale * horizontalStretch).roundToInt(), (height * scale).roundToInt(), true)
        try {
            val parts = engine.recognize(view).results.sortedBy { it.box.points.minOf { p -> p.x } }
            if (parts.size !in 1..3 || parts.any { it.confidence !in .92f..1f }) return null
            if (!parts.zipWithNext().all { (a, b) ->
                    val first = a.box.points
                    val next = b.box.points
                    // A padded digit box can cover part of the much smaller trailing unit.
                    val allowance = if (allowSmallYuanSuffix && parts.size == 2 && b.text.trim() == "元")
                        (next.maxOf { it.x } - next.minOf { it.x }) * .5f else 0f
                    first.maxOf { it.x } <= next.minOf { it.x } + allowance &&
                        first.maxOf { it.y } > next.minOf { it.y } && next.maxOf { it.y } > first.minOf { it.y }
                }) return null
            val minLength = if (allowSmallYuanSuffix) 2 else 4
            parts.joinToString("") { it.text }.trim().takeIf { it.length in minLength..64 }
        } finally { if (view !== crop) view.recycle() }
    } catch (_: OCRError) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } finally { if (crop !== image) crop.recycle() }
}
