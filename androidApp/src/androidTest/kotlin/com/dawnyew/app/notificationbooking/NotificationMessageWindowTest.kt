package com.dawnyew.app.notificationbooking

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.core.NotificationSource
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationMessageWindowTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val since = 1_800_000_000_000L
    private val posted = since + 60_000L
    private val sms = "test.dawn.smsbill"

    private fun body(amount: String) = "【招商银行】您尾号6789的账户工资已到账人民币${amount}元。交易时间：00:07。"

    private fun conversation(vararg messages: Pair<Long, String>): Notification {
        val style = Notification.MessagingStyle(Person.Builder().setName("本人").build())
        val bank = Person.Builder().setName("95555").build()
        messages.forEach { (timestamp, amount) -> style.addMessage(body(amount), timestamp, bank) }
        return Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info).setStyle(style).build()
    }

    private fun parse(notice: Notification) = NotificationBookingListener().evidence(
        notice, NotificationSource.SMS, sms, "android:0", "message-key", posted, since,
    )

    @Test fun newCardContainingHistoryOnlyAdmitsMessagesFromTheCurrentAccessWindow() {
        val current = arrayOf(since to "65.04", posted to "66.05", posted to "67.06")
        val expected = parse(conversation(*current))
        assertEquals(listOf(6504L, 6605L, 6706L), expected.map { it.amountMinor })
        assertNotEquals(expected[1].messageIdHash, expected[2].messageIdHash)
        val historical = arrayOf(since - 1L to "61.01", 0L to "62.02", posted + 1L to "63.03")
        assertEquals(expected, parse(conversation(*historical, *current)))
        assertEquals(emptyList(), parse(conversation(*historical)))
    }

    @Test fun plainNotificationKeepsItsOwnPostBoundaryAndTransactionTime() {
        val notice = Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("95555").setContentText(body("68.07")).build()
        val observed = parse(notice).single()
        assertEquals(6807L, observed.amountMinor)
        assertEquals("00:07", observed.occurrence)
        assertNull(observed.messageIdHash)
    }

    @Test fun expandedWalletReceiptUsesOnlyFieldsFromOnePostingAndRejectsChats() {
        val app = "com.eg.android.AlipayGphone"
        fun card(vararg fields: String, heading: String = "支付宝", compact: String = "查看扣费详情"): Notification {
            val style = Notification.InboxStyle().setBigContentTitle("支付宝自动扣费通知")
            fields.forEach { style.addLine(it) }
            return Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(heading).setContentText(compact).setStyle(style).build()
        }
        fun parseWallet(n: Notification) = NotificationBookingListener().evidence(
            n, NotificationSource.ALIPAY, app, "android:0", "card-key", posted, since)
        val fields = arrayOf("自动扣费成功", "扣费金额：12.34元", "商户：样例书店", "扣费时间：18:21")
        val good = parseWallet(card(*fields)).single()
        assertEquals(1234L, good.amountMinor)
        assertEquals("18:21", good.occurrence)
        assertEquals("样例书店", good.merchant)
        assertEquals(emptyList(), parseWallet(card(*fields, heading = "朋友")))
        assertEquals(emptyList(), parseWallet(card(*fields, compact = "扣费失败")))
        assertEquals(emptyList(), parseWallet(card(*fields, "自动扣费成功", "扣费金额：24元")))
        assertEquals(emptyList(), parseWallet(card(*fields).apply { category = Notification.CATEGORY_MESSAGE }))
    }

    @Test fun deliveryDiagnosticsRespectBindingAndOriginalPostingTime() {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                baseContext.getSharedPreferences("test_wallet_delivery", mode)
        }
        val prefs = NotificationBookingSources(isolated)
        val pkg = "local.fixture.signed"
        val binding = NotificationBookingSources.Binding(NotificationSource.ALIPAY, "session", since)
        try {
            prefs.storage.edit().putBoolean("enabled", true).putBoolean("listener_granted", true)
                .putString("source:$pkg", binding.token).commit()
            prefs.observed(pkg, binding, since - 1, true)
            assertNull(prefs.lastDelivery(pkg))
            prefs.observed(pkg, binding, posted, false)
            assertEquals(SourceDelivery(posted, false), prefs.lastDelivery(pkg))
            prefs.observed(pkg, binding, since, true)
            assertEquals(SourceDelivery(posted, false), prefs.lastDelivery(pkg))
            prefs.observed(pkg, binding, posted, true)
            assertEquals(SourceDelivery(posted, true), prefs.lastDelivery(pkg))
            prefs.observed(pkg, binding.copy(token = "removed"), posted + 1, false)
            assertEquals(SourceDelivery(posted, true), prefs.lastDelivery(pkg))
            prefs.clearDeliveries(pkg)
            assertNull(prefs.lastDelivery(pkg))
        } finally {
            context.deleteSharedPreferences("test_wallet_delivery")
        }
    }
}
