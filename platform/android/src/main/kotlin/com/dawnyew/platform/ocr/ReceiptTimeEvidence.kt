package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureTimeCandidate
import com.dawnyew.core.CaptureTimeSource
import com.dawnyew.core.OcrTextBlock
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/** One printed reading per candidate. No timestamp is assembled from separate OCR regions. */
internal object ReceiptTimeEvidence {
    private val payment = Regex("""(?:交易|支付|付款|扣款|收款|入账|到账)(?:时间|日期)""")
    private val creation = Regex("""(?:账单)?创建时间""")
    private val orderTime = Regex("""^下单时间(?:[:：\s]|$)""")
    private val printedTimeLabel = Regex("""^(?:交易|支付|付款|扣款|收款|入账|到账)(?:时间|日期)\s*[:：]?\s*|^(?:(?:账单)?创建时间|下单时间)\s*[:：]?\s*""")
    private val photo = Regex("""(?:截图|拍摄|照片|相片|图片|保存|修改)(?:时间|日期)""")
    private val galleryTool = Regex("""^(?:发送|分享|编辑|收藏|删除|更多|详情)(?:[\s·|]+(?:发送|分享|编辑|收藏|删除|更多|详情))*$""")
    private val albumDay = Regex("""20\d{2}年\d{1,2}月\d{1,2}日""")
    private val albumSource = Regex("""\d{1,2}[:：]\d{2}\s*[|｜]\s*[\p{L}\p{N}· ]{1,20}""")
    private val receiptHeading = Regex("""^[<〈‹←《\s]*(?:账单详情|交易详情|支付详情|订单详情)$""")
    private val calendar = """(?:(20\d{2})[-./年])?(\d{1,2})[-./月](\d{1,2})日?"""
    private val clock = """(\d{1,2}):(\d{2})(?::(\d{2}))?"""
    private val reading = Regex("""(?<![\d:./-])(?:$calendar(?:\s*[T ]?\s*$clock)?|$clock)(?![\d:.])""")
    private val statusClock = Regex("""^\d{1,2}:\d{2}(?:\s*[^\d:]{1,4}|\s+[\dA-Za-z]{1,2})?$""")
    private val clockWithIcon = Regex("""^\d{1,2}:\d{2}\s*[^\d\s:]$""")
    private val serviceClock = Regex("""送达|配送时间|营业|营业至|计费时段|时段费|有效期|到期时间|可用时间""")
    private val clockRange = Regex("""\d{1,2}:\d{2}\s*[-~～—至]\s*\d{1,2}:\d{2}""")
    private val joined = Regex("""(20\d{2})年(\d{2})月?(\d{2})(\d{2}:\d{2}:\d{2})""")

    fun galleryRegions(blocks: List<OcrTextBlock>): Set<OcrTextBlock> {
        val trustworthy = blocks.filter { it.confidence in .85f..1f }
        val photoLabel = trustworthy.filter { photo.containsMatchIn(it.text) }
        val tools = trustworthy.filter { galleryTool.matches(it.text.trim()) }.joinToString(" ") { it.text }
        val hasTools = ("编辑" in tools || "分享" in tools || "发送" in tools) &&
            listOf("发送", "分享", "编辑", "收藏", "删除", "更多", "详情").count { it in tools } >= 2
        // A title locates the boundary of the photo; it never supplies money, direction or a time.
        // Real gallery downsampling can depress the title's OCR score while the field label remains clear.
        val hasPaymentLabel = blocks.any { it.confidence in .95f..1f && payment.matches(it.text.trim().trimEnd(':', '：')) }
        val titleThreshold = if (hasTools && hasPaymentLabel) .80f else .85f
        val receiptTop = blocks.filter { it.confidence in titleThreshold..1f && receiptHeading.matches(it.text.trim()) && it.polygon.size == 4 }
            .map { b -> b.polygon.minOf { it.y } }.singleOrNull()
        val header = if (hasTools) albumHeader(trustworthy) else emptySet()
        return blocks.filterTo(mutableSetOf()) { b ->
            b in header || photo.containsMatchIn(b.text) || photoLabel.any { PaymentScreenshotParser.sameRow(it, b) } ||
                hasTools && receiptTop != null && b.polygon.isNotEmpty() && b.polygon.maxOf { it.y } < receiptTop &&
                reading.matchEntire(b.text.trim())?.groupValues?.get(2)?.isNotEmpty() == true
        }
    }

    /** Xiaomi Gallery prints the album date directly above “time | source app” even when
     * its toolbar covers the receipt title. Keep both readings available for manual review. */
    private fun albumHeader(blocks: List<OcrTextBlock>): Set<OcrTextBlock> {
        val positioned = blocks.filter { it.polygon.size == 4 && it.polygon.all { p -> p.x.isFinite() && p.y.isFinite() } }
        val source = positioned.singleOrNull { albumSource.matches(it.text.trim()) } ?: return emptySet()
        val top = source.polygon.minOf { it.y }
        val left = source.polygon.minOf { it.x }
        val first = positioned.minOf { it.polygon.minOf { p -> p.y } }
        val last = positioned.maxOf { it.polygon.maxOf { p -> p.y } }
        if (top > first + (last - first) / 3) return emptySet()
        val day = positioned.singleOrNull { block ->
            if (!albumDay.matches(block.text.trim())) return@singleOrNull false
            val bottom = block.polygon.maxOf { it.y }
            val height = bottom - block.polygon.minOf { it.y }
            height > 0f && top - bottom in (-height / 4)..height &&
                kotlin.math.abs(left - block.polygon.minOf { it.x }) <= height
        } ?: return emptySet()
        return setOf(day, source)
    }

