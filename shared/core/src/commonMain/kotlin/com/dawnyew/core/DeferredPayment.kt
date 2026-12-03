package com.dawnyew.core

import kotlinx.serialization.Serializable

/** Order number and account scope are digests. Money moves only through an actual Entry. */
@Serializable data class DeferredOrder(
    val id: String, val ledgerId: String, val expectedMinor: Long, val orderedOn: String,
    val merchant: String? = null, val platform: String? = null, val orderReference: String? = null,
    val accountScope: String? = null, val fingerprint: String? = null, val countdown: String? = null,
    val dueDate: String? = null, val remind: Boolean = false, val cancelledOn: String? = null,
)
@Serializable data class DeferredPaymentLink(val orderId: String, val entryId: String, val finish: Boolean = false)
enum class DeferredStatus { PENDING, PARTIAL, SETTLED, CANCELLED }
data class DeferredBalance(val expectedMinor: Long, val chargedMinor: Long, val refundedMinor: Long,
                           val remainingMinor: Long, val status: DeferredStatus)

@Serializable sealed interface DeferredAction {
    @Serializable data class Track(val order: DeferredOrder) : DeferredAction
    @Serializable data class Cancel(val orderId: String, val onDate: String) : DeferredAction
    @Serializable data class SetReminder(val orderId: String, val dueDate: String?, val enabled: Boolean) : DeferredAction
    @Serializable data class LinkExisting(val orderId: String, val entryId: String, val finish: Boolean = false) : DeferredAction
}

private fun validateDay(date: String) = validateOccurrence(date + "T00:00:00")

fun validateDeferredOrder(order: DeferredOrder) {
    validateId(order.id)
    validateId(order.ledgerId)
    Money.requireValid(order.expectedMinor)
    validateDay(order.orderedOn)
    for (day in listOfNotNull(order.cancelledOn, order.dueDate)) {
        validateDay(day)
        if (day < order.orderedOn) invalid("订单日期不能早于下单日")
    }
    if (order.remind && order.dueDate == null) invalid("开启提醒前需要填写预计扣款日期")
    for ((text, limit) in listOf(order.merchant to 80, order.platform to 48, order.countdown to 64)) {
        if (text != null && (text != text.trim() || codePointCount(text) !in 1..limit || text.any { it.code < 32 }))
            invalid("待扣订单文字字段无效")
    }
    listOfNotNull(order.fingerprint, order.orderReference, order.accountScope).forEach(::validateDigest)
}

fun validateDeferredLink(link: DeferredPaymentLink) {
    validateId(link.orderId)
    validateId(link.entryId)
}

private fun DeferredOrder.scopeKey(): List<String>? =
    if (platform != null && accountScope != null && orderReference != null) listOf(platform, accountScope, orderReference) else null

internal fun validateDeferredRelations(state: LedgerState) {
    if (state.deferredOrders.isEmpty() && state.deferredLinks.isEmpty()) return
    val orders = state.deferredOrders.associateBy { it.id }
    val ledgers = state.ledgers.map { it.id }.toSet()
    val fingerprints = mutableSetOf<String>()
    val identities = mutableSetOf<List<String>>()
    if (orders.size != state.deferredOrders.size) invalid("待扣订单标识重复")
    for (order in state.deferredOrders) {
        validateDeferredOrder(order)
        if (order.ledgerId !in ledgers || order.fingerprint?.let { !fingerprints.add(it) } == true ||
            order.scopeKey()?.let { !identities.add(it) } == true) invalid("待扣订单归属或来源重复")
    }
    val entries = state.entries.associateBy { it.id }
    val unrecorded = state.entryDetails.filterNot { it.recorded }.mapTo(mutableSetOf()) { it.entryId }
    val linked = mutableSetOf<String>()
    val finalDates = mutableMapOf<String, String>()
    val latestDates = mutableMapOf<String, String>()
    for (link in state.deferredLinks) {
        validateDeferredLink(link)
        val order = orders[link.orderId] ?: invalid("待扣订单不存在")
        val entry = entries[link.entryId] ?: invalid("扣款流水不存在")
        if (!linked.add(entry.id) || entry.id in unrecorded || entry.kind != EntryKind.EXPENSE || entry.ledgerId != order.ledgerId ||
            entry.localDate < order.orderedOn || (entry.active && order.cancelledOn != null && entry.localDate > order.cancelledOn))
            invalid("扣款流水归属或日期冲突")
        if (entry.active) {
            latestDates[order.id] = maxOf(latestDates[order.id].orEmpty(), entry.occurrence)
            if (link.finish && finalDates.put(order.id, entry.occurrence) != null) invalid("同一订单只能有一笔尾款")
        }
    }
    if (finalDates.any { (id, at) -> latestDates[id] != at }) invalid("扣款时间不能晚于尾款")
}

