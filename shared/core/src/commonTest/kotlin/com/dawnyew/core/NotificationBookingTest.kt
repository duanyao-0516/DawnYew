package com.dawnyew.core

import kotlin.test.*

class NotificationBookingTest {
    private var sequence = 0
    private val time = "2026-10-24T19:32:15"
    private val env = object : DomainEnvironment {
        override fun id() = "00000000-0000-4000-8000-${(++sequence).toString().padStart(12, '0')}"
        override fun localNow() = "2026-10-26T12:00:00"
        override fun utcNow() = "2026-10-26T04:00:00Z"
        override fun normalize(value: String) = normalizeTextNfc(value)
    }
    private val engine = DomainEngine(env)
    private var state = engine.initialState()
    private val evidence = NotificationEvidence("a".repeat(64), "android:0", "bank.test", NotificationSource.BANK,
        NotificationMoneyAction.RECEIPT, Direction.INCOME, 3500, 1792857600000, time, "便利店", "1234")
    private val ref = NotificationReference("银行", "逐笔流水", "b".repeat(64), "c".repeat(64), true)
    private fun run(command: Command, expected: Long? = null): List<String> {
        val mutation = engine.apply(state, command, env.id(), expected)
        state = mutation.state
        return mutation.resultIds
    }
    private fun review(action: NotificationAction) = run(Command.Notification(state.datasetId, action), state.contentVersion)
    private fun ingest(e: NotificationEvidence) = review(NotificationAction.Ingest(e))
    private fun book(id: String) = NotificationAction.Book(id, 3500, time, state.ledgers.first().id,
        state.categories.first { it.direction == Direction.INCOME }.id, Direction.INCOME)
    private fun capture(hash: String = "1".repeat(64)) = Command.RecordCapture(state.datasetId, 3500, Direction.INCOME, time, hash, "offline", time)

    @Test fun replayAndQualifiedCorroborationNeverMakeSecondBookingEvenAfterPurge() {
        val bank = evidence.copy(reference = ref)
        val id = ingest(bank).single()
        val version = state.contentVersion
        assertTrue(ingest(bank.copy(postedAtMillis = bank.postedAtMillis + 5555)).isEmpty())
        assertEquals(version, state.contentVersion)
        val other = bank.copy(sourcePackage = "pay.test", source = NotificationSource.ALIPAY, eventKeyHash = "d".repeat(64))
        assertTrue(ingest(other).isEmpty())
        assertEquals(2, state.notificationCandidates.single().evidence.size)
        val command = Command.Notification(state.datasetId, book(id))
        val op = env.id()
        val booked = engine.apply(state, command, op, state.contentVersion)
        val replay = engine.apply(booked.state, command, op, state.contentVersion)
        assertEquals(booked, replay)
        state = booked.state
        val entry = state.entries.single()
        assertEquals(OriginKind.NOTIFICATION, entry.originKind)
        run(Command.SoftDelete(entry.id)); run(Command.Purge(entry.id))
        assertTrue(ingest(bank).isEmpty())
        assertTrue(ingest(other.copy(eventKeyHash = "e".repeat(64))).isEmpty())
        assertEquals(NotificationCandidateStatus.BOOKED, state.notificationCandidates.single().status)
        assertTrue(state.entries.isEmpty())
    }

    @Test fun conflictAndMinuteOnlySourcesRemainIndependentUntilExplicitlyResolved() {
        val bank = evidence.copy(reference = ref, occurrence = time.take(16))
        val id = ingest(bank).single()
        val bad = ingest(bank.copy(amountMinor = 4300, eventKeyHash = "2".repeat(64))).single()
        assertEquals(listOf(bad), state.notificationMatches(id).candidates.map { it.id })
        assertFailsWith<DomainException> { review(NotificationAction.Merge(id, bad)) }
        val sms = ingest(bank.copy(eventKeyHash = "3".repeat(64), sourcePackage = "sms.system", source = NotificationSource.SMS)).single()
        assertFailsWith<DomainException> { review(book(id)) }
        review(NotificationAction.Separate(id, bad))
        review(NotificationAction.Merge(sms, id))
        assertTrue(state.notificationMatches(id).candidates.isEmpty())
        review(book(id))
        assertTrue(state.notificationMatches(bad).entries.isEmpty())
        assertEquals(1, state.entries.size)
    }

