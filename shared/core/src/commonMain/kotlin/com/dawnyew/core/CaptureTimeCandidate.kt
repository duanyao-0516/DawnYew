package com.dawnyew.core

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.daysUntil
import kotlin.math.abs

/** Transient OCR evidence. A partial reading carries only the component(s) actually visible together. */
data class CaptureTimeCandidate(val date: String?, val time: String?, val source: CaptureTimeSource) {
    val value: String get() = listOfNotNull(date, time).joinToString("T")
    val label: String get() = "${source.label} · ${value.replace('T', ' ')}"

    /** Full date and minute printed on a labelled bill row. Store minute-precision values at :00. */
    val receiptMinute: Boolean get() = date?.length == 10 && time?.length == 5 &&
        source in setOf(CaptureTimeSource.TRANSACTION, CaptureTimeSource.CREATION, CaptureTimeSource.ORDER)

    /** Suggest a local civil timestamp for review. Neither the printed evidence nor its precision changes. */
    fun complete(referenceOccurrence: String): CaptureTimeCompletion? {
        if (date == null && time == null || !isValidOccurrence(referenceOccurrence)) return null
        val proposedDate = when (date?.length) {
            null -> referenceOccurrence.substring(0, 10)
            5 -> referenceOccurrence.take(4) + "-" + date
            10 -> date
            else -> return null
        }
        val proposedTime = when (time?.length) {
            null -> referenceOccurrence.substring(11)
            5 -> if (receiptMinute) "$time:00" else time + referenceOccurrence.substring(16)
            8 -> time
            else -> return null
        }
        val proposed = "${proposedDate}T${proposedTime}"
        if (!isValidOccurrence(proposed)) return null
        val generated = buildList {
            if (date == null || date.length == 5) add(CaptureTimePart.YEAR)
            if (date == null) addAll(listOf(CaptureTimePart.MONTH, CaptureTimePart.DAY))
            if (time == null) addAll(listOf(CaptureTimePart.HOUR, CaptureTimePart.MINUTE))
            if (time == null || time.length == 5) add(CaptureTimePart.SECOND)
        }
        return CaptureTimeCompletion(this, proposed, referenceOccurrence, generated)
    }
}

enum class CaptureTimeSource(val label: String) {
    TRANSACTION("账单交易时间"), CREATION("账单创建时间"), ORDER("下单时间"), GALLERY("相册显示时间"), SCREEN("画面其他时间"), CURRENT("当前时间"),
}

/** Review-only shortcut. The supplied local clock is read again when the user selects this option. */
fun currentTimeChoice(now: String): CaptureTimeCandidate =
    CaptureTimeCandidate(now.substringBefore('T'), now.substringAfter('T'), CaptureTimeSource.CURRENT)

fun List<CaptureTimeCandidate>.withCurrentTimeChoice(reference: String): List<CaptureTimeCandidate> {
    if (!isValidOccurrence(reference) || size > 1) return this
    val only = singleOrNull()?.complete(reference)?.occurrence
    if (only != null) {
        val reading = LocalDateTime.parse(only)
        val now = LocalDateTime.parse(reference)
        val seconds = reading.date.daysUntil(now.date) * 86400L +
            now.time.toSecondOfDay() - reading.time.toSecondOfDay()
        if (abs(seconds) < 86400L && only <= reference) return this
    }
    return this + currentTimeChoice(reference)
}

internal enum class CaptureTimePart(val label: String, val digits: IntRange) {
    YEAR("年", 0..3), MONTH("月", 5..6), DAY("日", 8..9),
    HOUR("时", 11..12), MINUTE("分", 14..15), SECOND("秒", 17..18),
}

class CaptureTimeCompletion internal constructor(
    val candidate: CaptureTimeCandidate,
    val occurrence: String,
    private val reference: String,
    private val generated: List<CaptureTimePart>,
) {
    val generatedRanges: List<IntRange> get() = generated.map { it.digits }
    val hint: String? get() = hintFor(occurrence)

    private fun retained(current: String): List<CaptureTimePart> {
        if (!isValidOccurrence(current)) return emptyList()
        return generated.filter { current.substring(it.digits) == occurrence.substring(it.digits) }
    }

    fun generatedRangesFor(current: String): List<IntRange> = retained(current).map { it.digits }

    fun hintFor(current: String): String? {
        val shown = retained(current)
        if (shown.isEmpty()) return null
        if (candidate.receiptMinute && shown == listOf(CaptureTimePart.SECOND))
            return "账单时间精确到分钟，秒按 00 保存。"
        val parts = shown.joinToString("、") { it.label }
        val warning = if (current > reference) "该时间晚于核对时刻，请核实实际日期。" else "请对照原图核对。"
        return "${parts}由本机时间补全。$warning"
    }
}