/** As-of is an inclusive local calendar date. Refunds reduce actual expenditure, never revive a closed order. */
fun LedgerState.deferredBalance(orderId: String, asOf: String? = null): DeferredBalance {
    if (deferredOrders.none { it.id == orderId }) invalid("待扣订单不存在")
    return deferredBalances(asOf).getValue(orderId)
}

fun LedgerState.deferredBalances(asOf: String? = null): Map<String, DeferredBalance> {
    asOf?.let(::validateDay)
    if (deferredOrders.isEmpty()) return emptyMap()
    val charged = mutableMapOf<String, Long>()
    val refunded = mutableMapOf<String, Long>()
    val finished = mutableSetOf<String>()
    val links = deferredLinks.associateBy { it.entryId }
    val unrecorded = entryDetails.filterNot { it.recorded }.mapTo(mutableSetOf()) { it.entryId }
    for (entry in entries) {
        if (!entry.active || entry.id in unrecorded || (asOf != null && entry.localDate > asOf)) continue
        if (entry.kind == EntryKind.REFUND) {
            val orderId = links[entry.parentExpenseId]?.orderId ?: continue
            refunded[orderId] = Money.add(refunded[orderId] ?: 0L, entry.amountMinor)
        } else {
            val link = links[entry.id] ?: continue
            charged[link.orderId] = Money.add(charged[link.orderId] ?: 0L, entry.amountMinor)
            if (link.finish) finished.add(link.orderId)
        }
    }
    return deferredOrders.associate { order ->
        val existed = asOf == null || order.orderedOn <= asOf
        val expected = if (existed) order.expectedMinor else 0L
        val paid = charged[order.id] ?: 0L
        val status = when {
            !existed -> DeferredStatus.PENDING
            order.cancelledOn != null && (asOf == null || order.cancelledOn <= asOf) -> DeferredStatus.CANCELLED
            paid >= expected || order.id in finished -> DeferredStatus.SETTLED
            paid > 0 -> DeferredStatus.PARTIAL
            else -> DeferredStatus.PENDING
        }
        val open = status == DeferredStatus.PENDING || status == DeferredStatus.PARTIAL
        order.id to DeferredBalance(expected, paid, refunded[order.id] ?: 0L, if (open) expected - paid else 0L, status)
    }
}

fun LedgerState.deferredMatches(ledgerId: String, amountMinor: Long, onDate: String, merchant: String? = null,
                                platform: String? = null, accountScope: String? = null, orderReference: String? = null): List<DeferredOrder> {
    if (!isValidOccurrence(onDate + "T00:00:00")) return emptyList()
    val scope = if (platform != null && accountScope != null && orderReference != null) listOf(platform, accountScope, orderReference) else null
    val balances = deferredBalances()
    return deferredOrders.filter { order ->
        order.ledgerId == ledgerId && order.orderedOn <= onDate &&
            (scope == null || order.scopeKey() == null || scope == order.scopeKey()) && balances.getValue(order.id).let { balance ->
            balance.remainingMinor > 0 && (balance.remainingMinor == amountMinor || order.expectedMinor == amountMinor ||
                merchant != null && order.merchant == merchant || scope != null && scope == order.scopeKey())
        }
    }.sortedByDescending { scope != null && it.scopeKey() == scope }
}

internal fun linkDeferred(state: LedgerState, orderId: String, entryId: String, finish: Boolean, now: String): LedgerState {
    val order = state.deferredOrders.find { it.id == orderId } ?: invalid("待扣订单不存在")
    if (state.ledgers.none { it.id == order.ledgerId && !it.archived }) invalid("请先取消归档该账本")
    val entry = state.entries.find { it.id == entryId && it.active } ?: invalid("请先恢复扣款流水")
    if (entry.kind != EntryKind.EXPENSE || entry.ledgerId != order.ledgerId || entry.localDate < order.orderedOn || entry.occurrence > now ||
        state.entryDetails.any { it.entryId == entry.id && !it.recorded })
        invalid("请选择下单日及以后、同一账本的实际支出")
    val link = DeferredPaymentLink(orderId, entryId, finish)
    state.deferredLinks.find { it.entryId == entryId }?.let { old ->
        if (old != link) conflict("该扣款已关联，不能重复分配")
        return state
    }
    if (state.deferredBalance(orderId).remainingMinor == 0L) conflict("订单已关闭或已结清")
    return state.copy(deferredLinks = state.deferredLinks + link)
}