    @Test fun collidingMovementReferenceWithDifferentBusinessDatesStaysPending() {
        val first = evidence.copy(reference = ref)
        val second = first.copy(occurrence = "2026-10-25T19:32:15", eventKeyHash = "d".repeat(64))
        val a = ingest(first).single()
        val b = ingest(second).single()
        review(NotificationAction.Separate(a, b))
        assertEquals(1, ingest(first.copy(eventKeyHash = "f".repeat(64))).size)
        assertEquals(3, state.notificationCandidates.count { it.status == NotificationCandidateStatus.PENDING })
        assertTrue(state.entries.isEmpty())
    }

    @Test fun sharedNotificationKeyKeepsDistinctMessagesAndProfiles() {
        val e = evidence.copy(occurrence = "19:32", reference = ref.copy(perMovement = false))
        val first = ingest(e.copy(messageIdHash = "a".repeat(64))).single()
        val second = ingest(e.copy(messageIdHash = "b".repeat(64))).single()
        val work = ingest(e.copy(profile = "android:10", messageIdHash = "b".repeat(64))).single()
        assertEquals(listOf(second), state.notificationMatches(first).candidates.map { it.id })
        assertTrue(state.notificationMatches(work).candidates.isEmpty())
        review(NotificationAction.Ignore(first))
        assertTrue(ingest(e.copy(messageIdHash = "a".repeat(64))).isEmpty())
        assertEquals(1, state.notificationCandidates.count { it.status == NotificationCandidateStatus.IGNORED })
    }

    @Test fun screenshotAndNoticeBothOrdersIncludeIncomeAndRequireCurrentReview() {
        val id = ingest(evidence).single()
        val float = capture()
        val category = state.categories.first { it.direction == Direction.INCOME }
        val album = Command.SaveEntry(ledgerId = category.ledgerId, kind = EntryKind.INCOME, amountMinor = 3500,
            categoryId = category.id, occurrence = time, note = "", originKind = OriginKind.OCR, captureFingerprint = float.fingerprint, captureEngineVersion = "offline")
        assertFailsWith<DomainException> { run(float) }
        assertFailsWith<DomainException> { run(album) }
        assertFailsWith<DomainException> { run(album.copy(captureDatasetId = env.id(), duplicateReviewVersion = state.contentVersion)) }
        val outdated = state.contentVersion
        run(Command.SetPreference("theme", "dark"))
        assertFailsWith<DomainException> { run(album.copy(duplicateReviewVersion = outdated)) }
        val entry = run(album.copy(duplicateReviewVersion = state.contentVersion)).single()
        assertEquals(listOf(entry), run(float))
        assertEquals(listOf(entry), state.notificationMatches(id).entries.map { it.id })
        assertFailsWith<DomainException> { review(book(id)) }
        review(NotificationAction.Link(id, entry))
        assertEquals(entry, state.notificationCandidates.single().entryId)
        assertEquals(1, state.entries.size)

        state = engine.initialState()
        val first = run(capture()).single()
        val after = ingest(evidence).single()
        assertEquals(first, state.notificationMatches(after).entries.single().id)
        assertFailsWith<DomainException> { review(book(after)) }
        review(NotificationAction.Link(after, first))
        assertEquals(first, state.notificationCandidates.single().entryId)
    }

