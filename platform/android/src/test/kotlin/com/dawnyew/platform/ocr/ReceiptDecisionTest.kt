package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class ReceiptDecisionTest {
    private fun row(text: String, y: Int, x: Int = 10, width: Int = 120): OcrTextBlock {
        val left = x.toFloat()
        val top = y.toFloat()
        return OcrTextBlock(text, .99f, listOf(OcrPoint(left, top), OcrPoint(left + width, top),
            OcrPoint(left + width, top + 20), OcrPoint(left, top + 20)))
    }

    private val items = listOf(
        row("订单明细", 10), row("商品甲", 80), row("到手￥35.00", 80, 200),
        row("商品乙", 120), row("到手￥15.00", 120, 200), row("运费 ￥5.00", 155),
        row("实际支付", 200), row("共减￥4.00 合计￥51.00", 200, 190),
        row("订单号", 240), row("82400000000", 240, 190),
        row("支付方式", 280), row("银行卡支付", 280, 190), row("展开订单详情", 320),
    )
    private fun parse(rows: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(rows, "offline"))

    @Test fun paidAmountIsIndependentOfNonFinancialTextAndIndividualItemPrices() {
        val substitutions = mapOf("订单号" to "订单编号", "实际支付" to "实付款", "商品甲" to "旅行套装",
            "展开订单详情" to "更多", "到手￥35.00" to "到手￥17.50")
        val layouts = listOf(items, items + row("支付成功", 45), items + row("其他快递 · 运输中", 365),
            items.filterNot { it.text == "展开订单详情" }, items.shuffled(kotlin.random.Random(42))) +
            substitutions.map { (from, to) -> items.map { if (it.text == from) it.copy(text = to) else it } }
        for (rows in layouts) {
            val result = parse(rows)
            assertEquals(ReceiptSettlementState.PAID, result.settlementState)
            assertEquals(5100L, result.amountMinor)
            assertEquals(Direction.EXPENSE, result.direction)
            assertEquals(listOf(5100L), result.amountCandidates)
            assertNull(result.localDate)
            assertFalse(result.autoBookEligible)
        }
    }

    @Test fun successfulStatusDoesNotTurnPromotionalCopyIntoThePaymentAmount() {
        for (advert in listOf("使用钱包支付￥42.60享优惠", "您已获得￥12.30补贴金", "您可领取返利 25.00 元")) {
            val result = parse(listOf(row("支付成功", 10), row(advert, 50), row("查看订单", 95)))
            assertNull(advert, result.amountMinor)
            assertFalse(result.autoBookEligible)
        }
    }

    @Test fun changingOnlyTheFundsStateCannotBookAnUnpaidOrRefundedOrder() {
        for (status in listOf("等待付款", "已退款", "退款处理中", "交易已关闭")) {
            val result = parse(items + row(status, 45))
            assertNull(status, result.amountMinor)
            assertNull(status, result.direction)
            assertFalse(result.autoBookEligible)
        }
    }
}
