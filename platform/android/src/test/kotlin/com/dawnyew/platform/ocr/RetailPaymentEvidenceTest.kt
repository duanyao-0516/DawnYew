package com.dawnyew.platform.ocr

import com.dawnyew.core.*
import org.junit.Assert.*
import org.junit.Test

class RetailPaymentEvidenceTest {
    private fun line(text: String, y: Int, x: Int = 10, confidence: Float = .97f) =
        OcrTextBlock(text, confidence, listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint(x + 90f, y.toFloat()),
            OcrPoint(x + 90f, y + 20f), OcrPoint(x.toFloat(), y + 20f)))
    private fun parse(blocks: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(blocks, "retail"))
    private val order = listOf(
        line("正在出库", 10), line("星月自营官方店", 90), line("进店>", 104, 300),
        line("到手￥42.60", 180), line("￥67.85", 220),
        line("实付款", 300), line("共减￥25.25 合计￥42.60>", 300, 200),
        line("订单编号", 340), line("123456789123", 340, 150),
        line("支付方式", 380), line("银行卡支付>", 380, 180),
        line("支付时间", 420), line("2026-03-2400:52:36", 420, 180),
        line("下单时间", 460), line("2026-03-2400:52:00", 460, 180), line("申请退款", 510),
    )
    private val success = listOf(
        line("00:52", 0), line("支付成功", 60), line("京东支付￥42.60，共优惠¥6.98", 100),
        line("查看订单", 145), line("￥500补贴金", 145, 180), line("¥15.17红包", 300),
        line("本单已返5元，再领至高999元", 400), line("预售商品包邮先享后付", 500),
    )

    @Test fun orderUsesThePaidRowTotalAndItsPaymentTimestamp() {
        for (rows in listOf(order, order.filterNot { it.text.startsWith("共减") } + listOf(
            line("共减￥25.25", 300, 130), line("合计", 300, 240), line("￥42.60>", 300, 350)))) {
            val result = parse(rows)
            assertEquals(4260L, result.amountMinor)
            assertEquals(listOf(4260L), result.amountCandidates)
            assertEquals(Direction.EXPENSE, result.direction)
            assertEquals("星月自营官方店", result.merchant)
            assertEquals("00:52:36", result.localTime)
            assertEquals(CaptureCategoryHint.SHOPPING, result.categoryHint)
            assertFalse(result.autoBookEligible)
        }
    }

    @Test fun gatewayReceiptsKeepOnlyTheHeadlinePaymentAndLeaveMissingFieldsEmpty() {
        val result = parse(success)
        assertTrue(result.hasBillEvidence)
        assertEquals(listOf(4260L), result.amountCandidates)
        assertEquals(4260L, result.amountMinor)
        assertEquals(Direction.EXPENSE, result.direction)
        assertNull(result.merchant)
        assertNull(result.categoryHint)
        assertNull(result.deferred)
        assertNull(result.localDate)
        assertNull(result.localTime)
        assertTrue(result.timeCandidates.none { it.source == CaptureTimeSource.TRANSACTION })
        assertFalse(result.autoBookEligible)
    }

    private val foldedOrder get() = order.filterNot { it.text.contains("时间") || it.text.startsWith("2026-") } +
        listOf(line("00:53", -30), line("全部订单信息 ﹀", 420))

    @Test fun collapsedShippingOrderWithCorroboratedImmediatePaymentKeepsAmountButRequiresTime() {
        val candidate = parse(foldedOrder)
        assertEquals(4260L, candidate.amountMinor)
        assertEquals(Direction.EXPENSE, candidate.direction)
        assertEquals(listOf(4260L), candidate.amountCandidates)
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertNull(candidate.localDate)
        assertNull(candidate.localTime)
        assertFalse(candidate.autoBookEligible)
    }

    @Test fun anOrderTotalAndDispatchAloneCannotProveAnImmediateCharge() {
        fun replace(text: String, replacement: String, confidence: Float = .97f) =
            foldedOrder.map { if (it.text == text) it.copy(text = replacement, confidence = confidence) else it }
        for (blocks in listOf(
            replace("银行卡支付>", "货到付款>"), replace("银行卡支付>", "京东白条>"),
            replace("银行卡支付>", "先用后付>"), replace("银行卡支付>", "银行卡支付>", .51f),
            replace("123456789123", "复制"),
            replace("正在出库", "确认订单"), replace("正在出库", "等待付款"),
            foldedOrder + line("退款成功", 630), foldedOrder + line("交易关闭", 630),
            foldedOrder + line("货到付款", 630), foldedOrder + line("尾款待支付", 630),
        )) {
            val candidate = parse(blocks)
            assertNull(blocks.toString(), candidate.amountMinor)
            assertNull(candidate.direction)
            assertFalse(candidate.autoBookEligible)
        }
    }

    @Test fun aDamagedPaymentChannelRequiresTwoConsistentPixelReads() {
        val partial = foldedOrder.map { if (it.text == "银行卡支付>") it.copy(text = "银卡支付>") else it }
        assertEquals("银卡支付>", PaymentTenderField.clippedTender(partial)?.text)
        assertEquals("银行卡支付", PaymentTenderField.corroboratedTender("银卡支付>", "银行卡支付", "银行卡支付"))
        assertEquals("银行卡支付", PaymentTenderField.corroboratedTender("银卡付>", "银行卡支付", "银行卡支付"))
        assertNull(PaymentTenderField.corroboratedTender("银付卡>", "银行卡支付", "银行卡支付"))
        assertNull(PaymentTenderField.corroboratedTender("支付>", "银行卡支付", "银行卡支付"))
        assertNull(PaymentTenderField.corroboratedTender("银卡支付>", "银行卡支付", "银卡支付"))
        assertNull(PaymentTenderField.corroboratedTender("白条支付", "银行卡支付", "银行卡支付"))
    }

    @Test fun aProductNameOrPromotionCannotChangeAFundedOrderIntoACreditOrder() {
        val text = listOf(line("冷冻白条鸡", 185, 150), line("支持货到付款", 236), line("分期付款优惠", 270))
        assertEquals(4260L, parse(foldedOrder + text).amountMinor)
        assertEquals(4260L, parse(success + line("京东白条", 700)).amountMinor)
    }

    @Test fun explicitRefundOrDepositStatesBlockTheFullAmountAcrossPaymentLayouts() {
        val statuses = listOf("退款已到账", "退款已完成", "已付定金", "定金支付成功", "交易状态：退款已到账",
            "付款状态：已付定金 ¥12.00", "订单状态：定金支付成功", "退款状态：已到账", "定金支付结果：成功",
            "付款方式：京东白条")
        for (base in listOf(foldedOrder, order, success)) {
            for (status in statuses) {
                val candidate = parse(base + line(status, 650))
                assertNull(status, candidate.amountMinor)
                assertNull(status, candidate.direction)
                assertFalse(status, candidate.autoBookEligible)
            }
            assertNull(parse(base + listOf(line("退款状态", 660), line("已完成", 660, 190))).amountMinor)
        }
    }

    @Test fun galleryAndLogisticsDetailsDoNotSupplyOrOverrideThePaidAmount() {
        val base = foldedOrder.filterNot { it.text == "正在出库" }
        val warehouse = line("仓库处理中 预计明天送达", 5)
        val logistics = line("京东快递 · 您的订单已进入第三方卖家仓库，准", 35)
        val album = listOf(line("2026年12月3日", -90), line("00:53 | 京东", -60))
        val candidate = parse(base + album + listOf(warehouse, logistics, line("备出库", 60)))
        assertEquals(4260L, candidate.amountMinor)
        assertEquals(Direction.EXPENSE, candidate.direction)
        assertNull(candidate.localDate)
        assertNull(candidate.localTime)
        assertFalse(candidate.autoBookEligible)
        for (extra in listOf(emptyList(), listOf(warehouse), listOf(logistics),
            listOf(line("到手￥79.90", 200, 200), line("运费￥6.00", 240)), listOf(line("包装中", 5)))) {
            val plain = base.filterNot { it.text.startsWith("全部订单信息") || it.text.startsWith("到手") }
            assertEquals(4260L, parse(plain + album + extra).amountMinor)
        }
        val incomplete = base.filterNot { it.text.startsWith("实付款") || it.text.startsWith("共减") }
        assertNull(parse(incomplete + album + warehouse + logistics).amountMinor)
    }

    @Test fun aPlatformBadgeCanBeMergedIntoItsShopHeadingAtGalleryScale() {
        val heading = order.single { it.text == "星月自营官方店" }
        for ((text, expected) in listOf("京喜自营官方店" to "京喜自营官方店",
            "京喜自营京喜自营官方店" to "京喜自营官方店", "星月星月专营店" to "星月星月专营店")) {
            val candidate = parse(order - heading + heading.copy(text = text))
            assertEquals(expected, candidate.merchant)
            assertEquals(CaptureCategoryHint.SHOPPING, candidate.categoryHint)
        }
    }

    @Test fun shippingAndCartControlsSupportShoppingWhenTheShopHeadingIsIllegible() {
        val unlabelled = order.filterNot { it.text == "星月自营官方店" }
        val catalog = listOf(line("加入购物车", 260), line("配送方式", 560), line("普通快递", 560, 180))
        val result = parse(unlabelled + catalog)
        assertNull(result.merchant)
        assertEquals(CaptureCategoryHint.SHOPPING, result.categoryHint)
        assertNull(parse(unlabelled + catalog.take(1)).categoryHint)
        assertNull(parse(success + catalog).categoryHint)
    }

    @Test fun twoIndependentPixelReadsMustCorroborateTheMissingShopGlyph() {
        val partial = "京喜自营京喜自营官店"
        val full = "京喜自营官方店"
        val heading = order.single { it.text == "星月自营官方店" }
        val clipped = heading.copy(text = partial)
        assertEquals(clipped, RetailPaymentEvidence.clippedShopHeading(order - heading + clipped))
        assertNull(RetailPaymentEvidence.clippedShopHeading(listOf(clipped, line("进店>", 104, 300))))
        assertEquals(full, RetailPaymentEvidence.corroboratedShop(partial, full, full))
        assertNull(RetailPaymentEvidence.corroboratedShop(partial, full, "京喜自营专营店"))
        assertNull(RetailPaymentEvidence.corroboratedShop(partial, full, null))
        assertNull(RetailPaymentEvidence.corroboratedShop(partial, "京喜自营专营店", "京喜自营专营店"))
    }

    @Test fun aGatewayNameOnThePaymentMethodRowLeavesTheOriginalReceiptIntact() {
        val candidate = parse(listOf(line("支付成功", 10), line("-18.24", 60), line("实付金额：人民币18.24元", 100),
            line("支付方式", 140), line("京东支付", 140, 190), line("支付时间：2026-03-24 00:52:36", 180),
            line("商户名称：星月商行", 220)))
        assertEquals(1824L, candidate.amountMinor)
        assertEquals(Direction.EXPENSE, candidate.direction)
        assertEquals("00:52:36", candidate.localTime)
        assertEquals("星月商行", candidate.merchant)
    }

    @Test fun discountsDamagedTotalsAndConflictingStatesCannotCreateAnExpense() {
        val noTime = parse(order.filterNot { it.text == "支付时间" })
        assertEquals(4260L, noTime.amountMinor)
        assertNull(noTime.localTime)
        val total = order.single { it.text.startsWith("共减") }
        for (rows in listOf(order + line("待支付", 540), order + line("退款成功", 540),
            order - total + total.copy(text = "共减￥25.25"),
            order - total + total.copy(text = "共减￥25.25 合计￥42.60 合计￥32.60"),
            order - total + total.copy(confidence = .6f),
            success + line("已退款", 200),
            success + line("实际支付人民币12.34元", 230),
            success + line("京东支付￥2.70", 124),
            success.filterNot { it.text == "支付成功" },
            success.filterNot { it.text.startsWith("京东支付") } + line("使用京东支付￥42.60享优惠", 100))) {
            val result = parse(rows)
            assertNull(rows.toString(), result.amountMinor)
            assertFalse(result.autoBookEligible)
        }
    }
}
