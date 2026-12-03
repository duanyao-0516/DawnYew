package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class ReceiptAmountEvidenceTest {
    private fun cell(text: String, y: Int, x: Int = 0, width: Int = 100, score: Float = .99f) =
        OcrTextBlock(text, score, listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint(x + width.toFloat(), y.toFloat()),
            OcrPoint(x + width.toFloat(), y + 20f), OcrPoint(x.toFloat(), y + 20f)))

    @Test fun aPaidRowOwnsItsTotalRegardlessOfItemsBrandTimestampOrLogistics() {
        val products = listOf(cell("A商品", 10), cell("到手价￥18.20", 10, 220),
            cell("B商品", 40), cell("到手价￥21.00", 40, 220))
        for (row in listOf(listOf(cell("实付款 共减￥8.50 合计￥39.20", 90)), listOf(
            cell("实付款", 90), cell("共减￥8.50", 90, 120), cell("合计", 90, 245), cell("￥39.20", 90, 460)))) {
            val e = ReceiptAmountEvidence.read((products + row + cell("猜你喜欢", 170) + cell("实付金额￥8.80", 200)).reversed())
            assertEquals(ReceiptAmountEvidence.Resolution.UNIQUE, e.resolution)
            assertEquals(3920L, e.minor)
            assertEquals(Direction.EXPENSE, e.direction)
        }
    }

    @Test fun aMixedRowRecognizesTheReceiptAmountRatherThanTheOtherMoneyRoles() {
        val e = ReceiptAmountEvidence.read(listOf(cell("运费￥1.20 优惠￥3.00 实收款￥16.80 余额￥99.00", 40)))
        assertEquals(1680L, e.minor)
        assertEquals(Direction.INCOME, e.direction)
        val onlyPrices = listOf(cell("商品原价￥16.80", 10), cell("优惠券￥1.20", 40), cell("合计￥15.60", 70),
            cell("待扣金额￥15.60", 100), cell("优惠后实付价￥15.60", 130))
        val none = ReceiptAmountEvidence.read(onlyPrices)
        assertEquals(ReceiptAmountEvidence.Resolution.INSUFFICIENT, none.resolution)
        assertTrue(none.excludedBlocks.containsAll(onlyPrices))
    }

    @Test fun chargeAndReceiptAmountConflictsAndDamagedActualRowsCannotFallBack() {
        val initial = listOf(cell("实付 ￥10.00", 30))
        for (extra in listOf(cell("到账金额￥10.00", 100), cell("扣款金额￥10.02", 100),
            cell("实付款/￥1..30", 100), cell("实收款", 100, score = .64f))) {
            assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT, ReceiptAmountEvidence.read(initial + extra).resolution)
        }
        val duplicated = listOf(cell("账单详情", 0), cell("实付￥10.00", 30),
            cell("账单详情", 100), cell("实付￥10.00", 130))
        assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT, ReceiptAmountEvidence.read(duplicated).resolution)
        val twoOrders = listOf(cell("实付款 ￥10.00", 20), cell("订单编号：A9000000001", 50),
            cell("实付款 ￥10.00", 95), cell("订单号：A9000000002", 125))
        assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT, ReceiptAmountEvidence.read(twoOrders).resolution)
    }

    @Test fun aReceiptStatusCanStandAloneAboveItsAmountWithoutOwningItemPrices() {
        val status = cell("已收款", 0)
        val amount = listOf(cell("收款金额", 90), cell("￥28.70", 90, 175))
        val receipt = PaymentScreenshotParser.parse(com.dawnyew.core.OcrResult(listOf(status) + amount, "offline-test"))
        assertEquals(2870L, receipt.amountMinor)
        assertEquals(Direction.INCOME, receipt.direction)
        assertFalse(receipt.autoBookEligible)
        assertEquals(4990L, ReceiptAmountEvidence.read(listOf(cell("已收款￥49.90", 0))).minor)
        for (bad in listOf(cell("收款金额", 145), cell("已收款：￥I0.86", 145))) {
            assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT,
                ReceiptAmountEvidence.read(listOf(status, bad) + amount).resolution)
        }
        val product = listOf(status, cell("挂件", 38), cell("￥18.90", 38, 175))
        assertNull(PaymentScreenshotParser.parse(com.dawnyew.core.OcrResult(product, "offline-test")).amountMinor)
    }

    @Test fun paymentSummariesUseNearbySuccessOnlyAndTheMatchingOrderTenderIsIndependentOfUnitPrices() {
        val paid = listOf(cell("支付成功", 10), cell("京东支付￥32.15，共优惠￥5.20", 40))
        assertEquals(ReceiptAmountEvidence.Source.PAYMENT_SUMMARY, ReceiptAmountEvidence.read(paid).source)
        assertNull(ReceiptAmountEvidence.read(listOf(paid[0], cell(paid[1].text, 40, 180))).minor)
        val receipt = listOf(cell("订单详情", 5), cell("共4份 总价￥32.15", 80), cell("订单信息", 120),
            cell("支付方式", 150), cell("扫码支付-三方-微信￥32.15", 150, 220))
        assertEquals(ReceiptAmountEvidence.Source.ORDER_TENDER, ReceiptAmountEvidence.read(receipt).source)
        assertEquals(3215L, ReceiptAmountEvidence.read(receipt).minor)
        assertNull(ReceiptAmountEvidence.read(receipt.dropLast(1) + cell("微信￥42.16", 150, 220)).minor)
    }

    @Test fun aMarketingSuccessMessageAndPriceCellsAreNotACashMovement() {
        val rows = listOf(cell("支付成功", 0), cell("毛绒玩具", 40), cell("￥19.00", 40, 220),
            cell("配送费", 80), cell("￥6.00", 80, 220), cell("猜你喜欢", 140), cell("实收款¥10.50", 170))
        val money = ReceiptAmountEvidence.read(rows)
        assertEquals(ReceiptAmountEvidence.Resolution.INSUFFICIENT, money.resolution)
        assertTrue(rows.filter { it.text.startsWith("￥") || it.text.startsWith("实收款") }.all { it in money.excludedBlocks })
        assertNull(PaymentScreenshotParser.parse(com.dawnyew.core.OcrResult(rows, "offline-test")).amountMinor)
    }

    @Test fun signedHeadlineCorroboratesTheActualFieldAndAdvertisementsCannotRestartTheReceipt() {
        val conflict = ReceiptAmountEvidence.read(listOf(cell("支付成功", 0), cell("-88.00", 30), cell("实付金额:￥8.80", 65)))
        assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT, conflict.resolution)
        val ads = listOf(cell("交易成功", 0), cell("-88.00", 30), cell("猜你喜欢", 75), cell("支付成功", 120), cell("钱包支付￥8.80", 150))
        val e = ReceiptAmountEvidence.read(ads)
        assertNull(e.minor)
        assertTrue(ads.takeLast(2).all { it in e.excludedBlocks })
        val mixed = ReceiptAmountEvidence.read(listOf(cell("优惠-￥8.80 实收款+￥8.80", 50)))
        assertEquals(setOf(Direction.INCOME), mixed.printedSigns)
        assertEquals(setOf(Direction.INCOME), ReceiptAmountEvidence.read(listOf(cell("实付款 +15.0", 30))).printedSigns)
        assertEquals(setOf(Direction.EXPENSE), ReceiptAmountEvidence.read(listOf(cell("实收金额 -88", 30))).printedSigns)
    }

    @Test fun orderSummaryRoleCoversInlineHorizontalAndStackedBreakdowns() {
        for (rows in listOf(listOf(cell("实付款 合计¥12.30", 0)), listOf(cell("实付款", 0), cell("合计¥12.30", 0, 210)),
            listOf(cell("实付款", 0), cell("共减¥1.00", 28), cell("合计¥12.30", 55)))) {
            val money = ReceiptAmountEvidence.read(rows)
            assertTrue(money.orderSummary)
            assertEquals(1230L, money.minor)
        }
        assertFalse(ReceiptAmountEvidence.read(listOf(cell("实付¥12.30", 50))).orderSummary)
    }

    @Test fun terminalCurrencyAgreesWithNetCollectedAndNeverAssignsTheCashiersDirection() {
        fun parsed(detail: String, total: String, change: String) = ReceiptAmountEvidence.read(listOf(
            cell("原价：28.00", 25), cell("现价：14", 54), cell("支付：$detail", 54, 210),
            cell("实收：$total", 84), cell("找零：$change", 84, 210)))
        for (money in listOf(parsed("数字人民币：￥14，积分抵现：￥2", "14", "0"),
            parsed("银行卡：￥7.50、现金：￥10，代金券：￥3", "14", "3.50"))) {
            assertEquals(1400L, money.minor)
            assertEquals(ReceiptAmountEvidence.Source.TENDER_BREAKDOWN, money.source)
            assertNull(money.direction)
        }
        for (money in listOf(parsed("积分抵扣：￥14", "14", "0"), parsed("未知方式：￥14", "14", "0"),
            parsed("现金：￥16.00，积分抵现：￥2", "14", "0"), parsed("银行卡：￥16", "14", "2"))) {
            assertEquals(ReceiptAmountEvidence.Resolution.CONFLICT, money.resolution)
            assertNull(money.minor)
        }
    }
}
