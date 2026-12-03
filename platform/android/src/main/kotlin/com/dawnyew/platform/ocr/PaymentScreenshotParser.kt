package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureTimeCandidate
import com.dawnyew.core.CaptureTimeSource
import com.dawnyew.core.CaptureCategoryHint
import com.dawnyew.core.Money
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import com.dawnyew.core.Direction
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.max

enum class CaptureDisposition { REVIEW, AMBIGUOUS, UNSUPPORTED, DEFERRED }

/** Every field is an unconfirmed candidate. This object cannot write to the ledger. */
data class PaymentCaptureCandidate(
    val disposition: CaptureDisposition,
    /** Positive minor-unit magnitude; the selected token's sign is represented by direction. */
    val amountMinor: Long? = null,
    val amountCandidates: List<Long> = emptyList(),
    val merchant: String? = null,
    val localDate: String? = null,
    val localTime: String? = null,
    val messages: List<String> = emptyList(),
    /** Null when no single confident amount and direction pair can be selected. */
    val direction: Direction? = null,
    /** True only when independent, high confidence receipt rows agree. */
    val autoBookEligible: Boolean = false,
    /** A transaction-specific field or a trusted amount in the context of a bill. */
    val hasBillEvidence: Boolean = false,
    val timeCandidates: List<CaptureTimeCandidate> = emptyList(),
    val categoryHint: CaptureCategoryHint? = null,
    val timeWarnings: List<String> = emptyList(),
    val missingBillExplanation: String = "",
    val deferred: DeferredOrderEvidence? = null,
    val product: String? = null,
    val settlementState: ReceiptSettlementState = ReceiptSettlementState.UNKNOWN,
)

/** Extracts evidence for human review. A visible number does not establish a settled payment. */
object PaymentScreenshotParser {
    const val VERSION = "payment-screenshot-10"
    private const val MIN_FIELD_CONFIDENCE = 0.85f
    private const val AMOUNT_PREFIX = "(?:[+\\-−]\\s*[￥¥]?\\s*|[￥¥]\\s*[+\\-−]?\\s*)?"
    private val amount = Regex("(?<![0-9A-Za-z.,+\\-−￥¥$€£])${AMOUNT_PREFIX}((?:[1-9]\\d{0,2}(?:,\\d{3})+|0|[1-9]\\d*)\\.\\d{2})(?![0-9A-Za-z.,]|\\s*[%％])")
    private val merchantLabel = Regex("^(?:(?:商户全称|商户名称|收款方全称)[：:]?\\s*|收款方(?:[：:]\\s*|\\s+|$))(.*)$")
    private val date = Regex("(?<!\\d)(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?(?:(?:\\s+|(?<=日))(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?(?!\\d)")

