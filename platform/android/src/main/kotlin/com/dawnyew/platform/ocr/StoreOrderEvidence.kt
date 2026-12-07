package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrTextBlock

/** A completed order total is a reviewable expense only when the actual payment-method row agrees. */
internal object StoreOrderEvidence {
    data class Order(val amount: Long?, val merchant: OcrTextBlock?, val dining: Boolean)
    private val deferred = Regex("""先用后付|先享后付|先买后付""")
    private val activeService = Regex("""^正在(?:享受|使用)(?:先用后付|先享后付|先买后付)(?:服务)?$""")
    private val pending = Regex("""(?:待扣款|尚未扣款|未扣款|等待扣款|待自动扣款|(?:将于|预计|后)(?:自动|动)?扣款)""")
    private val pendingOrderStates = setOf("待扣款", "等待扣款", "尚未扣款", "待自动扣款")
    private val zeroPaid = Regex("""^(?:实付款|实付金额|实际支付|实际付款|实付)\s*[:：]?\s*(?:人民币|[¥￥])?\s*0(?:\.0{1,2})?\s*元?$""")
    private val zeroValue = Regex("""(?:人民币|[¥￥])?\s*0(?:\.0{1,2})?\s*元?""")
    private val actualPaidLabel = Regex("""(?:实付款|实付金额|实际支付|实际付款|实付)\s*[:：]?""")

    fun unsettled(blocks: List<OcrTextBlock>, settlement: ReceiptSettlement): PaymentCaptureCandidate? {
        val texts = blocks.filter { it.confidence in .85f..1f }.map { it.text.trim() }
        val hasDeferred = texts.any { deferred.containsMatchIn(it) }
        if (texts.any { activeService.matches(it) } || hasDeferred && texts.any { pending.containsMatchIn(it) }) {
            if (settlement.state != ReceiptSettlementState.PENDING) return PaymentCaptureCandidate(CaptureDisposition.UNSUPPORTED,
                settlementState = settlement.state, messages = listOf("请打开当前待扣订单或实际扣款详情，核对这笔资金的最新状态。"))
            val evidence = DeferredOrderEvidence.read(blocks)
            val specific = evidence.expectedMinor != null || evidence.countdown != null || evidence.dueDate != null ||
                evidence.orderedDate != null || evidence.orderReference != null ||
                texts.any { title.matches(it) } && texts.any(pendingOrderStates::contains)
            if (!specific) return PaymentCaptureCandidate(CaptureDisposition.UNSUPPORTED,
                messages = listOf("页面显示先用后付服务，请打开单笔待扣订单详情核对。"))
            return PaymentCaptureCandidate(CaptureDisposition.DEFERRED, messages = listOf("该订单使用先用后付，尚未实际扣款。"),
                deferred = evidence)
        }
        val inlineZeros = blocks.filter { it.confidence in .85f..1f && zeroPaid.matches(it.text.trim()) }
        val splitZero = blocks.any { label ->
            label.confidence in .85f..1f && actualPaidLabel.matches(label.text.trim()) &&
                blocks.singleOrNull { PaymentScreenshotParser.sameRow(label, it) }?.let {
                    it.confidence in .85f..1f && zeroValue.matches(it.text.trim())
                } == true
        }
        if (!splitZero && (inlineZeros.isEmpty() || allZeroPricesBelongToGifts(blocks, inlineZeros))) return null
        return PaymentCaptureCandidate(CaptureDisposition.UNSUPPORTED, messages = listOf("订单显示实付款为零，本次未记账。请在实际扣款后识别扣款凭证。"))
    }

    private fun allZeroPricesBelongToGifts(blocks: List<OcrTextBlock>, prices: List<OcrTextBlock>): Boolean {
        val gifts = blocks.filter { it.confidence in .85f..1f && "赠品" in it.text }
        if (prices.any { price -> gifts.none { PaymentScreenshotParser.sameRow(it, price) } }) return false
        val amount = ReceiptAmountEvidence.read(blocks)
        if (amount.source != ReceiptAmountEvidence.Source.DELIVERY_TOTAL) return false
        val summaryTop = amount.summary.mapNotNull(::top).minOrNull() ?: return false
        return prices.all { it.polygon.maxOf { point -> point.y } <= summaryTop }
    }

