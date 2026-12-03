package com.dawnyew.core

/** Transient OCR evidence. A partial reading carries only the component(s) actually visible together. */
data class CaptureTimeCandidate(val date: String?, val time: String?, val source: CaptureTimeSource) {
    val value: String get() = listOfNotNull(date, time).joinToString("T")
    val label: String get() = "${source.label} · ${value.replace('T', ' ')}"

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
            5 -> time + referenceOccurrence.substring(16)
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
    TRANSACTION("账单交易时间"), CREATION("账单创建时间"), ORDER("下单时间"), GALLERY("相册显示时间"), SCREEN("画面其他时间"),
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
        val parts = shown.joinToString("、") { it.label }
        val warning = if (current > reference) "该时间晚于核对时刻，请核实实际日期。" else "请对照原图核对。"
        return "${parts}由本机时间补全。$warning"
    }
}