    fun parse(result: OcrResult): PaymentCaptureCandidate {
        val blocks = result.blocks.filter { it.text.isNotBlank() }.take(OcrResourceLimits.MAX_TEXT_BLOCKS + 1)
        if (blocks.isEmpty()) return unsupported("未识别到可用文字，请换一张清晰截图")
        if (blocks.size > OcrResourceLimits.MAX_TEXT_BLOCKS) return unsupported("文字区域超出模型处理上限，请缩小识别范围")
        val gallery = ReceiptTimeEvidence.galleryRegions(blocks)
        val promotions = ReceiptBodyRegions.promotions(blocks)
        val receiptBlocks = blocks.filterNot { it in gallery || it in promotions }
        val settlement = ReceiptSettlementEvidence.classify(receiptBlocks)
        StoreOrderEvidence.unsettled(receiptBlocks, settlement)?.let {
            return it.copy(settlementState = if (it.disposition == CaptureDisposition.DEFERRED)
                ReceiptSettlementState.PENDING else settlement.state)
        }
        val money = ReceiptAmountEvidence.read(receiptBlocks, emptySet())
        val order = StoreOrderEvidence.read(receiptBlocks, money)
        val retail = RetailPaymentEvidence.read(receiptBlocks, money)
        val readings = receiptBlocks.flatMap(::readAmounts)
        val headlines = readings.filter { it.block !in money.excludedBlocks && isHeadline(it) }
        val foreign = receiptBlocks.any { foreignCurrency.containsMatchIn(normalize(it.text)) }
        val uncertain = settlement.blocksBooking
        val structured = order != null || retail != null
        val requiresSettlement = money.orderSummary || money.source == ReceiptAmountEvidence.Source.PAYMENT_SUMMARY
        val selected = when {
            foreign || uncertain || requiresSettlement && !settlement.settled -> null
            money.resolution == ReceiptAmountEvidence.Resolution.UNIQUE -> money.minor
            money.resolution == ReceiptAmountEvidence.Resolution.CONFLICT -> null
            money.excludedBlocks.isNotEmpty() && !hasBillAmount(receiptBlocks, headlines) -> null
            else -> headlines.map { it.minor }.distinct().singleOrNull()?.takeIf {
                headlines.all { trusted(it.block) }
            }
        }
        // A cash register reports what the merchant received. The owner of the phone
        // may be either party, so the receipt can supply a magnitude for manual review.
        val cashierReceipt = money.source == ReceiptAmountEvidence.Source.TENDER_BREAKDOWN
        val direction = selected?.takeUnless { cashierReceipt }?.let { value ->
            buildSet {
                settlement.direction?.let(::add)
                money.direction?.let(::add)
                addAll(money.printedSigns)
                if (money.source == null) headlines.filter { it.minor == value }.mapNotNullTo(this) { it.sign }
            }.singleOrNull()
        }
        val dates = parseDates(receiptBlocks, uncertain, money.source == ReceiptAmountEvidence.Source.ORDER_TENDER &&
            settlement.settled && selected != null)
        val candidates = (listOfNotNull(dates?.let { CaptureTimeCandidate(it.day, it.time,
            it.source) }) +
            ReceiptTimeEvidence.collect(blocks.filterNot { it in promotions }, gallery)).distinctBy { it.value }
        val timeWarnings = buildList {
            if (candidates.size > 1) add("画面中有多个时间，请对照账单核对交易时间。")
            if (dates == null) add("未确定交易日期，请核对日期。")
            else {
                if (dates.source == CaptureTimeSource.ORDER) add("已完成订单只显示下单时间，请对照支付凭证核对实际交易时间。")
                if (dates.source == CaptureTimeSource.CREATION) add("该笔账单显示已完成，已取账单创建时间，请对照原图核对。")
                if (dates.restored) add("交易时间缺少分隔符，已按年月日和时分秒补全，请对照原图核对。")
                if (dates.reread) add("已重新识读日期行，请对照原图核对。")
                if (dates.time == null) add("原图只读到交易日期，请核对时分秒。")
                else if (dates.time.length == 5) add("原图只读到时分，未读到秒，请对照原图核对。")
            }
        }
        val messages = buildList {
            when {
                foreign -> add("画面涉及外币，请核对实际人民币金额后填写。")
                uncertain -> add("画面含未结算、退款或转账状态，请先核对实际资金变动，再填写金额与类型。")
                selected == null -> add("未确定唯一的本次交易金额，请核对原图后填写。")
                cashierReceipt -> add("小票显示商家实收，请选择这笔账对你是支出还是收入。")
                direction == null -> add("收支方向不明确，请对照原图选择。")
                !settlement.settled -> add("未读到明确的结算状态，请核对是否已发生收支。")
            }
            addAll(timeWarnings)
        }
        val hasBillEvidence = dates != null || money.minor != null && (!requiresSettlement || settlement.settled) ||
            !requiresSettlement && hasBillAmount(receiptBlocks, headlines)
        return PaymentCaptureCandidate(
            disposition = if (selected != null && direction != null) CaptureDisposition.REVIEW else CaptureDisposition.AMBIGUOUS,
            amountMinor = selected,
            amountCandidates = when {
                selected != null -> listOf(selected)
                structured -> emptyList()
                else -> readings.map { it.minor }.distinct()
            },
            merchant = if (retail != null) retail.merchant else parseMerchant(receiptBlocks) ?: order?.merchant?.text?.trim(),
            product = if (selected != null && direction == Direction.EXPENSE)
                ReceiptProductEvidence.read(receiptBlocks, retail, order) else null,
            localDate = dates?.day, localTime = dates?.time, timeCandidates = candidates,
            messages = messages, direction = direction,
            settlementState = settlement.state,
            autoBookEligible = !structured && settlement.settled && direction != null && messages.isEmpty() &&
                corroboratedReceipt(blocks, readings, selected, direction),
            hasBillEvidence = hasBillEvidence,
            categoryHint = when {
                retail != null -> CaptureCategoryHint.SHOPPING.takeIf { direction == Direction.EXPENSE && retail.hasShoppingDetails(receiptBlocks) }
                hasBillEvidence -> ReceiptCategoryEvidence.suggest(receiptBlocks, order?.dining == true)
                else -> null
            },
            timeWarnings = timeWarnings,
            missingBillExplanation = if (!hasBillEvidence && !uncertain && !foreign && StoreOrderEvidence.missingTitleOrStatus(receiptBlocks))
                "请露出订单的付款状态或支付凭证，再点悬浮球重试。" else "",
        )
    }

