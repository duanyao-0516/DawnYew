package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrTextBlock
import kotlin.math.abs

/** Locates shop metadata around the independently identified transaction amount. */
internal data class RetailPaymentEvidence(
    val amount: Long?,
    val summary: List<OcrTextBlock>,
    val shoppingOrder: Boolean,
    val merchant: String? = null,
) {
    fun hasShoppingDetails(blocks: List<OcrTextBlock>): Boolean = shoppingOrder && (merchant != null ||
        blocks.any { it.clear && it.compact() in cartActions } &&
        blocks.any { it.clear && it.compact().trimEnd('：', ':') == "配送方式" })

    companion object {
        private val shopName = Regex("""[\p{IsHan}A-Za-z0-9·（）()]{2,36}(?:旗舰店|官方店|自营店|专营店|专卖店)""")
        private val possibleShopName = Regex("""[\p{IsHan}A-Za-z0-9·（）()]{2,40}店""")
        private val enterShop = Regex("""进店[>›〉]?""")
        private const val JINGXI_BADGE = "京喜自营"
        private val cartActions = setOf("加购物车", "加入购物车")

        fun read(blocks: List<OcrTextBlock>, evidence: ReceiptAmountEvidence = ReceiptAmountEvidence.read(blocks)): RetailPaymentEvidence? {
            if (evidence.source == ReceiptAmountEvidence.Source.PAYMENT_SUMMARY)
                return RetailPaymentEvidence(evidence.minor, evidence.summary, false)
            if (evidence.source != ReceiptAmountEvidence.Source.PAID) return null
            val anchor = evidence.summary.firstOrNull() ?: return null
            val store = shopHeading(blocks, anchor)
            val hasShopCard = store != null || blocks.any { it.clear && enterShop.matches(it.compact()) } &&
                blocks.any { it.clear && it.compact().startsWith("订单编号") } ||
                blocks.any { it.clear && it.compact() in cartActions } &&
                blocks.any { it.clear && it.compact().trimEnd('：', ':') == "配送方式" }
            if (!hasShopCard) return null
            return RetailPaymentEvidence(evidence.minor, evidence.summary, true, store?.let { confirmedName(it.text) })
        }

        private val OcrTextBlock.clear get() = confidence in .85f..1f
        private fun OcrTextBlock.compact() = text.filterNot(Char::isWhitespace)

        private fun shopHeading(blocks: List<OcrTextBlock>, summary: OcrTextBlock): OcrTextBlock? {
            if (summary.polygon.size != 4) return null
            val link = blocks.singleOrNull { it.clear && enterShop.matches(it.compact()) && it.polygon.size == 4 } ?: return null
            return blocks.singleOrNull { block ->
                block.clear && possibleShopName.matches(block.compact()) && block.polygon.size == 4 &&
                    block.polygon.maxOf { it.y } < summary.polygon.minOf { it.y } &&
                    block.polygon.maxOf { it.x } <= link.polygon.minOf { it.x } &&
                    abs(block.polygon.minOf { it.y } - link.polygon.minOf { it.y }) <=
                        (block.polygon.maxOf { it.y } - block.polygon.minOf { it.y }) * 1.5f
            }
        }

        private fun withoutBadge(text: String): String {
            val name = text.filterNot(Char::isWhitespace)
            return if (name.startsWith(JINGXI_BADGE + JINGXI_BADGE)) name.removePrefix(JINGXI_BADGE) else name
        }

        private fun confirmedName(text: String) = withoutBadge(text).takeIf(shopName::matches)

        fun clippedShopHeading(blocks: List<OcrTextBlock>): OcrTextBlock? {
            // Only reread a recognizably merged header on its own settled order.
            if (blocks.none { it.compact().startsWith(JINGXI_BADGE + JINGXI_BADGE) }) return null
            val order = read(blocks) ?: return null
            if (order.amount == null || order.merchant != null) return null
            return shopHeading(blocks, order.summary.first())?.takeIf { it.compact().startsWith(JINGXI_BADGE + JINGXI_BADGE) }
        }

        fun corroboratedShop(initial: String, first: String?, second: String?): String? {
            val name = first?.let(::confirmedName) ?: return null
            if (second?.let(::confirmedName) != name) return null
            // A full-page recognizer can skip a glyph inside a merged title. Accept only
            // an insertion witnessed twice in the same source pixels, preserving every original glyph.
            val original = withoutBadge(initial)
            if (name.length != original.length + 1 || !name.startsWith(JINGXI_BADGE)) return null
            val index = original.indices.firstOrNull { original[it] != name[it] } ?: original.length
            return name.takeIf { name.removeRange(index, index + 1) == original }
        }
    }
}
