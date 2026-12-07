package com.dawnyew.presentation

import com.dawnyew.core.*

/** User input carries only the changed field. Asynchronous OCR state is controller-owned. */
sealed interface EditorChange {
    data class Amount(val value: String) : EditorChange
    data class Note(val value: String) : EditorChange
    data class Date(val value: String) : EditorChange
    data class Time(val value: String) : EditorChange
    data class CaptureTime(val value: CaptureTimeCandidate) : EditorChange
    data class Kind(val value: EntryKind) : EditorChange
    data class Ledger(val value: String?) : EditorChange
    data class Category(val value: String) : EditorChange
    data class Confirmed(val value: Boolean) : EditorChange
    data class DuplicateAcknowledged(val value: Boolean) : EditorChange
    data class Account(val value: String?) : EditorChange
    data class Recorded(val value: Boolean) : EditorChange
    data class ExcludedFromBudget(val value: Boolean) : EditorChange
    data class Reconciled(val value: Boolean) : EditorChange
    data class Project(val value: String?) : EditorChange
    data class Merchant(val value: String?) : EditorChange
    data class Tags(val value: Set<String>) : EditorChange
    data class DeferredOrder(val orderId: String?, val finish: Boolean = false) : EditorChange
}

/** Process-memory only. Never serialize this object into saved-state bundles or files. */
data class EditorDraft(
    val operationId: String,
    val ledgerId: String?,
    val kind: EntryKind?,
    val amount: String,
    val categoryId: String?,
    val date: String,
    val time: String,
    val note: String,
    val editId: String? = null,
    val expectedRevision: Long? = null,
    val refundParentId: String? = null,
    val capture: CaptureDraftUi? = null,
    val confirmed: Boolean = false,
    val dirty: Boolean = false,
    val duplicateCheckPending: Boolean = false,
    val duplicateCheckError: String? = null,
    val duplicateAcknowledged: Boolean = false,
    val duplicateMessages: List<String> = emptyList(),
    val accountId: String? = null,
    val recorded: Boolean = true,
    val excludedFromBudget: Boolean = false,
    val reconciled: Boolean = false,
    val projectId: String? = null,
    val merchantId: String? = null,
    val tagIds: Set<String> = emptySet(),
    val duplicateReviewVersion: Long? = null,
    val captureDatasetId: String? = null,
    val captureTimeReference: String? = null,
    val selectedCaptureTime: CaptureTimeCandidate? = null,
    val deferredOrderId: String? = null,
    val deferredFinish: Boolean = false,
    val deferredOrderReviewed: Boolean = false,
    val deferredDatasetId: String? = null,
    val deferredReviewVersion: Long? = null,
) {
    val needsDiscardConfirmation get() = dirty || capture != null
    val occurrence: String get() = date + "T" + if (capture == null && time.length == 5) "$time:00" else time
    val hasValidOccurrence: Boolean get() = isValidOccurrence(occurrence)
    val captureTimeChoices: List<CaptureTimeCandidate> get() = captureTimeReference?.let { reference ->
        capture?.timeCandidates?.withCurrentTimeChoice(reference)
    }.orEmpty()
    val futureCaptureTime: Boolean get() {
        val reference = captureTimeReference ?: return false
        val checkedAt = selectedCaptureTime?.takeIf { it.source == CaptureTimeSource.CURRENT }?.value ?: reference
        return hasValidOccurrence && occurrence > checkedAt
    }
    private val needsTimeSelection: Boolean get() = capture?.needsTimeChoice == true && selectedCaptureTime == null &&
        occurrence == capture.occurrence
    val canConfirmOccurrence: Boolean get() = hasValidOccurrence && !futureCaptureTime && !needsTimeSelection
    fun timeCompletion(item: CaptureTimeCandidate) = captureTimeReference?.let(item::complete)
    val selectedTimeCompletion get() = selectedCaptureTime?.let(::timeCompletion)
    val generatedTimeRanges get() = selectedTimeCompletion?.generatedRangesFor(occurrence).orEmpty()
    val visibleCaptureWarnings: List<String> get() {
        val source = capture ?: return emptyList()
        val reviewedTime = hasValidOccurrence && (selectedCaptureTime != null || occurrence != source.occurrence)
        return if (reviewedTime) source.warnings - source.timeWarnings.toSet() else source.warnings
    }

    fun command(): Command {
        if (duplicateCheckPending) invalid("正在核对本机疑似重复记录，请稍后")
        duplicateCheckError?.let {invalid(it)}
        val selectedKind = kind ?: invalid("请选择这笔账单是收入还是支出")
        if (capture?.isRefund == true) {
            val intendedKind = if (refundParentId == null) EntryKind.INCOME else EntryKind.REFUND
            if (selectedKind != intendedKind) invalid("请选择关联原支出，或将退款记为收入")
        }
        if (capture?.duplicateWarning == true && !duplicateAcknowledged) invalid("请核对疑似重复记录，并确认仍要保留本次账单")
        if (needsTimeSelection) invalid("请选择或填写实际交易时间")
        if (futureCaptureTime) invalid("交易时间晚于本次核对时刻，请修改日期或时间")
        if (capture != null && !confirmed) invalid("请确认识别出的金额、日期、类型和分类")
        val minor = AmountCalculator.evaluate(amount)
        validateOccurrence(occurrence)
        val details = EntryDetails(editId.orEmpty(), accountId, recorded, if (kind == EntryKind.REFUND) false else excludedFromBudget, reconciled, projectId, merchantId)
        val entry = if (refundParentId != null) Command.AddRefund(refundParentId, minor, occurrence, note, details, tagIds.sorted(),
            capture?.takeIf { it.isRefund }?.let {
                RefundCaptureSource(captureDatasetId ?: invalid("请重新核对退款所属账本"), it.fingerprint ?: invalid("请重新识别退款截图"),
                    it.engineVersion ?: invalid("请重新识别退款截图"), duplicateReviewVersion.takeIf { duplicateAcknowledged })
            })
        else Command.SaveEntry(editId, ledgerId ?: invalid("请选择记入的实际账本"), selectedKind, minor,
            categoryId ?: invalid("请选择分类"), occurrence, note, expectedRevision,
            if (capture != null) OriginKind.OCR else OriginKind.MANUAL, capture?.fingerprint, capture?.engineVersion, details, tagIds.sorted(), duplicateReviewVersion.takeIf { duplicateAcknowledged }, captureDatasetId)
        val orderId = deferredOrderId ?: return entry
        if (!deferredOrderReviewed || selectedKind != EntryKind.EXPENSE || editId != null || !recorded)
            invalid("请为已发生的新支出选择待扣订单")
        return Command.WithDeferredSettlement(deferredDatasetId ?: invalid("请重新选择待扣订单"), orderId, entry, deferredFinish)
    }

    /** A continuation is a new manual operation, retaining only still-valid selections. */
    fun continuation(state: LedgerState, operationId: String, now: String): EditorDraft {
        val nextKind = kind.takeIf { it != EntryKind.REFUND } ?: EntryKind.EXPENSE
        val direction = if (nextKind == EntryKind.INCOME) Direction.INCOME else Direction.EXPENSE
        val nextLedger = ledgerId?.takeIf { id -> state.ledgers.any { it.id == id && !it.archived } }
        val available = state.categories.filter { it.ledgerId == nextLedger && it.enabled && it.direction == direction }
        val nextCategory = categoryId?.takeIf { id -> available.any { it.id == id } } ?: available.minWithOrNull(compareBy<Category> { it.sortOrder }.thenBy { it.id })?.id
        return create(state, operationId, now, nextLedger).copy(kind = nextKind, categoryId = nextCategory,
            accountId = accountId?.takeIf { state.writableAccount(it, nextLedger) }, recorded = recorded,
            excludedFromBudget = excludedFromBudget, reconciled = reconciled,
            projectId = projectId?.takeIf { state.writableDimension(it, nextLedger, DimensionKind.PROJECT) },
            merchantId = merchantId?.takeIf { state.writableDimension(it, nextLedger, DimensionKind.MERCHANT) },
            tagIds = tagIds.filter { state.writableDimension(it, nextLedger, DimensionKind.TAG) }.toSet())
    }

    companion object {
        fun create(state: LedgerState, operationId: String, now: String, defaultLedgerId: String?,
                   editId: String? = null, refundParentId: String? = null, capture: CaptureDraftUi? = null): EditorDraft {
            val existing = editId?.let { id -> state.entries.find { it.id == id && it.active } ?: invalid("这笔账单已不存在") }
            val parent = refundParentId?.let { id -> state.entries.find { it.id == id && it.active && it.kind == EntryKind.EXPENSE } ?: invalid("原支出已不存在") }
            if (capture?.isRefund == true && existing != null) invalid("请新建退款或收入记录")
            val ledger = existing?.ledgerId ?: parent?.ledgerId ?: defaultLedgerId?.takeIf { id -> state.ledgers.any { it.id == id && !it.archived } }
            val kind = existing?.kind ?: when {
                parent != null -> EntryKind.REFUND
                capture?.isRefund == true -> EntryKind.INCOME
                capture == null -> EntryKind.EXPENSE
                capture.direction == Direction.INCOME -> EntryKind.INCOME
                capture.direction == Direction.EXPENSE -> EntryKind.EXPENSE
                else -> null
            }
            val categoryDirection = kind.categoryDirection
            val occurrence = existing?.occurrence ?: capture?.occurrence ?: now
            val category = existing?.categoryId ?: parent?.categoryId ?: if (capture != null) {
                selectCaptureCategory(state.categories, ledger, categoryDirection, capture.categoryHint)?.id
            } else {
                state.categories.filter { it.ledgerId == ledger && it.enabled && it.direction == categoryDirection }
                    .minWithOrNull(compareBy<Category> { it.sortOrder }.thenBy { it.id })?.id
            }
            val details = (existing ?: parent)?.let { entry -> state.entryDetails.find { it.entryId == entry.id } }
            val accountTime = occurrence.takeIf { capture?.isRefund == true }
            val account = if (existing != null) details?.accountId else state.captureAccount(ledger, accountTime, details?.accountId)
            // Editing preserves historical associations. A new refund may inherit only usable dimensions.
            fun inheritedDimension(id: String?, kind: DimensionKind) = id?.takeIf { existing != null || state.writableDimension(it, ledger, kind) }
            return EditorDraft(operationId, ledger, kind, existing?.let { Money.format(it.amountMinor) } ?: capture?.amount.orEmpty(),
                category, occurrence.substringBefore('T'), occurrence.substringAfter('T', ""), existing?.note ?: capture?.note.orEmpty(),
                existing?.id, existing?.revision, parent?.id, capture, confirmed = capture == null, captureDatasetId = state.datasetId.takeIf { capture != null },
                accountId = account,
                recorded = if (existing != null) details?.recorded ?: true else true,
                excludedFromBudget = if (kind == EntryKind.REFUND) false else details?.excludedFromBudget ?: false,
                reconciled = if (existing != null) details?.reconciled ?: false else false,
                projectId = inheritedDimension(details?.projectId, DimensionKind.PROJECT),
                merchantId = inheritedDimension(details?.merchantId, DimensionKind.MERCHANT),
                tagIds = state.entryTags.filter { it.entryId == (existing ?: parent)?.id }.mapNotNull { inheritedDimension(it.tagId, DimensionKind.TAG) }.toSet(),
                captureTimeReference = now.takeIf { capture != null }, selectedCaptureTime = capture?.preferredTime)
        }
    }
}

val EntryKind?.categoryDirection: Direction? get() = when (this) {
    EntryKind.INCOME -> Direction.INCOME
    EntryKind.EXPENSE, EntryKind.REFUND -> Direction.EXPENSE
    null -> null
}

internal fun LedgerState.writableAccount(id: String, ledgerId: String?): Boolean =
    accounts.any { it.id == id && it.ledgerId == ledgerId && !it.archived } && obligations.none { it.virtualAccountId == id }
internal fun LedgerState.writableDimension(id: String, ledgerId: String?, kind: DimensionKind): Boolean =
    dimensions.any { it.id == id && it.ledgerId == ledgerId && it.kind == kind && !it.archived }