    private data class AmountReading(
        val minor: Long,
        val sign: Direction?,
        val block: OcrTextBlock,
        val token: String,
    )

    private fun trusted(block: OcrTextBlock) = block.confidence.isFinite() && block.confidence in MIN_FIELD_CONFIDENCE..1f

    private val billHeadings = setOf("账单详情", "交易详情", "银行交易详情", "转账详情", "交易明细", "流水详情", "交易成功", "交易完成")
    internal val billAmountLabel = Regex("^(?:交易|转账|退款|还款|账单)金额\\s*[:：]?\\s*")
    private val billStatePrefix = Regex("^(?:交易|订单|支付|付款|退款|扣款|转账|收款|已退款|部分退款)")

    private fun isHeadline(reading: AmountReading): Boolean {
        val value = normalize(reading.block.text).replaceFirst(billAmountLabel, "")
            .removePrefix("人民币").trim().removeSuffix("元").trim()
        return value == reading.token.trim()
    }

    private fun hasBillAmount(blocks: List<OcrTextBlock>, headlines: List<AmountReading>): Boolean {
        val amountLabels = blocks.filter { trusted(it) && billAmountLabel.matches(normalize(it.text)) }
        val billHeading = blocks.any { block ->
            val text = normalize(block.text).trimStart('<', '‹', '〈').trimStart()
            trusted(block) && (text in billHeadings || ReceiptSettlementEvidence.isDirectionalStatus(text) ||
                (billStatePrefix.containsMatchIn(text) && ReceiptSettlementEvidence.isBlockingStatus(text)))
        }
        return headlines.any { reading ->
            trusted(reading.block) && (billHeading || billAmountLabel.containsMatchIn(normalize(reading.block.text)) ||
                amountLabels.any { sameRow(it, reading.block) })
        }
    }

    private fun readAmounts(block: OcrTextBlock): List<AmountReading> =
        amount.findAll(normalize(block.text)).mapNotNull { match ->
            val minor = match.groupValues[1].replace(",", "").replace(".", "").toLongOrNull()
                ?.takeIf { it in 1..Money.MAX } ?: return@mapNotNull null
            val sign = when {
                '+' in match.value -> Direction.INCOME
                '-' in match.value || '−' in match.value -> Direction.EXPENSE
                else -> null
            }
            AmountReading(minor, sign, block, match.value)
        }.toList()

    private val quickPaidFields = setOf("实付", "实付款", "实付金额", "实际支付", "支付金额", "付款金额", "扣款金额")
    private val quickReceivedFields = setOf("实收", "实收金额", "到账金额", "收款金额", "入账金额")
    private val neutralReceiptText = Regex("微信支付|支付宝|财付通|账单详情|交易详情|支付详情|订单详情|返回|完成|关闭|[0-2]?\\d:[0-5]\\d|\\d{1,3}%|(?:商户全称|商户名称|收款方|商品说明)[:：]\\s*[^0-9]{1,80}|(?:交易单号|商户单号|订单号)[:：]\\s*[A-Za-z0-9-]{4,80}")
    private val foreignCurrency = Regex("[\\p{Sc}&&[^￥¥]]|(?<![A-Za-z])(?:USD|JPY|EUR|GBP|HKD|TWD|AUD|CAD|CHF|KRW|SGD|MOP|THB|RUB|INR|MYR)(?![A-Za-z])|美元|美金|日元|日圆|日币|港[元币]|台币|欧元|英镑|韩元|新加坡元|澳元|加元", RegexOption.IGNORE_CASE)
    private val conflictingText = Regex("退款|退还|撤销|关闭交易|转账|优惠|原价|手续费|服务费|汇率|待付|待收|未付|待处理|失败|取消|外币|演示|模拟|示例|测试")

