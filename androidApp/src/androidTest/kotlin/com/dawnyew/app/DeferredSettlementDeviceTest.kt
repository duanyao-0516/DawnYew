package com.dawnyew.app

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.core.*
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.*

@RunWith(AndroidJUnit4::class)
class DeferredSettlementDeviceTest {
    @Test fun walletPaymentSettlesOneExpenseAndLeavesPriorMonthPending() = runBlocking {
        val ui = PersonalityDeviceDriver("deferred-settlement")
        val app = ui.app
        val activity = ui.instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var backup: LedgerState? = null
        try {
            ui.await { app.repository.state.value != null && app.session.authorized }
            backup = app.repository.snapshot()
            val initial = DomainEngine(app.environment).initialState()
            app.repository.replace(initial)
            ui.await { app.controller.ui.value.dataset?.datasetId == initial.datasetId }
            val ledger = initial.ledgers.first { !it.archived }
            val paidOn = LocalDate.now().withDayOfMonth(1).minusDays(1)
            val previousMonthEnd = paidOn.withDayOfMonth(1).minusDays(1).toString()
            val merchant = "验收商家" + app.environment.id().take(6)
            val order = DeferredOrder(app.environment.id(), ledger.id, 2586L, previousMonthEnd, merchant)
            val op = app.environment.id()
            app.repository.execute(Command.Deferred(initial.datasetId, DeferredAction.Track(order)), op, initial.contentVersion)
            app.repository.acknowledgeOperation(op)
            val debit = NotificationEvidence(Sha256.hex(merchant.encodeToByteArray()), "android:0", "example.wallet",
                NotificationSource.ALIPAY, NotificationMoneyAction.PAYMENT, Direction.EXPENSE, 2586L, System.currentTimeMillis(),
                occurrence = paidOn.toString() + "T12:30:00", merchant = merchant)
            assertTrue(app.repository.ingestNotification(app.repository.epoch, debit) { true })
            ui.instrumentation.runOnMainSync { app.controller.finance.open("通知账单") }
            ui.click("扣款　¥25.86")
            ui.click("先用后付订单")
            val label = "$merchant · $previousMonthEnd 下单 · 预计 ¥25.86 · 剩余 ¥25.86"
            ui.click(label)
            ui.click("确认入账")
            ui.await { app.repository.state.value?.deferredLinks?.any { it.orderId == order.id } == true }
            val saved = app.repository.snapshot()
            val entry = saved.entries.single { it.id == saved.deferredLinks.single { link -> link.orderId == order.id }.entryId }
            assertEquals(paidOn.toString(), entry.localDate)
            assertEquals(2586L, entry.amountMinor)
            assertEquals(initial.entries.size + 1, saved.entries.size)
            assertEquals(2586L, saved.deferredBalance(order.id, previousMonthEnd).remainingMinor)
            assertEquals(DeferredStatus.SETTLED, saved.deferredBalance(order.id).status)
            assertFalse(app.repository.ingestNotification(app.repository.epoch, debit) { true })
            ui.instrumentation.runOnMainSync { app.controller.finance.open("待扣款", order.id) }
            ui.reveal("已结清")
            ui.click("实际扣款")
            ui.reveal("关联的先用后付订单")
            ui.click("关联的先用后付订单")
            ui.await { app.controller.finance.navigation.value.id == order.id && app.controller.navigation.value.page == "待扣款" }
        } finally {
            backup?.let { app.repository.replace(it) }
            ui.instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
