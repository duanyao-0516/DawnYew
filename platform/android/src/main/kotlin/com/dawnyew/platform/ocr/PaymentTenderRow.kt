package com.dawnyew.platform.ocr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import com.paddle.ocr.PaddleOCR
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Rereads a clipped immediate-payment method from its own field, excluding the navigation arrow. */
internal object PaymentTenderRow {
    suspend fun recover(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val original = PaymentTenderField.clippedTender(blocks) ?: return
        val points = original.polygon
        if (image.config == Bitmap.Config.HARDWARE || points.size != 4 || points.any { !it.x.isFinite() || !it.y.isFinite() }) return
        val left = floor(points.minOf { it.x }).toInt().coerceAtLeast(0)
        val right = ceil(points.maxOf { it.x }).toInt().coerceAtMost(image.width)
        val top = floor(points.minOf { it.y }).toInt().coerceAtLeast(0)
        val bottom = ceil(points.maxOf { it.y }).toInt().coerceAtMost(image.height)
        val height = bottom - top
        val width = right - left
        if (height !in 8..110 || width !in height..800) return

        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, left, top, width, height)
        val lightBackground = Color.green(pixels.first()) > 160
        fun ink(x: Int, y: Int): Boolean {
            val pixel = pixels[y * width + x]
            return if (lightBackground) maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) < 140
            else minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 160
        }
        val columns = BooleanArray(width) { x -> (0 until height).count { y -> ink(x, y) } >= 2 }
        val textEnd = if (original.text.trim().lastOrNull() in setOf('>', '›', '〉'))
            arrowBoundary(columns, height) ?: return else width
        val firstColumn = (0 until textEnd).firstOrNull { columns[it] } ?: return
        val lastColumn = (0 until textEnd).last { columns[it] }
        val rows = (0 until height).filter { y -> (firstColumn..lastColumn).any { x -> columns[x] && ink(x, y) } }
        val glyphs = Rect(left + firstColumn, top + rows.first(), left + lastColumn + 1, top + rows.last() + 1)
        if (glyphs.height() < 6 || glyphs.width() < 2 * glyphs.height()) return

        // The detector includes a variable amount of whitespace at different gallery scales.
        // Anchor both reads to the printed glyphs so neither the arrow nor an adjacent row is decoded.
        suspend fun read(padding: Float, zoom: Float, stretch: Float): String? {
            val h = glyphs.height().toFloat()
            val x0 = maxOf(0, glyphs.left - (h * .45f).roundToInt()).toFloat()
            val x1 = minOf(left + textEnd, glyphs.right + (h * .15f).roundToInt()).toFloat()
            val dy = (h * padding).roundToInt()
            val y0 = (glyphs.top - dy).coerceAtLeast(0).toFloat()
            val y1 = (glyphs.bottom + dy).coerceAtMost(image.height).toFloat()
            val line = original.copy(polygon = listOf(OcrPoint(x0, y0), OcrPoint(x1, y0), OcrPoint(x1, y1), OcrPoint(x0, y1)))
            return readOcrLine(engine, image, line, h, 0f, 0f, zoom, rightMargin = 0f, horizontalStretch = stretch)
        }
        val first = read(.25f, 1f, 1.3f) ?: return
        val second = read(.5f, 2f, 1.6f)
        val name = PaymentTenderField.corroboratedTender(original.text, first, second) ?: return
        blocks[blocks.indexOf(original)] = original.copy(text = name, confidence = .92f, reread = true)
    }

    private fun arrowBoundary(ink: BooleanArray, height: Int): Int? {
        // The rightmost narrow ink component must be separated from the text by a blank gap.
        val edge = ink.indexOfLast { it }
        if (edge < 0) return null
        var start = edge
        while (start > 0 && ink[start - 1]) start--
        if (edge - start + 1 !in 2..(height / 2)) return null
        var previous = start - 1
        while (previous >= 0 && !ink[previous]) previous--
        if (previous < ink.size / 2 || start - previous < maxOf(2, height / 8)) return null
        return (previous + start + 1) / 2
    }
}
