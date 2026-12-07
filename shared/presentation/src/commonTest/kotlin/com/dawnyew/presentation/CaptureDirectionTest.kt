package com.dawnyew.presentation

import com.dawnyew.core.*
import kotlin.test.*

class CaptureDirectionTest {
    private val now = "2026-10-25T12:00:00"
    private val data = LedgerState(
        "dataset",
        ledgers = listOf(Ledger("l", "日常"), Ledger("other", "其他")),
        categories = listOf(
            Category("income-z", "l", Direction.INCOME, "奖金", sortOrder = 2),
            Category("income-later", "l", Direction.INCOME, "其他收入", sortOrder = 3),
            Category("income-disabled", "l", Direction.INCOME, "停用收入", enabled = false, sortOrder = -2),
            Category("income-other", "other", Direction.INCOME, "另一账本收入", sortOrder = -3),
            Category("expense-z", "l", Direction.EXPENSE, "购物", sortOrder = 0),
            Category("expense-disabled", "l", Direction.EXPENSE, "停用支出", enabled = false, sortOrder = -2),
            Category("expense-other", "other", Direction.EXPENSE, "另一账本支出", sortOrder = -3),
            Category("income-a", "l", Direction.INCOME, "工资", sortOrder = 2),
            Category("expense-a", "l", Direction.EXPENSE, "餐饮", sortOrder = 0),
        ),
    )

    @Test fun incomeCaptureWithoutEvidenceUsesOtherIncomeEvenWhenSalarySortsFirst() {
        for (categories in listOf(data.categories, data.categories.reversed())) {
            val draft = EditorDraft.create(data.copy(categories = categories), "ocr", now, "l",
                capture = CaptureDraftUi(amount = "12.34", direction = Direction.INCOME))
            assertEquals(EntryKind.INCOME, draft.kind)
            assertEquals("income-later", draft.categoryId)
            assertEquals("l", draft.ledgerId)
        }
    }

    @Test fun receiptSelectsMatchingEnabledCategoryInItsLedgerAndHonoursManualOverride() {
        val categories = data.categories + listOf(
            Category("other-expense", "l", Direction.EXPENSE, "其他支出", sortOrder = -5),
            Category("inactive-yield", "l", Direction.INCOME, "理财收益", enabled = false),
            Category("different-yield", "other", Direction.INCOME, "理财收益"),
            Category("wrong-direction", "l", Direction.EXPENSE, "理财收益"),
            Category("yield", "l", Direction.INCOME, "投资收益"),
        )
        val incomeHint = CaptureCategoryHint.INVESTMENT_INCOME
        val unknown = CaptureDraftUi(amount = "1.23", categoryHint = incomeHint)
        assertNull(EditorDraft.create(data.copy(categories = categories), "ocr", now, "l", capture = unknown).categoryId)
        val draft = EditorDraft.create(data.copy(categories = categories), "ocr", now, "l",
            capture = unknown.copy(direction = Direction.INCOME, occurrence = now))
        assertEquals("yield", draft.categoryId)
        val manual = draft.copy(categoryId = "income-a", confirmed = true)
        assertEquals("income-a", assertIs<Command.SaveEntry>(manual.command()).categoryId)
        assertEquals("income-a", selectCaptureCategory(categories, "l", Direction.INCOME, incomeHint, "income-a")?.id)
        assertEquals("income-later", selectCaptureCategory(categories.filterNot { it.id == "yield" },
            "l", Direction.INCOME, incomeHint)?.id)
        assertEquals("other-expense", selectCaptureCategory(categories, "l", Direction.EXPENSE, incomeHint)?.id)
        assertEquals("expense-a", selectCaptureCategory(categories, "l", Direction.EXPENSE, CaptureCategoryHint.DINING)?.id)
        assertNull(selectCaptureCategory(categories, "missing", Direction.EXPENSE, CaptureCategoryHint.DINING))
    }

    @Test fun expenseCaptureSelectsAnEnabledExpenseCategory() {
        for (categories in listOf(data.categories, data.categories.reversed())) {
            val draft = EditorDraft.create(data.copy(categories = categories), "ocr", now, "l",
                capture = CaptureDraftUi(amount = "12.34", direction = Direction.EXPENSE))
            assertEquals(EntryKind.EXPENSE, draft.kind)
            assertEquals("expense-a", draft.categoryId)
        }
    }

    @Test fun missingDirectionOffersNeitherATypeNorACategoryAndCannotBeConfirmedIntoAnExpense() {
        val draft = EditorDraft.create(data, "ocr", now, "l", capture = CaptureDraftUi(amount = "12.34"))
        assertNull(draft.kind)
        assertNull(draft.categoryId)
        assertFailsWith<DomainException> { draft.copy(confirmed = true, categoryId = "expense-a").command() }
    }

    @Test fun incomeWithoutAnAvailableIncomeCategoryDoesNotFallBackToExpense() {
        val withoutIncome = data.copy(categories = data.categories.filterNot {
            it.ledgerId == "l" && it.direction == Direction.INCOME && it.enabled
        })
        val draft = EditorDraft.create(withoutIncome, "ocr", now, "l",
            capture = CaptureDraftUi(amount = "12.34", direction = Direction.INCOME))
        assertEquals(EntryKind.INCOME, draft.kind)
        assertNull(draft.categoryId)
        assertFailsWith<DomainException> { draft.copy(confirmed = true).command() }
    }

