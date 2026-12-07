package com.dawnyew.app.capture

import com.dawnyew.core.CaptureTimeCandidate
import com.dawnyew.core.deferredMatches
import com.dawnyew.core.Direction
import com.dawnyew.core.EntryKind
import com.dawnyew.core.Money
import com.dawnyew.core.captureFallbackCategoryName
import com.dawnyew.core.hasCaptureAmountMatch
import com.dawnyew.core.isValidOccurrence
import com.dawnyew.core.selectCaptureCategory
import com.dawnyew.core.Category
import com.dawnyew.core.LedgerState
import com.dawnyew.core.Ledger
import com.dawnyew.core.RefundExpenseCandidate
import com.dawnyew.core.refundExpenseCandidates
import com.dawnyew.presentation.CaptureDraftUi

internal enum class FloatingCaptureSubmission { PANEL, NOTIFICATION, AUTOMATIC }

internal sealed interface FloatingCaptureDuplicate {
    data object ExactImage : FloatingCaptureDuplicate
    data class SameDayAmount(val day: String, val amountMinor: Long, val contentVersion: Long) : FloatingCaptureDuplicate
}

internal fun LedgerState.floatingDuplicate(fingerprint: String?, amountMinor: Long?, occurrence: String,
                                          excludingExpenseId: String? = null): FloatingCaptureDuplicate? {
    if (fingerprint != null && entries.any { it.captureFingerprint == fingerprint }) return FloatingCaptureDuplicate.ExactImage
    val day = occurrence.substringBefore('T')
    return if (amountMinor != null && hasCaptureAmountMatch(amountMinor, day, excludingExpenseId))
        FloatingCaptureDuplicate.SameDayAmount(day, amountMinor, contentVersion)
    else null
}

private fun LedgerState.soleMatchingExpense(draft: CaptureDraftUi, duplicate: FloatingCaptureDuplicate?): String? {
    if (!draft.isRefund || duplicate !is FloatingCaptureDuplicate.SameDayAmount) return null
    val expense = entries.singleOrNull { it.kind == EntryKind.EXPENSE && it.amountMinor == duplicate.amountMinor &&
        it.localDate == duplicate.day } ?: return null
    return expense.id.takeUnless { hasCaptureAmountMatch(duplicate.amountMinor, duplicate.day, it) }
}

internal class FloatingCaptureRecheck(val review: FloatingCaptureReview) : Exception()

private fun LedgerState.writableLedgers() =
    ledgers.filterNot { it.archived }.sortedWith(compareBy<Ledger> { it.sortOrder }.thenBy { it.id })

private fun LedgerState.preferredLedgerId() = preferences.firstOrNull { it.key == "lastLedgerId" }?.value

internal fun LedgerState.floatingReview(
    draft: CaptureDraftUi, requestId: String, capturedAt: String, expiresAt: Long,
): FloatingCaptureReview {
    val ledgers = writableLedgers()
    val preferred = preferredLedgerId()
    val ledger = ledgers.firstOrNull { it.id == preferred } ?: ledgers.firstOrNull() ?: error("没有可用账本")
    val category = selectCaptureCategory(categories, ledger.id, draft.direction, draft.categoryHint)
    val amount = runCatching { Money.parse(draft.amount) }.getOrNull()
    val duplicate = floatingDuplicate(draft.fingerprint, amount, draft.occurrence)
    val quickConfirm = !draft.isRefund && duplicate == null && amount != null && draft.direction != null && category != null &&
        isValidOccurrence(draft.occurrence) && draft.occurrence <= capturedAt &&
        !draft.needsTimeChoice && draft.timeCandidates.size <= 1 && draft.warnings.isEmpty()
    val other = if (draft.direction == Direction.INCOME) "其他收入" else "其他支出"
    val trustedDefaults = (ledgers.size == 1 || ledger.id == preferred) && category?.name == other
    return FloatingCaptureReview(
        requestId, capturedAt, datasetId, draft.copy(duplicateWarning = duplicate != null),
        ledgers, categories, ledger.id, category?.id, contentVersion, expiresAt,
        quickConfirmAllowed = quickConfirm, autoBookAllowed = draft.autoBookEligible && quickConfirm && trustedDefaults,
        defaultLedgerId = ledger.id, defaultCategoryId = category?.id, duplicate = duplicate,
        selectedTimeCandidate = draft.preferredTime,
        refundExpenses = if (draft.isRefund) refundExpenseCandidates(null, null, draft.merchant) else emptyList(),
        duplicateExpenseId = soleMatchingExpense(draft, duplicate),
    )
}

