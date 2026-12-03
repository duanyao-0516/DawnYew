package com.dawnyew.app.notifications

import com.dawnyew.core.Direction
import com.dawnyew.core.NotificationMoneyAction
import com.dawnyew.core.NotificationSource
import org.junit.Test
import kotlin.test.*

/** Invented notification samples exercise field semantics without holding a user's notifications. */
class PaymentNoticeParserTest {
    private fun pay(body: String, title: String = "自动扣款成功") =
        PaymentNoticeParser.parse(NotificationSource.ALIPAY, "com.eg.android.AlipayGphone", title, body)
    private fun bank(body: String) =
        PaymentNoticeParser.parse(NotificationSource.BANK, "cmb.pb", "账户动账通知", body)
    private fun sms(body: String) =
        PaymentNoticeParser.parse(NotificationSource.SMS, "com.android.messaging", "95555", body)

    @Test fun aPlatformOrderNeedsItsExplicitPlatformAccountAndOrderNumberOnTheSuccessfulWalletReceipt() {
        val debit = "扣款成功；实际扣款金额：人民币25.86"
        val identity = "订单平台：淘宝；平台账户ID：Acct-0009；平台订单号：Order-0017"
        val notice = assertNotNull(pay("$debit；$identity"))
        assertEquals("淘宝", notice.orderPlatform)
        assertEquals(com.dawnyew.core.Sha256.hex("Acct-0009".encodeToByteArray()), notice.orderAccountScope)
        assertEquals(com.dawnyew.core.Sha256.hex("Order-0017".encodeToByteArray()), notice.orderReference)
        assertNull(notice.referenceDigest)
        for (fields in listOf(identity.replace("平台账户ID", "银行卡尾号"), identity.replace("平台订单号", "商户订单号"),
            identity.replace("订单平台", "支付方式"), "$identity；平台订单号：Other-0001", identity.replace("Order", "Ｏrder"))) {
            assertNull(assertNotNull(pay("$debit；$fields")).orderReference)
        }
        assertNull(pay("预计将于明天扣款；$identity"))
    }

    @Test fun domesticWalletDebitRequiresSettlementAndOneYuanAmount() {
        val body = "扣费成功。扣费金额：12.34元；商户名称：样例书店；扣款时间：2026年11月27日 19:32:15"
        val alipay = assertNotNull(pay(body, "支付宝自动扣费通知"))
        val wechat = assertNotNull(PaymentNoticeParser.parse(NotificationSource.WECHAT, "com.tencent.mm",
            "微信支付", "自动扣费凭证\n$body"))
        for (notice in listOf(alipay, wechat)) {
            assertEquals(Direction.EXPENSE, notice.direction)
            assertEquals("CNY", notice.currency)
            assertEquals(1234L, notice.amountMinor)
            assertEquals("样例书店", notice.merchant)
            assertEquals("2026-11-27T19:32:15", notice.occurrence)
        }
        assertEquals(425L, pay("您已成功扣费4.25元", "免密支付通知")?.amountMinor)
        assertEquals(425L, pay("扣费成功；扣费金额：4.25元；商户：Apple VIP", "自动扣费通知")?.amountMinor)
        for (qualifier in listOf("美元", "境外商户", "汇率", "日币", "澳门元", "原币", "币种：其他", "马币")) {
            assertNull(pay("自动扣费成功；扣费金额：12.34元；$qualifier", "自动扣费成功")?.amountMinor)
        }
        assertNull(bank("已成功扣款12.34元")?.amountMinor)
        assertNull(pay("下月将自动扣费12.34元", "自动扣费通知"))
        assertNull(pay("本次未扣费。扣费金额：12.34元", "自动扣费成功"))
        assertNull(pay("自动扣费成功；扣费金额：2元；下期预计9元", "自动扣费通知"))
        assertNull(PaymentNoticeParser.parse(NotificationSource.WECHAT, "com.tencent.mm", "朋友", "自动扣费凭证\n$body"))
        assertNull(PaymentNoticeParser.parse(NotificationSource.WECHAT, "com.tencent.mm", "微信支付", body))
        assertNull(pay("扣费失败；实付2元", "免密支付通知"))
    }

    @Test fun successfulDebitKeepsOnlyStructuredPaymentFields() {
        val n = assertNotNull(pay("实际扣款金额：人民币12.34元；商户：绿叶书店；交易时间：2026年11月27日 19:32:15；支付账户尾号 7890；支付宝交易号：202611270001234567890120"))
        assertEquals(1234L, n.amountMinor); assertEquals("CNY", n.currency)
        assertEquals(Direction.EXPENSE, n.direction); assertEquals(NotificationMoneyAction.PAYMENT, n.action)
        assertEquals("绿叶书店", n.merchant); assertEquals("7890", n.accountTail)
        assertEquals("2026-11-27T19:32:15", n.occurrence)
        assertEquals(64, n.referenceDigest?.length); assertNull(n.referenceAccountScope)
        assertFalse(n.toString().contains("202611270001234567890120"))
    }

