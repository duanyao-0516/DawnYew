package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrTextBlock
import kotlin.math.abs

/** Reads a purchased item from its receipt field or order row. A product never establishes a payment. */
internal object ReceiptProductEvidence {
    private val quantity = Regex("""数量\s*[×xX]\s*[1-9]\d{0,2}(?:\s*[,，]\s*(.{1,30}))?""")
    private val price = Regex("""[¥￥]\s*(?:0|[1-9]\d{0,9})(?:\.\d{1,2})?""")
    private val portion = Regex("""[×xX]\s*[1-9]\d{0,2}\s*份""")
    private val productField = Regex("""商品(?:名称|说明)?(?:\s*[:：]\s*(.*))?""")
    private val endOfReceipt = Regex("""(?:商户全称|收款方全称|对方账户|收单机构|支付方式|付款方式|交易单号)[：:]?""")
    private val ellipsis = Regex("""(?:\.{2,}|…+|。{2,})$""")
    private val unsafeText = Regex("""(?:\d[\s-]?){7}|[*＊]{2}|https?://|收货(?:人|地址)|手机号码?|联系电话|订单(?:号|编号)|快递(?:单号)?|交易(?:单号|快照)|优惠券|红包|申请退款|退货|立即领取|支付方式""")

    fun read(blocks: List<OcrTextBlock>, retail: RetailPaymentEvidence?, order: StoreOrderEvidence.Order?): String? {
        val lines = blocks.filter { it.polygon.size == 4 && it.polygon.all { p -> p.x.isFinite() && p.y.isFinite() } &&
            it.height > 0f && it.right > it.left }
        return when {
            retail != null -> retailItem(lines, retail)
            order != null -> diningItem(lines, order)
            else -> receiptField(lines)
        }
    }

    private fun retailItem(lines: List<OcrTextBlock>, retail: RetailPaymentEvidence): String? {
        if (!retail.shoppingOrder || retail.amount == null) return null
        val store = lines.singleOrNull { it.clear && it.text.trim().trimEnd('>', '›', '〉').trim() == "进店" } ?: return null
        val summary = retail.summary.firstOrNull()?.takeIf { it in lines } ?: return null
        val card = lines.filter { it.top >= store.bottom && it.bottom <= summary.top }
        val itemPrice = card.singleOrNull { it.text.trim().startsWith("到手") &&
            price.matches(it.text.trim().removePrefix("到手").trim()) }?.takeIf { it.clear } ?: return null
        val qty = card.singleOrNull { quantity.matches(it.text.trim()) }?.takeIf { it.clear } ?: return null
        val title = card.singleOrNull { PaymentScreenshotParser.sameRow(it, itemPrice) && qty.justBelow(it) &&
            abs(qty.left - it.left) <= it.height && it.clear }?.let { safeText(it.text) } ?: return null
        val spec = quantity.matchEntire(qty.text.trim())?.groupValues?.get(1)?.let(::safeText)
        return if (spec == null || spec in title) title else "$title（$spec）"
    }

    private fun diningItem(lines: List<OcrTextBlock>, order: StoreOrderEvidence.Order): String? {
        if (!order.dining || order.amount == null) return null
        val store = order.merchant?.takeIf { it in lines } ?: return null
        val summary = lines.singleOrNull { it.clear && it.text.trim().startsWith("共") &&
            ("总价" in it.text || "合计" in it.text) } ?: return null
        val card = lines.filter { it.top >= store.bottom && it.bottom <= summary.top }
        val qty = card.singleOrNull { portion.matches(it.text.trim()) }?.takeIf { it.clear } ?: return null
        val unitPrice = card.singleOrNull { it.clear && price.matches(it.text.trim()) && qty.justBelow(it) &&
            abs(qty.right - it.right) <= it.height } ?: return null
        return card.singleOrNull { it.clear && PaymentScreenshotParser.sameRow(it, unitPrice) }?.let { safeText(it.text) }
    }

    private fun receiptField(lines: List<OcrTextBlock>): String? {
        val field = lines.singleOrNull { productField.matches(it.text.trim()) }?.takeIf { it.clear } ?: return null
        // Payment apps lay a series of key/value rows in one column. Avoid product labels in later recommendations.
        if (lines.none { it.clear && it.top >= field.bottom && abs(it.left - field.left) <= field.height &&
                endOfReceipt.matches(it.text.trim()) }) return null
        val inline = productField.matchEntire(field.text.trim())?.groupValues?.get(1).orEmpty()
        val siblings = lines.filter { PaymentScreenshotParser.sameRow(field, it) }
        if (inline.isNotBlank()) return inline.takeIf { siblings.isEmpty() }?.let(::safeText)
        val value = siblings.singleOrNull()?.takeIf { it.clear } ?: return null
        val title = safeText(value.text) ?: return null
        // A label/value cell may wrap a long name or a transaction reference. Keep only its first line.
        val continues = lines.any { it !== value && it.justBelow(value) && abs(it.left - value.left) < value.height &&
            lines.none { label -> label.left < value.left && PaymentScreenshotParser.sameRow(label, it) } }
        return if (continues && !title.endsWith('…')) "$title…" else title
    }

    private fun safeText(text: String): String? {
        val name = text.trim().replace(ellipsis, "…")
        return name.takeIf { it.length in 2..80 && it.any(Char::isLetter) && !unsafeText.containsMatchIn(it) }
    }

    private val OcrTextBlock.clear get() = confidence in .85f..1f
    private val OcrTextBlock.top get() = polygon.minOf { it.y }
    private val OcrTextBlock.bottom get() = polygon.maxOf { it.y }
    private val OcrTextBlock.height get() = bottom - top
    private val OcrTextBlock.left get() = polygon.minOf { it.x }
    private val OcrTextBlock.right get() = polygon.maxOf { it.x }

    private fun OcrTextBlock.justBelow(upper: OcrTextBlock): Boolean =
        top > upper.top && bottom >= upper.bottom && top - upper.bottom in -upper.height * .25f..upper.height * 1.3f
}
