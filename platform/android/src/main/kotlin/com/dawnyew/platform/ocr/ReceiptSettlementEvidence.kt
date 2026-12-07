package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.OcrTextBlock

enum class ReceiptSettlementState { PAID, RECEIVED, COMPLETED, PENDING, REFUNDED, REFUND_OR_PARTIAL, CANCELLED_OR_UNCLEAR, CONFLICT, UNKNOWN }

internal data class ReceiptSettlement(val state: ReceiptSettlementState) {
    val direction: Direction? get() = when (state) {
        ReceiptSettlementState.PAID -> Direction.EXPENSE
        ReceiptSettlementState.RECEIVED -> Direction.INCOME
        else -> null
    }
    val settled get() = direction != null || state == ReceiptSettlementState.COMPLETED
    val blocksBooking get() = !settled && state != ReceiptSettlementState.UNKNOWN
}

/** Classifies cash movement before selecting a monetary value. A completed commercial order alone proves no payment. */
internal object ReceiptSettlementEvidence {
    private val paid = setOf("支付成功", "付款成功", "扣款成功", "自动扣款成功", "实际扣款成功", "已支付", "已付款", "已扣款", "扣款完成")
    private val received = setOf("收款成功", "收款到账", "已到账", "到账成功", "入账成功", "已入账", "已收款")
    private val neutral = setOf("交易成功", "交易完成", "交易已完成")
    private val strictPaid = setOf("支付成功", "付款成功", "扣款成功", "自动扣款成功")
    private val strictReceived = setOf("收款成功", "收款到账", "入账成功")
    private val debitStatus = Regex("""(?:(?:当前状态|(?:交易|支付|扣款)(?:状态|结果))[:：]?)?(?:(?:实际|自动)?扣款成功|扣款完成|已扣款)|扣款(?:状态|结果)[:：]?成功""")
    private val stateField = Regex("""(?:当前状态|(?:订单|交易|付款|支付|结算|退款|收款|扣款|转账|[定订]金(?:支付)?)(?:状态|结果)|状态|结果)""")
    private val methodField = Regex("""(?:支付|付款|结算|扣款|收款)方式|(?:支付|收款)渠道""")
    private val contextField = Regex("""商品(?:名称|说明|描述)?|商户(?:名称|全称)|备注|推荐理由|优惠说明|活动说明|问题描述""")
    private val payActions = setOf("确认订单", "选择支付方式", "去支付", "去付款", "立即支付", "确认支付", "提交支付")
    private val actualPaid = Regex("""(?:本单)?实付(?:总额|合计|款|金额)?|实际支付(?:金额)?|实际付款(?:金额)?|实扣(?:金额)?|本次扣款(?:金额)?|扣款金额""")
    private val actualReceived = Regex("""实收(?:款|金额)?|实际(?:收款|到账)(?:金额)?|到账金额|入账金额|本次到账(?:金额)?""")
    private val incomeType = setOf("收益发放", "收益入账", "利息入账", "利息收入", "利息结息入账", "分红入账")
    private val transactionType = Regex("""交易类型|业务类型|交易种类""")
    private val consumptionType = Regex("""交易(?:类别|类型|种类)""")
    internal val recordedConsumption = Regex("""${consumptionType.pattern}[:：]?(?:消费|刷卡消费|消费支出)""")
    private val descriptionField = Regex("""商品说明|交易说明|交易摘要|业务摘要""")
    private val issuedEarnings = Regex("""(?:(?:[\p{L}\d·]{1,32}[-－·])?20\d{2}[-./年]\d{1,2}[-./月]\d{1,2}日?[-－·])?(?:收益发放|收益入账|利息入账|利息收入|分红入账)""")
    private val projected = Regex("""待发放|未发放|未到账|待到账|预计|预估|预期|试算|模拟|最高|教程|规则|广告""")
    private val earningsRecord = Regex("""(?:(?:查看|我的|个人)(?:收益|利息|分红)(?:明细|入账记录)|(?:本次收益|本期利息)已(?:入账|发放至(?:本人|您的|我的)账户))[>›〉]?""")
    private val reference = Regex("""(?:订单(?:编号|号)|交易(?:编号|单号|流水号|号)|流水号|凭证号)""")
    private val time = Regex("""(?:支付|付款|扣款|收款|到账|入账|交易)(?:时间|日期)""")
    private val orderTotal = Regex("""(?:共\d+(?:份|件|项|笔))?(?:订单总(?:额|价)|(?:订单)?(?:合计|总计)|总价|总金额)""")
    private val identifier = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{5,63}(?:[|丨｜]?复制)?""")
    private val dateValue = Regex("""20\d{2}[-./年](?:0?[1-9]|1[0-2])[-./月](?:0?[1-9]|[12]\d|3[01])日?(?:T?(?:[01]?\d|2[0-3])[:：][0-5]\d(?:[:：][0-5]\d)?)?""")
    private const val MONEY = """(?:人民币|[¥￥])?[+−-]?\d+(?:[,.]\d+)*元?"""
    private val financialValue = Regex("""^(?:(?:人民币|[￥¥])?[-+−]?\d|(?:共减|合计|共优惠)[:：]?[￥¥]\d)""")
    private val amountsInTender = Regex("""(?:人民币|[￥¥])\d+(?:\.\d{1,2})?元?$""")
    private val tender = Regex("""(?:(?:(?:[\p{IsHan}]{0,8}银行)?(?:信用卡|借记卡|储蓄卡)|[\p{IsHan}]{0,8}银行卡)(?:支付)?(?:[（(]\d{4}[）)])?|(?:现金|(?:账户|钱包)?余额|零钱|数字人民币|微信|支付宝|云闪付|京东支付)(?:支付)?|扫码(?:支)?付(?:款)?[-－](?:三方?|第三方)[-－][\p{IsHan}]{1,12})""")
    private val conditionalTender = Regex("""支持|推迟|延迟|预计|选择|可用|尚未|待付""")
    private val credit = Regex("""(?:先[享用买]后付|(?:京东)?白条(?:支付)?|分期(?:付款|支付)|货到付款|到付|信用购|预授权)[>›〉]?""")
    private val pending = Regex("""(?:待对方收款|等待(?:支付|付款|扣款)|未(?:支付|付款|扣款)|尚未扣款|待(?:支付|付款|收款|扣款|自动扣款|还款)|(?:收益|利息)(?:待发放|未发放|待到账|未到账)|支付中|扣款中|尾款待(?:付|支付)|待付尾款|货到付款|到付|正在(?:享受|使用)先[享用买]后付(?:服务)?|(?:(?:预计|将于)[\d年月日时天:：-]*|[\d天日小时分钟]+后)(?:自动)?扣款)""")
    private val refundOrPartial = Regex("""(?:退款(?:金额|申请(?:已|待|正在)?(?:处理|受理|提交|审核|通过)(?:中)?|处理中|待受理|到账|成功|完成|失败|中|已(?:到账|完成|成功|退回))|部分退款|已退款|待退款|原路退回|已(?:付|支付)[定订]金|[定订]金(?:已付(?:款)?|已支付|支付成功)|预售定金)""")
    private val cancelled = Regex("""(?:(?:(?:交易|该?订单|支付|付款|收款|扣款|转账)(?:已)?|已)(?:取消|关闭)|(?:交易|订单|支付|付款|收款|(?:实际|自动)?扣款|转账|申请)?(?:已|正在)?(?:撤销|撤回|失效|过期|失败|处理中|受理中|审核中)|转账成功)""")
    private val plannedDebit = Regex("""(?:预计|待)(?:自动)?扣款(?:金额|日期|时间)[:：]?(?:(?:人民币|[￥¥])?\d[\d.年月日时分秒:/-]*元?)?""")
    private val optionalAmount = Regex("""[:：]?$MONEY$""")
    private val destructiveState = setOf(ReceiptSettlementState.REFUND_OR_PARTIAL, ReceiptSettlementState.CANCELLED_OR_UNCLEAR)
    private val fields = listOf(stateField, methodField, actualPaid, actualReceived, reference, time, orderTotal, consumptionType)
    private val spaces = Regex("""\s+""")

    fun isStrictCompletion(text: String, direction: Direction): Boolean = text.trim() in
        if (direction == Direction.EXPENSE) strictPaid else strictReceived
    fun isReceiptCompletion(text: String): Boolean = text.trim() in neutral || text.trim() in strictPaid || text.trim() in strictReceived
    fun isDirectionalStatus(text: String): Boolean = when (statement("", text)) {
        ReceiptSettlementState.PAID, ReceiptSettlementState.RECEIVED -> true
        else -> false
    }
    fun isBlockingStatus(text: String): Boolean {
        val state = statement("", text)
        return state in destructiveState || state == ReceiptSettlementState.PENDING
    }

    private fun statement(field: String, value: String): ReceiptSettlementState? {
        val compact = value.filterNot(Char::isWhitespace).trimEnd('。')
        val declared = if (field.isEmpty()) stateField.matchAt(compact, 0) else null
        val label = declared?.value ?: field
        val content = if (declared != null) compact.substring(declared.range.last + 1).trimStart(':', '：') else compact
        val main = content.substringBefore('，').substringBefore(',').substringBefore('。')
        val explanatory = main != content
        // Match a complete statement or the leading status before its explanation.
        val body = main.trimEnd('>', '›', '〉').replace(optionalAmount, "").trimEnd(':', '：')
        if (label.startsWith("退款") && (body.startsWith("申请") || body in setOf("成功", "已成功", "完成", "已完成", "到账", "已到账", "退回", "已退回", "处理中")))
            return ReceiptSettlementState.REFUND_OR_PARTIAL
        if ((label.startsWith("定金") || label.startsWith("订金")) && body in setOf("已付", "已付款", "已支付", "成功", "支付成功"))
            return ReceiptSettlementState.REFUND_OR_PARTIAL
        return when {
            pending.matches(body) || plannedDebit.matches(main) -> ReceiptSettlementState.PENDING
            refundOrPartial.matches(body) -> ReceiptSettlementState.REFUND_OR_PARTIAL
            cancelled.matches(body) -> ReceiptSettlementState.CANCELLED_OR_UNCLEAR
            explanatory -> null
            body in paid -> ReceiptSettlementState.PAID
            body in received -> ReceiptSettlementState.RECEIVED
            body in neutral -> ReceiptSettlementState.COMPLETED
            body == "成功" && label in setOf("支付状态", "支付结果", "付款状态", "付款结果", "扣款状态", "扣款结果") -> ReceiptSettlementState.PAID
            body == "成功" && label in setOf("收款状态", "收款结果") -> ReceiptSettlementState.RECEIVED
            body == "成功" && label in setOf("交易状态", "交易结果") -> ReceiptSettlementState.COMPLETED
            else -> null
        }
    }

    private fun OcrTextBlock.compact() = text.filterNot(Char::isWhitespace)
    private val OcrTextBlock.clear get() = confidence in .85f..1f

    private fun describesIssuedIncome(rows: List<OcrTextBlock>, financialRows: List<OcrTextBlock>): Boolean {
        val records = rows.filter { it.clear && earningsRecord.matches(it.compact()) }
        for (row in financialRows.filter { it.clear }) {
            val text = row.compact()
            val type = transactionType.matchAt(text, 0)
            val field = type ?: descriptionField.matchAt(text, 0) ?: continue
            val inline = text.substring(field.range.last + 1).trimStart(':', '：')
            val value = if (inline.isNotEmpty()) row else rows.singleOrNull { PaymentScreenshotParser.sameRow(row, it) }
                ?.takeIf { it.clear } ?: continue
            val body = inline.ifEmpty { value.compact() }
            if (type != null && body in incomeType) return true
            if (type != null || !issuedEarnings.matches(body) || projected.containsMatchIn(body)) continue
            // A product can be named after interest or dividends. The separate personal earnings
            // record must appear directly below the same value, before an unrelated field or card.
            val box = value.polygon
            if (box.size != 4) continue
            val height = box.maxOf { it.y } - box.minOf { it.y }
            if (height <= 0f) continue
            if (records.any { link ->
                val p = link.polygon
                p.size == 4 && p.minOf { it.y } - box.maxOf { it.y } in 0f..(height * 2f) &&
                    minOf(p.maxOf { it.x }, box.maxOf { it.x }) > maxOf(p.minOf { it.x }, box.minOf { it.x }) &&
                    rows.none { between -> between !== link && between !== value && between.clear && between.polygon.size == 4 &&
                        between.polygon.minOf { it.y } > box.maxOf { it.y } && between.polygon.maxOf { it.y } <= p.minOf { it.y } }
            }) return true
        }
        return false
    }

    fun classify(receiptBlocks: List<OcrTextBlock>): ReceiptSettlement {
        val promotions = ReceiptBodyRegions.promotions(receiptBlocks)
        val rows = receiptBlocks.filterNot { it in promotions }
        val descriptions = rows.filter { contextField.matches(it.compact().trimEnd(':', '：')) }
        val financialRows = rows.filterNot { row -> descriptions.any { PaymentScreenshotParser.sameRow(it, row) } }
        val states = mutableSetOf<ReceiptSettlementState>()
        var consumerDebit = false
        var paidRecord = false
        var receivedRecord = false
        var recordedMethod = false
        var methodWithAmount = false
        var orderReference = false
        var transactionReference = false
        var orderCompleted = false
        var hasTotal = false
        var creditInstrument = false
        var debitCompleted = false
        var debitTimestamp = false
        for (row in financialRows) {
            val text = row.compact()
            if (row.clear && text == "已完成") orderCompleted = true
            if (row.clear && debitStatus.matches(text)) debitCompleted = true
            if (text in payActions) states.add(ReceiptSettlementState.PENDING)
            val direct = statement("", row.text)
            if (direct != null && (row.clear || ReceiptSettlement(direct).blocksBooking)) states.add(direct)
            // OCR sometimes merges two visible status headings into one text block.
            val words = row.text.trim().split(spaces)
            if (row.clear && words.size > 1 && words.all(::isDirectionalStatus))
                words.mapNotNullTo(states) { statement("", it) }
            val field = fields.firstNotNullOfOrNull { regex -> regex.find(text)?.takeIf { it.range.first == 0 }?.let { regex to it } } ?: continue
            val (role, match) = field
            val inline = text.substring(match.range.last + 1).trimStart(':', '：')
            val values = if (inline.isNotEmpty()) listOf(row to inline) else financialRows.filter { PaymentScreenshotParser.sameRow(row, it) }
                .map { it to it.compact() }
            for ((block, value) in values) {
                val clear = row.clear && block.clear
                when (role) {
                    stateField -> {
                        statement(match.value, value)?.let { if (clear || ReceiptSettlement(it).blocksBooking) states.add(it) }
                        if (clear && debitStatus.matches(match.value + value)) debitCompleted = true
                    }
                    methodField -> {
                        val method = value.trimEnd('>', '›', '〉')
                        if (credit.matches(method)) creditInstrument = true
                        val withoutMoney = method.replace(amountsInTender, "")
                        if (clear && values.size == 1 && !conditionalTender.containsMatchIn(withoutMoney) && tender.matches(withoutMoney)) {
                            recordedMethod = true
                            if (method != withoutMoney) methodWithAmount = true
                        }
                    }
                    consumptionType -> if (clear && values.size == 1 && recordedConsumption.matches(match.value + value)) consumerDebit = true
                    actualPaid -> if (clear && financialValue.containsMatchIn(value)) paidRecord = true
                    actualReceived -> if (clear && financialValue.containsMatchIn(value)) receivedRecord = true
                    orderTotal -> if (clear && financialValue.containsMatchIn(value)) hasTotal = true
                    reference -> if (clear && identifier.matches(value)) {
                        if (match.value.startsWith("订单")) orderReference = true else transactionReference = true
                    }
                    time -> if (clear && dateValue.matches(value)) {
                        transactionReference = true
                        if (match.value.startsWith("扣款")) debitTimestamp = true
                    }
                }
            }
        }
        val neutralComplete = ReceiptSettlementState.COMPLETED in states
        if (creditInstrument && !(debitCompleted && debitTimestamp && paidRecord)) states.add(ReceiptSettlementState.PENDING)
        if (states.none { ReceiptSettlement(it).blocksBooking }) {
            if (states.isNotEmpty() && describesIssuedIncome(rows, financialRows)) states.add(ReceiptSettlementState.RECEIVED)
            // A printed consumption type establishes a debit on a dated or referenced transaction record.
            if (consumerDebit && transactionReference) states.add(ReceiptSettlementState.PAID)
            if (transactionReference || neutralComplete || orderReference && recordedMethod) {
                if (paidRecord) states.add(ReceiptSettlementState.PAID)
                if (receivedRecord) states.add(ReceiptSettlementState.RECEIVED)
            }
            if (orderCompleted && hasTotal && methodWithAmount) states.add(ReceiptSettlementState.PAID)
        }
        val expense = ReceiptSettlementState.PAID in states
        val income = ReceiptSettlementState.RECEIVED in states
        val pending = ReceiptSettlementState.PENDING in states
        val result = when {
            ReceiptSettlementState.REFUND_OR_PARTIAL in states -> ReceiptSettlementState.REFUND_OR_PARTIAL
            ReceiptSettlementState.CANCELLED_OR_UNCLEAR in states -> ReceiptSettlementState.CANCELLED_OR_UNCLEAR
            expense && income || pending && (expense || income || neutralComplete) -> ReceiptSettlementState.CONFLICT
            expense -> ReceiptSettlementState.PAID
            income -> ReceiptSettlementState.RECEIVED
            pending -> ReceiptSettlementState.PENDING
            neutralComplete -> ReceiptSettlementState.COMPLETED
            else -> ReceiptSettlementState.UNKNOWN
        }
        return ReceiptSettlement(result)
    }
}
