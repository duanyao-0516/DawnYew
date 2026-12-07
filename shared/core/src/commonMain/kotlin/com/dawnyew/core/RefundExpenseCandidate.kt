package com.dawnyew.core

data class RefundExpenseCandidate(
    val expense: Entry,
    val ledgerName: String,
    val remainingMinor: Long,
    val merchantName: String? = null,
)

/** A snapshot of possible original payments. Saving rechecks the live parent and its balance. */
fun LedgerState.refundExpenseCandidates(
    amountMinor: Long?, occurrence: String?, merchant: String? = null, ledgerId: String? = null,
): List<RefundExpenseCandidate> {
    val writableLedgers = ledgers.filterNot { it.archived }.associateBy { it.id }
    val refunded = entries.filter { it.active && it.kind == EntryKind.REFUND }
        .groupingBy { it.parentExpenseId }.fold(0L) { total, refund -> Money.add(total, refund.amountMinor) }
    val merchants = dimensions.filter { it.kind == DimensionKind.MERCHANT }.associate { it.id to it.name }
    val details = entryDetails.associateBy { it.entryId }
    return entries.mapNotNull { expense ->
        if (!expense.active || expense.kind != EntryKind.EXPENSE) return@mapNotNull null
        val ledger = writableLedgers[expense.ledgerId] ?: return@mapNotNull null
        val remaining = expense.amountMinor - (refunded[expense.id] ?: 0L)
        if (remaining <= 0L) return@mapNotNull null
        RefundExpenseCandidate(expense, ledger.name, remaining, merchants[details[expense.id]?.merchantId])
    }.forRefund(amountMinor, occurrence, merchant, ledgerId)
}

fun List<RefundExpenseCandidate>.forRefund(
    amountMinor: Long?, occurrence: String?, merchant: String? = null, ledgerId: String? = null,
): List<RefundExpenseCandidate> {
    val deadline = occurrence?.takeIf(::isValidOccurrence)
    val shop = merchant?.trim()?.takeIf { it.isNotEmpty() }
    return filter {
        (amountMinor == null || it.remainingMinor >= amountMinor) &&
            (deadline == null || it.expense.occurrence <= deadline) &&
            (ledgerId == null || it.expense.ledgerId == ledgerId)
    }.sortedWith(compareByDescending<RefundExpenseCandidate> {
        shop != null && (shop.equals(it.merchantName, ignoreCase = true) || it.expense.note.contains(shop, ignoreCase = true))
    }.thenByDescending { it.remainingMinor == amountMinor }.thenByDescending { it.expense.occurrence }.thenBy { it.expense.id })
}
