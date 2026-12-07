package com.dawnyew.platform.ocr

import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock

/** Display text from the same receipt section as the amount. These fields never authorize booking. */
internal data class ReceiptDescription(val merchant: String? = null, val items: List<String> = emptyList()) {
    val product: String? get() = items.takeIf { it.isNotEmpty() }?.let { names ->
        val text = names.take(5).joinToString("、")
        if (names.size > 5) "$text 等${names.size}款" else text
    }
}

internal object ReceiptDescriptions {
    private val clock = Regex("""[^\p{L}\d]{0,3}\s*\d{1,2}[:：]\d{2}""")
    private val chargeLabel = Regex("""^(?:商品总额|打包费|包装费|用户配送费|配送费|活动优惠|优惠券|准时宝)(?:\s|$)""")
    private val unitPrice = Regex("""[¥￥]\s*\d+(?:\.\d{1,2})?""")
    private val itemPayment = Regex("""^实付\s*[:：]?\s*[¥￥vV]?\s*\d+(?:\.\d{1,2})?$""")
    private val productBadge = Regex("""^(?:秒.价|\d+(?:\.\d+)?折)\s*""")
    private val packageSize = Regex("""\s*\d+(?:\.\d+)?\s*(?:[kK]?[gG]|毫升|千克|克|粒装|支装)(?:\b|[^a-zA-Z]).*$|\s*\d+(?:\.\d+)?\s*[kK]?[gG]$""")
    private val deliveryService = Regex("""^[|｜\s]*\d{1,3}分钟(?:快送|送达|配送).*$""")
    private val merchantName = Regex("""(?:公司|集团|商行|商店|门店|超市|商场|餐厅|饭馆|茶饮|书店|工作室|[\p{IsHan}]店)(?:[（(][^()（）]*[）)])?$""")
    private val branch = Regex("""^.{2,55}[（(].{1,32}店[）)]$""")
    private val unsafe = Regex("""[*＊]{2}|\d{7,}|收货(?:地址|人|备注)|配送地址|联系电话|银行卡|信用卡|订单编号|立即抢购|优惠券|补贴|红包|广告|客服电话|配送费|打包费|已优惠|用户协议""")

    private val OcrTextBlock.top get() = polygon.minOf { it.y }
    private val OcrTextBlock.bottom get() = polygon.maxOf { it.y }
    private val OcrTextBlock.left get() = polygon.minOf { it.x }
    private val OcrTextBlock.right get() = polygon.maxOf { it.x }
    private val OcrTextBlock.height get() = bottom - top

    private fun valid(b: OcrTextBlock) = b.confidence in .85f..1f && b.polygon.size == 4 &&
        b.polygon.all { it.x.isFinite() && it.y.isFinite() } && b.right > b.left && b.bottom > b.top

    private fun name(raw: String): String? = raw.trim().trimEnd('>', '›', '〉', ' ').takeIf {
        it.length in 2..80 && it.count(Char::isLetter) >= 2 && !unsafe.containsMatchIn(it)
    }

    fun trip(blocks: List<OcrTextBlock>): ReceiptDescription {
        val clear = blocks.filter(::valid)
        val summary = clear.singleOrNull { ReceiptAmountEvidence.tripDescription(it.text) != null } ?: return ReceiptDescription()
        val fare = clear.firstOrNull { it.top > summary.bottom && it.text.startsWith("费用说明") }
        val route = clear.filter { it.top >= summary.bottom && it.bottom <= (fare?.top ?: summary.bottom) }
        val stops = route.filter { clock.matches(it.text.trim()) }.sortedBy { it.top }.mapNotNull { time ->
            route.filter { PaymentScreenshotParser.sameRow(time, it) }.minByOrNull { it.left }?.text?.let(::name)
                ?.takeUnless { it.contains("再来一单") || it.contains("呼叫返程") }
                ?.replace(Regex("""[.。]{2,}$"""), "…")
        }
        val detail = ReceiptAmountEvidence.tripDescription(summary.text) ?: return ReceiptDescription()
        val provider = clear.singleOrNull { it.bottom <= summary.top && it.text.trim().matches(Regex("""[\p{IsHan}A-Za-z]{2,8}(?:打车|出行)""")) }
        return ReceiptDescription(merchant = provider?.text?.trim(),
            items = listOf(if (stops.size == 2) "${stops[0]} → ${stops[1]} · $detail" else "打车 · $detail"))
    }