internal fun mutateDeferred(state: LedgerState, action: DeferredAction, now: String): Mutation {
    if (action is DeferredAction.Track) {
        val order = action.order
        validateDeferredOrder(order)
        if (order.orderedOn > now.take(10) || order.cancelledOn != null) invalid("只能跟踪已下单且尚未取消的订单")
        val scope = order.scopeKey()
        val matches = state.deferredOrders.filter { it.id == order.id || order.fingerprint != null && it.fingerprint == order.fingerprint ||
            scope != null && scope == it.scopeKey() }
        if (matches.isNotEmpty()) {
            val existing = matches.singleOrNull() ?: conflict("待扣订单来源冲突")
            if (existing.expectedMinor != order.expectedMinor || existing.ledgerId != order.ledgerId ||
                (existing.scopeKey() != null && scope != null && existing.scopeKey() != scope))
                conflict("该来源已跟踪，账本或预计金额不同，请核对原订单")
            return Mutation(state, listOf(existing.id))
        }
        if (state.ledgers.none { it.id == order.ledgerId && !it.archived }) invalid("请选择可用账本")
        return Mutation(state.copy(deferredOrders = state.deferredOrders + order), listOf(order.id))
    }
    if (action is DeferredAction.LinkExisting)
        return Mutation(linkDeferred(state, action.orderId, action.entryId, action.finish, now), listOf(action.entryId))
    val id = when (action) {
        is DeferredAction.Cancel -> action.orderId
        is DeferredAction.SetReminder -> action.orderId
        else -> error("Unsupported action")
    }
    val order = state.deferredOrders.find { it.id == id } ?: invalid("待扣订单不存在")
    if (state.ledgers.none { it.id == order.ledgerId && !it.archived }) invalid("请先取消归档该账本")
    if (action is DeferredAction.Cancel && order.cancelledOn == action.onDate) return Mutation(state, listOf(id))
    if (state.deferredBalance(id).remainingMinor == 0L) conflict("该订单已关闭或已结清")
    val updated = when (action) {
        is DeferredAction.Cancel -> {
            validateDay(action.onDate)
            if (action.onDate > now.take(10)) invalid("不能提前取消未来的扣款")
            order.copy(cancelledOn = action.onDate, remind = false)
        }
        is DeferredAction.SetReminder -> order.copy(dueDate = action.dueDate, remind = action.enabled)
        else -> error("Unsupported action")
    }
    return Mutation(state.copy(deferredOrders = state.deferredOrders.map { if (it.id == id) updated else it }), listOf(id))
}

internal fun validateDeferredBooking(state: LedgerState, command: Command.WithDeferredSettlement) {
    if (command.datasetId != state.datasetId) conflict("订单所属数据集已切换")
    when (val booking = command.booking) {
        is Command.Notification -> {
            if (booking.datasetId != state.datasetId) conflict("通知所属数据集已切换")
            when (val action = booking.action) {
                is NotificationAction.Link -> if (action.transfer) invalid("转账不能作为订单扣款")
                is NotificationAction.Book -> Unit
                else -> invalid("该通知操作不能关联待扣订单")
            }
        }
        is Command.RecordCapture -> requireCaptureDataset(state, booking.datasetId)
        is Command.SaveEntry -> booking.captureDatasetId?.let { requireCaptureDataset(state, it) }
        else -> invalid("只能关联实际支出")
    }
}

internal fun settleDeferred(state: LedgerState, command: Command.WithDeferredSettlement, now: String, write: (Command) -> Mutation): Mutation {
    val booking = command.booking
    val action = (booking as? Command.Notification)?.action
    val candidateId = when (action) {
        is NotificationAction.Book -> action.candidateId
        is NotificationAction.Link -> action.candidateId
        else -> null
    }
    if (candidateId != null) {
        val evidence = state.notificationCandidates.find { it.id == candidateId }?.evidence.orEmpty()
        if (evidence.isEmpty() || evidence.any { it.action != NotificationMoneyAction.PAYMENT }) invalid("只能关联实际扣款通知")
        val scope = state.deferredOrders.find { it.id == command.orderId }?.scopeKey()
        if (scope != null && evidence.any { it.orderReference != null && listOf(it.orderPlatform, it.orderAccountScope, it.orderReference) != scope })
            conflict("扣款通知的明确订单或账户与所选订单不同")
    }
    val written = write(booking)
    val entryId = (action as? NotificationAction.Link)?.targetId ?: written.resultIds.singleOrNull() ?: invalid("未找到唯一实际支出")
    val entry = written.state.entries.find { it.id == entryId } ?: invalid("未找到实际支出")
    // A repeated screenshot can return an existing entry. An edited receipt may no longer match that screenshot.
    val matches = when (booking) {
        is Command.RecordCapture -> booking.amountMinor == entry.amountMinor && booking.occurrence == entry.occurrence &&
            booking.direction == Direction.EXPENSE && (booking.ledgerId == null || booking.ledgerId == entry.ledgerId)
        is Command.SaveEntry -> booking.amountMinor == entry.amountMinor && booking.occurrence == entry.occurrence &&
            booking.kind == EntryKind.EXPENSE && booking.ledgerId == entry.ledgerId
        else -> true
    }
    if (!matches) conflict("已存在的流水与核对字段不同，请打开原流水核对")
    return Mutation(linkDeferred(written.state, command.orderId, entryId, command.finish, now), written.resultIds)
}
