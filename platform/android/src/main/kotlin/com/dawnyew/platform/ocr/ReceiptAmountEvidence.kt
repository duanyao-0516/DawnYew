package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.Money
import com.dawnyew.core.OcrTextBlock

/** What money is printed for this transaction. Independent of whether the transaction settled. */
internal data class ReceiptAmountEvidence(
    val resolution: Resolution,
    val minor: Long?,
    val direction: Direction?,
    val source: Source?,
    val summary: List<OcrTextBlock>,
    val excludedBlocks: Set<OcrTextBlock>,
    val orderSummary: Boolean,
    val printedSigns: Set<Direction>,
) {
    enum class Resolution { INSUFFICIENT, UNIQUE, CONFLICT }
    enum class Source { PAID, RECEIVED, PAYMENT_SUMMARY, ORDER_TENDER, TENDER_BREAKDOWN, CUSTOMER_RECEIPT, TRIP_FARE, DELIVERY_TOTAL, STATEMENT }

    data class FareRegion(val heading: OcrTextBlock, val label: OcrTextBlock, val previous: List<OcrTextBlock>,
        val amountMinor: Long? = null, val savings: String? = null)

    private data class Field(val minor: Long, val direction: Direction?, val source: Source, val row: Row,
        val isTotal: Boolean = false, val sign: Direction? = null)
    private data class SummaryRows(val fields: List<Field>, val consumed: Set<Row>, val damaged: Boolean)
    private data class Row(val blocks: List<OcrTextBlock>) {
        val text = blocks.joinToString(" ") { it.text.trim() }
        val clear = blocks.all { it.confidence in .85f..1f }
        val top get() = blocks.minOf { it.top }
        val bottom get() = blocks.maxOf { it.bottom }
        val left get() = blocks.minOf { it.left }
        val right get() = blocks.maxOf { it.right }
    }

    companion object {
        private val OcrTextBlock.top get() = polygon.minOfOrNull { it.y } ?: Float.NaN
        private val OcrTextBlock.bottom get() = polygon.maxOfOrNull { it.y } ?: Float.NaN
        private val OcrTextBlock.left get() = polygon.minOfOrNull { it.x } ?: Float.NaN
        private val OcrTextBlock.right get() = polygon.maxOfOrNull { it.x } ?: Float.NaN

        private const val PAID = "实际支付金额|实际付款金额|本次扣款金额|实际支付|实际付款|实付合计|实付总额|实付金额|实付款|支付金额|付款金额|扣款金额|支出金额|实付|支出"
        private const val RECEIVED = "实际到账金额|实际收款金额|实际到账|实际收款|实收金额|实收款|实收|收款金额|到账金额|入账金额|收入金额|已收款|收入"
        private const val TOTAL = "订单总价|订单合计|订单金额|总金额|总价|合计|总额"
        private const val OTHER = "预计实付(?:款|金额)?|优惠后实付价?|实付价|待扣(?:款)?金额|待扣款|待支付金额|待付金额|应付(?:款|金额)?|商品总价|商品金额|商品价格|到手价?|标价|原价|现价|单价|小计|共减|(?:共|总|店铺|平台)?优惠(?:券|金额)?|折扣|立减|抵扣|减免|红包|积分|运费|配送费|服务费|手续费|(?:找零|应找)(?:金额)?|(?:账户|可用|剩余)?余额"
        private const val CURRENCY = "(?:人民币|[￥¥])"
        private const val NUMBER = "(?:[1-9]\\d{0,2}(?:,\\d{3})+|0|[1-9]\\d{0,11})(?:\\.\\d{1,2})?"
        private val unsignedNumber = Regex(NUMBER)
        private val money = Regex("""(?:[+−-]\s*)?(?:$CURRENCY\s*)?(?:[+−-]\s*)?($NUMBER)\s*元?""")
        private val words = Regex("""($OTHER)|($PAID)|($RECEIVED)|($TOTAL)""")
        private val fieldPrefix = Regex("""(?:本次|本单|订单|商品|人民币|共\s*[1-9]\d{0,2}\s*(?:份|件))?""")
        private val comparableTotal = Regex("""(?:共\s*[1-9]\d{0,2}\s*(?:份|件)\s*)?(?:总价|合计|订单总价|订单合计)\s*[:：]?\s*$CURRENCY\s*($NUMBER)\s*元?""")
        private val method = Regex("""(?:支付|付款)(?:方式|明细)\s*[:：]?\s*""")
        private val tender = Regex("""(?:扫码(?:支)?付(?:款)?\s*[-－]\s*(?:三方?|第三方)\s*[-－]\s*)?(?:微信(?:支付)?|支付宝(?:支付)?|银行卡(?:支付)?|京东支付|云闪付|现金|数字人民币)\s*[:：]?\s*$CURRENCY\s*($NUMBER)\s*元?""")
        private val channel = Regex("""(?:[\p{IsHan}]{2,8}支付|支付宝|云闪付)\s*[:：]?\s*(?=$CURRENCY)""")
        private val summaryTail = Regex("""(?:[,，]\s*)?(?:共|已|总)?(?:优惠|节省|立减)\s*[:：]?\s*$CURRENCY\s*$NUMBER\s*元?""")
        private val unsupportedChannel = Regex("""预计|应付|待付|代付|立即|确认|模拟|最高|推荐|补贴|可用|活动|申请|取消|去支付""")
        private val receiptHeading = Regex("""[<〈‹←]?\s*(?:订单详情|账单详情|交易详情|支付成功|付款成功|收款成功)""")
        private val reference = Regex("""(订单(?:编号|号)|交易(?:单号|编号))\s*[:：]?\s*([A-Za-z0-9-]{8,48})\s*(?:[|丨｜]?\s*复制)?""")
        private val success = setOf("支付成功", "付款成功", "扣款成功")
        private val bareValue = Regex("""(?:[￥¥]|人民币|[+−-]|\d).*""")
        private val itemPrices = setOf("到手", "到手价", "实付价", "商品价格", "标价", "原价", "单价")
        private const val TRIP_STATUS = "(?:行程(?:已)?结束|行程已完成)"
        private val tripFinished = Regex("""$TRIP_STATUS(?:[|｜丨·，,：:\s].*)?""")
        private val tripSummary = Regex("""$TRIP_STATUS\s*[|｜丨·]?\s*(全程\s*\d+(?:\.\d+)?\s*公里[，,\s]+\d+\s*分钟)""")
        private val clippedTripSummary = Regex("""[\p{IsHan}]{0,6}(?:结束|完成)\s*[|｜丨·]?\s*全程\s*\d+(?:\.\d+)?\s*[公里]{1,2}[，,\s]+\d+\s*分钟""")
        private val passengerActions = setOf("联系司机", "打赏司机", "评价司机", "呼叫返程", "再来一单呼叫返程")
        private val fareLabel = Regex("""(?:费用说明|费用明细|车费明细)\s*[>›〉]?""")
        private const val YUAN_AMOUNT = "(?:$CURRENCY\\s*$NUMBER\\s*元?|$NUMBER\\s*元)"
        private const val SAVINGS = "(?:(?:已|共)?(?:优惠|节省|立减))\\s*[:：]?\\s*$YUAN_AMOUNT"
        private val fare = Regex("""(?:$CURRENCY\s*($NUMBER)\s*元?|($NUMBER)\s*元)\s*(?:$SAVINGS\s*)?[▴▾▲▼]?\s*${fareLabel.pattern}""")
        private val fareAmount = Regex(YUAN_AMOUNT)
        private val fareSavings = Regex("""$SAVINGS\s*[▴▾▲▼]?""")
        private val fulfillment = Regex("""配送地址|收货地址|预约配送|预计.{0,12}送达|商品准备中""")
        private val deliveryCharge = Regex("""(?:基础|用户)?(?:配送费|打包费|包装费)|商品总额""")
        private val itemPaid = Regex("""^实付\s*[:：]?\s*(?=$CURRENCY|\d)""")
        private val itemAttribute = Regex("""^(?:规格|单价|数量)\s*[:：]""")
        private val totalLabel = Regex("""^(?:订单)?(?:合计|总计)""")
        // The savings figure is informational. Its unit may be missing or read as a percent sign
        // at low resolution. The separate, final order amount still needs a clear yuan marker.
        private const val ORDER_SAVINGS = "(?:已|共|总)优惠\\s*(?:$CURRENCY|[%％])?\\s*$NUMBER\\s*(?:元|[%％])?"
        private val netTotal = Regex("""${totalLabel.pattern}\s*[:：]?\s*(?:$ORDER_SAVINGS\s*)?$CURRENCY\s*($NUMBER)\s*元?\s*[>›〉]?""")
        private val signedMoney = Regex("""(?:[+−-]\s*$CURRENCY|$CURRENCY\s*[+−-])\s*($NUMBER)\s*元?""")
        private val orderAmount = Regex("""订单金额\s*[:：]?\s*$CURRENCY\s*($NUMBER)\s*元?""")
        private val notMoneyField = Regex("""^(?:时间|日期|方式|状态|成功|失败|规则|须知|说明|记录|管理)""")
        private val actualLabel = Regex("""(?:$PAID|$RECEIVED)\s*[:：]?""")
        private val breakdown = Regex("""^(?:共减|(?:共|总)?优惠|立减|合计|总额)""")

        internal fun isTripHeading(block: OcrTextBlock) =
            block.confidence in .85f..1f && (tripFinished.matches(block.text.trim()) || tripDescription(block.text) != null)

        fun tripDescription(text: String): String? = tripSummary.matchEntire(text.trim())?.groupValues?.get(1)

        fun incompleteTripHeading(blocks: List<OcrTextBlock>): OcrTextBlock? {
            val heading = blocks.singleOrNull { it.confidence in .85f..1f &&
                clippedTripSummary.matches(it.text.trim()) } ?: return null
            if (tripDescription(heading.text) != null || heading.polygon.size != 4 ||
                heading.polygon.any { !it.x.isFinite() || !it.y.isFinite() }) return null
            return heading.takeIf { blocks.any { it.top >= heading.bottom && it.confidence in .85f..1f && fareLabel.matches(it.text.trim()) } }
        }

        /** Recovered pixels may supply missed Han glyphs, never change status text or a distance digit. */
        fun corroboratedTripHeading(original: String, read: String?): String? {
            val full = read?.trim()?.takeIf { tripDescription(it) != null } ?: return null
            if (!clippedTripSummary.matches(original.trim())) return null
            fun normalized(text: String) = text.filter { it.isLetterOrDigit() || it == '.' }
            val before = normalized(original)
            val after = normalized(full)
            if (after.length - before.length !in 1..3) return null
            var index = 0
            for (c in after) {
                if (index < before.length && before[index] == c) index++
                else if (Character.UnicodeScript.of(c.code) != Character.UnicodeScript.HAN) return null
            }
            return full.takeIf { index == before.length }
        }

        /** An empty or fragmentary fare field can be re-detected beside its fee-detail label. */
        fun tripFareRegion(blocks: List<OcrTextBlock>): FareRegion? {
            val heading = blocks.singleOrNull(::isTripHeading) ?: return null
            val label = blocks.singleOrNull { fareLabel.matches(it.text.trim()) && it.confidence in .92f..1f } ?: return null
            if (!(heading.bottom < label.top && heading.left < label.left)) return null
            val row = blocks.filter { it !== label && it.text.isNotBlank() &&
                minOf(it.bottom, label.bottom) > maxOf(it.top, label.top) }.sortedBy { it.left }
            if (row.isEmpty()) return FareRegion(heading, label, row)
            val savings = row.singleOrNull { fareSavings.matches(it.text.trim()) && it.confidence in .85f..1f } ?: return null
            val price = row.takeWhile { it !== savings }
            if (price.isEmpty() || price.size > 2 || price.any { it.confidence !in .85f..1f || it.left >= savings.left }) return null
            val printed = price.joinToString("") { it.text.trim() }
            if (!unsignedNumber.matches(printed) && !fareAmount.matches(printed)) return null
            val tail = row.drop(price.size + 1)
            // An isolated dropdown mark at the end of the discount can look like a dash.
            // Permit a second look only in that position. A second price or currency blocks recovery.
            if (tail.isNotEmpty()) {
                val icon = tail.singleOrNull() ?: return null
                if (icon.confidence !in 0f..<.65f || icon.text.trim() !in setOf("-", "▾", "▴", "▲", "▼") ||
                    icon.left < savings.right - (icon.right - icon.left) / 2 || icon.right > label.left) return null
            } else if (fareAmount.matches(printed)) return null
            val amount = money.matchEntire(printed)?.let { minor(it.groupValues[1]) } ?: return null
            return FareRegion(heading, label, row, amount, savings.text.trim().trimEnd('▾', '▴', '▲', '▼').trim())
        }

        fun confirmsFareCrop(blocks: List<OcrTextBlock>, region: FareRegion, recovered: List<OcrTextBlock>): Boolean {
            if (recovered.size !in 1..3 || recovered.any { it.confidence !in .92f..1f }) return false
            val evidence = read(blocks.filterNot { it in region.previous || it.text.isBlank() } + recovered)
            if (evidence.source != Source.TRIP_FARE || evidence.summary.toSet() != (recovered + region.label).toSet()) return false
            if (region.amountMinor == null) return true
            val text = recovered.sortedBy { it.left }.joinToString("") { it.text.trim() }.trimEnd('▾', '▴', '▲', '▼').trim()
            return evidence.minor == region.amountMinor && region.savings != null && text.endsWith(region.savings)
        }

        fun incompleteTripFare(blocks: List<OcrTextBlock>): OcrTextBlock? {
            val heading = blocks.singleOrNull(::isTripHeading) ?: return null
            val label = blocks.singleOrNull { it.top >= heading.bottom && it.confidence in .85f..1f &&
                fareLabel.matches(it.text.trim()) } ?: return null
            val line = blocks.filter { it.text.isNotBlank() && minOf(it.bottom, label.bottom) > maxOf(it.top, label.top) }
            val number = line.singleOrNull { unsignedNumber.matches(it.text.trim()) } ?: return null
            val tail = line.filter { it != number && it != label }
            if (tail.isNotEmpty() && tail.singleOrNull()?.let {
                    it.confidence in .85f..1f && fareSavings.matches(it.text.trim()) && it.left >= number.right &&
                        it.right <= label.left
                } != true) return null
            return number.takeIf { it.confidence in .85f..1f && unsignedNumber.matches(it.text.trim()) &&
                PaymentScreenshotParser.sameRow(it, label) }
        }

        fun read(blocks: List<OcrTextBlock>, promotions: Set<OcrTextBlock> = ReceiptBodyRegions.promotions(blocks)): ReceiptAmountEvidence {
            val excluded = promotions.toMutableSet()
            val body = blocks.filterNot { it in promotions }
            val checkout = ReceiptTenderBreakdown.read(body)
            val invoice = ReceiptTenderBreakdown.customerInvoice(body)
            val rows = wrappedTotals(visualRows(body))
            val contextual = summaryRows(body, rows)
            val fields = contextual.fields.toMutableList()
            invoice?.netMinor?.let { fields += Field(it, Direction.EXPENSE, Source.CUSTOMER_RECEIPT, Row(invoice.row.toList())) }
            if (invoice != null) excluded += invoice.row
            contextual.consumed.forEach { excluded += it.blocks }
            val summaries = mutableListOf<Pair<Row, Long?>>()
            val tenders = mutableListOf<Pair<Row, Long?>>()
            val headings = rows.flatMap { it.blocks }.filter { it.confidence in .85f..1f && it.text.trim() in success }
            var damaged = contextual.damaged || (invoice != null && invoice.netMinor == null)
            for ((index, row) in rows.withIndex()) {
                if (row in contextual.consumed) continue
                if (invoice != null && row.blocks.all { it in invoice.row }) continue
                if (checkout != null && row.blocks.any { it in checkout.row }) {
                    excluded += row.blocks
                    continue
                }
                val text = row.text.trim()
                if (isStatusHeading(text)) continue
                val tenderLabel = method.find(text)?.takeIf { it.range.first == 0 }
                if (tenderLabel != null) {
                    val value = text.substring(tenderLabel.range.last + 1).trim()
                    if (value.contains('￥') || value.contains('¥') || value.contains("人民币")) {
                        tenders += row to tender.matchEntire(value)?.let { minor(it.groupValues[1]) }?.takeIf { row.clear }
                        excluded += row.blocks
                    }
                    continue
                }
                val cart = comparableTotal.matchEntire(text)
                if (cart != null) summaries += row to minor(cart.groupValues[1])?.takeIf { row.clear }

                val markers = words.findAll(text).toList()
                val gateway = channel.find(text)?.takeIf { it.range.first == 0 && markers.firstOrNull()?.range?.first != 0 }
                if (gateway != null) {
                    excluded += row.blocks
                    val body = text.substring(gateway.range.last + 1)
                    val token = money.find(body)?.takeIf { it.range.first == 0 }
                    val tail = token?.let { body.substring(it.range.last + 1).trim() }
                    val anchor = headings.singleOrNull { it.bottom <= row.top && row.top - it.bottom <= 3 * (it.bottom - it.top) &&
                        minOf(it.right, row.right) > maxOf(it.left, row.left) }
                    val value = token?.takeIf { row.clear && !unsupportedChannel.containsMatchIn(gateway.value) &&
                        anchor != null && (tail.isNullOrEmpty() || summaryTail.matches(tail)) }?.let { minor(it.groupValues[1]) }
                    if (value == null) damaged = true else fields += Field(value, Direction.EXPENSE, Source.PAYMENT_SUMMARY, row)
                    continue
                }

                if (markers.isEmpty()) {
                    // A named item with a separate price cell is detail, even if a success
                    // badge is visible elsewhere on the screen.
                    val neutralAmount = row.blocks.any { b -> b.confidence in .85f..1f &&
                        PaymentScreenshotParser.billAmountLabel.matches(b.text.trim()) }
                    if (!neutralAmount && row.blocks.size > 1 && row.blocks.any { b -> b.text.any(Char::isLetter) } &&
                        row.blocks.any { b -> money.matches(b.text.trim()) }) excluded += row.blocks
                    continue
                }
                if (!fieldPrefix.matches(text.substring(0, markers.first().range.first).trim())) {
                    // e.g. a promotional "预估到手价" or words embedded in a product name.
                    if (text.any(Char::isDigit)) excluded += row.blocks
                    continue
                }
                var pending: Source? = null
                if (markers.first().groups[2] != null && markers.count { it.groups[4] != null } > 1) damaged = true
                for ((i, marker) in markers.withIndex()) {
                    val raw = text.substring(marker.range.last + 1, markers.getOrNull(i + 1)?.range?.first ?: text.length)
                    val segment = raw.trim(' ', '：', ':', ',', '，', '>', '›', '〉').removePrefix("（元）").removePrefix("(元)").trim()
                    if (notMoneyField.containsMatchIn(segment)) continue
                    val role = when {
                        marker.groups[2] != null -> Source.PAID
                        marker.groups[3] != null -> Source.RECEIVED
                        marker.groups[4] != null -> pending
                        else -> null
                    }
                    if (role == null) {
                        excluded += row.blocks
                        // An item can print a sale price and the crossed-out list price
                        // immediately beneath it, in its own number-only cell.
                        if (markers.size == 1 && (segment.isEmpty() || marker.value in itemPrices))
                            adjacentValue(row, rows.getOrNull(index + 1))?.let { excluded += it.blocks }
                        continue
                    }
                    val next = if (segment.isEmpty() && markers.size == 1) adjacentValue(row, rows.getOrNull(index + 1)) else null
                    if (segment.isEmpty() && next == null && i == 0 && markers.size > 1) {
                        pending = role
                        continue
                    }
                    val printed = next?.text?.trim() ?: segment
                    val value = money.matchEntire(printed)?.let { minor(it.groupValues[1]) }
                    if (value == null || !row.clear || next?.clear == false) damaged = true
                    else fields += Field(value, if (role == Source.PAID) Direction.EXPENSE else Direction.INCOME, role,
                        if (next == null) row else Row(row.blocks + next.blocks),
                        isTotal = marker.groups[4] != null || marker.value in setOf("实付合计", "实付总额"), sign = sign(printed))
                    if (marker.groups[4] != null) pending = null
                }
                if (pending != null) damaged = true
            }
            if (tenders.isNotEmpty()) {
                val tender = tenders.singleOrNull()
                val total = summaries.singleOrNull()
                val amount = tender?.second
                if (tender == null || total == null || amount == null || total.second != amount || total.first.bottom > tender.first.top) damaged = true
                else fields += Field(amount, Direction.EXPENSE, Source.ORDER_TENDER, total.first, isTotal = true)
            }
            val multipleReceipts = hasMultipleReceipts(rows, fields)
            val distinct = fields.distinctBy { it.minor to it.direction }
            val signedHeadlines = if (distinct.size == 1) rows.filter { row ->
                row.clear && row.blocks.size == 1 && row.blocks.first() !in excluded && sign(row.text) != null &&
                    headings.any { it.bottom <= row.top && row.top - it.bottom <= 2 * (it.bottom - it.top) &&
                        minOf(it.right, row.right) > maxOf(it.left, row.left) }
            }.mapNotNull { row -> money.matchEntire(row.text)?.let { match -> minor(match.groupValues[1])?.let { it to sign(row.text) } } } else emptyList()
            val resolution = when {
                damaged || multipleReceipts || distinct.size > 1 || signedHeadlines.any { it.first != distinct.single().minor } ||
                    checkout != null && (checkout.netMinor == null || checkout.netMinor != distinct.singleOrNull()?.minor) -> Resolution.CONFLICT
                distinct.isEmpty() -> Resolution.INSUFFICIENT
                else -> Resolution.UNIQUE
            }
            val primary = fields.firstOrNull { it.source == Source.PAID || it.source == Source.RECEIVED } ?: fields.firstOrNull()
            val resolved = primary.takeIf { resolution == Resolution.UNIQUE }
            val source = when {
                resolved == null -> null
                invoice != null || checkout != null && ReceiptTenderBreakdown.hasItemTable(body) -> Source.CUSTOMER_RECEIPT
                checkout != null -> Source.TENDER_BREAKDOWN
                else -> resolved.source
            }
            val direction = when (source) {
                Source.CUSTOMER_RECEIPT -> Direction.EXPENSE
                Source.TENDER_BREAKDOWN -> null
                else -> resolved?.direction
            }
            return ReceiptAmountEvidence(resolution, resolved?.minor, direction, source,
                primary?.row?.blocks.orEmpty(), excluded, fields.any { it.isTotal },
                fields.mapNotNull { it.sign }.toSet() + signedHeadlines.mapNotNull { it.second })
        }

        /** Scope fares, order totals and statement amounts to the document that explains their role.
         * Individual SKU prices in that document do not establish the amount for the entire order. */
        private fun summaryRows(body: List<OcrTextBlock>, rows: List<Row>): SummaryRows {
            val tripHeader = rows.singleOrNull { row -> row.blocks.any(::isTripHeading) }
            val passenger = tripHeader != null && body.any { it.confidence in .85f..1f && it.text.filterNot(Char::isWhitespace) in passengerActions }
            val hasFulfillment = body.any { it.confidence in .85f..1f && fulfillment.containsMatchIn(it.text.trim()) }
            val firstCharge = rows.firstOrNull { row -> row.clear && deliveryCharge.matchAt(row.text.trim(), 0) != null }?.takeIf {
                hasFulfillment && body.any { it.confidence in .85f..1f && it.text.trim() == "订单信息" }
            }
            val consumption = rows.any { it.clear && ReceiptSettlementEvidence.recordedConsumption.matches(it.text.filterNot(Char::isWhitespace)) }
            val statementAmounts = if (consumption) rows.filter { it.clear && signedMoney.matches(it.text.trim()) } else emptyList()
            val consumed = mutableSetOf<Row>()
            val fields = mutableListOf<Field>()
            var damaged = false
            for ((index, row) in rows.withIndex()) {
                val text = row.text.trim()
                val isTripFare = tripHeader != null && row.top >= tripHeader.bottom &&
                    row.blocks.any { fareLabel.matches(it.text.trim()) || fare.matches(it.text.trim()) }
                val isDeliveryTotal = firstCharge != null && row.top >= firstCharge.bottom && totalLabel.containsMatchIn(text)
                if (isTripFare || isDeliveryTotal) {
                    consumed += row
                    val source = if (isTripFare) Source.TRIP_FARE else Source.DELIVERY_TOTAL
                    val match = if (isTripFare) fare.matchEntire(text) else netTotal.matchEntire(text)
                    val digits = match?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty)
                    val value = digits?.let(::minor)
                    if (!row.clear || value == null || fields.any { it.source == source }) damaged = true
                    else fields += Field(value, Direction.EXPENSE.takeIf { !isTripFare || passenger }, source, row)
                    continue
                }
                // A standalone per-item paid price followed by its SKU details precedes the order totals.
                if (hasFulfillment && (firstCharge == null || row.bottom < firstCharge.top) && itemPaid.containsMatchIn(text) &&
                    rows.subList(index + 1, minOf(index + 3, rows.size)).any { itemAttribute.containsMatchIn(it.text.trim()) }) {
                    consumed += row
                    continue
                }
                if (consumption && text.startsWith("订单金额") && statementAmounts.isNotEmpty()) {
                    consumed += row
                    val headline = statementAmounts.singleOrNull()?.takeIf { it.bottom <= row.top }
                    val magnitude = headline?.let { signedMoney.matchEntire(it.text.trim()) }?.let { minor(it.groupValues[1]) }
                    val detail = orderAmount.matchEntire(text)?.let { minor(it.groupValues[1]) }
                    if (!row.clear || headline == null || magnitude == null || magnitude != detail || sign(headline.text) != Direction.EXPENSE) damaged = true
                    else fields += Field(magnitude, Direction.EXPENSE, Source.STATEMENT, row, sign = Direction.EXPENSE)
                    continue
                }
            }
            return SummaryRows(fields, consumed, damaged)
        }

        private fun sign(text: String): Direction? = when {
            '+' in text -> Direction.INCOME
            '-' in text || '−' in text -> Direction.EXPENSE
            else -> null
        }

        private fun hasMultipleReceipts(rows: List<Row>, fields: List<Field>): Boolean {
            if (fields.isEmpty()) return false
            val references = rows.filter { it.clear }.mapNotNull { reference.matchEntire(it.text.trim()) }
            if (references.groupBy { it.groupValues[1].take(2) }.values.any { group ->
                    group.map { it.groupValues[2] }.distinct().size > 1
                }) return true
            val headings = rows.filter { row -> row.blocks.any { receiptHeading.matches(it.text.trim()) } }
            return headings.withIndex().count { (index, heading) ->
                val end = headings.getOrNull(index + 1)?.top ?: Float.POSITIVE_INFINITY
                fields.any { it.row.top >= heading.bottom && it.row.bottom <= end }
            } > 1
        }

        private fun minor(digits: String): Long? = runCatching { Money.parse(digits.replace(",", "")) }.getOrNull()

        private fun adjacentValue(row: Row, next: Row?): Row? = next?.takeIf {
            it.blocks.size == 1 && bareValue.matches(it.text.trim()) && it.top - row.bottom in 0f..((row.bottom - row.top) * 1.5f) &&
                minOf(it.right, row.right) > maxOf(it.left, row.left)
        }

        // A standalone completion statement (e.g. 已收款) does not require a price.
        // The same words followed by a colon or a value still declare an amount field.
        private fun isStatusHeading(text: String) = words.matches(text) && ReceiptSettlementEvidence.isDirectionalStatus(text)

        private fun wrappedTotals(rows: List<Row>): List<Row> {
            val joined = mutableListOf<Row>()
            var index = 0
            while (index < rows.size) {
                val anchor = rows[index++]
                val parts = mutableListOf(anchor)
                if (actualLabel.matches(anchor.text.trim()) && !isStatusHeading(anchor.text.trim())) {
                    for (next in rows.subList(index, minOf(index + 2, rows.size))) {
                        val previous = parts.last()
                        if (!breakdown.containsMatchIn(next.text.trim()) || next.top - previous.bottom !in 0f..(previous.bottom - previous.top) ||
                            minOf(next.right, previous.right) <= maxOf(next.left, previous.left)) break
                        parts += next
                        if (words.findAll(next.text).any { it.groups[4] != null }) break
                    }
                }
                if (parts.size > 1 && words.findAll(parts.last().text).any { it.groups[4] != null }) {
                    joined += Row(parts.flatMap { it.blocks })
                    index += parts.size - 1
                } else joined += anchor
            }
            return joined
        }

        private fun visualRows(blocks: List<OcrTextBlock>): List<Row> {
            val grouped = mutableListOf<MutableList<OcrTextBlock>>()
            val trip = blocks.singleOrNull(::isTripHeading)
            for (block in blocks.sortedBy { (it.top + it.bottom) / 2 }) {
                val last = grouped.lastOrNull()
                if (last != null && last.all { PaymentScreenshotParser.sameRow(it, block) || PaymentScreenshotParser.sameRow(block, it) ||
                        overlapsAmountSuffix(it, block, trip) || overlapsAmountSuffix(block, it, trip) }) {
                    last += block
                } else grouped += mutableListOf(block)
            }
            return grouped.map { Row(it.sortedBy { b -> b.left }) }
        }

        // The detector pads large digits into smaller text printed on the same baseline.
        private fun overlapsAmountSuffix(number: OcrTextBlock, suffix: OcrTextBlock, trip: OcrTextBlock?): Boolean {
            val height = minOf(suffix.bottom - suffix.top, number.bottom - number.top)
            val overlap = minOf(number.bottom, suffix.bottom) - maxOf(number.top, suffix.top)
            if (!(number.left < suffix.left && suffix.left < number.right && number.right < suffix.right &&
                    height > 0 && overlap >= height * .75f)) return false
            val text = number.text.trim()
            if (suffix.text.trim() == "元") return unsignedNumber.matches(text) && suffix.bottom - suffix.top <= number.bottom - number.top
            return trip != null && trip.bottom <= number.top && (text == "元" || fareAmount.matches(text)) &&
                fareSavings.matches(suffix.text.trim()) &&
                number.right - suffix.left <= minOf(number.right - number.left, suffix.right - suffix.left) * .4f
        }
    }
}
