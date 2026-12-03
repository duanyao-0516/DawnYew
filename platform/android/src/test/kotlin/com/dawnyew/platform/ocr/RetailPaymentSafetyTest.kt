package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RetailPaymentSafetyTest {
    private fun line(text: String, y: Float, left: Float = 10f, right: Float = 490f) =
        OcrTextBlock(text, .99f, listOf(
            OcrPoint(left, y), OcrPoint(right, y), OcrPoint(right, y + 22f), OcrPoint(left, y + 22f),
        ))

    private fun parse(vararg rows: String) = PaymentScreenshotParser.parse(
        OcrResult(rows.mapIndexed { index, text -> line(text, index * 32f) }, "offline-test"))

    private fun assertNoSettledCharge(candidate: PaymentCaptureCandidate) {
        assertFalse("A complete expense or income must not be prefilled from this page",
            candidate.hasBillEvidence && candidate.amountMinor != null && candidate.direction != null)
        assertFalse(candidate.autoBookEligible)
    }

    @Test fun aCheckoutPromotionAndCreditServiceBadgesDoNotProveAChargeOrDebt() {
        val result = parse("确认订单", "支付方式", "京东支付", "预计优惠¥6.98", "去支付",
            "猜你喜欢", "包邮 先享后付", "¥15.17红包", "点击领取")
        assertNoSettledCharge(result)
        assertNull(result.deferred)
    }

    @Test fun unsuccessfulOrdersAndActualRefundStatusesTakePrecedenceOverHistoricalPayment() {
        for (status in listOf("待付款", "交易关闭", "退款成功", "部分退款")) {
            val result = parse("订单详情", status, "京东支付¥88.80，共优惠¥6.98", "实付款 合计¥88.80",
                "支付方式：银行卡支付", "支付时间：2026-06-15 12:20:21", "订单编号：100000000123")
            assertNoSettledCharge(result)
            assertNull(result.deferred)
        }
    }

    @Test fun twoDifferentPaymentSummariesCannotEstablishOneSettledAmount() {
        assertNoSettledCharge(parse("支付成功", "京东支付¥88.80，共优惠¥6.98", "查看订单",
            "支付成功", "京东支付¥78.80，共优惠¥5.00", "查看订单"))
    }

    @Test fun conflictingPaidOrderAndGatewayTotalsCannotEstablishOneExpense() {
        assertNoSettledCharge(parse("正在出库", "实付款 共减¥10.00 合计¥88.80", "订单编号：100000000123",
            "支付方式：银行卡支付", "支付时间：2026-06-15 12:20:21", "支付成功", "京东支付¥78.80，共优惠¥5.00"))
        assertNoSettledCharge(parse("订单详情", "已完成", "共1份 总价￥35.1", "订单信息",
            "支付方式：微信￥35.1", "支付成功", "京东支付¥78.80，共优惠¥5.00"))
    }

    @Test fun paymentStatusInADifferentColumnCannotCertifyThePrice() {
        val blocks = listOf(line("支付成功", 60f, 10f, 120f), line("京东支付¥78.80，共优惠¥5.00", 92f, 300f, 700f))
        assertNoSettledCharge(PaymentScreenshotParser.parse(OcrResult(blocks, "offline-test")))
    }
}
