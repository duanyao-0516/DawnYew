package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class ReceiptSettlementEvidenceTest {
    private fun line(text: String, y: Int, x: Int = 0, width: Int = 100, confidence: Float = .99f) =
        OcrTextBlock(text, confidence, listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint(x + width.toFloat(), y.toFloat()),
            OcrPoint(x + width.toFloat(), y + 18f), OcrPoint(x.toFloat(), y + 18f)))

    private fun classify(vararg text: String) = ReceiptSettlementEvidence.classify(text.mapIndexed { i, s -> line(s, 32 * i) })

    @Test fun transactionCompletionAndFulfillmentAloneDoNotSpecifyCashDirection() {
        val neutral = classify("交易成功", "18.00")
        assertEquals(ReceiptSettlementState.COMPLETED, neutral.state)
        assertNull(neutral.direction)
        assertTrue(neutral.settled)
        for (status in listOf("已完成", "已签收", "已发货", "将要发货"))
            assertEquals(ReceiptSettlementState.UNKNOWN, classify(status, "总计¥32.12").state)
    }

    @Test fun actualReceiptOrDebitHasThePrintedDirectionWithoutAnyMoneySelection() {
        assertEquals(Direction.EXPENSE, classify("当前状态：已扣款").direction)
        assertEquals(Direction.INCOME, classify("入账成功").direction)
        assertEquals(Direction.INCOME, classify("交易成功", "实收金额：¥36.00").direction)
        assertEquals(Direction.INCOME, classify("实际到账金额：¥36.00", "交易流水号：A12345678").direction)
        assertEquals(Direction.INCOME, classify("到账金额：¥36.00", "交易流水号：编号", "入账时间：2026年3月1日 10:30").direction)
        assertEquals(Direction.EXPENSE, classify("实际支付￥22.00", "交易单号：ABC12345678").direction)
    }

    @Test fun orderAccountingUsesAnActualPaidFieldAndTenderRegardlessOfPlatformOrFoldButtons() {
        val order = listOf(line("实付款", 20), line("共减¥2.00 合计¥30.00", 20, 180),
            line("订单编号", 70), line("20260312345", 70, 180), line("支付方式", 100), line("某城银行卡支付", 100, 180))
        assertEquals(ReceiptSettlementState.PAID, ReceiptSettlementEvidence.classify(order).state)
        assertEquals(ReceiptSettlementState.UNKNOWN, ReceiptSettlementEvidence.classify(order.dropLast(1)).state)
        for (damaged in listOf("银卡支付", "推迟支付", "支持银行卡支付")) {
            assertEquals(ReceiptSettlementState.UNKNOWN, ReceiptSettlementEvidence.classify(order.dropLast(1) + line(damaged, 100, 180)).state)
        }
        assertEquals(ReceiptSettlementState.UNKNOWN, ReceiptSettlementEvidence.classify(order.map {
            if (it.text == "实付款") it.copy(text = "商品总价") else it }).state)
        val noFunds = order + line("确认订单", 140) + line("去支付", 170)
        assertTrue(ReceiptSettlementEvidence.classify(noFunds).blocksBooking)
    }

    @Test fun restaurantReceiptDoesNotRequireAnOrderIdentifier() {
        val receipt = classify("已完成", "共1份 总价￥35.1", "支付方式：扫码付-三-微信￥35.1")
        assertEquals(ReceiptSettlementState.PAID, receipt.state)
        assertEquals(ReceiptSettlementState.UNKNOWN, classify("已完成", "共1份 总价￥35.1", "支付方式：银行卡支付").state)
        assertEquals(ReceiptSettlementState.UNKNOWN, classify("已完成", "支付方式：扫码付-三-微信￥35.1").state)
    }

    @Test fun confirmedDebitOfAnEarlierDeferredPurchaseIsPaidAtCollection() {
        val receipt = arrayOf("扣款成功", "支付方式：先用后付", "实付款：￥25.86", "扣款时间：2026-11-28 17:30:10")
        assertEquals(ReceiptSettlementState.PAID, classify(*receipt).state)
        assertEquals(ReceiptSettlementState.PAID, classify("扣款状态：成功", *receipt.drop(1).toTypedArray()).state)
        assertTrue(classify(*receipt, "尚未扣款").blocksBooking)
        assertTrue(classify(*receipt, "退款已到账").blocksBooking)
        assertTrue(classify(*receipt, "尾款待支付").blocksBooking)
        assertTrue(classify("实付款：￥25.86", "支付方式：先用后付", "订单号：123456789").blocksBooking)
    }

    @Test fun pendingCreditRefundPartialAndCancelledFundsBlockEvenAlongsideHistoricSuccess() {
        for (status in listOf("待对方收款", "支付中", "支付方式：货到付款", "结算方式：先用后付", "付款方式：分期支付")) {
            val candidate = classify(status)
            assertEquals(status, ReceiptSettlementState.PENDING, candidate.state)
            assertFalse(candidate.settled)
        }
        for (status in listOf("退款申请处理中", "退款结果：已到账", "已付定金", "付款状态：定金支付成功", "部分退款")) {
            assertEquals(status, ReceiptSettlementState.REFUND_OR_PARTIAL, classify("支付成功", status).state)
        }
        for (status in listOf("订单已撤销", "支付失败，请重新支付", "交易状态：处理中", "转账成功")) {
            assertEquals(status, ReceiptSettlementState.CANCELLED_OR_UNCLEAR, classify(status).state)
        }
        assertEquals(ReceiptSettlementState.CONFLICT, classify("支付成功", "等待付款").state)
        assertEquals(ReceiptSettlementState.CONFLICT, classify("已付款", "已收款").state)
    }

    @Test fun earningsRequireAnActualTransactionRoleOrAnIndependentlyLinkedAccountRecord() {
        val receipt = listOf(line("交易成功", 0), line("0.02", 25), line("商品说明", 75),
            line("某基金-2026.11.26-收益发放", 75, 150, 250), line("查看收益明细>", 110, 150))
        fun result(rows: List<OcrTextBlock>) = ReceiptSettlementEvidence.classify(rows)
        assertEquals(ReceiptSettlementState.RECEIVED, result(receipt).state)
        assertEquals(ReceiptSettlementState.UNKNOWN, result(receipt.drop(1)).state)
        for (type in listOf("利息入账", "利息收入", "收益发放")) {
            assertEquals(ReceiptSettlementState.RECEIVED, classify("交易成功", "交易类型：$type").state)
            assertFalse(classify("交易类型：$type").settled)
        }
        for (invalid in listOf(
            receipt.dropLast(1), receipt.dropLast(1) + line("查看收益明细>", 540, 150),
            receipt.dropLast(1) + line("查看收益明细>", 110, 500),
            receipt.map { if (it.text == "商品说明") it.copy(text = "账单分类") else it },
            receipt.map { if (it.text.contains("某基金")) it.copy(text = "收益发放教程") else it },
            receipt.map { if (it.text.contains("某基金")) it.copy(text = "预计收益-2026.11.26-收益发放") else it },
            receipt.take(3) + line("交易类型：利息收入", 75, 150),
            receipt.take(2) + line("猜你喜欢", 45) + receipt.drop(2),
        )) assertEquals(ReceiptSettlementState.COMPLETED, result(invalid).state)
        assertTrue(result(receipt + line("收益未发放", 190)).blocksBooking)
        assertEquals(ReceiptSettlementState.CONFLICT, classify("支付成功", "交易类型：利息收入").state)
    }

    @Test fun scopeStatusToTheReceiptNotProductsPromotionsOrCustomerActions() {
        val rows = listOf(line("交易状态", 10), line("支付成功", 10, 140),
            line("商品说明", 45), line("退款成功", 45, 140), line("申请退款", 80), line("联系商家", 110),
            line("猜你喜欢", 150), line("收款到账", 185))
        assertEquals(ReceiptSettlementState.PAID, ReceiptSettlementEvidence.classify(rows).state)
        assertEquals(ReceiptSettlementState.UNKNOWN, classify("支付成功，领最高99元奖励", "商品：支付成功", "申请退款", "余额¥99.00").state)
        for (text in listOf("支持货到付款", "冷冻白条鸡", "分期付款优惠"))
            assertEquals(ReceiptSettlementState.PAID, classify("支付成功", text).state)
    }

    @Test fun creditMethodIsBoundToItsFieldAndWeakCompletedTextCannotAuthorizeAPayment() {
        val success = listOf(line("支付成功", 0))
        assertEquals(ReceiptSettlementState.PAID, ReceiptSettlementEvidence.classify(success + line("京东白条", 50)).state)
        val credit = success + line("支付方式", 50) + line("京东白条", 50, 150)
        assertTrue(ReceiptSettlementEvidence.classify(credit).blocksBooking)
        val weak = ReceiptSettlementEvidence.classify(listOf(line("收款到账", 0, confidence = .7f), line("+9.99", 45)))
        assertEquals(ReceiptSettlementState.UNKNOWN, weak.state)
        assertFalse(weak.settled)
    }
}
