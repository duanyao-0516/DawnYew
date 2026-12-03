package com.dawnyew.platform.ocr

import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock

/** Currency and voucher components printed by a checkout terminal. The payer's perspective is unknown. */
internal data class ReceiptTenderBreakdown(val netMinor: Long?, val row: Set<OcrTextBlock>) {
    companion object {
        private val heading = Regex("""^(?:支付|付款|结算)(?:明细|构成)?\s*[:：]\s*""")
        private val received = Regex("""^(?:实收(?:款|金额)?|实际收款)\s*[:：]?""")
        private val change = Regex("""(?:^|(?<=[\d元])\s+)(?:找零|应找)(?:金额)?\s*[:：]?\s*""")
        private const val NUMBER = """(?:0|[1-9]\d{0,8})(?:\.\d{1,2})?"""
        private val entry = Regex("""([^:：￥¥\d]{1,16}?)\s*[:：]?\s*(?:(?:人民币|[￥¥])\s*($NUMBER)元?|($NUMBER)元)""")
        private val changeAmount = Regex("""(?:人民币|[￥¥])?\s*($NUMBER)\s*元?""")
        private val currency = Regex("""(?:数字人民币|现金|现钞|(?:银联)?银行卡|信用卡|借记卡|银联|云闪付|微信|支付宝|银行转账)(?:支付|收款)?""")
        private val nonCash = Regex("""(?:积分|优惠券|代金券|折扣券|红包)(?:抵现|抵扣|抵用|优惠)?""")

        fun read(blocks: List<OcrTextBlock>): ReceiptTenderBreakdown? {
            if (blocks.none { received.containsMatchIn(it.text.trim()) }) return null
            val headers = blocks.filter { heading.containsMatchIn(it.text.trim()) }
            val changes = blocks.filter { change.containsMatchIn(it.text.trim()) }
            if (headers.isEmpty()) return if (changes.isEmpty()) null else ReceiptTenderBreakdown(null, emptySet())
            val header = headers.singleOrNull() ?: return ReceiptTenderBreakdown(null, headers.toSet())
            val row = listOf(header) + blocks.filter { PaymentScreenshotParser.sameRow(header, it) }
                .sortedBy { it.polygon.minOf { point -> point.x } }
            val text = row.joinToString(" ") { it.text.trim() }.replaceFirst(heading, "")
            val entries = text.split(',', '，', '、', ';', '；', '|').map(String::trim)
            if (changes.isEmpty() && entries.size == 1) return null
            val area = row.toSet()
            if (row.any { it.confidence !in .85f..1f }) return ReceiptTenderBreakdown(null, area)
            var funds = 0L
            var cash = 0L
            for (part in entries) {
                val item = entry.matchEntire(part) ?: return ReceiptTenderBreakdown(null, area)
                val channel = item.groupValues[1].trim()
                val minor = value(item.groupValues[2].ifEmpty { item.groupValues[3] }) ?: return ReceiptTenderBreakdown(null, area)
                if (nonCash.matches(channel)) continue
                if (!currency.matches(channel)) return ReceiptTenderBreakdown(null, area)
                funds += minor
                if (channel.startsWith("现金") || channel.startsWith("现钞")) cash += minor
            }
            var cashChange = 0L
            if (changes.isNotEmpty()) {
                val block = changes.singleOrNull()?.takeIf { it.confidence in .85f..1f } ?: return ReceiptTenderBreakdown(null, area)
                val raw = block.text.trim().split(change, limit = 2).last().trim().ifEmpty {
                    blocks.singleOrNull { PaymentScreenshotParser.sameRow(block, it) && it.confidence in .85f..1f }?.text?.trim().orEmpty()
                }
                cashChange = changeAmount.matchEntire(raw)?.let { value(it.groupValues[1]) } ?: return ReceiptTenderBreakdown(null, area)
            }
            return ReceiptTenderBreakdown((funds - cashChange).takeIf { it in 1..Money.MAX && cashChange <= cash }, area)
        }

        private fun value(text: String): Long? = if (text == "0" || text == "0.0" || text == "0.00") 0L
            else runCatching { Money.parse(text) }.getOrNull()
    }
}
