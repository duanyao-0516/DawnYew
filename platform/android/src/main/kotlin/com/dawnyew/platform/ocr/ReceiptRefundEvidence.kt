package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureTimeCandidate
import com.dawnyew.core.OcrTextBlock

/** Evidence for a buyer's separate refund receipt. Linking an expense is a review decision. */
internal class ReceiptRefundEvidence(
    val merchant: String?, val product: String?, private val progressMinutes: List<String>,
) {
    fun supportsTime(candidate: CaptureTimeCandidate): Boolean {
        val minute = candidate.time?.take(5) ?: return false
        val day = candidate.date?.takeLast(5) ?: return false
        return progressMinutes.all { it == day + minute }
    }

    companion object {
        private val status = setOf("退款成功", "退款已到账", "退款到账")
        private val billTitle = setOf("账单详情", "交易详情", "退款详情")
        // At gallery scale the recognizer can join the left-pointing navigation chevron to the title.
        private val backChevrons = setOf('<', '＜', '‹', '〈', '←', 'く')
        private fun isBillTitle(text: String) = text in billTitle ||
            (text.firstOrNull() in backChevrons && text.drop(1) in billTitle)
        private val otherTransaction = Regex("""部分退款|原(?:订单|交易)(?:金额|实付)|原支付金额|退给|退款给|(?:向|退[至到])(?:对方|买家|顾客|客户)|退款支出|商家后台|退款(?:中|处理中|申请|失败|关闭)|银行处理失败|未到账|待到账|待退款|已撤销""")
        private val progressStep = Regex("""退款进度|提交银(?:行)?处理|(?:银行|退款)(?:已)?(?:处理中|受理中|已受理|待入账)""")
        private val finishedStep = setOf("银行处理成功", "银行已入账", "退款已入账", "已退回银行卡", "已退回原支付账户")
        private val destination = Regex("""[\p{IsHan}]{0,14}(?:信用卡|借记卡|储蓄卡|银行卡)|[\p{IsHan}]{1,16}卡[（(]\d{4}[）)]|(?:支付宝|微信|账户|钱包)?余额|零钱(?:通)?""")
        private val shortDate = Regex("""(\d{2}-\d{2})\s*(\d{2}[:：]\d{2})(?::\d{2})?""")
        private val amountCell = Regex("""[+−-]?(?:[￥¥]|人民币)?\d+(?:[.,]\d+)*元?""")

        fun read(blocks: List<OcrTextBlock>, amount: OcrTextBlock): ReceiptRefundEvidence? {
            fun OcrTextBlock.clean() = text.filterNot(Char::isWhitespace).trimEnd('>', '›', '〉')
            fun OcrTextBlock.clear() = confidence in .85f..1f
            val succeeded = blocks.singleOrNull { it.clear() && it.clean() in status } ?: return null
            if (!PaymentScreenshotParser.nearbyBelow(amount, succeeded)) return null
            if (blocks.none { it.clear() && isBillTitle(it.clean()) }) return null
            val rest = blocks - succeeded
            if (ReceiptSettlementEvidence.classify(rest).state != ReceiptSettlementState.UNKNOWN) return null
            val progress = rest.filter { progressStep.matches(it.clean()) }
            if (progress.isNotEmpty()) {
                // The platform can report success before the bank posts the refund. Only a later
                // completed bank step supersedes the pending steps on that timeline.
                val finished = rest.singleOrNull { it.clear() && it.clean() in finishedStep } ?: return null
                val finalTop = finished.polygon.minOfOrNull { it.y } ?: return null
                if (progress.any { step ->
                    step.polygon.maxOfOrNull { it.y }?.let { it > finalTop } != false &&
                        !PaymentScreenshotParser.sameRow(step, finished)
                }) return null
            }
            if (blocks.any { row ->
                    val text = row.clean()
                    val plausiblePrice = row.clear() || text.any { !it.isDigit() } ||
                        PaymentScreenshotParser.sameRow(row, amount) || PaymentScreenshotParser.sameRow(amount, row)
                    otherTransaction.containsMatchIn(text) || ReceiptSettlementEvidence.isDirectionalStatus(text) ||
                        (row !== amount && plausiblePrice && amountCell.matches(text))
                }) return null
            val fields = blocks.filter { it.clear() }
            fun field(label: String): String? {
                val key = fields.singleOrNull { it.clean().trimEnd('：', ':') == label } ?: return null
                return fields.singleOrNull { PaymentScreenshotParser.sameRow(key, it) }?.text?.trim()
            }
            if (field("关联记录")?.trimEnd('>', '›', '〉')?.trim() != "查看原账单") return null
            val instrument = field("退款方式")?.filterNot(Char::isWhitespace)?.trimEnd('>', '›', '〉') ?: return null
            if (!destination.matches(instrument)) return null
            val merchant = fields.filter { PaymentScreenshotParser.nearbyBelow(it, amount) }.map { it.text.trim() }
                .singleOrNull { it.length in 2..80 && it.any(Char::isLetter) && it !in billTitle && it !in status }
            val product = field("商品说明")?.takeIf { it.length in 2..120 }
            val minutes = blocks.mapNotNull { shortDate.matchEntire(it.text.trim())?.let { hit ->
                hit.groupValues[1] + hit.groupValues[2].replace('：', ':')
            } }
            return ReceiptRefundEvidence(merchant, product, minutes)
        }
    }
}
