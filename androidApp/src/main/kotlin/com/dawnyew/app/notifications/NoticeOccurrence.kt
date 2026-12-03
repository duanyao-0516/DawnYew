package com.dawnyew.app.notifications

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

internal object NoticeOccurrence {
    private val label = Regex("""(?:交易|扣款|扣费|支付|付款|到账|入账|消费|收款|转账|退款|还款)(?:日期|时间|时刻)\s*[:为]?\s*""")
    private val metadata = Regex("""通知(?:日期|时间)|(?:消息|发送|发出|推送|账单|申请|下单|发起|创建|统计|余额更新|原交易)(?:日期|时间)|北京时间以外""")
    private val embedded = Regex("""(?:于|在)\s*(?=\d{4}[-/.年]|\d{1,2}:)""")
    private val movement = Regex("""交易|消费|扣款|支付|收入|支出|入账|到账|转账|还款|存入|扣收""")
    private val date = Regex("""(?<!\d)(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?!\d)""")
    private val time = Regex("""(?<![\d:])(\d{1,2}):(\d{2})(?::(\d{2}))?(?![\d:.])""")
    private val zone = Regex("""(?:UTC|GMT|时区|美东时间|当地时间|\dZ\b|\d\s*[+-]\d{2}:?\d{2})""", RegexOption.IGNORE_CASE)
    private val partialDate = Regex("""\d{1,2}[-月/]\d{1,2}日?""")
    private val leadingTimestamp = Regex("""^(?:\d{4}[-/.年]|\d{1,2}:|\d{1,2}[-月/]\d{1,2})""")

    fun read(clauses: List<String>): Pair<String?, String?> {
        val days = mutableSetOf<String>()
        val clocks = mutableSetOf<String>()
        for (clause in clauses) {
            if (metadata.containsMatchIn(clause)) continue
            val field = label.find(clause) ?: embedded.find(clause)?.takeIf { movement.containsMatchIn(clause) } ?: continue
            val value = clause.substring(field.range.last + 1).trim()
            if (!leadingTimestamp.containsMatchIn(value)) continue
            if (zone.containsMatchIn(value)) return null to null
            val day = date.find(value)
            val clock = time.find(value)
            // An invalid explicit date invalidates its attached time too.
            try {
                if (day != null) {
                    val (y, m, d) = day.destructured
                    days += LocalDate.of(y.toInt(), m.toInt(), d.toInt()).toString()
                } else if (value.firstOrNull()?.isDigit() == true && clock == null && !partialDate.containsMatchIn(value)) continue
                if (clock != null) {
                    val (h, m, s) = clock.destructured
                    val local = LocalTime.of(h.toInt(), m.toInt(), s.ifEmpty { "0" }.toInt())
                    val hhmm = String.format(Locale.ROOT, "%02d:%02d", local.hour, local.minute)
                    clocks += if (s.isEmpty()) hhmm else "$hhmm:%02d".format(Locale.ROOT, local.second)
                }
            } catch (_: DateTimeException) {
                return null to null
            }
            if (date.findAll(value).count() > 1 || time.findAll(value).count() > 1) return null to null
        }
        if (days.size > 1) return null to null
        return days.singleOrNull() to clocks.singleOrNull()
    }
}