    /** Returns the field label left of a complete yuan-denominated amount (empty for a split row). */
    private fun yuanField(reading: AmountReading): String? {
        val text = normalize(reading.block.text)
        val start = text.indexOf(reading.token)
        val prefix = text.substring(0, start).trimEnd()
        val suffix = text.substring(start + reading.token.length).trim()
        if (suffix.isNotEmpty() && suffix != "元") return null
        if (!prefix.endsWith("人民币")) return null
        return prefix.removeSuffix("人民币").trimEnd().trimEnd(':', '：').trimEnd()
    }

    /** A heading, signed number, labeled currency amount and timestamp must occupy four distinct rows. */
    private fun corroboratedReceipt(
        blocks: List<OcrTextBlock>, readings: List<AmountReading>, selected: Long?, direction: Direction,
    ): Boolean {
        if (readings.size != 2 || readings.any { it.minor != selected } ||
            blocks.any { conflictingText.containsMatchIn(normalize(it.text)) }) return false
        val labels = if (direction == Direction.EXPENSE) quickPaidFields else quickReceivedFields
        val status = blocks.singleOrNull { ReceiptSettlementEvidence.isStrictCompletion(normalize(it.text), direction) } ?: return false
        val headline = readings.singleOrNull { it.sign == direction && normalize(it.block.text) == it.token } ?: return false
        val detail = readings.singleOrNull { reading ->
            val field = yuanField(reading)
            reading != headline && field != null && (field.isEmpty() || field in labels)
        } ?: return false
        val separateLabel = if (yuanField(detail).isNullOrEmpty()) {
            blocks.singleOrNull { normalize(it.text).trimEnd(':', '：').trimEnd() in labels && sameRow(it, detail.block) }
                ?: return false
        } else null
        val timestamp = blocks.singleOrNull { block ->
            val text = normalize(block.text)
            val match = date.find(text)
            match != null && match.range.last == text.lastIndex && match.groupValues[6].isNotEmpty() &&
                (match.range.first == 0 || transactionTimeLabel.matches(text.substring(0, match.range.first).trim()))
        } ?: return false
        val timeLabel = if (date.matches(normalize(timestamp.text))) {
            blocks.singleOrNull { transactionTimeLabel.matches(normalize(it.text)) && sameRow(it, timestamp) }
                ?: return false
        } else null
        val criticalRows = listOf(listOf(status), listOf(headline.block),
            listOfNotNull(detail.block, separateLabel), listOfNotNull(timestamp, timeLabel))
        val critical = criticalRows.flatten()
        if (blocks.any { it !in critical && !neutralReceiptText.matches(normalize(it.text)) }) return false
        if (critical.any { block ->
                block.confidence !in .99f..1f || block.polygon.size != 4 ||
                    block.polygon.any { !it.x.isFinite() || !it.y.isFinite() } ||
                    block.polygon.minOf { it.y } >= block.polygon.maxOf { it.y } ||
                    block.polygon.minOf { it.x } >= block.polygon.maxOf { it.x }
            }) return false
        val rows = criticalRows.map { row ->
            row.minOf { block -> block.polygon.minOf { it.y } } to row.maxOf { block -> block.polygon.maxOf { it.y } }
        }.sortedBy { it.first }
        return rows.zipWithNext().all { (above, below) -> above.second <= below.first }
    }

    internal fun sameRow(left: OcrTextBlock, right: OcrTextBlock): Boolean {
        if (left.polygon.size != 4 || right.polygon.size != 4) return false
        if ((left.polygon + right.polygon).any { !it.x.isFinite() || !it.y.isFinite() }) return false
        val leftY = left.polygon.map { it.y }.average().toFloat()
        val rightY = right.polygon.map { it.y }.average().toFloat()
        val height = max(left.polygon.maxOf { it.y } - left.polygon.minOf { it.y }, right.polygon.maxOf { it.y } - right.polygon.minOf { it.y })
        return right.polygon.minOf { it.x } >= left.polygon.maxOf { it.x } && abs(leftY - rightY) <= height / 2
    }

