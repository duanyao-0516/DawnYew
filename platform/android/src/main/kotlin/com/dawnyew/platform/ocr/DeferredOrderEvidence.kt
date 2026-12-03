package com.dawnyew.platform.ocr

import com.dawnyew.core.deferredOrderPlatforms
import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock
import java.security.MessageDigest
import java.time.LocalDate

/** Fields from a pending order; none imply a completed payment. */
data class DeferredOrderEvidence(
    val expectedMinor: Long?, val merchant: String?, val orderReference: String?, val platform: String?,
    val accountScope: String?, val countdown: String?, val dueDate: String?, val orderedDate: String?,
) {
    internal companion object {
        private val relative = Regex("""((?:(?:[1-9]\d{0,2}|0)天(?:\d{1,2}(?:小时|时))?|(?:[1-9]\d{0,2}|0)(?:小时|时)|(?:[1-9]\d{0,2}|0)分钟)后)(?:将)?(?:自动|动)?扣款[：:]?\s*(.+)""")
        private val rmb = Regex("""(?:(?:人民币|[¥￥])\s*([0-9]+(?:\.\d{1,2})?)\s*元?|([0-9]+(?:\.\d{1,2})?)\s*元)""")
        private val amountLabel = Regex("""(?:预计(?:自动)?扣款(?:金额)?|待扣款金额)(?=[：:\s¥￥0-9]|$)[：:]?\s*(.*)""")
        private val dueLabel = Regex("""(?:预计(?:自动)?扣款(?:时间|日期)|自动扣款日期)[：:]?\s*(.*)""")
        private val orderedLabel = Regex("""(?:下单(?:时间|日期)|订单创建时间)[：:]?\s*(.*)""")
        private val merchantLabel = Regex("""(?:商户名称|商家名称|店铺名称)[：:]?\s*(.*)""")
        private val platformLabel = Regex("""订单平台[：:]?\s*(.*)""")
        private val referenceLabel = Regex("""(?:平台订单号|订单编号|订单号)[：:]?\s*(.*)""")
        private val accountLabel = Regex("""平台(?:账户|账号)ID[：:]?\s*(.*)""")
        private val date = Regex("""(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?""")
        private val foreign = Regex("""美元|港元|港币|日元|欧元|英镑|美金|外币|USD|HKD|JPY|EUR|GBP|[$€£]""", RegexOption.IGNORE_CASE)
        private fun digest(raw: String) = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).toHexString()
        private fun day(value: String?): String? {
            val parts = value?.let(date::matchEntire)?.groupValues ?: return null
            return runCatching { LocalDate.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt()).toString() }.getOrNull()
        }

        fun read(blocks: List<OcrTextBlock>): DeferredOrderEvidence {
            val clear = blocks.filter { it.confidence in .90f..1f }
            fun rowValue(row: OcrTextBlock, label: Regex): String? {
                if (row !in clear) return null
                val inline = label.matchEntire(row.text.trim())!!.groupValues[1].trim()
                val adjacent = blocks.filter { PaymentScreenshotParser.sameRow(row, it) }
                return if (inline.isNotEmpty()) inline.takeIf { adjacent.isEmpty() }
                else adjacent.singleOrNull()?.takeIf { it in clear }?.text?.trim()
            }
            fun value(label: Regex): String? = blocks.singleOrNull { label.matches(it.text.trim()) }?.let { rowValue(it, label) }
            val timedRows = blocks.mapNotNull { row -> relative.matchEntire(row.text.trim())?.let { row to it } }
            val money = timedRows.map { (row, match) -> match.groupValues[2].takeIf { row in clear } } +
                blocks.filter { amountLabel.matches(it.text.trim()) }.map { rowValue(it, amountLabel) }
            val amounts = money.map { raw -> raw?.let(rmb::matchEntire)?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty)
                ?.let { runCatching { Money.parse(it) }.getOrNull() } }
            val hasForeign = blocks.any { foreign.containsMatchIn(it.text) }
            val platform = value(platformLabel)?.takeIf(deferredOrderPlatforms::contains)
            return DeferredOrderEvidence(
                amounts.distinct().singleOrNull()?.takeUnless { hasForeign },
                value(merchantLabel)?.takeIf { it.length in 2..80 && it.none(Char::isISOControl) },
                value(referenceLabel)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{8,64}")) }?.let(::digest), platform,
                value(accountLabel)?.takeIf { platform != null && it.matches(Regex("[A-Za-z0-9_-]{6,64}")) }?.let(::digest),
                timedRows.singleOrNull()?.takeIf { it.first in clear }?.second?.groupValues?.get(1), day(value(dueLabel)), day(value(orderedLabel)),
            )
        }
    }
}