/** Process-only, bounded to one explicit screenshot request and its original dataset. */
internal data class FloatingCaptureReview(
    val requestId: String,
    val capturedAt: String,
    val datasetId: String,
    val draft: CaptureDraftUi,
    val ledgers: List<Ledger>,
    val categories: List<Category>,
    val ledgerId: String,
    val categoryId: String?,
    val contentVersion: Long,
    val expiresAt: Long,
    val quickConfirmAllowed: Boolean,
    val autoBookAllowed: Boolean,
    val defaultLedgerId: String? = null,
    val defaultCategoryId: String? = null,
    val duplicate: FloatingCaptureDuplicate? = null,
    val acknowledgedDuplicate: FloatingCaptureDuplicate.SameDayAmount? = null,
    val timeConfirmed: Boolean = false,
    val selectedTimeCandidate: CaptureTimeCandidate? = null,
    val refundExpenses: List<RefundExpenseCandidate> = emptyList(),
    val refundParentId: String? = null,
    val duplicateExpenseId: String? = null,
) {
    val requiresTimeChoice: Boolean get() = draft.needsTimeChoice || draft.timeCandidates.size > 1 && draft.preferredTime == null

    fun acceptsTimeChoice(submission: FloatingCaptureSubmission): Boolean =
        !requiresTimeChoice || (submission == FloatingCaptureSubmission.PANEL && timeConfirmed)

    fun fallbackCategoryName(ledgerId: String, direction: Direction): String =
        captureFallbackCategoryName(categories, ledgerId, direction)

    /** A changed or newly available destination must be shown before writing, including virtual fallback names. */
    fun hasCurrentFiling(state: LedgerState): Boolean {
        if (refundParentId != null) {
            val amount = runCatching { Money.parse(draft.amount) }.getOrNull() ?: return false
            val previous = refundExpenses.find { it.expense.id == refundParentId } ?: return false
            val latest = state.refundExpenseCandidates(amount, draft.occurrence, draft.merchant)
                .find { it.expense.id == refundParentId } ?: return false
            return previous == latest && categories.find { it.id == previous.expense.categoryId }?.name ==
                state.categories.find { it.id == latest.expense.categoryId }?.name
        }
        val direction = draft.direction ?: return false
        val ledger = state.ledgers.firstOrNull { it.id == ledgerId && !it.archived } ?: return false
        if (ledger.name != ledgers.firstOrNull { it.id == ledgerId }?.name) return false
        val current = selectCaptureCategory(state.categories, ledgerId, direction, draft.categoryHint, categoryId)
        if (current != null) return current.id == categoryId && current.name == categories.firstOrNull { it.id == categoryId }?.name
        return categoryId == null && fallbackCategoryName(ledgerId, direction) ==
            captureFallbackCategoryName(state.categories, ledgerId, direction)
    }

    val autoBookVersion: Long? get() = contentVersion.takeIf { autoBookAllowed }

    /** Notification and automatic saves rely on the earlier duplicate check and category defaults. */
    fun expectedVersion(submission: FloatingCaptureSubmission, checkedVersion: Long = contentVersion): Long = when (submission) {
        FloatingCaptureSubmission.PANEL -> checkedVersion
        FloatingCaptureSubmission.NOTIFICATION -> contentVersion
        FloatingCaptureSubmission.AUTOMATIC -> checkNotNull(autoBookVersion) { "本次识别需要手动核对" }
    }

    fun permitsDuplicate(submission: FloatingCaptureSubmission, actual: FloatingCaptureDuplicate?): Boolean =
        actual !is FloatingCaptureDuplicate.SameDayAmount ||
            (submission == FloatingCaptureSubmission.PANEL && acknowledgedDuplicate == actual && duplicate == actual)

    fun forRecheck(state: LedgerState, match: FloatingCaptureDuplicate?): FloatingCaptureReview {
        val available = state.writableLedgers()
        val preferred = state.preferredLedgerId()
        val ledger = available.firstOrNull { it.id == ledgerId }
            ?: available.firstOrNull { it.id == preferred }
            ?: available.firstOrNull()
        val category = selectCaptureCategory(state.categories, ledger?.id, draft.direction, draft.categoryHint, categoryId)
        return copy(
            contentVersion = state.contentVersion, duplicate = match, acknowledgedDuplicate = null,
            ledgers = available, categories = state.categories, ledgerId = ledger?.id ?: ledgerId, categoryId = category?.id,
            refundExpenses = if (draft.isRefund) state.refundExpenseCandidates(null, null, draft.merchant) else emptyList(),
            duplicateExpenseId = state.soleMatchingExpense(draft, match),
            quickConfirmAllowed = false, autoBookAllowed = false,
            draft = draft.copy(duplicateWarning = match != null, warnings = (draft.warnings +
                "请重新核对当前填写的账单后保存。").distinct()),
        )
    }
}

internal fun FloatingCaptureReview.needsDeferredSelection(data: LedgerState): Boolean {
    if (draft.direction != Direction.EXPENSE || data.deferredOrders.isEmpty()) return false
    val amount = runCatching { Money.parse(draft.amount) }.getOrNull() ?: return false
    return data.deferredMatches(ledgerId, amount, draft.occurrence.substringBefore('T'),
        draft.merchant).isNotEmpty()
}
