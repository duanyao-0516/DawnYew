package com.dawnyew.presentation

import com.dawnyew.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Screenshots remain in memory until the user confirms the expected order. */
class DeferredController internal constructor(private val app: AppController) {
    private val mutableCapture = MutableStateFlow<DeferredCaptureDraft?>(null)
    val capture = mutableCapture.asStateFlow()

    internal fun open(draft: DeferredCaptureDraft) {
        val data = app.ui.value.dataset ?: return
        val existing = data.deferredOrders.singleOrNull { it.fingerprint == draft.fingerprint }
        mutableCapture.value = draft.takeIf { existing == null }
        app.finance.open("待扣款", existing?.id)
    }

    fun clearCapture(draft: DeferredCaptureDraft? = null) {
        if (draft == null) mutableCapture.value = null else mutableCapture.compareAndSet(draft, null)
    }

    fun apply(datasetId: String, version: Long, action: DeferredAction, onSuccess: (List<String>) -> Unit = {}) =
        app.performVersioned(Command.Deferred(datasetId, action), datasetId, version, onSuccess)
}

internal fun EditorDraft.withoutDeferredChoice() = copy(deferredOrderId = null, deferredFinish = false,
    deferredOrderReviewed = false, deferredDatasetId = null, deferredReviewVersion = null)

fun EditorDraft.deferredMatches(data: LedgerState): List<DeferredOrder> {
    if (kind != EntryKind.EXPENSE || editId != null || !recorded) return emptyList()
    val ledger = ledgerId ?: return emptyList()
    val amountMinor = runCatching { AmountCalculator.evaluate(amount) }.getOrNull() ?: return emptyList()
    if (!isValidOccurrence("${date}T00:00:00")) return emptyList()
    val merchant = data.dimensions.firstOrNull { it.id == merchantId && it.kind == DimensionKind.MERCHANT }?.name
    return data.deferredMatches(ledger, amountMinor, date, merchant ?: capture?.merchant)
}

fun LedgerState.deferredNotificationMatches(candidate: NotificationCandidate, ledgerId: String?, amountMinor: Long?,
                                            occurrence: String?): List<DeferredOrder> {
    if (ledgerId == null || amountMinor == null || candidate.status != NotificationCandidateStatus.PENDING ||
        candidate.evidence.any { it.action != NotificationMoneyAction.PAYMENT || it.direction != Direction.EXPENSE }) return emptyList()
    val date = occurrence?.take(10) ?: return emptyList()
    if (!isValidOccurrence("${date}T00:00:00")) return emptyList()
    // Merged bank and wallet receipts can carry different merchants. A platform order reference
    // belongs to its own evidence and must never be combined with an account from another row.
    return candidate.evidence.flatMap { e ->
        deferredMatches(ledgerId, amountMinor, date, e.merchant, e.orderPlatform, e.orderAccountScope, e.orderReference)
    }.distinctBy { it.id }.sortedByDescending { order ->
        candidate.evidence.any { e -> order.orderReference != null && order.orderReference == e.orderReference &&
            order.accountScope != null && order.accountScope == e.orderAccountScope &&
            order.platform != null && order.platform == e.orderPlatform }
    }
}