    private val title = Regex("""^[<〈‹←《\s]*订单详情$""")
    private val total = Regex("""共\s*[1-9]\d{0,2}\s*(?:份|件)\s*(?:总价|合计)\s*[:：]?\s*(?:人民币|[¥￥])\s*((?:0|[1-9]\d{0,11})(?:\.\d{1,2})?)\s*元?""")
    private val label = Regex("""^支付方式\s*[:：]?\s*""")
    private val branchTitle = Regex("""[\p{IsHan}A-Za-z0-9·]{2,28}[ \u3000]*[（(][\p{IsHan}A-Za-z0-9·]{1,28}店[）)]""")
    private val diningName = Regex("""(?:拉面|面馆|面店|餐厅|餐饮|餐馆|饭店|火锅|火锅店|咖啡馆|奶茶店|烤肉|寿司)$""")
    private val diningLabels = setOf("桌台名称", "取餐号", "用餐方式", "餐品信息")
    private val tableNumber = Regex("""[A-Za-z]{0,3}\d{1,4}(?:号?桌)?""")

    private fun hasTitle(blocks: List<OcrTextBlock>) = blocks.any { it.confidence in .85f..1f && title.matches(it.text.trim()) }
    /** A narrowly identified order can suggest a clearer capture without making any field trusted. */
    fun missingTitleOrStatus(blocks: List<OcrTextBlock>): Boolean {
        val clear = blocks.filter { it.confidence in .85f..1f }
        if (hasTitle(clear) && clear.any { it.text.trim() == "已完成" }) return false
        return clear.any { it.text.trim() == "订单信息" } &&
            clear.any { label.containsMatchIn(it.text.trim()) } &&
            clear.any { total.matches(it.text.trim()) }
    }

    private fun top(block: OcrTextBlock): Float? = block.polygon.takeIf { it.size == 4 && it.all { p -> p.y.isFinite() && p.x.isFinite() } }?.minOf { it.y }
    fun merchantTitle(blocks: List<OcrTextBlock>): OcrTextBlock? {
        if (!hasTitle(blocks)) return null
        val shop = blocks.singleOrNull { it.confidence in .85f..1f && it.text.trim() in setOf("收藏当前门店", "门店信息", "商家信息") }
            ?.let(::top) ?: return null
        val end = blocks.singleOrNull { it.confidence in .85f..1f && it.text.trim() == "订单信息" }?.let(::top) ?: return null
        return blocks.filter { block -> branchTitle.matches(block.text.trim()) && top(block)?.let { it > shop && it < end } == true }
            .singleOrNull()?.takeIf { it.confidence in .85f..1f }
    }

    fun read(blocks: List<OcrTextBlock>, evidence: ReceiptAmountEvidence): Order? {
        if (!hasTitle(blocks) || blocks.none { it.confidence in .85f..1f && it.text.trim() == "订单信息" } ||
            blocks.none { label.containsMatchIn(it.text.trim()) || total.matches(it.text.trim()) }) return null
        val amount = evidence.minor.takeIf { evidence.source == ReceiptAmountEvidence.Source.ORDER_TENDER }
        // An unlabelled store heading alone may have lost its first glyph in full-page OCR.
        val heading = merchantTitle(blocks)
        val merchant = heading?.takeIf { it.reread }
        val dining = heading != null && diningName.containsMatchIn(heading.text.substringBefore('（').substringBefore('(').trimEnd()) &&
            blocks.any { label -> label.confidence in .85f..1f && label.text.trim() in diningLabels &&
                (merchant != null || label.text.trim() == "桌台名称" && blocks.any { value ->
                    value.confidence in .85f..1f && tableNumber.matches(value.text.trim()) &&
                        PaymentScreenshotParser.sameRow(label, value)
                })
            }
        return Order(amount, merchant, dining)
    }
}
