package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureCategoryHint
import com.dawnyew.core.Direction
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class StoreOrderParserTest {
    private fun reading(text: String, y: Int, x: Int = 10, score: Float = .98f) = OcrTextBlock(text, score,
        listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint(x + 140f, y.toFloat()),
            OcrPoint(x + 140f, y + 16f), OcrPoint(x.toFloat(), y + 16f)))
    private val receipt = listOf(
        reading("订单详情", 10), reading("已完成", 40), reading("收藏当前门店", 70),
        reading("青园拉面（花园店）", 120).copy(reread = true), reading("已完成", 150), reading("商品 A", 180), reading("￥39", 180, 280),
        reading("优惠券", 210), reading("-￥3.9", 210, 280), reading("共1份 总价￥35.1", 250),
        reading("订单信息", 290), reading("支付方式", 320), reading("扫码付-三-微信￥35.1", 320, 280),
        reading("下单时间", 360), reading("2026-11-2818:40:53", 360, 280), reading("桌台名称", 400),
    )
    private fun parse(blocks: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(blocks, "test"))
    private fun replace(old: String, new: String) = receipt.map { if (it.text == old) it.copy(text = new) else it }

    @Test fun obscuredOrderSuggestsRecapturingOnlyWhenSettlementEvidenceIsMissing() {
        val withoutStatus = receipt.filterNot { it.text == "已完成" }
        for (partial in listOf(withoutStatus,
            withoutStatus + reading("已完成", 150, score = .847f))) {
            val c = parse(partial)
            assertFalse(c.hasBillEvidence)
            assertFalse(c.autoBookEligible)
            assertTrue("Expected recovery guidance specific to the visible order", c.missingBillExplanation.contains("露出订单的付款状态"))
        }
        val coveredTitle = parse(receipt.filterNot { it.text == "订单详情" })
        assertEquals(3510L, coveredTitle.amountMinor)
        assertEquals(Direction.EXPENSE, coveredTitle.direction)
        assertTrue(coveredTitle.hasBillEvidence)
        assertFalse(coveredTitle.autoBookEligible)
        for (ordinary in listOf(listOf(reading("系统设置", 0), reading("支付方式", 30)),
            withoutStatus + reading("待支付", 150), withoutStatus + reading("订单已取消", 150),
            withoutStatus + reading("正在享受先用后付服务", 150), receipt)) {
            assertTrue(parse(ordinary).missingBillExplanation.isEmpty())
        }
    }

    @Test fun pendingDeferredOrderHasNoBookableFieldsIncludingDiscountsAndFutureDebit() {
        val details = listOf("正在享受先用后付服务", "9天19时后动扣款25.86元", "实付价￥25.86价格明细",
            "店铺优惠", "-￥7.14", "共减￥40.14", "实付款￥0")
        for (variation in listOf(details, details.dropLast(1), listOf("订单详情","先用后付", "待扣款", "实付款￥25.86"))) {
            val candidate = parse(variation.mapIndexed { i, row -> reading(row, i * 30) })
            assertEquals(CaptureDisposition.DEFERRED, candidate.disposition)
            assertNull(candidate.amountMinor); assertNull(candidate.direction); assertTrue(candidate.amountCandidates.isEmpty())
            assertFalse(candidate.hasBillEvidence); assertFalse(candidate.autoBookEligible)
            assertTrue(candidate.messages.any { "扣款" in it })
        }
        val actualDebit = listOf("扣款成功", "支付方式：先用后付", "实付款：￥25.86", "扣款时间：2026-11-28 17:30:10")
        assertEquals(2586L, parse(actualDebit.mapIndexed { i, row -> reading(row, i * 30) }).amountMinor)
        val paidZero = listOf("支付成功","优惠券 ¥7.14","实付款：￥0.00")
        assertNull(parse(paidZero.mapIndexed { i, row -> reading(row, i * 30) }).amountMinor)
    }

    @Test fun completedOrderBindsPaymentMethodToItsIndependentTotalAndKeepsOrderTimeLabel() {
        val c = parse(receipt)
        assertEquals(3510L, c.amountMinor); assertEquals(Direction.EXPENSE, c.direction)
        assertEquals("青园拉面（花园店）", c.merchant); assertEquals(CaptureCategoryHint.DINING, c.categoryHint)
        assertEquals("2026-11-28", c.localDate); assertEquals("18:40:53", c.localTime)
        assertEquals("下单时间", c.timeCandidates.single().source.label)
        assertTrue(c.timeWarnings.any { "下单时间" in it }); assertTrue(c.hasBillEvidence); assertFalse(c.autoBookEligible)
        for ((printed, minor) in listOf("8" to 800L, "98.09" to 9809L, "1.5" to 150L)) {
            assertEquals(minor, parse(receipt.map { it.copy(text = it.text.replace("35.1", printed)) }).amountMinor)
        }
        val paidTime = parse(receipt + reading("支付时间：2026-11-28 18:44:20", 440))
        assertEquals("18:44:20", paidTime.localTime)
        assertEquals(listOf("账单交易时间", "下单时间"), paidTime.timeCandidates.map { it.source.label })
    }

    @Test fun expandedMerchantLineMayRestoreOnlyAffixesWithAnUnchangedBranch() {
        val printed = "花园（南门店）"
        val recovered = "新花园面（南门店）"
        assertEquals(recovered, StoreTitleRow.corroboratedTitle(printed, recovered, recovered))
        assertNull(StoreTitleRow.corroboratedTitle(printed, recovered, "新花园店（南门店）"))
        for (unrelated in listOf("新花园面（北门店）", "新花苑面（南门店）", "新花香园面（南门店）",
            "很长很长的花园面（南门店）", "2花园面（南门店）")) {
            assertNull(StoreTitleRow.corroboratedTitle(printed, unrelated, unrelated))
        }
    }

    @Test fun separatedBranchHeadingCanBeRereadButNeverSuppliesUnverifiedMerchantText() {
        for (heading in listOf("青园拉面 (花园店)", "青园拉面　（花园店）")) {
            val rows = replace("青园拉面（花园店）", heading).map { it.copy(reread = false) }
            assertEquals(heading, StoreOrderEvidence.merchantTitle(rows)?.text)
            assertEquals("青园拉面（花园店）",
                StoreTitleRow.corroboratedTitle(heading, "青园拉面(花园店)", "青园拉面　（花园店）"))
            assertNull(StoreTitleRow.corroboratedTitle(heading, "青园拉面(花园店)", "青园拉面（庭园店）"))
            val candidate = parse(rows)
            assertNull(candidate.merchant)
            assertNull(candidate.categoryHint)
            assertEquals(3510L, candidate.amountMinor)
            assertEquals("18:40:53", candidate.localTime)
            assertNull(StoreOrderEvidence.merchantTitle(rows + reading("青禾面馆 （东城店）", 135)))
        }
        for (mixed in listOf("青 园拉面 (花园店)", "青园拉面 (花 园店)", "青园拉面 (花园店) 推荐",
            "青园拉面\n(花园店)", "青园拉面 (商品详情)")) {
            assertNull(StoreOrderEvidence.merchantTitle(replace("青园拉面（花园店）", mixed)))
        }
    }

    @Test fun tableAssignmentAndRestaurantHeadingSupportDiningEvenWhenTheExactNameNeedsReview() {
        val rows = receipt.map { it.copy(reread = false) }
        val tableNumber = reading("D12", 400, 280)
        val matched = parse(rows + tableNumber)
        assertEquals(CaptureCategoryHint.DINING, matched.categoryHint)
        assertNull(matched.merchant)
        assertNull(parse(rows + reading("D12", 440, 280)).categoryHint)
        assertNull(parse(rows + tableNumber.copy(confidence = .61f)).categoryHint)
        assertNull(parse(rows.map { if (it.text.contains("青园拉面")) it.copy(text = "青园书屋（花园店）") else it } + tableNumber).categoryHint)
    }

    @Test fun orderReviewDoesNotInventSettlementOrMergeUnrelatedAmountsAndFields() {
        val variants = listOf(
            replace("已完成", "待支付"), replace("已完成", "已取消"),
            replace("扫码付-三-微信￥35.1", "微信￥34.10"), replace("共1份 总价￥35.1", "共1份 总价￥3.510"),
            replace("扫码付-三-微信￥35.1", "预计微信￥35.1"), replace("共1份 总价￥35.1", "优惠总价￥35.1"),
            receipt.filterNot { it.text == "支付方式" }, receipt + reading("订单状态：退款处理中", 410),
            receipt + reading("币种：日元", 430), receipt + reading("实付款￥20.00", 430),
            receipt + reading("实付款￥20", 430), receipt + reading("订单状态：待扣款", 430),
            receipt.map { if (it.text.startsWith("扫码付")) it.copy(confidence = .65f) else it },
            receipt + reading("微信￥35.1", 320, 460),
        )
        for ((i, rows) in variants.withIndex()) {
            val c = parse(rows)
            assertNull("case $i", c.amountMinor); assertNull("case $i", c.direction); assertFalse(c.autoBookEligible)
        }
        val multipleStores = parse(receipt + reading("另一家拉面（南门店）", 135))
        assertNull(multipleStores.merchant); assertNull(multipleStores.categoryHint)
        val unverifiedStore = parse(receipt.map { if (it.reread) it.copy(reread = false) else it })
        assertNull(unverifiedStore.merchant); assertNull(unverifiedStore.categoryHint)
        val notDining = parse(replace("青园拉面（花园店）", "城市运动馆（花园店）"))
        assertNull(notDining.categoryHint)
        val twoDates = parse(receipt + reading("下单时间：2026-11-29 17:35:01", 450))
        assertNull(twoDates.localDate); assertNull(twoDates.localTime)
    }
}