    private fun parseMerchant(blocks: List<OcrTextBlock>): String? {
        val candidates = blocks.mapIndexedNotNull { index, block ->
            if (!trusted(block)) return@mapIndexedNotNull null
            val match = merchantLabel.matchEntire(normalize(block.text)) ?: return@mapIndexedNotNull null
            val inline = match.groupValues[1].trim()
            val value = inline.ifEmpty {
                blocks.getOrNull(index + 1)?.takeIf { next -> trusted(next) && (sameRow(block, next) || nearbyBelow(block, next)) }?.text?.trim().orEmpty()
            }
            value.takeIf { it.length in 1..80 && !it.contains('：') && !it.contains(':') && !ReceiptSettlementEvidence.isDirectionalStatus(it) && !amount.containsMatchIn(it) && !date.containsMatchIn(it) }
        }.distinct()
        return candidates.singleOrNull()
    }

    private fun nearbyBelow(label: OcrTextBlock, value: OcrTextBlock): Boolean {
        if (label.polygon.size != 4 || value.polygon.size != 4) return false
        if ((label.polygon + value.polygon).any { !it.x.isFinite() || !it.y.isFinite() }) return false
        val bottom = label.polygon.maxOf { it.y }
        val height = bottom - label.polygon.minOf { it.y }
        val gap = value.polygon.minOf { it.y } - bottom
        val overlap = minOf(label.polygon.maxOf { it.x }, value.polygon.maxOf { it.x }) -
            maxOf(label.polygon.minOf { it.x }, value.polygon.minOf { it.x })
        return height > 0 && overlap > 0 && gap in 0f..(height * 1.5f)
    }

    private val transactionTimeLabel = Regex("(?:交易|支付|付款|扣款|收款|入账|到账)(?:时间|日期)\\s*[:：]?")
    private val creationTimeLabel = Regex("创建时间\\s*[:：]?")
    private val orderTimeLabel = Regex("""下单时间\s*[:：]?""")
    private const val OTHER_METADATA = "(?:(?:消费|到期|发货|签收)(?:时间|日期)|会员到期|创建日期|订单号|商户单号|交易单号)"
    private const val OTHER_DATE_FIELD = "(?:$OTHER_METADATA|下单(?:时间|日期))"
    private val orderMetadataLabel = Regex("""$OTHER_METADATA\s*[:：]?\s*$""")
    private val paymentMetadataLabel = Regex("(?:$OTHER_DATE_FIELD|创建时间)\\s*[:：]?\\s*$")
    private val creationMetadataLabel = Regex("$OTHER_DATE_FIELD\\s*[:：]?\\s*$")
    private val productLabel = Regex("^商品(?:说明)?(?:[：:\\s]+|$)")
    private data class TransactionTime(val day: String, val time: String?, val restored: Boolean = false,
        val source: CaptureTimeSource = CaptureTimeSource.TRANSACTION, val reread: Boolean = false)
    private val joinedIsoTime = Regex("(20\\d{2}-\\d{2}-\\d{2})(\\d{2}:\\d{2}:\\d{2})")
    private val joinedChineseTime = Regex("(20\\d{2})年(\\d{2})月?(\\d{2})(\\d{2}:\\d{2}:\\d{2})")
    private val dateStart = Regex("20\\d{2}[年./-]\\d")

    private fun restoreJoinedTime(value: String): TransactionTime? {
        // A missing separator is recoverable only with all six fixed-width fields intact.
        val iso = joinedIsoTime.matchEntire(value)
        val (day, time) = if (iso != null) iso.groupValues[1] to iso.groupValues[2] else {
            val chinese = joinedChineseTime.matchEntire(value) ?: return null
            val (year, month, dayOfMonth, clock) = chinese.destructured
            "$year-$month-$dayOfMonth" to clock
        }
        return runCatching { TransactionTime(LocalDate.parse(day).toString(),
            LocalTime.parse(time).format(DateTimeFormatter.ISO_LOCAL_TIME), restored = true) }.getOrNull()
    }

