package com.dawnyew.platform.ocr

import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock

/** Reread a damaged payment-method cell only when it belongs to a receipt with an explicit paid row. */
internal object PaymentTenderField {
    private val immediate = setOf("银行卡支付", "微信支付", "支付宝支付", "京东支付", "余额支付", "数字人民币支付", "云闪付支付")
    private val method = Regex("""(?:支付|付款)方式[:：]?""")
    private val orderId = Regex("""(?:订单编号|订单号)[:：]?(?:\d{8,32}(?:[|丨｜]?复制)?)?""")
    private fun tenderName(text: String) = text.filterNot(Char::isWhitespace).trimEnd('>', '›', '〉')

    private fun consistent(original: String, confirmed: String): Boolean {
        if (original == confirmed) return true
        if (confirmed.length - original.length !in 1..2 || original.length < 3) return false
        var matched = 0
        for (letter in confirmed) if (original.getOrNull(matched) == letter) matched++
        return matched == original.length
    }

    fun clippedTender(blocks: List<OcrTextBlock>): OcrTextBlock? {
        val label = blocks.singleOrNull { it.confidence in .85f..1f && method.matches(it.text.trim()) } ?: return null
        val value = blocks.singleOrNull { PaymentScreenshotParser.sameRow(label, it) } ?: return null
        val original = tenderName(value.text)
        if (value.confidence !in .70f..1f || original in immediate && value.confidence >= .85f ||
            immediate.none { consistent(original, it) }) return null
        if (blocks.none { it.confidence in .85f..1f && orderId.matches(it.text.filterNot(Char::isWhitespace)) }) return null
        return value.takeIf { ReceiptAmountEvidence.read(blocks).source == ReceiptAmountEvidence.Source.PAID }
    }

    fun corroboratedTender(original: String, first: String?, second: String?): String? {
        val confirmed = first?.let(::tenderName) ?: return null
        return confirmed.takeIf { it in immediate && second?.let(::tenderName) == it && consistent(tenderName(original), it) }
    }
}