    @Test fun acceptSettledIncomeFromBankAndBankSmsButSmsIsNeverAnAuthenticatedReference() {
        val body = "【招商银行】您尾号6789的账户工资已到账人民币1,230.06元，可用余额人民币23,919.82元。交易时间：00:07。银行交易流水号：T202601021357"
        for (n in listOf(assertNotNull(bank(body)), assertNotNull(sms(body)))) {
            assertEquals(123006L, n.amountMinor); assertEquals(Direction.INCOME, n.direction)
            assertEquals("00:07", n.time); assertNull(n.date); assertEquals("6789", n.accountTail)
        }
        assertNull(sms(body)?.referenceDigest)
    }

    @Test fun clockPrecisionAndUnrelatedDatesNeverBorrowTheNotificationTime() {
        assertEquals("2026-11-26", pay("实付人民币9元。交易日期：2026-11-26。通知时间：2026-11-27 00:03:00")?.occurrence)
        assertEquals("2026-11-26T23:59", pay("实付人民币9元。交易时间：2026-11-26 23:59")?.occurrence)
        assertNull(pay("实付人民币9元。发送时间：2026-11-27 00:01:00")?.occurrence)
        assertNull(pay("实付人民币9元。交易时间：2026-02-30 11:08:00")?.occurrence)
        assertNull(pay("实付人民币9元。交易时间：2026-11-26T23:59:00Z")?.occurrence)
    }

    @Test fun foreignOrAmbiguousMoneyCannotBecomeCnyAndDifferentTransactionAmountsDoNotCollapse() {
        assertNull(pay("实际付款 USD 8.40；账户余额人民币90元")?.amountMinor)
        assertNull(pay("实付 ¥8.40")?.amountMinor)
        assertNull(pay("扣款金额：人民币2.15元；实际支付：人民币7.00元")?.amountMinor)
        assertNull(pay("实付金额：人民币3.478元")?.amountMinor)
        assertNull(pay("实付金额：人民币1,23元")?.amountMinor)
        assertEquals(6090L, pay("原交易金额 USD8.40；实际人民币结算金额：人民币60.90元；余额人民币800元")?.amountMinor)
    }

    @Test fun neverTreatAnOtpReminderFailureMessageOrImpersonationAsSettled() {
        for (text in listOf("验证码 314159，切勿转发", "扣款失败", "即将扣款", "尚未到账", "扣款待确认",
            "预约扣款成功", "请点击链接验证", "若非本人操作请拨打 13800138000", "如支付成功即可领取红包")) {
            assertNull(pay("扣款金额人民币100.00元；$text"), text)
        }
        assertNull(pay("可用额度人民币18000元", "余额提醒"))
        assertNull(sms("【快递通知】您的包裹派送成功。优惠人民币9元"))
        assertNull(PaymentNoticeParser.parse(NotificationSource.ALIPAY, "unrelated.app", "支付成功", "实付人民币10元"))
        assertNull(PaymentNoticeParser.parse(NotificationSource.WECHAT, "com.tencent.mm", "小王", "微信支付成功，实付人民币10元"))
    }

    @Test fun aReferenceAndAnAccountRequireIndependentIssuerScopedFields() {
        val n = assertNotNull(bank("尾号6789已入账人民币19.20元。交易账户：6210000000006789。银行交易流水号：B202611271234"))
        assertEquals(1920L, n.amountMinor)
        assertEquals("招商银行", n.issuer)
        assertEquals(64, n.referenceAccountScope?.length)
        assertEquals(64, n.referenceDigest?.length)
        assertFalse(n.toString().contains("6210000000006789"))
        assertNull(bank("尾号6789已入账人民币19.20元。交易账户：6210000000001234。银行交易流水号：B202611271234")?.referenceAccountScope)
        assertNull(sms("【中国建设银行】尾号6789已入账人民币10元"))
        assertNull(bank("尾号6789已入账人民币10元；已扣款人民币10元"))
    }

    @Test fun specialFundsAreNeverClassifiedAsAnOrdinaryExpenseOrIncome() {
        for ((title, type) in listOf("退款成功" to NotificationMoneyAction.REFUND, "转账成功" to NotificationMoneyAction.TRANSFER,
            "信用卡还款成功" to NotificationMoneyAction.REPAYMENT)) {
            val n = assertNotNull(pay("交易金额：人民币45元，商户订单号：ORDER2026112789", title))
            assertEquals(type, n.action); assertNull(n.direction); assertNull(n.referenceDigest)
            assertEquals(4500L, n.amountMinor)
        }
    }
}
