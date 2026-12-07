package com.dawnyew.platform.ocr

import com.dawnyew.core.*
import org.junit.Assert.*
import org.junit.Test

class CompletedRefundTest {
    private fun row(s: String, y: Int, x: Int = 100, w: Int = 110) = OcrTextBlock(s, .99f, listOf(
        OcrPoint(x.toFloat(), y.toFloat()), OcrPoint((x+w).toFloat(), y.toFloat()),
        OcrPoint((x+w).toFloat(), (y+24).toFloat()), OcrPoint(x.toFloat(), (y+24).toFloat())))
    private val bill = listOf(row("账单详情", 10, 5), row("某航空服务", 60), row("0.10", 98),
        row("退款成功", 139), row("关联记录", 200, 0), row("查看原账单", 200, 160),
        row("创建时间", 245, 0), row("2025-05-1416:28:35", 245, 160),
        row("退款方式", 290, 0), row("某行信用卡(1234)>", 290, 160),
        row("银行处理中", 345), row("05-1416:28", 380), row("银行处理成功", 415),
        row("05-1416:28", 450), row("商品说明", 495, 0), row("退款-班车票", 495, 160))
    private fun parse(rows: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(rows, "test"))

    @Test fun completedBuyerRefundOffersLinkedReview() {
        val result = parse(bill.reversed())
        assertEquals(10L, result.amountMinor)
        assertEquals(Direction.INCOME, result.direction)
        assertEquals("REFUNDED", result.settlementState.name)
        assertEquals(CaptureDisposition.REVIEW, result.disposition)
        assertEquals("某航空服务", result.merchant)
        assertEquals("退款-班车票", result.product)
        assertEquals("2025-05-14T16:28:35", result.preferredTime?.value)
        assertFalse(result.autoBookEligible)
        assertTrue(result.hasBillEvidence)
    }

    @Test fun purchaseOrUnresolvedRefundDoesNotOfferIncomingCash() {
        for (extra in listOf("部分退款", "退款失败", "退款处理中", "支付成功", "已退给买家", "退款给顾客", "向买家退款", "USD 1.00", "1.00")) {
            assertNull(extra, parse(bill + row(extra, 555)).direction)
        }
        assertNull(parse(bill + row("支付状态", 555, 0) + row("成功", 555, 170)).direction)
        assertNull(parse(bill + row("交易已撤销", 555)).direction)
        for (status in listOf("待退款", "退款处理中", "退款失败")) {
            assertNull(status, parse(bill.map { if(it.text == "退款成功") it.copy(text=status) else it }).direction)
        }
        assertNull(parse(bill.filterNot { it.text == "退款方式" }).direction)
        assertNull(parse(bill.map { if (it.text=="0.10") it.copy(text="-0.10") else it }).direction)
        assertNull(parse(bill.map { if (it.text=="0.10") it.copy(confidence=.50f) else it }).direction)
    }

    @Test fun laterBankCompletionPreventsDefaultingToTheCreationTime() {
        val result = parse(bill.map { if (it.text=="05-1416:28" && it.polygon.first().y > 420) it.copy(text="05-15 17:30") else it })
        assertEquals(10L, result.amountMinor)
        assertNull(result.preferredTime)
    }

    @Test fun bankProgressMustShowAFinalSuccessfulStepAfterProcessing() {
        val incomplete = bill.filterNot { it.text == "银行处理成功" } + row("退款进度", 315, 0)
        for (rows in listOf(incomplete, incomplete + row("银行处理成功", 300),
            incomplete + row("银行处理成功", 415).copy(confidence=.6f),
            incomplete + row("银行受理成功", 415))) {
            val candidate = parse(rows)
            assertNull(candidate.amountMinor)
            assertNull(candidate.direction)
            assertNull(candidate.preferredTime)
            assertFalse(candidate.autoBookEligible)
        }
    }

    @Test fun cardSuffixAndLowConfidenceIconInBillManagementStillDescribeOneRefund() {
        val rows = bill.map { if (it.text.endsWith("卡(1234)>")) it.copy(text="某银信卡(1234)>") else it } +
            row("账单管理", 650, 0) + row("1", 690, 350).copy(confidence=.27f)
        assertEquals(10L, parse(rows).amountMinor)
    }

    @Test fun backChevronJoinedToTheHeadingPreservesOnlyACompletedRefund() {
        fun withHeading(label: String) = bill.map { if (it.text == "账单详情") it.copy(text = label) else it }
        val rows = withHeading("く账单详情")
        val result = parse(rows)
        assertEquals(ReceiptSettlementState.REFUNDED, result.settlementState)
        assertEquals(10L, result.amountMinor)
        assertEquals(Direction.INCOME, result.direction)
        assertNull(parse(rows.filterNot { it.text == "银行处理成功" }).direction)
        assertNull(parse(withHeading("历史账单详情")).direction)
        assertNull(parse(withHeading("账单详情帮助")).direction)
    }
}