    private fun parseDates(blocks: List<OcrTextBlock>, uncertain: Boolean, completedOrder: Boolean): TransactionTime? {
        val fromCreation = blocks.none { transactionTimeLabel.find(normalize(it.text))?.range?.first == 0 }
        val orderTime = completedOrder && fromCreation && blocks.none { creationTimeLabel.find(normalize(it.text))?.range?.first == 0 }
        if (fromCreation && !orderTime && (uncertain || blocks.none {
                val text = normalize(it.text)
                trusted(it) && ReceiptSettlementEvidence.isReceiptCompletion(text)
            })) return null
        val source = when {
            orderTime -> CaptureTimeSource.ORDER
            fromCreation -> CaptureTimeSource.CREATION
            else -> CaptureTimeSource.TRANSACTION
        }
        val target = when {
            orderTime -> orderTimeLabel
            fromCreation -> creationTimeLabel
            else -> transactionTimeLabel
        }
        val otherDateLabel = when {
            orderTime -> orderMetadataLabel
            fromCreation -> creationMetadataLabel
            else -> paymentMetadataLabel
        }
        val declaredLabels = blocks.filter { target.find(normalize(it.text))?.range?.first == 0 }
        val timeLabels = declaredLabels.filter { trusted(it) && target.matches(normalize(it.text)) }
        val resolvedLabels = mutableSetOf<OcrTextBlock>()
        val productLabels = blocks.filter { trusted(it) && productLabel.matches(normalize(it.text)) }
        val otherLabels = blocks.filter { trusted(it) && otherDateLabel.matches(normalize(it.text)) } + productLabels
        val values = blocks.filter(::trusted).mapNotNull { block ->
            val text = normalize(block.text)
            val inline = target.find(text)?.takeIf { it.range.first == 0 }
            val value = if (inline == null) text else text.substring(inline.range.last + 1).trimStart()
            val match = date.matchEntire(value)
            if (inline == null && otherLabels.any { sameRow(it, block) }) return@mapNotNull null
            val rowLabels = timeLabels.filter { sameRow(it, block) }
            val label = if (inline != null) block.takeIf { rowLabels.isEmpty() } else {
                val candidates = if (match != null && rowLabels.isEmpty()) timeLabels.filter { nearbyBelow(it, block) } else rowLabels
                candidates.singleOrNull()
            } ?: return@mapNotNull null
            val reading = if (match == null) {
                if ("时间" !in (inline?.value ?: label.text)) return@mapNotNull null
                restoreJoinedTime(value)
            } else runCatching {
                val day = LocalDate.of(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
                val (hour, minute, second) = match.groupValues.drop(4)
                val time = when {
                    hour.isEmpty() -> null
                    second.isEmpty() -> LocalTime.of(hour.toInt(), minute.toInt()).toString()
                    else -> LocalTime.of(hour.toInt(), minute.toInt(), second.toInt()).format(DateTimeFormatter.ISO_LOCAL_TIME)
                }
                TransactionTime(day.toString(), time)
            }.getOrNull()
            if (reading == null) return@mapNotNull null
            resolvedLabels += label
            reading.copy(source = source, reread = block.reread)
        }
        if (!resolvedLabels.containsAll(declaredLabels)) return null
        val resolved = values.distinct().singleOrNull() ?: return null
        if (resolved.restored || resolved.source != CaptureTimeSource.TRANSACTION || resolved.reread) {
            val possibleDates = blocks.sumOf { block ->
                val text = normalize(block.text)
                dateStart.findAll(text).count { start ->
                    val prefix = text.substring(0, start.range.first)
                    val productDate = (productLabel.containsMatchIn(text) || productLabels.any { sameRow(it, block) }) &&
                        !dateStart.containsMatchIn(prefix) && !transactionTimeLabel.containsMatchIn(prefix) &&
                        !creationTimeLabel.containsMatchIn(prefix)
                    val metadata = trusted(block) && (otherDateLabel.containsMatchIn(prefix) || productDate) ||
                        prefix.isEmpty() && otherLabels.any { sameRow(it, block) } && timeLabels.none { sameRow(it, block) }
                    !metadata
                }
            }
            if (possibleDates != 1) return null
        }
        return resolved
    }

    private fun normalize(text: String) = text.replace('\u3000', ' ').replace('\u00a0', ' ').trim()
    private fun unsupported(message: String) = PaymentCaptureCandidate(CaptureDisposition.UNSUPPORTED, messages = listOf(message))
}