    fun delivery(blocks: List<OcrTextBlock>, summary: List<OcrTextBlock>): ReceiptDescription {
        val clear = blocks.filter(::valid)
        val end = summary.filter(::valid).minOfOrNull { it.top } ?: return ReceiptDescription()
        val rows = clear.filter { it.bottom <= end }
        val header = rows.singleOrNull { it.text.trim() == "商品费用" }
        val firstCharge = rows.filter { it.top >= (header?.bottom ?: 0f) && chargeLabel.containsMatchIn(it.text.trim()) }
            .minOfOrNull { it.top } ?: end
        val card = rows.filter { it.top >= (header?.bottom ?: 0f) && it.bottom <= firstCharge }
        val shop = if (header != null) card.mapNotNull { name(it.text) }.filter(branch::matches).distinct().singleOrNull() else null
        val footer = clear.filter { it.top > end }
        val signature = footer.mapNotNull { label ->
            val parts = label.text.split('|', '｜', limit = 2)
            val store = parts.first().trim()
            if (!store.endsWith("超市") && !store.endsWith("便利店")) return@mapNotNull null
            val service = parts.getOrNull(1) ?: footer.singleOrNull { other ->
                other.left >= label.right - label.height * .25f &&
                    kotlin.math.abs(other.top - label.top) <= label.height / 2 && deliveryService.matches(other.text.trim())
            }?.text
            name(store).takeIf { service != null && deliveryService.matches(service.trim()) }
        }.distinct().singleOrNull()
        val itemRows = card.filter { itemPayment.matches(it.text.trim()) ||
            (header != null && unitPrice.matches(it.text.trim())) }.sortedBy { it.top }
        val items = itemRows.mapNotNull { amount ->
            val title = card.filter { PaymentScreenshotParser.sameRow(it, amount) && name(it.text) != null }
                .maxByOrNull { it.right } ?: return@mapNotNull null
            val text = title.text.trim().replace(productBadge, "")
            val continuation = card.firstOrNull { it !== title && it.top > title.top &&
                it.top - title.bottom <= title.height && kotlin.math.abs(it.left - title.left) <= title.height }
            val titleText = if (continuation?.text?.trim()?.matches(Regex("""(?:[gG]|粒装|支装|克|毫升).*""")) == true)
                text.trimEnd(Char::isDigit) else text
            name(titleText.replace(packageSize, ""))
        }
        return ReceiptDescription(shop ?: signature, items.distinct())
    }

    fun paymentMerchant(blocks: List<OcrTextBlock>, amount: Long): String? {
        val rows = blocks.filter(::valid)
        val status = rows.singleOrNull { it.text.trim() in setOf("支付成功", "付款成功") } ?: return null
        val method = rows.singleOrNull { it.top > status.bottom && it.text.trim() in setOf("付款方式", "支付方式") } ?: return null
        val body = rows.filter { it.top >= status.bottom && it.bottom <= method.top }
        val names = body.filter { price ->
            val raw = price.text.trim()
            unitPrice.matches(raw) && runCatching { Money.parse(raw.drop(1).trim()) }.getOrNull() == amount
        }.mapNotNull { price ->
            body.singleOrNull { PaymentScreenshotParser.sameRow(it, price) }?.text?.let(::name)
                ?.takeIf { merchantName.containsMatchIn(it) }
        }
        return names.distinct().singleOrNull()
    }
}
