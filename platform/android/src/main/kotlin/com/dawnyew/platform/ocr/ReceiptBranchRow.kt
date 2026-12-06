package com.dawnyew.platform.ocr

import android.graphics.Bitmap
import com.dawnyew.core.OcrTextBlock
import com.paddle.ocr.PaddleOCR
import kotlin.math.abs

/** Long branch names can lose interior glyphs when a full-page line is resized for recognition. */
internal object ReceiptBranchRow {
    private val title = Regex("""([^()（）]{2,40})[（(]([^()（）]{1,32}店)[)）]\s*[>›〉》]?""")

    suspend fun recover(engine: PaddleOCR, image: Bitmap, blocks: MutableList<OcrTextBlock>) {
        val target = target(blocks) ?: return
        val h = target.polygon.maxOf { it.y } - target.polygon.minOf { it.y }
        suspend fun read(verticalMargin: Float, stretch: Float) =
            readOcrLine(engine, image, target, h, leftMargin = .2f, verticalMargin = verticalMargin,
                zoom = .9f, rightMargin = .2f, horizontalStretch = stretch)
        val first = insertion(target.text, read(.37f, .45f)) ?: return
        if (insertion(target.text, read(.18f, .75f)) == first) {
            blocks[blocks.indexOf(target)] = target.copy(text = first, reread = true)
        }
    }

    internal fun target(blocks: List<OcrTextBlock>): OcrTextBlock? {
        val clear = blocks.filter { it.confidence in .85f..1f && it.polygon.size == 4 &&
            it.polygon.all { p -> p.x.isFinite() && p.y.isFinite() } }
        val payee = clear.singleOrNull { it.text.trim().trimEnd(':', '：') == "收款方" }
        val header = clear.singleOrNull { it.text.trim() == "商品费用" }
        if (payee == null && header == null) return null
        return clear.singleOrNull { row ->
            val h = row.polygon.maxOf { it.y } - row.polygon.minOf { it.y }
            h in 8f..110f && title.matches(row.text.trim()) &&
                (payee != null && PaymentScreenshotParser.sameRow(payee, row) ||
                    header != null && row.polygon.minOf { it.y } - header.polygon.maxOf { it.y } in 0f..3f * h &&
                    abs(row.polygon.minOf { it.x } - header.polygon.minOf { it.x }) <= h)
        }
    }

    /** Require an unchanged merchant and branch in order. Only extra Han characters from the pixels can enter the note. */
    internal fun insertion(original: String, read: String?): String? {
        val source = original.trim()
        val before = title.matchEntire(source) ?: return null
        val after = title.matchEntire(read?.trim() ?: return null) ?: return null
        if (before.groupValues[1].filterNot(Char::isWhitespace) != after.groupValues[1].filterNot(Char::isWhitespace)) return null
        val old = before.groupValues[2]
        val new = after.groupValues[2]
        if (new.length - old.length !in 1..3) return null
        var next = 0
        for (c in new) {
            if (next < old.length && c == old[next]) next++
            else if (Character.UnicodeScript.of(c.code) != Character.UnicodeScript.HAN) return null
        }
        if (next != old.length) return null
        val range = requireNotNull(before.groups[2]).range
        return source.replaceRange(range, new)
    }
}
