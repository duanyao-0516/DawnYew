package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class DeferredOrderEvidenceTest {
    private fun parse(vararg lines: String) = PaymentScreenshotParser.parse(OcrResult(
        (listOf("正在享受先用后付服务") + lines).map { OcrTextBlock(it, .99f, emptyList()) }, "offline"))

    @Test fun historicalOrConflictingOrderCannotCreateAnotherPendingCharge() {
        val pending = arrayOf("平台订单号：order-12345", "9天19时后自动扣款25.86元", "实付款￥0")
        val active = parse(*pending, "申请退款")
        assertEquals(CaptureDisposition.DEFERRED, active.disposition)
        assertEquals(2586L, active.deferred?.expectedMinor)
        for (closed in listOf("退款已到账", "定金支付成功", "该订单已取消", "实际扣款成功", "自动扣款失败", "支付成功", "收款成功")) {
            val history = parse(*pending, closed)
            assertEquals(closed, CaptureDisposition.UNSUPPORTED, history.disposition)
            assertNull(closed, history.deferred)
            assertNull(closed, history.amountMinor)
            assertFalse(history.autoBookEligible)
            assertNotEquals(ReceiptSettlementState.PENDING, history.settlementState)
        }
    }

    @Test fun countdownIsRelativeAndOnlyAnExplicitUpcomingDebitSuppliesMoney() {
        val c = parse("9天19时后动扣款25.86元", "商品总价66元", "店铺优惠33元", "预计后天送达", "实付款￥0")
        assertEquals(CaptureDisposition.DEFERRED, c.disposition)
        assertNull(c.amountMinor); assertFalse(c.hasBillEvidence); assertFalse(c.autoBookEligible)
        assertEquals(2586L, c.deferred?.expectedMinor)
        assertEquals("9天19时后", c.deferred?.countdown)
        assertNull(c.deferred?.dueDate)
        assertNull(parse("商品总价66元", "实付价￥25.86价格明细", "店铺优惠33元").deferred?.expectedMinor)
        assertNull(parse("预计扣款金额：￥10", "预计扣款金额：￥20").deferred?.expectedMinor)
        assertNull(parse("9天19时后动扣款25.86元", "预计扣款金额：￥10", "预计扣款金额：￥20").deferred?.expectedMinor)
        assertNull(parse("预计扣款金额：￥10", "订单已取消").deferred)
        assertNull(parse("预计扣款金额：￥10", "扣款成功").deferred)
        assertNull(parse("预计扣款金额：10美元").deferred?.expectedMinor)
    }

    @Test fun datesRequireAnExactRoleAndARealCalendarDate() {
        val c = parse("预计扣款金额：￥12.30", "下单时间：2026年11月25日 13:20", "预计扣款日期：2026-12-05",
            "送达时间：2026-11-26", "订单编号：DD962750123", "商户名称：青园商店")
        assertEquals(1230L, c.deferred?.expectedMinor)
        assertEquals("2026-11-25", c.deferred?.orderedDate)
        assertEquals("2026-12-05", c.deferred?.dueDate)
        assertEquals("青园商店", c.deferred?.merchant)
        assertTrue(c.deferred?.orderReference?.matches(Regex("[a-f0-9]{64}")) == true)
        val bad = parse("预计扣款日期：2026-02-30", "截图时间：2026-11-25", "预计12月5日送达")
        assertNull(bad.deferred?.dueDate); assertNull(bad.deferred?.orderedDate)
    }
    @Test fun productBenefitOrUnrelatedWalletDetailsCannotStartOrderTracking() {
        for (notice in listOf(parse(), parse("账户权益", "待扣款提醒设置", "支付方式：支付宝"))) {
            assertNull(notice.deferred); assertNull(notice.amountMinor); assertFalse(notice.hasBillEvidence)
        }
    }

    @Test fun platformOrderAndAccountMustComeFromIndependentTypedFields() {
        val trusted = parse("订单平台：支付宝", "平台账户ID：Account123", "平台订单号：order-12345").deferred!!
        assertEquals("支付宝", trusted.platform)
        assertEquals(com.dawnyew.core.Sha256.hex("Account123".encodeToByteArray()), trusted.accountScope)
        assertEquals(com.dawnyew.core.Sha256.hex("order-12345".encodeToByteArray()), trusted.orderReference)
        val weak = parse("订单详情", "待扣款", "支付方式：支付宝", "账户尾号：1234", "支付流水：order-12345").deferred!!
        assertNull(weak.platform); assertNull(weak.accountScope); assertNull(weak.orderReference)
        assertNull(parse("平台订单号：order-12345", "订单编号：other-12345").deferred?.orderReference)
    }

}
