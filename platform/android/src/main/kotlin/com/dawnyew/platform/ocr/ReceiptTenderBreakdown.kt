package com.dawnyew.platform.ocr

import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock

/** Currency and voucher components printed by a checkout terminal. */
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
        private val tableColumns = setOf("商品名称", "品名", "单价", "数量", "小计")
        private val shopLabel = Regex("""(?:门店|店名|收银员)\s*[:：].+""")
        private val terminalLabel = Regex("""终端(?:编号|号)\s*[:：]?.*""")
        private val invoice = Regex("""开票金额\s*[（(]\s*(?:用户|顾客)实付\s*[)）]\s*[:：]?\s*""")
        private val merchantNet = Regex("""商户实收(?:金额)?\s*[:：]?\s*""")

        fun hasItemTable(blocks: List<OcrTextBlock>): Boolean {
            val trusted = blocks.filter { it.confidence in .85f..1f }.map { it.text.trim() }
            return trusted.any { shopLabel.matches(it) } && trusted.toSet().intersect(tableColumns).size >= 2
        }

        /** Customer amount on a POS slip must agree with the separately printed merchant net. */
        fun customerInvoice(blocks: List<OcrTextBlock>): ReceiptTenderBreakdown? {
            if (blocks.none { it.confidence in .85f..1f && terminalLabel.matches(it.text.trim()) } ||
                blocks.none { invoice.matchAt(it.text.trim(), 0) != null }) return null
            val area = mutableSetOf<OcrTextBlock>()
            fun readField(label: Regex): Long? {
                val anchor = blocks.singleOrNull { label.matchAt(it.text.trim(), 0) != null } ?: return null
                area += anchor
                val inline = anchor.text.trim().replaceFirst(label, "").trim()
                val row = blocks.filter { PaymentScreenshotParser.sameRow(anchor, it) && it.text.isNotBlank() }
                area += row
                if (anchor.confidence !in .85f..1f) return null
                val amount = if (inline.isEmpty()) row.singleOrNull()?.takeIf { it.confidence in .85f..1f }?.text?.trim()
                    else inline.takeIf { row.isEmpty() }
                return amount?.let { changeAmount.matchEntire(it) }?.let { value(it.groupValues[1]) }?.takeIf { it > 0 }
            }
            val buyer = readField(invoice)
            val merchant = readField(merchantNet)
            return ReceiptTenderBreakdown(buyer?.takeIf { it == merchant }, area)
        }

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