    fun collect(
        blocks: List<OcrTextBlock>, gallery: Set<OcrTextBlock>, geometry: List<OcrTextBlock> = blocks,
    ): List<CaptureTimeCandidate> {
        val labels = blocks.filter { it.confidence in .85f..1f }
        fun source(block: OcrTextBlock): CaptureTimeSource {
            val candidates = labels.filter { it === block || PaymentScreenshotParser.sameRow(it, block) }
            if (candidates.any { payment.containsMatchIn(it.text) }) return CaptureTimeSource.TRANSACTION
            if (candidates.any { creation.containsMatchIn(it.text) }) return CaptureTimeSource.CREATION
            if (candidates.any { orderTime.containsMatchIn(it.text.trim()) }) return CaptureTimeSource.ORDER
            return if (block in gallery) CaptureTimeSource.GALLERY else CaptureTimeSource.SCREEN
        }
        // A phone status bar includes a clock at the upper left and system symbols far to its right.
        // Inspect the bounds of the actual screenshot content so clocks on the route card remain selectable.
        val positioned = geometry.take(OcrResourceLimits.MAX_TEXT_BLOCKS * 2).filter { it.polygon.size == 4 && it.polygon.all { p -> p.x.isFinite() && p.y.isFinite() } }
        val right = positioned.maxOfOrNull { it.polygon.maxOf { p -> p.x } } ?: 0f
        fun isStatusClock(block: OcrTextBlock, value: String): Boolean {
            if (block.polygon.size != 4 || !statusClock.matches(value) || right <= 0f) return false
            val bottom = block.polygon.maxOf { it.y }
            val top = block.polygon.minOf { it.y }
            val height = bottom - top
            if (top < 0 || height <= 0 || block.polygon.maxOf { it.x } >= right * .43f) return false
            val rightCells = positioned.filter { it.polygon.minOf { p -> p.x } > right * .50f &&
                PaymentScreenshotParser.sameRow(block, it) }
            if (top < height * 2) return clockWithIcon.matches(value) || rightCells.isNotEmpty()
            // A gallery may add a second system bar above the screenshot. Accept the inner
            // clock only above readable receipt content, beside compact connectivity/battery glyphs.
            return top < height * 4.5f && rightCells.any { cell ->
                val glyphs = cell.text.trim()
                val han = glyphs.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
                glyphs.length <= 8 && (han == 0 || han == 1 && cell.confidence < .85f && glyphs.count(Char::isDigit) >= 2)
            } && positioned.none { it.polygon.maxOf { p -> p.y } < top && it.confidence >= .85f &&
                it.text.count { c -> Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN } >= 2 }
        }
        return blocks.filter { it.confidence in .80f..1f }.flatMap { block ->
            val type = source(block)
            val original = block.text.trim().replaceFirst(printedTimeLabel, "").replace('：', ':').trim()
            if (type == CaptureTimeSource.SCREEN && (isStatusClock(block, original) ||
                    serviceClock.containsMatchIn(original) || clockRange.containsMatchIn(original)))
                return@flatMap emptyList()
            val text = if (type == CaptureTimeSource.TRANSACTION || type == CaptureTimeSource.CREATION || type == CaptureTimeSource.ORDER)
                joined.replace(original, "$1-$2-$3 $4") else original
            // A decimal amount such as 36.60 is not a month/day. Partial dates require an explicit Chinese month.
            reading.findAll(text).mapNotNull { m ->
                val (year, month, day, h, min, sec, otherH, otherMin, otherSec) = m.destructured
                if (month.isNotEmpty() && year.isEmpty() && '月' !in m.value) return@mapNotNull null
                val date = if (month.isEmpty()) null else runCatching {
                    val d = LocalDate.of(year.ifEmpty { "2000" }.toInt(), month.toInt(), day.toInt())
                    if (year.isEmpty()) d.toString().substring(5) else d.toString()
                }.getOrNull() ?: return@mapNotNull null
                val hour = h.ifEmpty { otherH }
                val time = if (hour.isEmpty()) null else runCatching {
                    val seconds = sec.ifEmpty { otherSec }
                    val t = LocalTime.of(hour.toInt(), min.ifEmpty { otherMin }.toInt(), seconds.ifEmpty { "0" }.toInt())
                    String.format(Locale.ROOT, "%02d:%02d", t.hour, t.minute) +
                        if (seconds.isEmpty()) "" else String.format(Locale.ROOT, ":%02d", t.second)
                }.getOrNull() ?: return@mapNotNull null
                CaptureTimeCandidate(date, time, type)
            }.toList()
        }.sortedBy { it.source.ordinal }.distinctBy { it.value }
    }
}
