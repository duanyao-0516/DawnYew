package com.dawnyew.core

import kotlin.test.*

class DeferredPaymentTest {
    private var next = 0
    private val env = object : DomainEnvironment {
        override fun id() = "00000000-0000-4000-8000-" + (++next).toString().padStart(12, '0')
        override fun localNow() = "2026-12-20T18:00:00"
        override fun utcNow() = "2026-12-20T10:00:00Z"
        override fun normalize(value: String) = normalizeTextNfc(value)
    }
    private val engine = DomainEngine(env)
    private var state = engine.initialState()
    private val ledger get() = state.ledgers.first().id
    private val order = DeferredOrder(env.id(), ledger, 2586, "2026-11-20", fingerprint = "a".repeat(64))
    private fun execute(command: Command): String {
        val result = engine.apply(state, command, env.id(), state.contentVersion)
        state = result.state
        return result.resultIds.firstOrNull().orEmpty()
    }
    private fun act(action: DeferredAction) = execute(Command.Deferred(state.datasetId, action))
    private fun charge(amount: Long, date: String, finish: Boolean = false): String {
        val cmd = Command.SaveEntry(ledgerId = ledger, kind = EntryKind.EXPENSE, amountMinor = amount,
            categoryId = state.categories.first().id, occurrence = date + "T11:22:33", note = "")
        return execute(Command.WithDeferredSettlement(state.datasetId, order.id, cmd, finish))
    }
    @Test fun partialThenDiscountedFinalRefundUndoAndHistoricalExposure() {
        assertEquals(order.id, act(DeferredAction.Track(order)))
        assertEquals(order.id, act(DeferredAction.Track(order.copy(id = env.id()))))
        assertTrue(state.entries.isEmpty())
        val first = charge(800, "2026-12-01")
        assertEquals(1786L, state.deferredBalance(order.id).remainingMinor)
        val final = charge(1200, "2026-12-03", true)
        execute(Command.AddRefund(first, 300, "2026-12-04T12:13:14", ""))
        assertEquals(0L, state.deferredBalance(order.id).remainingMinor)
        assertEquals(300L, state.deferredBalance(order.id).refundedMinor)
        assertEquals(2586L, state.deferredBalance(order.id, "2026-11-30").remainingMinor)
        assertEquals(1786L, state.deferredBalance(order.id, "2026-12-02").remainingMinor)
        val group = execute(Command.SoftDelete(final))
        assertEquals(1786L, state.deferredBalance(order.id).remainingMinor)
        execute(Command.RestoreGroup(group))
        assertEquals(0L, state.deferredBalance(order.id).remainingMinor)
    }
    @Test fun cancellationDoesNotCreateIncomeAndOnlyAffectsThatDateOnward() {
        act(DeferredAction.Track(order))
        charge(500, "2026-11-30")
        act(DeferredAction.Cancel(order.id, "2026-12-01"))
        assertEquals(2086L, state.deferredBalance(order.id, "2026-11-30").remainingMinor)
        assertEquals(DeferredStatus.CANCELLED, state.deferredBalance(order.id).status)
        assertEquals(1, state.entries.size)
        val snapshot = state
        assertFailsWith<DomainException> { charge(100, "2026-12-02") }
        assertEquals(snapshot, state)
    }

    @Test fun staleSelectionUnrecordedMovementAndRefundCannotCountAsDeduction() {
        act(DeferredAction.Track(order))
        val entry = charge(500, "2026-12-01")
        val another = order.copy(id = env.id(), fingerprint = null)
        act(DeferredAction.Track(another))
        assertFailsWith<DomainException> { act(DeferredAction.LinkExisting(another.id, entry)) }
        val before = state
        assertFailsWith<DomainException> { execute(Command.Finance(FinanceAction.SetEntryDetails(
            entry, EntryDetails(entry, recorded = false), emptyList(), 1))) }
        assertEquals(before, state)
        val refund = execute(Command.AddRefund(entry, 100, "2026-12-01T14:00:00", ""))
        assertFailsWith<DomainException> { act(DeferredAction.LinkExisting(another.id, refund)) }
        val stale = Command.Deferred(state.datasetId, DeferredAction.Cancel(another.id, "2026-12-01"))
        assertFailsWith<DomainException> { engine.apply(state, stale, env.id(), before.contentVersion) }
        assertFailsWith<DomainException> { engine.apply(state, stale, env.id()) }
    }

