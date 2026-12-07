package com.dawnyew.presentation

import com.dawnyew.core.*
import kotlin.test.*

class FinanceEditorTest {
    private val entry = Entry("e", "l", EntryKind.EXPENSE, 1234, "c", "2026-10-24T10:00:00", "old", revision = 4, createdAt = "now", updatedAt = "now", creationOperationId = "op")
    private val data = LedgerState("dataset", ledgers = listOf(Ledger("l", "日常")), categories = listOf(Category("c", "l", Direction.EXPENSE, "餐饮")), entries = listOf(entry),
        accounts = listOf(Account("a", "l", "现金", openingAt = "2026-01-01T00:00:00")),
        entryDetails = listOf(EntryDetails("e", "a", recorded = false, excludedFromBudget = true, reconciled = true, projectId = "project", merchantId = "shop")),
        entryTags = listOf(EntryTag("e", "tag")))

    @Test fun reopeningAnEntryPreservesAllFinancialSelectionsAndSavesAtomically() {
        val draft = EditorDraft.create(data, "edit", "2026-10-24T12:00:00", "l", editId = "e")
        assertEquals("a", draft.accountId)
        assertFalse(draft.recorded)
        assertTrue(draft.excludedFromBudget)
        assertEquals(setOf("tag"), draft.tagIds)
        val command = draft.copy(note = "changed").command() as Command.SaveEntry
        assertEquals(4, command.expectedRevision)
        assertEquals(data.entryDetails.single(), command.details)
        assertEquals(listOf("tag"), command.tagIds)
    }

    @Test fun refundCopiesAccountButBudgetExclusionRemainsParentOwned() {
        val draft = EditorDraft.create(data, "refund", "2026-10-24T12:00:00", "l", refundParentId = "e").copy(amount = "2")
        assertEquals("a", draft.accountId)
        assertFalse(draft.excludedFromBudget)
        val command = draft.command() as Command.AddRefund
        assertEquals("a", command.details?.accountId)
        assertFalse(command.details!!.excludedFromBudget)
    }

    @Test fun historicalRefundUsesAnOpenAccountAndOnlyInheritsActiveDimensions() {
        val capture = CaptureDraftUi("1.00", "2026-10-22T12:00:00", isRefund = true)
        val existingAccount = data.accounts.single()
        val state = data.copy(
            accounts = listOf(existingAccount.copy(archived = true), existingAccount.copy(id = "new", openingAt = "2026-10-23T00:00:00")),
            preferences = listOf(UserPreference("defaultAccountId", "new")),
            dimensions = listOf(Dimension("shop","l",DimensionKind.MERCHANT,"旧店",archived=true),
                Dimension("tag","l",DimensionKind.TAG,"促销",archived=true),
                Dimension("project","l",DimensionKind.PROJECT,"出差")),
        )
        val draft = EditorDraft.create(state, "refund", "2026-10-24T12:00:00","l",refundParentId="e", capture=capture)
        assertNull(draft.accountId)
        assertNull(draft.merchantId)
        assertTrue(draft.tagIds.isEmpty())
        assertEquals("project",draft.projectId)
        assertEquals("a",state.entryDetails.single().accountId)
    }

    @Test fun defaultAccountMustBeWritableInTheSelectedLedger() {
        val preferred = data.copy(preferences = listOf(UserPreference("defaultAccountId", "a")))
        assertEquals("a", EditorDraft.create(preferred, "new", "2026-10-24T12:00:00", "l").accountId)
        assertNull(EditorDraft.create(preferred, "new", "2026-10-24T12:00:00", "other").accountId)
        assertNull(EditorDraft.create(preferred.copy(accounts = preferred.accounts.map { it.copy(archived = true) }), "new", "2026-10-24T12:00:00", "l").accountId)
    }

    @Test fun addingDetailsDoesNotBypassOcrConfirmation() {
        val draft = EditorDraft.create(data, "ocr", "2026-10-24T12:00:00", "l", capture = CaptureDraftUi(amount = "12.34", occurrence = "2026-10-22T10:42:27", direction = Direction.EXPENSE))
        assertFailsWith<DomainException> { draft.copy(accountId = "a", recorded = false).command() }
        val saved = draft.copy(accountId = "a", confirmed = true).command() as Command.SaveEntry
        assertEquals(OriginKind.OCR, saved.originKind)
        assertEquals("a", saved.details?.accountId)
    }
}
