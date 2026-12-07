package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import com.dawnyew.core.Direction
import com.dawnyew.core.CaptureCategoryHint
import org.junit.Assert.*
import org.junit.Test

class PaymentScreenshotParserTest {
    @Test fun nestedSystemClockIsNotAnAlternativeToThePrintedTransactionTime() {
        fun box(text: String, x: Float, y: Float, width: Float) = OcrTextBlock(text, .98f,
            listOf(OcrPoint(x,y), OcrPoint(x+width,y), OcrPoint(x+width,y+20), OcrPoint(x,y+20)))
        val outer = box("5G", 270f, 0f, 30f)
        val clock = box("12:33", 15f, 70f, 55f)
        val battery = box("", 260f, 71f, 50f)
        val payment = box("支付时间 2026-01-01 11:15:05", 30f, 200f, 200f)
        val times = ReceiptTimeEvidence.collect(listOf(clock, payment), emptySet(), listOf(outer, clock, battery, payment))
        assertEquals(listOf("2026-01-01T11:15:05"), times.map { it.value })
        val icons = battery.copy(text = "川82●", confidence = .75f)
        assertEquals(times, ReceiptTimeEvidence.collect(listOf(clock, payment), emptySet(), listOf(outer, clock, icons, payment)))
        val route = listOf(box("行程结束", 15f, 20f, 70f), clock, box("北站", 130f, 70f, 50f), battery)
        assertEquals(listOf("12:33"), ReceiptTimeEvidence.collect(route, emptySet()).map { it.value })
    }

    private fun input(vararg lines: String) = OcrResult(lines.mapIndexed { index, text ->
        block(text, index * 32f)
    }, "fixture")
    private fun block(text: String, y: Float, confidence: Float = 0.99f) = OcrTextBlock(
        text, confidence, listOf(OcrPoint(10f, y), OcrPoint(500f, y), OcrPoint(500f, y + 24), OcrPoint(10f, y + 24)),
    )

    @Test fun categoryUsesOnlyContextualReceiptFieldsAndDoesNotDecideDirection() {
        fun classified(vararg fields: String) =
            PaymentScreenshotParser.parse(input("账单详情", "交易成功", "12.34", *fields))

        assertEquals(CaptureCategoryHint.DINING, classified("商品说明：番茄肥牛面").categoryHint)
        for (product in listOf("面", "餐饮", "面条", "西红柿鸡蛋面", "热干面", "热干面（大份）×2", "堂食 牛肉面 x1", "鸡蛋面 大碗 1份")) {
            assertEquals(product, CaptureCategoryHint.DINING, classified("商品：$product").categoryHint)
        }
        assertEquals(CaptureCategoryHint.DINING, classified("商品：蘭味兰州（示例店）-美团").categoryHint)
        val income = classified("商品说明：余额宝-收益发放", "账单分类：投资理财>")
        assertEquals(CaptureCategoryHint.INVESTMENT_INCOME, income.categoryHint)
        assertNull(income.direction)
        assertFalse(income.autoBookEligible)
        assertEquals(CaptureCategoryHint.DINING, classified("商品说明：百货公司", "账单分类：餐饮美食 >").categoryHint)
        assertEquals(CaptureCategoryHint.SHOPPING, classified("商户名称：示例餐饮有限公司", "账单分类：购物").categoryHint)
        assertNull(classified("账单分类：购物", "账单分类：餐饮美食").categoryHint)
        for (value in listOf("页面", "面额", "面膜", "桌面", "封面", "美团", "兰州地图", "兰州（示例店）", "蘭味兰州面膜", "面条机", "拉面碗", "面包机", "餐饮设备")) {
            assertNull(value, classified("商品：$value").categoryHint)
        }
        assertNull(classified("推荐餐厅", "商家小程序：蘭味兰州", "去看看餐饮美食", "支付奖励：餐饮美食").categoryHint)
        assertNull(PaymentScreenshotParser.parse(input("商品说明：番茄肥牛面", "12.34")).categoryHint)
        assertNull(classified("商品说明：餐饮设备", "商品金额 30.00").categoryHint)
        assertTrue(income.messages.containsAll(income.timeWarnings))
        assertFalse(income.timeWarnings.any { "方向" in it })
    }

    @Test fun categorySplitFieldRequiresOneConfidentRightHandValueOnItsOwnRow() {
        val label = block("账单分类", 100f).copy(polygon = listOf(
            OcrPoint(10f, 100f), OcrPoint(100f, 100f), OcrPoint(100f, 124f), OcrPoint(10f, 124f)))
        fun right(text: String, y: Float = 100f, confidence: Float = .99f) =
            block(text, y, confidence).copy(polygon = block(text, y).polygon.map { OcrPoint(it.x + 150f, it.y) })
        fun hint(vararg fields: OcrTextBlock) = PaymentScreenshotParser.parse(OcrResult(
            input("账单详情", "-12.34").blocks + fields, "fixture")).categoryHint
        assertEquals(CaptureCategoryHint.DINING, hint(right("餐饮美食>"), label))
        assertNull(hint(label, right("餐饮美食>", y = 160f)))
        assertNull(hint(label, right("餐饮美食>", confidence = .65f)))
        assertNull(hint(label.copy(confidence = .6f), right("餐饮美食>")))
        assertNull(hint(label, right("餐饮美食>"), right("医疗健康>")))
    }

