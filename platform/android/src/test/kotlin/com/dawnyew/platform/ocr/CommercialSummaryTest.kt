package com.dawnyew.platform.ocr

import com.dawnyew.core.Direction
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class CommercialSummaryTest {
    private fun cell(text: String, y: Int, x: Int = 0, confidence: Float = .99f, w: Int = 130, h: Int = 24) = OcrTextBlock(
        text, confidence, listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint((x + w).toFloat(), y.toFloat()),
            OcrPoint((x + w).toFloat(), (y + h).toFloat()), OcrPoint(x.toFloat(), (y + h).toFloat())),
    )
    private fun parse(rows: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(rows, "offline-test"))

    @Test fun aCompletedTripOffersOnlyItsFareForReviewWithOrWithoutComponents() {
        val headline = cell("行程结束 | 全程7.6公里，12分钟", 40)
        val fare = cell("17.3元", 200)
        val summary = listOf(cell("6.60元抢购省钱套餐", 0), headline, cell("13:30 车站", 100),
            fare, cell("费用说明 >", 200, 220), cell("联系司机", 325))
        val items = listOf(cell("起步价", 245), cell("15元", 245, 230), cell("里程费", 285), cell("2.3元", 285, 230))
        for (rows in listOf(summary, summary + items, summary + cell("+×÷$", 300, confidence = .43f))) {
            val result = parse(rows)
            assertEquals(1730L, result.amountMinor)
            assertEquals(Direction.EXPENSE, result.direction)
            assertTrue(result.hasBillEvidence)
            assertEquals(ReceiptSettlementState.UNKNOWN, result.settlementState)
            assertFalse(result.autoBookEligible)
            assertTrue(result.messages.any { "核对" in it })
        }
        for (rows in listOf(summary - headline, summary - fare, summary + cell("待付款", 18),
            summary + cell("支付失败", 18), summary + cell("费用 USD 3.00", 300, confidence = .50f),
            summary - fare + cell("17.3元", 200, confidence = .55f))) {
            assertNull(parse(rows).amountMinor)
        }
        val driverPage = parse(summary.dropLast(1) + cell("联系乘客", 325))
        assertEquals(1730L, driverPage.amountMinor)
        assertNull(driverPage.direction)
    }

    @Test fun aWeakGlyphInTheRouteControlsCannotChangeTheCurrencyOfTheFare() {
        val route = listOf(cell("行程结束 | 全程7.6公里，12分钟", 0),
            cell("⚫ 16:26", 50), cell("体育中心（西门）", 50, 150), cell("联系司机", 230))
        val summary = route + cell("24.36元", 160) + cell("费用说明", 160, 480)
        val glyph = cell("£", 50, 370, .25f, w = 22)
        val result = parse(summary + glyph)
        assertEquals(2436L, result.amountMinor)
        assertEquals(Direction.EXPENSE, result.direction)
        assertFalse(result.autoBookEligible)
        assertEquals(ReceiptSettlementState.UNKNOWN, result.settlementState)
        for (extra in listOf(listOf(glyph.copy(confidence = .97f)), listOf(glyph.copy(text = "€2.50")),
            listOf(glyph, cell("2.50", 50, 400)), listOf(glyph, cell("2.50", 50, 380)),
            listOf(glyph, cell("2.50", 79, 365)), listOf(glyph, cell("起步价", 50, 520)),
            listOf(glyph, cell("币种", 50, 520)), listOf(glyph, cell("汇率 HKD", 260)),
            listOf(cell("$", 240, 150, .25f), cell("小计", 240)))) {
            assertNull(parse(summary + extra).amountMinor)
        }
        assertNull(parse(summary.filterNot { "体育中心" in it.text } + glyph).amountMinor)
    }

    @Test fun smallerYuanUnitMayOverlapTheRightEdgeOfTheFareDigits() {
        val header = cell("行程结束 | 全程8公里，20分钟", 0)
        val summary = listOf(header, cell("费用说明", 146, 490), cell("联系司机", 240))
        val number = cell("28.46", 110, 30, w = 165, h = 62)
        val unit = cell("元", 145, 179, w = 27, h = 24)
        val result = parse(summary + listOf(number, unit))
        assertEquals(2846L, result.amountMinor)
        assertTrue(result.hasBillEvidence)
        assertFalse(result.autoBookEligible)
        for (rows in listOf(summary + number + cell("元", 204, 180), summary + number + unit.copy(confidence = .45f),
            summary + number + unit + cell("小计", 145, 270), summary + number + unit + cell("12元 费用说明", 200),
            summary + number + unit + cell("行程结束", 55))) {
            assertNull(parse(rows).amountMinor)
        }
    }

    @Test fun onlyASingleUnqualifiedFareBesideItsLabelRequestsAnImageReread() {
        val header = cell("行程结束 | 全程6公里，9分钟", 40)
        val label = cell("费用说明>", 146, 490)
        val number = cell("28.46", 110, 30, w = 165, h = 62)
        val trip = listOf(header, number, label, cell("联系司机", 220))
        assertEquals(number, ReceiptAmountEvidence.incompleteTripFare(trip))
        assertNull(parse(trip).amountMinor)
        for (rows in listOf(trip - header, trip + cell("行程结束", 50), trip + cell("费用明细", 240),
            trip - number + number.copy(text = "28.46元"), trip + cell("USD", 146, 230),
            trip + cell("13.50", 146, 230), trip + cell("起步价", 146, 230), trip - number + number.copy(confidence = .7f),
            trip - number + cell("28.46", 80))) {
            assertNull(ReceiptAmountEvidence.incompleteTripFare(rows))
        }
    }

    @Test fun deliveryOrdersUseNetOrderTotalsWithInlineDiscountsAndIgnoreItemLevelPaidPrices() {
        val context = listOf(cell("订单信息", 0), cell("配送地址", 40), cell("商品费用", 80),
            cell("拿铁", 120), cell("¥33", 120, 220), cell("包装费", 180), cell("¥2", 180, 220))
        val items = listOf(cell("商品准备中", 80), cell("A 商品", 120), cell("实付￥12.5", 120, 220),
            cell("单价：￥12.5/件", 145), cell("B 商品", 205), cell("实付￥9.9", 205, 220),
            cell("规格：1盒", 235), cell("商品总额 ￥22.4", 260), cell("配送费 ￥0", 285))
        val total = listOf(cell("总计", 320), cell("已优惠￥2￥21.4", 320, 220))
        for ((rows, expected) in listOf(
            (context + cell("合计", 325) + cell("已优惠9元 ￥26", 325, 220)) to 2600L,
            (context.take(2) + items + total) to 2140L,
        )) {
            val result = parse(rows)
            assertEquals(expected, result.amountMinor)
            assertEquals(Direction.EXPENSE, result.direction)
            assertTrue(result.hasBillEvidence)
            assertEquals(ReceiptSettlementState.UNKNOWN, result.settlementState)
            assertFalse(result.autoBookEligible)
        }
        val order = context.take(2) + items
        for (rows in listOf(context + cell("合计 已优惠￥9", 325),
            order, order + total + cell("待支付", 390), order + total + cell("支付方式：货到付款", 390),
            order + total + cell("退款处理中", 390), order + total + cell("实付金额 ￥11.90", 400))) {
            assertNull(parse(rows).amountMinor)
        }
        // A cropped item list may have one price but no visible amount for the order.
        val cropped = listOf(cell("商品准备中", 15), cell("时令水果", 80), cell("实付 ￥13.90", 110), cell("规格：1盒", 145))
        assertNull(parse(cropped).amountMinor)
        val gift = listOf(cell("赠品", 85), cell("实付￥0", 85, 220))
        assertEquals(2140L, parse(order + gift + total).amountMinor)
        assertNull(parse(order + total + cell("实付款￥0", 390)).amountMinor)
    }

    @Test fun bankStatementLinksSignedHeadlineToRecordedConsumptionAndChecksPrintedOrderAmount() {
        val body = listOf(cell("银行卡交易详情", 0), cell("收款方 商户A", 100),
            cell("交易时间：2025-05-1710:21:36", 130), cell("交易类别", 190), cell("消费", 190, 250))
        val signed = cell("-￥28.70", 65)
        val orderAmount = cell("订单金额 ￥28.70", 160)
        val result = parse(body + signed + orderAmount)
        assertEquals(2870L, result.amountMinor)
        assertEquals(Direction.EXPENSE, result.direction)
        assertEquals(ReceiptSettlementState.PAID, result.settlementState)
        assertFalse(result.autoBookEligible)
        val conflict = parse(body + signed + cell("订单金额 ￥29.10", 160))
        assertNull(conflict.amountMinor)
        assertNull(parse(body + signed + orderAmount + cell("已撤销", 225)).amountMinor)
    }
}