    @Test fun pendingNotificationCannotBeConsumedByAnUnrecordedOrTrashedEntry() {
        val id = ingest(evidence).single()
        val ledger = state.ledgers.first().id
        val category = state.categories.first { it.ledgerId == ledger && it.direction == Direction.INCOME }
        val entry = run(Command.SaveEntry(ledgerId = ledger, kind = EntryKind.INCOME, amountMinor = evidence.amountMinor,
            categoryId = category.id, occurrence = time, note = "", details = EntryDetails("", recorded = false))).single()
        assertFailsWith<DomainException> { review(NotificationAction.Link(id, entry)) }
        assertEquals(NotificationCandidateStatus.PENDING, state.notificationCandidates.single().status)
        run(Command.SaveEntry(id = entry, ledgerId = ledger, kind = EntryKind.INCOME, amountMinor = evidence.amountMinor,
            categoryId = category.id, occurrence = time, note = "", expectedRevision = state.entries.single().revision,
            details = EntryDetails(entry, recorded = true)))
        run(Command.SoftDelete(entry))
        assertFailsWith<DomainException> { review(NotificationAction.Link(id, entry)) }
        assertEquals(NotificationCandidateStatus.PENDING, state.notificationCandidates.single().status)
    }

    @Test fun aReusedKeyWithOnlyMinutePrecisionDoesNotEraseASecondPurchase() {
        val ambiguous = evidence.copy(occurrence = time.take(16))
        val first = ingest(ambiguous).single()
        assertTrue(ingest(ambiguous).isEmpty())
        val second = ingest(ambiguous.copy(postedAtMillis = ambiguous.postedAtMillis + 1000)).single()
        assertEquals(second, state.notificationMatches(first).candidates.single().id)
        assertTrue(state.entries.isEmpty())
    }

    @Test fun partialTimesRequireManualCompletionAndNeverSubstitutePostedTime() {
        val id = ingest(evidence.copy(occurrence = "19:32")).single()
        for (date in listOf("", "19:32", "2026-13-31")) assertFalse(state.hasPendingNotificationPayment(3500, date))
        assertTrue(state.hasPendingNotificationPayment(3500, "2026-10-24"))
        for (invalid in listOf("", "19:32", time.take(16))) assertFailsWith<DomainException> { review(book(id).copy(occurrence = invalid)) }
        assertFailsWith<DomainException> { run(Command.Notification(state.datasetId, book(id))) }
        assertFailsWith<DomainException> { run(Command.Notification(env.id(), book(id)), state.contentVersion) }
        assertFailsWith<DomainException> { ingest(evidence.copy(currency = "USD")) }
        assertFailsWith<DomainException> { ingest(evidence.copy(merchant = "账号12345678901")) }
        assertEquals(time, run(bookCommand(id), state.contentVersion).let { state.entries.single().occurrence })
    }

    private fun bookCommand(id: String) = Command.Notification(state.datasetId, book(id))

    @Test fun refundAndRepaymentRequireOriginalExpenseAndRealAccounts() {
        val ledger = state.ledgers.single().id
        val category = state.categories.first { it.direction == Direction.EXPENSE }
        val parent = run(Command.SaveEntry(ledgerId = ledger, kind = EntryKind.EXPENSE, amountMinor = 10000, categoryId = category.id,
            occurrence = "2026-10-20T11:00:00", note = "")).single()
        val refund = ingest(evidence.copy(action = NotificationMoneyAction.REFUND)).single()
        assertFailsWith<DomainException> { review(book(refund)) }
        review(book(refund).copy(expenseId = parent))
        assertEquals(parent, state.entries.single { it.kind == EntryKind.REFUND }.parentExpenseId)
        val repay = ingest(evidence.copy(action = NotificationMoneyAction.REPAYMENT, direction = null)).single()
        review(NotificationAction.Separate(repay, refund))
        assertFailsWith<DomainException> { review(book(repay).copy(confirmedSeparate = true)) }
        val bank = Account(env.id(), ledger, "储蓄卡", AccountType.BANK, openingAt = "2026-01-01T00:00:00")
        val credit = bank.copy(id = env.id(), name = "信用卡", type = AccountType.CREDIT)
        run(Command.Finance(FinanceAction.SaveAccount(bank))); run(Command.Finance(FinanceAction.SaveAccount(credit)))
        assertFailsWith<DomainException> { review(book(repay).copy(confirmedSeparate = true, fromAccountId = credit.id, toAccountId = bank.id)) }
        review(book(repay).copy(confirmedSeparate = true, fromAccountId = bank.id, toAccountId = credit.id))
        assertEquals(1, state.transfers.size)
        assertEquals(2, state.entries.size)
    }
}