    @Test fun galleryChromeDoesNotOverrideAnExplicitBillTimeOrEnableQuickBooking() {
        val candidate = PaymentScreenshotParser.parse(input("16:08", "2026年11月27日 16:04", "账单详情", "交易成功", "-36.60",
            "支付时间 2026-11-2521:58:51", "发送", "编辑", "删除"))
        assertEquals("2026-11-25", candidate.localDate)
        assertEquals("21:58:51", candidate.localTime)
        assertEquals(listOf("2026-11-25T21:58:51", "2026-11-27T16:04", "16:08"), candidate.timeCandidates.map { it.value })
        assertEquals(com.dawnyew.core.CaptureTimeSource.TRANSACTION, candidate.timeCandidates.first().source)
        assertFalse(candidate.autoBookEligible)
    }

    @Test fun realGalleryResamplingCanWeakenTheHeadingWithoutChangingPaymentEvidence() {
        fun fixture(heading: String = "< 账单详情", headingScore: Float = .82f, labelScore: Float = .999f, tools: Boolean = true): PaymentCaptureCandidate {
            val prefix = listOf(block("16:08", 115f), block("2026年11月27日16:04", 179f), block("15:40", 281f),
                block(heading, 339f, headingScore), block("-36.60", 454f), block("交易成功", 520f))
            val label = block("支付时间", 642f, labelScore).copy(polygon = listOf(
                OcrPoint(211f,642f), OcrPoint(299f,642f), OcrPoint(299f,666f), OcrPoint(211f,666f)))
            val date = block("2026-11-2521:58:51", 643f, .98f).copy(polygon = listOf(
                OcrPoint(335f,643f), OcrPoint(576f,643f), OcrPoint(576f,667f), OcrPoint(335f,667f)))
            val controls = if (tools) listOf(block("发送", 1689f), block("编辑",1692f)) else listOf(block("更多",1690f))
            return PaymentScreenshotParser.parse(OcrResult(prefix + label + date + controls, "gallery"))
        }
        val result = fixture()
        assertEquals("2026-11-25", result.localDate)
        assertEquals("21:58:51", result.localTime)
        assertEquals(3660L, result.amountMinor)
        assertEquals(com.dawnyew.core.CaptureTimeSource.GALLERY,
            result.timeCandidates.single { it.value == "2026-11-27T16:04" }.source)
        assertFalse(result.autoBookEligible)
        for (uncertain in listOf(fixture(headingScore = .73f), fixture(labelScore = .86f), fixture(tools = false),
            fixture(heading = "商家提示：请仔细查看账单详情"))) {
            assertNull(uncertain.localDate)
            assertFalse(uncertain.timeCandidates.any { it.source == com.dawnyew.core.CaptureTimeSource.GALLERY })
            assertFalse(uncertain.autoBookEligible)
        }
    }

    @Test fun galleryWithADateAndTimeAboveAnObscuredOrderKeepsBothAsPhotoMetadata() {
        val rows = listOf("11:54", "2026年12月3日", "00:53 | 京东", "仓库处理中", "实付款", "编辑", "收藏")
        val candidate = PaymentScreenshotParser.parse(input(*rows.toTypedArray()))
        assertNull(candidate.localDate)
        assertNull(candidate.localTime)
        assertEquals(setOf("2026-12-03", "00:53"), candidate.timeCandidates.filter {
            it.source == com.dawnyew.core.CaptureTimeSource.GALLERY
        }.map { it.value }.toSet())
        val withoutToolbar = PaymentScreenshotParser.parse(input(*rows.dropLast(2).toTypedArray()))
        assertFalse(withoutToolbar.timeCandidates.any { it.source == com.dawnyew.core.CaptureTimeSource.GALLERY })
    }

    @Test fun timeOptionsNeverBindPreviousDayToUnrelatedClock() {
        val candidate = PaymentScreenshotParser.parse(input("16:08", "截图时间 2026年11月27日", "账单详情", "-36.60", "编辑",
            "交易时间 2026-02-30 21:58", "支付时间 07:42", "07:42"))
        assertNull(candidate.localDate)
        assertEquals(setOf("16:08", "2026-11-27", "07:42"), candidate.timeCandidates.map { it.value }.toSet())
        assertEquals(3, candidate.timeCandidates.size)
        assertFalse(candidate.autoBookEligible)
        val yearless = PaymentScreenshotParser.parse(input("-36.60", "截图时间 11月27日 13:20"))
        assertEquals("11-27T13:20", yearless.timeCandidates.single().value)
        assertNull(yearless.localDate)
    }

    @Test fun systemClockDeliveryScheduleAndTariffPeriodsCannotCompeteWithALabelledBillDate() {
        val clock = block("09:28 …", 8f).let { it.copy(polygon = it.polygon.map { p -> OcrPoint(p.x / 3, p.y) }) }
        val indicators = block("5G 74", 9f).copy(polygon = clock.polygon.map { OcrPoint(it.x + 550, it.y) })
        fun parse(vararg extra: String) = PaymentScreenshotParser.parse(OcrResult(listOf(clock, indicators) +
            (listOf("支付成功", "-32.60", "交易时间 2025-04-1609:25:37") + extra)
                .mapIndexed { i, text -> block(text, 90f + i * 40f) }, "fixture"))
        val result = parse("09:35-09:45预计送达", "计费时段 08:00-10:00", "营业至凌晨3:00", "计划11:16前送达")
        assertEquals(listOf("2025-04-16T09:25:37"), result.timeCandidates.map { it.value })
        assertEquals(result.timeCandidates.single(), result.preferredTime)
        assertNull(parse("付款时间 2025-04-15 08:52:47").preferredTime)
        assertEquals(2, parse("⚫ 08:52", "⚫ 09:03").timeCandidates.count { it.date == null })
    }