    @Test fun ordinaryPaymentNotificationAndExistingLinkAreAtomicAndIdempotent() {
        val prior = Command.SaveEntry(ledgerId = ledger, kind = EntryKind.EXPENSE, amountMinor = 2586,
            categoryId = state.categories.first().id, occurrence = "2026-12-10T11:22:33", note = "")
        val movement = execute(prior)
        act(DeferredAction.Track(order))
        val funds = NotificationEvidence("b".repeat(64), "android:0", "example.pay", NotificationSource.ALIPAY,
            NotificationMoneyAction.PAYMENT, Direction.EXPENSE, 2586, 1796803200000, prior.occurrence)
        val candidate = execute(Command.Notification(state.datasetId, NotificationAction.Ingest(funds)))
        val link = Command.WithDeferredSettlement(state.datasetId, order.id,
            Command.Notification(state.datasetId, NotificationAction.Link(candidate, movement)))
        val version = state.contentVersion
        val operation = env.id()
        val saved = engine.apply(state, link, operation, version)
        assertEquals(saved, engine.apply(saved.state, link, operation, version))
        state = saved.state
        assertEquals(listOf(movement), state.entries.map { it.id })
        assertEquals(movement, state.notificationCandidates.single().entryId)
        assertEquals(listOf(DeferredPaymentLink(order.id, movement)), state.deferredLinks)
        val old = state
        assertFailsWith<DomainException> { execute(link.copy(orderId=env.id())) }
        assertEquals(old, state)
        assertEquals("", execute(Command.Notification(state.datasetId, NotificationAction.Ingest(funds))))
        assertEquals(0L, state.deferredBalance(order.id).remainingMinor)
    }

    @Test fun scopedIdentityOnlyDeduplicatesThisPlatformAccountAndNeverEqualAmountsAlone() {
        val scoped = order.copy(platform="淘宝", accountScope="c".repeat(64), orderReference="d".repeat(64))
        act(DeferredAction.Track(scoped))
        assertEquals(scoped.id, act(DeferredAction.Track(scoped.copy(id=env.id(), fingerprint="b".repeat(64)))))
        val other = scoped.copy(id=env.id(), accountScope="e".repeat(64), fingerprint=null)
        act(DeferredAction.Track(other))
        assertEquals(2, state.deferredMatches(ledger, 2586, "2026-12-15").size)
        assertEquals(listOf(other), state.deferredMatches(ledger, 1000, "2026-12-15", platform=other.platform,
            accountScope=other.accountScope, orderReference=other.orderReference))
        assertTrue(state.deferredMatches(ledger, 1000, "2026-12-15", orderReference=scoped.orderReference).isEmpty())
        execute(Command.SoftDelete(charge(3000, "2026-12-15", true)))
        val deleted = state.entries.single()
        execute(Command.Purge(deleted.id))
        assertTrue(state.deferredLinks.isEmpty())
        assertEquals(2586L, state.deferredBalance(order.id).remainingMinor)
    }

    @Test fun receiptReplayMayNotAttachDifferentEditedAmountOrAnotherDataset() {
        act(DeferredAction.Track(order))
        val t = "2026-12-01T11:22:33"
        val capture = Command.RecordCapture(state.datasetId, 1000, Direction.EXPENSE, t, "e".repeat(64), "offline", t)
        val entry = execute(capture)
        val before = state
        assertFailsWith<DomainException> { execute(Command.WithDeferredSettlement(state.datasetId, order.id, capture.copy(amountMinor=2000))) }
        assertFailsWith<DomainException> { execute(Command.WithDeferredSettlement(state.datasetId, order.id, capture.copy(datasetId=env.id()))) }
        assertEquals(before, state)
        assertEquals(entry, execute(Command.WithDeferredSettlement(state.datasetId, order.id, capture)))
        assertEquals(1, state.entries.size)
        val mutation = execute(Command.UndoCapture(state.datasetId, entry, state.entries.single().creationOperationId, state.entries.single().revision))
        assertEquals(entry, mutation)
        assertEquals(2586L, state.deferredBalance(order.id).remainingMinor)
    }

    @Test fun twoIndependentPaymentNotificationsOnOneOrderUseTwoActualMovements() {
        val target = order.copy(platform="淘宝", accountScope="c".repeat(64), orderReference="d".repeat(64))
        act(DeferredAction.Track(target))
        fun settle(amount: Long, day: String, key: String, ref: String = target.orderReference!!, final: Boolean = false) {
            val occurrence = day + "T12:00:00"
            val funds = NotificationEvidence(key.repeat(64), "android:0", "example.pay", NotificationSource.ALIPAY,
                NotificationMoneyAction.PAYMENT, Direction.EXPENSE, amount, 1796803200000, occurrence,
                orderPlatform=target.platform, orderAccountScope=target.accountScope, orderReference=ref)
            val candidate = execute(Command.Notification(state.datasetId, NotificationAction.Ingest(funds)))
            val booking = NotificationAction.Book(candidate, amount, occurrence, ledger, state.categories.first().id, Direction.EXPENSE)
            execute(Command.WithDeferredSettlement(state.datasetId, target.id, Command.Notification(state.datasetId, booking), final))
        }
        settle(500, "2026-12-01", "1")
        assertFailsWith<DomainException> { settle(100, "2026-12-03", "2", ref="9".repeat(64)) }
        assertEquals(1, state.entries.size)
        assertEquals(1, state.notificationCandidates.count { it.status == NotificationCandidateStatus.PENDING })
        settle(1500, "2026-12-05", "3", final=true)
        assertEquals(2, state.entries.size)
        assertEquals(2, state.deferredLinks.size)
        assertEquals(2000L, state.deferredBalance(target.id).chargedMinor)
        assertEquals(0L, state.deferredBalance(target.id).remainingMinor)
    }
}