    @Test fun captureRequiresConfirmationAndSavesItsDirectionWithPositiveAmount() {
        for (direction in listOf(Direction.INCOME, Direction.EXPENSE)) {
            val draft = EditorDraft.create(data, "ocr", now, "l", capture = CaptureDraftUi(
                amount = "35.50", occurrence = now, direction = direction, fingerprint = "image-hash", engineVersion = "offline-v1",
            ))
            assertFalse(draft.confirmed)
            assertFailsWith<DomainException> { draft.command() }

            val command = assertIs<Command.SaveEntry>(draft.copy(confirmed = true).command())
            val income = direction == Direction.INCOME
            assertEquals(if (income) EntryKind.INCOME else EntryKind.EXPENSE, command.kind)
            assertEquals(if (income) "income-later" else "expense-a", command.categoryId)
            assertEquals(3550L, command.amountMinor)
            assertEquals(OriginKind.OCR, command.originKind)
            assertEquals("image-hash", command.captureFingerprint)
            assertEquals("offline-v1", command.captureEngineVersion)
        }
    }

    @Test fun editingAndLinkedRefundKeepTheirExistingKindAndCategoryOverCaptureDirection() {
        val expense = entry("expense", EntryKind.EXPENSE, "expense-z")
        val income = entry("income", EntryKind.INCOME, "income-z")
        val refund = entry("refund", EntryKind.REFUND, "expense-z").copy(parentExpenseId = expense.id)
        val withEntries = data.copy(entries = listOf(expense, income, refund))
        for (existing in withEntries.entries) {
            val captureDirection = if (existing.kind == EntryKind.INCOME) Direction.EXPENSE else Direction.INCOME
            val draft = EditorDraft.create(withEntries, "edit", now, "other", editId = existing.id,
                capture = CaptureDraftUi(amount = "35.50", direction = captureDirection))
            assertEquals(existing.kind, draft.kind)
            assertEquals(existing.categoryId, draft.categoryId)
            assertEquals(existing.ledgerId, draft.ledgerId)
            val command = assertIs<Command.SaveEntry>(draft.copy(confirmed = true).command())
            assertEquals(existing.kind, command.kind)
            assertEquals(existing.amountMinor, command.amountMinor)
        }

        val linkedRefund = EditorDraft.create(withEntries, "new-refund", now, "other", refundParentId = expense.id,
            capture = CaptureDraftUi(amount = "1.98", occurrence = now, direction = Direction.INCOME))
        assertEquals(EntryKind.REFUND, linkedRefund.kind)
        assertEquals(expense.categoryId, linkedRefund.categoryId)
        assertEquals(expense.ledgerId, linkedRefund.ledgerId)
        assertFailsWith<DomainException> { linkedRefund.command() }
        val command = assertIs<Command.AddRefund>(linkedRefund.copy(confirmed = true).command())
        assertEquals(expense.id, command.expenseId)
        assertEquals(198L, command.amountMinor)
    }

    @Test fun refundCaptureMayBeIncomeOrLinkedToAnExpenseAndBothRequireConfirmation() {
        val expense = entry("expense", EntryKind.EXPENSE, "expense-z")
        val state = data.copy(entries = listOf(expense))
        val capture = CaptureDraftUi(amount = "0.10", occurrence = now, direction = Direction.INCOME, isRefund = true,
            fingerprint = "b".repeat(64), engineVersion = "offline-test")
        val income = EditorDraft.create(state, "income", now, "l", capture = capture)
        assertEquals(EntryKind.INCOME, income.kind)
        assertFailsWith<DomainException> { income.command() }
        assertFailsWith<DomainException> { income.copy(confirmed = true, kind = EntryKind.EXPENSE).command() }
        val separate = assertIs<Command.SaveEntry>(income.copy(confirmed = true).command())
        assertEquals(EntryKind.INCOME, separate.kind)
        assertEquals(OriginKind.OCR, separate.originKind)
        assertEquals(capture.fingerprint, separate.captureFingerprint)
        val draft = EditorDraft.create(state, "refund", now, "l", refundParentId = expense.id, capture = capture)
        assertFailsWith<DomainException> { draft.command() }
        val command = assertIs<Command.AddRefund>(draft.copy(confirmed = true).command())
        assertEquals(expense.id, command.expenseId)
        assertEquals(10L, command.amountMinor)
        assertEquals(state.datasetId, command.capture?.datasetId)
        assertEquals(capture.fingerprint, command.capture?.fingerprint)
    }

    @Test fun incompleteCapturePreservesRecognizedPartsAndRequiresEnteringTheRestBeforeSaving() {
        for (occurrence in listOf("", "2026-10-23", "2026-10-23T19:32")) {
            val draft = EditorDraft.create(data, "capture", now, "l", capture =
                CaptureDraftUi(amount = "1.98", occurrence = occurrence, direction = Direction.EXPENSE))
            assertEquals(occurrence.substringBefore('T'), draft.date)
            assertEquals(occurrence.substringAfter('T', ""), draft.time)
            assertFalse(draft.hasValidOccurrence)
            assertFailsWith<DomainException> { draft.copy(confirmed = true).command() }
            val completed = draft.copy(date = "2026-10-23", time = "19:32:15", confirmed = true)
            assertEquals("2026-10-23T19:32:15", assertIs<Command.SaveEntry>(completed.command()).occurrence)
        }
        val manual = EditorDraft.create(data, "manual", now, "l").copy(amount = "1.98")
        assertEquals(now, assertIs<Command.SaveEntry>(manual.command()).occurrence)
        assertEquals("2026-10-25T18:10:00", assertIs<Command.SaveEntry>(manual.copy(time = "18:10").command()).occurrence)
    }

    private fun entry(id: String, kind: EntryKind, categoryId: String) = Entry(
        id, "l", kind, 1234, categoryId, now,
        createdAt = now, updatedAt = now, creationOperationId = "create-$id",
    )
}