    @Test fun successfulSingleExpenseRequiresReview() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12.34", "商户全称：示例咖啡店", "支付时间 2026-10-18 12:34:56"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertEquals(1234L, candidate.amountMinor)
        assertEquals("示例咖啡店", candidate.merchant)
        assertEquals("2026-10-18", candidate.localDate)
        assertEquals("12:34:56", candidate.localTime)
    }

    @Test fun unrelatedNumbersAndLowConfidenceFieldsDoNotOfferFloatingReview() {
        val unrelated = listOf(input("今日天气", "-13.25", "14:26", "2026-11-27"),
            input("商品价格", "￥39.99", "版本 13.50"), input("处理中", "12.34"), input("16:28"))
        for (page in unrelated) assertFalse(PaymentScreenshotParser.parse(page).hasBillEvidence)
        val low = OcrResult(listOf(block("支付成功", 0f), block("-12.34", 32f, .6f),
            block("支付时间 2026-11-27 01:23:45", 64f, .6f)), "fixture")
        assertFalse(PaymentScreenshotParser.parse(low).hasBillEvidence)
        assertFalse(PaymentScreenshotParser.parse(input()).hasBillEvidence)
    }

    @Test fun reliablePartialBankBillsFundIncomeAndRefundEvidenceCanBeReviewed() {
        for (page in listOf(input("银行交易详情", "交易金额：人民币88.00元"),
            input("支付时间 2026-11-27 14:30:20"), input("支付成功", "-4.99"),
            input("退款处理中", "￥12.34"), input("退款金额：￥8.99"))) {
            assertTrue(page.blocks.toString(), PaymentScreenshotParser.parse(page).hasBillEvidence)
        }
        val fund = PaymentScreenshotParser.parse(input("交易成功", "0.02", "创建时间：2026-11-2705:23:22"))
        assertTrue(fund.hasBillEvidence)
        assertEquals(2L, fund.amountMinor)
        assertNull(fund.direction)
        assertFalse(fund.autoBookEligible)
        val refund = PaymentScreenshotParser.parse(input("退款处理中", "￥12.34"))
        assertNull(refund.amountMinor)
        assertFalse(refund.autoBookEligible)
        val label = block("交易金额", 28f).copy(polygon =
            listOf(OcrPoint(10f, 28f), OcrPoint(95f, 28f), OcrPoint(95f, 52f), OcrPoint(10f, 52f)))
        val amount = block("88.00", 28f).copy(polygon =
            listOf(OcrPoint(180f, 28f), OcrPoint(310f, 28f), OcrPoint(310f, 52f), OcrPoint(180f, 52f)))
        assertTrue(PaymentScreenshotParser.parse(OcrResult(listOf(label, amount), "fixture")).hasBillEvidence)
        assertFalse(PaymentScreenshotParser.parse(OcrResult(listOf(label.copy(confidence = .5f), amount), "fixture")).hasBillEvidence)
    }

    @Test fun failedPendingAndRefundScreensKeepEvidenceButDoNotPrefillAnEntry() {
        for (state in listOf("支付失败", "未支付", "待付款", "交易关闭", "付款已取消", "退款成功", "退款处理中", "部分退款")) {
            val candidate = PaymentScreenshotParser.parse(input("支付宝", "支付成功", state, "￥99.00"))
            assertEquals(state, CaptureDisposition.AMBIGUOUS, candidate.disposition)
            assertNull(state, candidate.amountMinor)
            assertNull(state, candidate.direction)
            assertEquals(listOf(9900L), candidate.amountCandidates)
        }
    }

    @Test fun unsettledStatusOverridesAPriorSuccessAndDisablesOneTapConfirmation() {
        for (status in listOf("退款申请处理中", "退款状态：申请处理中", "支付失败，请重新支付", "订单已撤销", "交易已失效", "失效", "失败", "处理中", "交易状态：处理中", "等待支付", "已撤销", "退款待受理", "支付已过期")) {
            val candidate = PaymentScreenshotParser.parse(input("支付成功", "实付金额 人民币12.34元", status, "支付时间 2026-10-18 12:30:20"))
            assertEquals(status, CaptureDisposition.AMBIGUOUS, candidate.disposition)
            assertNull(status, candidate.amountMinor)
            assertNull(status, candidate.direction)
            assertFalse(status, candidate.autoBookEligible)
            assertTrue(status, candidate.messages.any { "实际资金变动" in it })
            assertEquals(status, listOf(1234L), candidate.amountCandidates)
        }
    }

    @Test fun refundActionIsNotMistakenForRefundState() {
        val candidate = PaymentScreenshotParser.parse(input("支付宝", "支付成功", "￥12.34", "申请退款"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
    }

    @Test fun multipleUnlabelledAmountsStayAmbiguous() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12.34", "￥22.34"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
        assertEquals(listOf(1234L, 2234L), candidate.amountCandidates)
    }

    @Test fun explicitPaidLabelCanDisambiguateOriginalPriceAndDiscount() {
        val candidate = PaymentScreenshotParser.parse(input("支付宝", "支付成功", "原价 ￥20.00", "优惠 ￥5.00", "实付款 ￥15.00"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertEquals(1500L, candidate.amountMinor)
    }

    @Test fun conflictingPaidLabelsStayAmbiguous() {
        val candidate = PaymentScreenshotParser.parse(input("支付宝", "支付成功", "实付款 ￥15.00", "支付金额 ￥16.00"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
    }

    @Test fun nonTransactionAmountsRemainVisibleForReviewWithoutBeingPrefilled() {
        for (label in listOf("余额", "原价", "优惠", "手续费", "合计", "总额", "订单金额")) {
            val candidate = PaymentScreenshotParser.parse(input("$label ￥12.34"))
            assertNull(label, candidate.amountMinor)
            assertEquals(label, listOf(1234L), candidate.amountCandidates)
        }
    }

    @Test fun descriptionAndAmountMayShareAnOcrBlockWithoutAFieldAllowlist() {
        for (text in listOf("收入 +12.34", "已收款 +12.34", "账单金额 -12.34")) {
            val candidate = PaymentScreenshotParser.parse(input(text))
            assertEquals(text, CaptureDisposition.REVIEW, candidate.disposition)
            assertEquals(text, 1234L, candidate.amountMinor)
        }
    }

    @Test fun datesAndAlphanumericIdentifiersAreNotDecimalAmountTokens() {
        val candidate = PaymentScreenshotParser.parse(input("2026.10.25", "2026-10-25 12:34:56", "订单号 ABC12.34XYZ", "编号 12.34XYZ", "编号 ABC12.34"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
        assertTrue(candidate.amountCandidates.isEmpty())
    }

    @Test fun missingDecimalPointIsNeverRepaired() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥1234"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
    }

    @Test fun lowConfidenceAmountCannotBePrefilled() {
        val result = OcrResult(listOf(block("支付宝", 0f), block("支付成功", 32f), block("￥12.34", 64f, 0.6f)), "fixture")
        val candidate = PaymentScreenshotParser.parse(result)
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
    }

    @Test fun dateMissingRemainsMissingInsteadOfUsingScreenshotOrToday() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12.34"))
        assertNull(candidate.localDate)
        assertNull(candidate.localTime)
    }

    @Test fun repeatedSuccessTextWithDifferentAmountsRemainsAmbiguous() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12.34", "支付成功", "￥22.34"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
        assertEquals(listOf(1234L, 2234L), candidate.amountCandidates)
    }

    @Test fun clearMagnitudeCanBeReadWithoutChannelOrStatusAndDirectionCanRemainUnknown() {
        for (text in listOf("支付宝", "交易成功", "其他应用")) {
            val result = PaymentScreenshotParser.parse(input(text, "￥12.34"))
            assertEquals(1234L, result.amountMinor)
            assertNull(result.direction)
        }
    }

    @Test fun lowConfidenceStatusDoesNotInvalidateAClearAmount() {
        val result = OcrResult(listOf(block("支付宝", 0f), block("支付成功", 32f, 0.2f), block("￥12.34", 64f)), "fixture")
        val candidate = PaymentScreenshotParser.parse(result)
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertEquals(1234L, candidate.amountMinor)
        assertNull(candidate.direction)
    }

    @Test fun automaticDebitDetailsCanExposeAnAmountWithoutChannelEvidence() {
        // Minimal non-personal text fixture from the first reported screenshot.
        val candidate = PaymentScreenshotParser.parse(input("全部账单", "自动扣款成功", "-1.98"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertEquals(198L, candidate.amountMinor)
        assertEquals(listOf(198L), candidate.amountCandidates)
    }

    @Test fun tenpayDetailsCanExposeAnAmountWithoutAChannelAllowlist() {
        // Minimal non-personal text fixture from the second reported screenshot.
        val candidate = PaymentScreenshotParser.parse(input("财付通", "支付成功", "-35.50"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertEquals(3550L, candidate.amountMinor)
        assertEquals(listOf(3550L), candidate.amountCandidates)
    }

    @Test fun moreThanEightAmountsRemainAvailableForManualSelection() {
        val expected = (1L..9L).map { it * 100 }
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", *(1..9).map { "￥$it.00" }.toTypedArray()))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
        assertEquals(expected, candidate.amountCandidates)
    }

    @Test fun explicitSignsAndCurrencyPositionsPreserveTheAmountMagnitude() {
        for (text in listOf("+12.34", "-12.34", "−12.34", "+￥12.34", "-￥12.34", "−￥12.34", "￥+12.34", "￥-12.34", "￥−12.34", "+¥12.34", "-¥12.34", "¥+12.34", "¥−12.34")) {
            val candidate = PaymentScreenshotParser.parse(input(text))
            assertEquals(text, CaptureDisposition.REVIEW, candidate.disposition)
            // The amount stays positive; direction is carried separately.
            assertEquals(text, 1234L, candidate.amountMinor)
            assertEquals(text, listOf(1234L), candidate.amountCandidates)
        }
    }

    @Test fun directionRequiresASignOrMatchingReceiptEvidence() {
        val income = listOf("+12.34", "+￥12.34", "￥+12.34", "+¥ 12.34", "¥ +12.34", "收入 +12.34", "收入 12.34")
        val expense = listOf("-12.34", "−12.34", "-￥12.34", "￥−12.34", "¥-12.34", "实付款 ￥12.34")
        for ((texts, expected) in listOf(income to Direction.INCOME, expense to Direction.EXPENSE)) {
            for (text in texts) {
                val candidate = PaymentScreenshotParser.parse(input(text))
                assertEquals(text, 1234L, candidate.amountMinor)
                assertEquals(text, expected, candidate.direction)
            }
        }
        assertNull(PaymentScreenshotParser.parse(input("￥12.34")).direction)
        assertEquals(Direction.INCOME, PaymentScreenshotParser.parse(input("收款成功", "￥12.34")).direction)
    }

    @Test fun directionConflictsLeaveTheMagnitudeAvailableForReview() {
        val candidate = PaymentScreenshotParser.parse(input("实付款 ￥+15.00", "优惠 -5.00", "余额 -100.00"))
        assertEquals(1500L, candidate.amountMinor)
        assertNull(candidate.direction)
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
    }

    @Test fun oppositeSignsForTheSameMagnitudeRemainUnresolved() {
        val candidate = PaymentScreenshotParser.parse(input("+12.34", "-12.34"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertEquals(1234L, candidate.amountMinor)
        assertNull(candidate.direction)
        assertEquals(listOf(1234L), candidate.amountCandidates)
        assertTrue(candidate.messages.any { it.contains("收支") })
    }

    @Test fun unclearOrMultipleAmountsDoNotProduceAnAutomaticDirection() {
        val lowConfidence = OcrResult(listOf(block("+12.34", 0f, 0.6f)), "fixture")
        for (result in listOf(lowConfidence, input("+12.34", "+22.34"))) {
            val candidate = PaymentScreenshotParser.parse(result)
            assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
            assertNull(candidate.amountMinor)
            assertNull(candidate.direction)
        }
    }

    @Test fun emptyOcrAndTextResourceOverflowRemainTechnicalRejections() {
        val empty = PaymentScreenshotParser.parse(input())
        assertEquals(CaptureDisposition.UNSUPPORTED, empty.disposition)
        assertNull(empty.amountMinor)
        val withinLimit = input("微信支付", "支付成功", *List(125) { "说明" }.toTypedArray(), "￥12.34")
        assertEquals(128, withinLimit.blocks.size)
        assertEquals(1234L, PaymentScreenshotParser.parse(withinLimit).amountMinor)
        val overLimit = withinLimit.copy(blocks = withinLimit.blocks + block("说明", 5000f))
        assertEquals(CaptureDisposition.UNSUPPORTED, PaymentScreenshotParser.parse(overLimit).disposition)
    }

    @Test fun groupingSeparatorsAreStrictAndOverflowIsRejected() {
        assertEquals(123456L, PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥1,234.56")).amountMinor)
        assertNull(PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12,34.56")).amountMinor)
        assertNull(PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥99999999999999999999.99")).amountMinor)
    }

    @Test fun invalidAndConflictingDatesRemainUnresolved() {
        assertNull(PaymentScreenshotParser.parse(input("支付宝", "支付成功", "￥12.34", "交易时间 2026-02-30 12:30:00")).localDate)
        assertNull(PaymentScreenshotParser.parse(input("支付宝", "支付成功", "￥12.34", "交易时间 2026-10-18 12:30:00", "交易时间 2026-10-19 12:30:00")).localDate)
    }

    @Test fun anUnreadableSecondTransactionTimePreventsQuickConfirmationOfTheFirst() {
        for (second in listOf("交易时间 2026年118日18:37:05", "支付时间：未识别", "扣款时间")) {
            val result = PaymentScreenshotParser.parse(input(*(corroboratedPayment + second).toTypedArray()))
            assertNull(second, result.localDate)
            assertNull(second, result.localTime)
            assertTrue(second, result.messages.any { "核对日期" in it })
            assertFalse(second, result.autoBookEligible)
        }
    }

    @Test fun labelsCanMatchAmountOnTheSameVisualRow() {
        val label = OcrTextBlock("实付款", 0.99f, listOf(OcrPoint(10f, 70f), OcrPoint(110f, 70f), OcrPoint(110f, 94f), OcrPoint(10f, 94f)))
        val amount = OcrTextBlock("￥15.00", 0.99f, listOf(OcrPoint(200f, 70f), OcrPoint(350f, 70f), OcrPoint(350f, 94f), OcrPoint(200f, 94f)))
        val result = OcrResult(listOf(block("支付宝", 0f), block("支付成功", 32f), label, amount, block("原价￥20.00", 110f)), "fixture")
        assertEquals(1500L, PaymentScreenshotParser.parse(result).amountMinor)
    }

    @Test fun lowConfidencePaidLabelCannotChooseBetweenAmounts() {
        val label = OcrTextBlock("实付款", 0.2f, listOf(OcrPoint(10f, 70f), OcrPoint(110f, 70f), OcrPoint(110f, 94f), OcrPoint(10f, 94f)))
        val amount = OcrTextBlock("￥15.00", 0.99f, listOf(OcrPoint(200f, 70f), OcrPoint(350f, 70f), OcrPoint(350f, 94f), OcrPoint(200f, 94f)))
        val result = OcrResult(listOf(block("支付宝", 0f), block("支付成功", 32f), label, amount, block("￥20.00", 110f)), "fixture")
        assertNull(PaymentScreenshotParser.parse(result).amountMinor)
    }

    @Test fun mixedChannelTextDoesNotRejectMultipleAmountCandidates() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功", "￥12.34", "支付宝", "付款成功", "￥22.34"))
        assertEquals(CaptureDisposition.AMBIGUOUS, candidate.disposition)
        assertNull(candidate.amountMinor)
        assertEquals(listOf(1234L, 2234L), candidate.amountCandidates)
    }

    @Test fun duplicateSuccessTextDoesNotRejectASingleClearAmount() {
        val candidate = PaymentScreenshotParser.parse(input("微信支付", "支付成功 支付成功", "￥12.34"))
        assertEquals(CaptureDisposition.REVIEW, candidate.disposition)
        assertEquals(1234L, candidate.amountMinor)
    }

    @Test fun nonFiniteMerchantConfidenceDoesNotPrefillMerchant() {
        val result = OcrResult(listOf(block("支付宝", 0f), block("支付成功", 32f), block("￥12.34", 64f), block("商户名称：不可信商户", 96f, Float.NaN)), "fixture")
        assertNull(PaymentScreenshotParser.parse(result).merchant)
    }

    @Test fun splitLabelOnLeftAndStackedLabelCannotSelectBalanceAsThePayment() {
        val label = block("可用余额", 50f).copy(polygon = listOf(OcrPoint(10f, 50f), OcrPoint(110f, 50f), OcrPoint(110f, 74f), OcrPoint(10f, 74f)))
        val balance = block("￥88.00", 50f).copy(polygon = listOf(OcrPoint(200f, 50f), OcrPoint(370f, 50f), OcrPoint(370f, 74f), OcrPoint(200f, 74f)))
        for (blocks in listOf(listOf(balance, label), listOf(block("优惠金额", 0f), block("￥88.00", 32f)))) {
            val candidate = PaymentScreenshotParser.parse(OcrResult(blocks, "fixture"))
            assertNull(candidate.amountMinor)
            assertEquals(listOf(8800L), candidate.amountCandidates)
        }
    }

    @Test fun mergedFieldsUseTheLabelNextToEachAmount() {
        val candidate = PaymentScreenshotParser.parse(input("原价 ￥20.00 实付 ￥15.00 余额 ￥50.00"))
        assertEquals(1500L, candidate.amountMinor)
        assertEquals(Direction.EXPENSE, candidate.direction)
    }

    @Test fun amountsOutsideSupportedLedgerRangeAndPercentagesAreNotCandidates() {
        val candidate = PaymentScreenshotParser.parse(input("实付 ￥1,000,000,000.00", "费率 12.50%"))
        assertNull(candidate.amountMinor)
        assertTrue(candidate.amountCandidates.isEmpty())
    }

    @Test fun minutePrecisionIsPreservedAndRequiresReview() {
        val minute = PaymentScreenshotParser.parse(input(*(corroboratedPayment.dropLast(1) + "支付时间 2026-10-18 09:35").toTypedArray()))
        assertEquals("09:35", minute.localTime)
        assertTrue(minute.messages.any { "秒" in it })
        assertFalse(minute.autoBookEligible)
        val exact = PaymentScreenshotParser.parse(input("支付时间 2026-10-18 09:35:00"))
        assertEquals("09:35:00", exact.localTime)
    }

    @Test fun chineseDayMarkerSeparatesTheClockAndMissingMonthMarkerCanBeAmbiguous() {
        for ((token, expected) in listOf("2026年11月23日05:15:04" to "2026-11-23", "2026年11月8日18:37:05" to "2026-11-08")) {
            val candidate = PaymentScreenshotParser.parse(input("支付时间 $token"))
            assertEquals(token, expected, candidate.localDate)
            assertEquals(token, token.substringAfter("日"), candidate.localTime)
        }
        assertNull(PaymentScreenshotParser.parse(input("支付时间 2026年118日18:37:05")).localDate)
        val reread = input(*corroboratedPayment.toTypedArray())
        val corrected = reread.blocks.dropLast(1) + reread.blocks.last().copy(text = "支付时间 2026年11月8日18:37:05", reread = true)
        val candidate = PaymentScreenshotParser.parse(reread.copy(blocks = corrected))
        assertEquals("2026-11-08", candidate.localDate)
        assertEquals("18:37:05", candidate.localTime)
        assertTrue(candidate.messages.any { "重新识读" in it })
        assertFalse(candidate.autoBookEligible)
    }

    @Test fun settledBillMayUseCreationTimeWhileTheProductDateIsExcluded() {
        fun cell(text: String, x: Float, y: Float) = block(text, y).copy(polygon = listOf(
            OcrPoint(x, y), OcrPoint(x + 90f, y), OcrPoint(x + 90f, y + 24), OcrPoint(x, y + 24)))
        val rows = listOf(block("交易成功", 0f), cell("创建时间", 32f, 50f), cell("2026-11-2705:23:22", 181f, 52f),
            cell("商品说明", 33f, 100f), cell("余额宝-2026.11.26-收益发放", 183f, 102f))
        fun recognize(blocks: List<OcrTextBlock>) = PaymentScreenshotParser.parse(OcrResult(blocks, "fixture"))
        val created = recognize(rows)
        assertEquals("2026-11-27", created.localDate)
        assertEquals("05:23:22", created.localTime)
        assertTrue(created.messages.any { "创建时间" in it })
        assertFalse(created.autoBookEligible)
        assertNull(recognize(rows + block("2026-11-25 12:14:16", 300f)).localDate)
        assertNull(recognize(rows + block("支付时间 2026年118日18:37:05", 300f)).localDate)
        val paid = recognize(rows + block("支付时间 2026-11-2521:58:51", 300f))
        assertEquals("2026-11-25", paid.localDate)
        assertEquals("21:58:51", paid.localTime)
        assertFalse(paid.messages.any { "创建时间" in it })
        assertNull(recognize(rows.drop(1)).localDate)
        assertNull(recognize(rows + block("支付失败", 300f)).localDate)
        assertNull(recognize(listOf(rows.first().copy(confidence = .6f)) + rows.drop(1)).localDate)
    }

    @Test fun joinedTransactionTimestampsAreRecoveredForManualReviewOnly() {
        for ((shown, time) in listOf("2026-10-2519:32:15" to "19:32:15", "2026年102517:49:01" to "17:49:01",
            "2026年10月2517:49:01" to "17:49:01")) {
            val receipt = corroboratedPayment.dropLast(1) + "支付时间：$shown"
            val result = PaymentScreenshotParser.parse(input(*receipt.toTypedArray()))
            assertEquals("2026-10-25", result.localDate)
            assertEquals(time, result.localTime)
            assertTrue(result.messages.any { "分隔符" in it && "核对" in it })
            assertFalse(result.autoBookEligible)
        }
        val normalized = PaymentScreenshotParser.parse(input(*corroboratedPayment.toTypedArray()))
        assertTrue(normalized.messages.isEmpty())
        assertTrue(normalized.autoBookEligible)
    }

    @Test fun aJoinedTimestampRequiresExactlyOneTrustedLabelOnItsOwnRow() {
        val label = block("支付时间", 96f).copy(polygon =
            listOf(OcrPoint(10f, 96f), OcrPoint(110f, 96f), OcrPoint(110f, 120f), OcrPoint(10f, 120f)))
        val value = block("2026年102517:49:01", 96f).copy(polygon =
            listOf(OcrPoint(160f, 96f), OcrPoint(510f, 96f), OcrPoint(510f, 120f), OcrPoint(160f, 120f)))
        fun recognize(vararg blocks: OcrTextBlock) = PaymentScreenshotParser.parse(OcrResult(blocks.toList(), "fixture"))
        assertEquals("17:49:01", recognize(label, value).localTime)
        assertNull(recognize(value).localDate)
        assertNull(recognize(label.copy(confidence = .70f), value).localDate)
        assertNull(recognize(label, value.copy(confidence = .70f)).localDate)
        assertNull(recognize(label, label.copy(text = "交易日期"), value).localDate)
        assertNull(recognize(label, label.copy(text = "订单号"), value).localDate)
        assertNull(recognize(label, block(value.text, 128f)).localDate)
    }

    @Test fun labeledProductConsumptionTimeCannotReplaceOrConflictWithPaymentTime() {
        val detail = "220ml_消费时间:2026-10-2519:32:02"
        val payment = "支付时间：2026-10-2519:32:15"
        val result = PaymentScreenshotParser.parse(input("商品说明", detail, payment))
        assertEquals("2026-10-25", result.localDate)
        assertEquals("19:32:15", result.localTime)
        assertTrue(result.messages.any { "分隔符" in it })
        assertFalse(result.autoBookEligible)
        assertNull(PaymentScreenshotParser.parse(input(detail)).localDate)
        assertNull(PaymentScreenshotParser.parse(input("订单号：2026-10-2519:32:15")).localDate)
        assertNull(PaymentScreenshotParser.parse(input(detail, payment, "2026-10-2519:33:00")).localDate)
        assertNull(PaymentScreenshotParser.parse(input("$detail 付款时间:2026-10-2519:33:00", payment)).localDate)
    }

    @Test fun joinedTimestampsRejectIncompleteAmbiguousConflictingAndInvalidTokens() {
        val invalid = listOf(
            "2026年12517:49:01", "2026-10-251:32:15", "2026-10-2519:32", "2026-02-3020:11:00",
            "2026年132517:49:01", "2026年102524:49:01", "2026-10-2519:60:00", "2026年102517:49:60",
            "A2026-10-2519:32:15", "2026年102517:49:01号", "2026年102517:49:019",
            "2026-10-2519:32:15 2026-10-2517:49:01",
        )
        for (token in invalid) {
            assertNull(token, PaymentScreenshotParser.parse(input("支付时间 $token")).localDate)
        }
        val joined = "支付时间 2026-10-2519:32:15"
        assertNull(PaymentScreenshotParser.parse(input("会员到期 2026-10-2519:32:15")).localDate)
        assertNull(PaymentScreenshotParser.parse(input(joined, "交易时间 2026-10-25 17:49:01")).localDate)
        assertNull(PaymentScreenshotParser.parse(input(joined, "2026年102517:49:01")).localDate)
    }

    @Test fun unrelatedDateDoesNotBecomeTheTransactionTime() {
        val candidate = PaymentScreenshotParser.parse(input("-8.80", "会员到期 2027-01-01 10:11:12"))
        assertNull(candidate.localDate)
        assertNull(candidate.localTime)
    }

    private val corroboratedPayment = listOf("支付成功", "-12.34", "实付款：人民币12.34", "支付时间 2026-10-18 12:30:20")

    @Test fun independentHighConfidencePaymentAndReceiptFieldsCanQualifyForQuickBooking() {
        val received = listOf("收款成功", "+12.34", "收款金额：人民币12.34", "收款时间 2026-10-18 12:30:20")
        for (lines in listOf(corroboratedPayment, received)) {
            assertTrue(PaymentScreenshotParser.parse(input(*lines.toTypedArray())).autoBookEligible)
        }
    }

    @Test fun quickBookingRejectsMissingContradictoryAndUnsettledEvidence() {
        val base = corroboratedPayment
        val changed = listOf(
            base.drop(1), base.filterNot { it.startsWith("-") }, base.dropLast(1),
            base.map { it.replace("-12.34", "12.34") }, base.map { it.replace("-12.34", "+12.34") },
            base.map { it.replace("人民币12.34", "人民币12.35") }, base.map { it.replace("人民币", "") },
            base + listOf("订单金额 ￥20.00"), base + "手续费 ￥0.00",
            base + "交易币种 JPY", base + "金额 USD 2.00", base + "积分抵扣", base + "退款申请处理中",
            base + "同账户转账", base + "等待支付", base + "支付成功",
            base.map { it.replace("12:30:20", "25:61:80") }, base.map { it.replace("支付时间", "过期时间") },
            base + "付款时间 2026-10-19 13:45:20",
            base.map { it.replace("实付款：人民币", "预计实付款：人民币") },
        )
        for (lines in changed) assertFalse(lines.toString(), PaymentScreenshotParser.parse(input(*lines.toTypedArray())).autoBookEligible)
    }

    @Test fun lowConfidenceOrOverlappingCriticalRowsCannotCountAsIndependentEvidence() {
        val fixture = input(*corroboratedPayment.toTypedArray())
        for (index in fixture.blocks.indices) {
            val low = fixture.blocks.mapIndexed { i, item -> if (index == i) item.copy(confidence = .95f) else item }
            assertFalse("row $index", PaymentScreenshotParser.parse(fixture.copy(blocks = low)).autoBookEligible)
        }
        val overlaps = fixture.blocks.toMutableList()
        overlaps[1] = overlaps[1].copy(polygon = overlaps[2].polygon)
        assertFalse(PaymentScreenshotParser.parse(fixture.copy(blocks = overlaps)).autoBookEligible)
    }

    @Test fun quickBookingSupportsSeparatedLabelAndValueOnOneDistinctReceiptRow() {
        val fixture = input(*corroboratedPayment.toTypedArray())
        fun cell(text: String, left: Float, right: Float) = block(text, 64f).copy(polygon =
            listOf(OcrPoint(left, 64f), OcrPoint(right, 64f), OcrPoint(right, 88f), OcrPoint(left, 88f)))
        val label = cell("实付款", 10f, 110f)
        val value = cell("人民币12.34", 150f, 320f)
        val blocks = listOf(fixture.blocks[0], fixture.blocks[1], label, value, fixture.blocks[3])
        assertTrue(PaymentScreenshotParser.parse(OcrResult(blocks, "fixture")).autoBookEligible)
        val unreliable = blocks.map { if (it == label) it.copy(confidence = .96f) else it }
        assertFalse(PaymentScreenshotParser.parse(OcrResult(unreliable, "fixture")).autoBookEligible)
    }

    @Test fun foreignCurrenciesNeverPrefillAYuanAmount() {
        for (unit in listOf("JPY", "日元", "USD", "港币", "€", "₩")) {
            val result = PaymentScreenshotParser.parse(input("支付成功", "支付金额 ￥12.34", "交易币种：$unit"))
            assertNull(unit, result.amountMinor)
            assertNull(unit, result.direction)
            assertFalse(unit, result.autoBookEligible)
        }
    }

    @Test fun quickBookingChecksSeparatedTransactionTimeLabelAtHighConfidence() {
        val fixture = input(*corroboratedPayment.dropLast(1).toTypedArray())
        fun cell(text: String, left: Float, right: Float) = block(text, 99f).copy(polygon =
            listOf(OcrPoint(left, 99f), OcrPoint(right, 99f), OcrPoint(right, 123f), OcrPoint(left, 123f)))
        val label = cell("支付时间", 10f, 110f)
        val time = cell("2026-10-18 12:30:20", 150f, 420f)
        val split = fixture.copy(blocks = fixture.blocks + listOf(label, time))
        assertTrue(PaymentScreenshotParser.parse(split).autoBookEligible)
        assertFalse(PaymentScreenshotParser.parse(split.copy(blocks = fixture.blocks +
            listOf(label.copy(confidence = .98f), time))).autoBookEligible)
        val ambiguous = split.copy(blocks = split.blocks + label.copy(text = "交易日期"))
        assertFalse(PaymentScreenshotParser.parse(ambiguous).autoBookEligible)
    }

    @Test fun explicitYuanDetailsCanCorroborateWhileForeignOrUnqualifiedAmountsCannot() {
        for (detail in listOf("实付金额 人民币12.34元", "实付金额：人民币12.34")) {
            val lines = corroboratedPayment.toMutableList().apply { set(2, detail) }
            assertTrue(detail, PaymentScreenshotParser.parse(input(*lines.toTypedArray())).autoBookEligible)
        }
        for (detail in listOf("实付金额 12.34元", "实付金额 ￥12.34", "实付金额 ¥12.34", "实付金额 12.34美元", "实付金额 12.34日元", "实付金额：12.34", "实付金额 12.34元积分", "预计实付金额人民币12.34元")) {
            val lines = corroboratedPayment.toMutableList().apply { set(2, detail) }
            assertFalse(detail, PaymentScreenshotParser.parse(input(*lines.toTypedArray())).autoBookEligible)
        }
    }
}
