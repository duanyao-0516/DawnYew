package com.dawnyew.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi

@Serializable enum class NotificationSource { ALIPAY, WECHAT, BANK, SMS }
@Serializable enum class NotificationMoneyAction { PAYMENT, RECEIPT, REFUND, TRANSFER, REPAYMENT }
@Serializable enum class NotificationCandidateStatus { PENDING, BOOKED, IGNORED }

@Serializable data class NotificationReference(val issuer: String, val namespace: String, val accountScope: String,
    val digest: String, val perMovement: Boolean)

val deferredOrderPlatforms = setOf("淘宝", "天猫", "京东", "拼多多", "美团", "支付宝", "微信支付")

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class NotificationEvidence(
    val eventKeyHash: String, val profile: String, val sourcePackage: String, val source: NotificationSource,
    val action: NotificationMoneyAction, val direction: Direction?, val amountMinor: Long, val postedAtMillis: Long,
    val occurrence: String? = null, val merchant: String? = null, val accountTail: String? = null,
    val reference: NotificationReference? = null, val messageIdHash: String? = null, val currency: String = "CNY",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val orderPlatform: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val orderAccountScope: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val orderReference: String? = null,
)

@Serializable data class NotificationCandidate(val id: String, val evidence: List<NotificationEvidence>,
    val status: NotificationCandidateStatus = NotificationCandidateStatus.PENDING,
    val entryId: String? = null, val transferId: String? = null, val separateFrom: List<String> = emptyList())

data class NotificationMatches(val candidates: List<NotificationCandidate>, val entries: List<Entry>, val transfers: List<AccountTransfer>)

@Serializable sealed interface NotificationAction {
    @Serializable data class Ingest(val evidence: NotificationEvidence) : NotificationAction
    @Serializable data class Ignore(val candidateId: String) : NotificationAction
    @Serializable data class Merge(val candidateId: String, val otherCandidateId: String) : NotificationAction
    @Serializable data class Separate(val candidateId: String, val otherCandidateId: String) : NotificationAction
    @Serializable data class Link(val candidateId: String, val targetId: String, val transfer: Boolean = false) : NotificationAction
    @Serializable data class Book(val candidateId: String, val amountMinor: Long, val occurrence: String, val ledgerId: String,
        val categoryId: String? = null, val direction: Direction? = null, val expenseId: String? = null,
        val fromAccountId: String? = null, val toAccountId: String? = null, val confirmedSeparate: Boolean = false,
        val note: String = "") : NotificationAction
}

private fun NotificationEvidence.validate() {
    validateDigest(eventKeyHash); messageIdHash?.let(::validateDigest)
    if (profile.length !in 1..96 || !profile.matches(Regex("[0-9A-Za-z_.:-]+")) ||
        !sourcePackage.matches(Regex("[A-Za-z0-9_]+(?:[.][A-Za-z0-9_]+)+")) || sourcePackage.length > 180 ||
        currency != "CNY" || postedAtMillis !in 1..253402300799999L) invalid("通知来源或币种无效")
    Money.requireValid(amountMinor)
    if (action == NotificationMoneyAction.PAYMENT && direction != Direction.EXPENSE ||
        action == NotificationMoneyAction.RECEIPT && direction != Direction.INCOME) invalid("资金动作与收支方向冲突")
    occurrence?.let { value ->
        val complete = when {
            Regex("\\d{4}-\\d{2}-\\d{2}").matches(value) -> value + "T00:00:00"
            Regex("\\d{2}:\\d{2}(:\\d{2})?").matches(value) -> "2000-01-01T" + if (value.length == 5) "$value:00" else value
            value.length == 16 -> "$value:00"
            else -> value
        }; validateOccurrence(complete)
    }
    fun label(text: String, limit: Int) {
        if (codePointCount(text) !in 1..limit || text != text.trim() || text.any { it.code < 32 } ||
            Regex("\\d(?:[ -]?\\d){6,}").containsMatchIn(text)) invalid("通知线索含无效或未脱敏字段")
    }
    merchant?.let { label(it, 64) }; accountTail?.let { if (!Regex("\\d{4}").matches(it)) invalid("账户尾号格式无效") }
    reference?.let { label(it.issuer, 48); label(it.namespace, 48); validateDigest(it.accountScope); validateDigest(it.digest) }
    if (orderPlatform != null || orderAccountScope != null || orderReference != null) {
        if (source !in setOf(NotificationSource.ALIPAY, NotificationSource.WECHAT) || action != NotificationMoneyAction.PAYMENT ||
            orderPlatform !in deferredOrderPlatforms || orderAccountScope == null || orderReference == null) invalid("平台订单关联线索不完整")
        validateDigest(orderAccountScope)
        validateDigest(orderReference)
    }
}

fun validateNotificationCandidate(candidate: NotificationCandidate) {
    validateId(candidate.id)
    if (candidate.evidence.size !in 1..12 || candidate.evidence.map { it.profile }.distinct().size != 1) invalid("通知来源集合无效")
    candidate.evidence.forEach { it.validate() }
    if (candidate.evidence.any { !it.sameMoney(candidate.evidence.first()) }) invalid("已合并来源的资金动作或金额冲突")
    listOfNotNull(candidate.entryId, candidate.transferId).forEach(::validateId)
    if ((candidate.status == NotificationCandidateStatus.BOOKED) != (listOfNotNull(candidate.entryId, candidate.transferId).size == 1) ||
        (candidate.entryId != null && candidate.transferId != null)) invalid("通知核对状态无效")
    candidate.separateFrom.forEach(::validateId)
    if (candidate.separateFrom.size > 128 || candidate.id in candidate.separateFrom || candidate.separateFrom.distinct().size != candidate.separateFrom.size) invalid("通知分笔标记无效")
}

private fun NotificationEvidence.matchesDay(day: String): Boolean {
    if (day.length != 10) return false
    val explicit = occurrence?.takeIf { it.length >= 10 }?.take(10)
    if (explicit != null) return explicit == day
    // Arrival is only a search window. Allow adjacent UTC dates for local zones and late delivery.
    val epochDay = runCatching { kotlinx.datetime.LocalDate.parse(day).toEpochDays().toLong() }.getOrNull() ?: return false
    return kotlin.math.abs(postedAtMillis / 86_400_000L - epochDay) <= 1
}

fun LedgerState.hasPendingNotificationPayment(amountMinor: Long, localDate: String): Boolean = notificationCandidates.any { it.isPendingPayment(amountMinor, localDate) }

fun NotificationCandidate.isPendingPayment(amountMinor: Long, localDate: String): Boolean =
    status == NotificationCandidateStatus.PENDING && evidence.any { it.amountMinor == amountMinor && it.matchesDay(localDate) }

/** Captures have no external movement number. All same-day/same-amount sources require manual review. */
fun LedgerState.hasCaptureAmountMatch(amountMinor: Long, localDate: String, excludingExpenseId: String? = null): Boolean =
    entries.any { it.id != excludingExpenseId && it.amountMinor == amountMinor && it.localDate == localDate } ||
        transfers.any { it.amountMinor == amountMinor && it.localDate == localDate } ||
        notificationCandidates.any { it.isCaptureAmountMatch(amountMinor, localDate) }

fun NotificationCandidate.isCaptureAmountMatch(amountMinor: Long, localDate: String): Boolean =
    status != NotificationCandidateStatus.IGNORED && evidence.any { it.amountMinor == amountMinor && it.matchesDay(localDate) }

private fun NotificationEvidence.sameMoney(other: NotificationEvidence) = action == other.action && direction == other.direction &&
    amountMinor == other.amountMinor && currency == other.currency

private fun NotificationEvidence.scopedReference(other: NotificationEvidence): Boolean = profile == other.profile && reference != null &&
    reference.perMovement && reference == other.reference && source != NotificationSource.SMS && other.source != NotificationSource.SMS

private fun NotificationEvidence.related(other: NotificationEvidence): Boolean {
    if (profile != other.profile) return false
    if (scopedReference(other)) return true
    if (amountMinor != other.amountMinor || currency != other.currency) return false
    val day = occurrence?.takeIf { it.length >= 10 }?.take(10)
    val otherDay = other.occurrence?.takeIf { it.length >= 10 }?.take(10)
    return when { day != null -> other.matchesDay(day); otherDay != null -> matchesDay(otherDay)
        else -> kotlin.math.abs(postedAtMillis - other.postedAtMillis) <= 86_400_000L }
}

fun LedgerState.notificationMatches(candidateId: String, amountMinor: Long? = null, occurrence: String? = null): NotificationMatches {
    val candidate = notificationCandidates.find { it.id == candidateId } ?: invalid("通知候选已不存在")
    val source = candidate.evidence.map { it.copy(amountMinor = amountMinor ?: it.amountMinor, occurrence = occurrence ?: it.occurrence) }
    val candidates = notificationCandidates.filter { c -> c.id != candidateId && c.id !in candidate.separateFrom && candidateId !in c.separateFrom &&
        c.status != NotificationCandidateStatus.IGNORED && c.evidence.any { theirs -> source.any { it.related(theirs) } } }
    val excludedTargets = notificationCandidates.filter { it.id in candidate.separateFrom || candidateId in it.separateFrom }.flatMap { listOfNotNull(it.entryId, it.transferId) }.toSet()
    return NotificationMatches(candidates, entries.filter { e -> e.id !in excludedTargets && source.any { it.amountMinor == e.amountMinor && it.matchesDay(e.localDate) } },
        transfers.filter { t -> t.id !in excludedTargets && source.any { it.amountMinor == t.amountMinor && it.matchesDay(t.localDate) } })
}

/** Comparison key for re-deliveries. Persist the original evidence with its real arrival timestamp. */
fun NotificationEvidence.replayIdentity(): NotificationEvidence {
    // With only a minute or no business time, Android may reuse the key for a second same-amount purchase.
    val durable = messageIdHash != null || scopedReference(this) || occurrence?.length == 19
    return if (durable) copy(postedAtMillis = 0) else this
}

private fun NotificationEvidence.enriches(old: NotificationEvidence): Boolean {
    if (profile != old.profile || eventKeyHash != old.eventKeyHash || sourcePackage != old.sourcePackage ||
        source != old.source || !sameMoney(old) || messageIdHash != old.messageIdHash) return false
    if (messageIdHash == null && (occurrence?.length != 19 || occurrence != old.occurrence)) return false
    return (old.orderReference == null || old.samePlatformOrder(this)) &&
        (old.reference == null || old.reference == reference) && (old.merchant == null || old.merchant == merchant) &&
        (old.accountTail == null || old.accountTail == accountTail) && (old.occurrence == null || old.occurrence == occurrence)
}

private fun NotificationEvidence.samePlatformOrder(other: NotificationEvidence) =
    orderPlatform == other.orderPlatform && orderAccountScope == other.orderAccountScope && orderReference == other.orderReference

internal fun ingestNotification(state: LedgerState, e: NotificationEvidence, env: DomainEnvironment): Mutation {
    e.validate()
    val replay = e.replayIdentity()
    if (state.notificationCandidates.any { c -> c.evidence.any { replay == it.replayIdentity() } }) return Mutation(state, emptyList())
    val strong = state.notificationCandidates.filter { c -> c.evidence.any { e.scopedReference(it) } }
    val existing = if (strong.isNotEmpty()) {
        val evidenceDate = e.occurrence?.takeIf { it.length >= 10 }?.take(10)
        val consistent = strong.all { c -> c.evidence.all { old ->
            val oldDate = old.occurrence?.takeIf { it.length >= 10 }?.take(10)
            e.sameMoney(old) && (e.orderReference == null || old.orderReference == null || e.samePlatformOrder(old)) &&
                (evidenceDate == null || oldDate == null || oldDate == evidenceDate)
        } }
        // Extra rows may archive overflow evidence of one already handled movement. Multiple
        // independently reviewable candidates with a colliding reference cannot pick an owner.
        val sameHandledTarget = strong.all { it.status != NotificationCandidateStatus.PENDING } &&
            strong.map { Triple(it.status, it.entryId, it.transferId) }.distinct().size == 1
        if (consistent && (strong.size == 1 || sameHandledTarget))
            strong.firstOrNull { it.evidence.size < 12 } ?: strong.first()
        else null
    }
        else state.notificationCandidates.filter { c -> c.evidence.any { e.enriches(it) } }.singleOrNull()
    if (existing != null && existing.evidence.size < 12) {
        val changed = existing.copy(evidence = existing.evidence + e)
        return Mutation(state.copy(notificationCandidates = state.notificationCandidates.map { if (it.id == changed.id) changed else it }), emptyList())
    }
    if (existing != null && existing.status != NotificationCandidateStatus.PENDING) {
        val archive = existing.copy(id = env.id(), evidence = listOf(e), separateFrom = emptyList())
        return Mutation(state.copy(notificationCandidates = state.notificationCandidates + archive), emptyList())
    }
    val candidate = NotificationCandidate(env.id(), listOf(e))
    return Mutation(state.copy(notificationCandidates = state.notificationCandidates + candidate), listOf(candidate.id))
}

internal fun handleNotification(state: LedgerState, action: NotificationAction, env: DomainEnvironment,
                                write: (Command) -> Mutation): Mutation {
    if (action is NotificationAction.Ingest) return ingestNotification(state, action.evidence, env)
    fun candidate(id: String) = state.notificationCandidates.find { it.id == id } ?: conflict("通知候选已变化，请刷新")
    fun pending(id: String) = candidate(id).also { if (it.status != NotificationCandidateStatus.PENDING) conflict("该通知已处理") }
    fun replace(c: NotificationCandidate) = Mutation(state.copy(notificationCandidates = state.notificationCandidates.map { if (it.id == c.id) c else it }), listOf(c.id))
    return when (action) {
        is NotificationAction.Ignore -> replace(pending(action.candidateId).copy(status = NotificationCandidateStatus.IGNORED))
        is NotificationAction.Separate -> {
            val c = pending(action.candidateId); val other = candidate(action.otherCandidateId)
            if (other !in state.notificationMatches(c.id).candidates) invalid("请选择待比对的来源")
            replace(c.copy(separateFrom = c.separateFrom + other.id))
        }
        is NotificationAction.Merge -> {
            val c = pending(action.candidateId); val other = candidate(action.otherCandidateId)
            if (other !in state.notificationMatches(c.id).candidates || other.status == NotificationCandidateStatus.IGNORED ||
                c.evidence.any { a -> other.evidence.any { b -> !a.sameMoney(b) } }) invalid("两份资金动作或金额不一致，不能合并")
            val merged = other.copy(evidence = (other.evidence + c.evidence).distinct(), separateFrom = (other.separateFrom + c.separateFrom).distinct() - c.id - other.id)
            validateNotificationCandidate(merged)
            val updated = state.notificationCandidates.filterNot { it.id == c.id }.map { row -> when {
                row.id == other.id -> merged
                c.id in row.separateFrom -> row.copy(separateFrom = (row.separateFrom - c.id + other.id).distinct())
                else -> row
            } }
            Mutation(state.copy(notificationCandidates = updated), listOf(other.id))
        }
        is NotificationAction.Link -> {
            val c = pending(action.candidateId); val matches = state.notificationMatches(c.id)
            val funds = c.evidence.first()
            val compatible = if (action.transfer) funds.action in transferActions && matches.transfers.any { t ->
                t.id == action.targetId && t.active && t.recorded && (funds.action != NotificationMoneyAction.REPAYMENT || state.accounts.any { it.id == t.toAccountId && it.type == AccountType.CREDIT })
            }
                else matches.entries.any { e -> e.id == action.targetId && e.active && e.kind == funds.entryKind() &&
                    state.entryDetails.none { it.entryId == e.id && !it.recorded } }
            if (!compatible) invalid("现有账目与通知的资金动作、日期或金额不符")
            replace(c.copy(status = NotificationCandidateStatus.BOOKED, entryId = action.targetId.takeUnless { action.transfer }, transferId = action.targetId.takeIf { action.transfer }))
        }
        is NotificationAction.Book -> {
            val c = pending(action.candidateId); val funds = c.evidence.first(); Money.requireValid(action.amountMinor); validateOccurrence(action.occurrence)
            val matches = state.notificationMatches(c.id, action.amountMinor, action.occurrence)
            if (matches.candidates.isNotEmpty() || !action.confirmedSeparate && (matches.entries.isNotEmpty() || matches.transfers.isNotEmpty())) conflict("请核对同额账目或通知，明确是否另一笔交易")
            val cmd = when (funds.action) {
                NotificationMoneyAction.REFUND -> {
                    val parent = state.entries.find { it.id == action.expenseId && it.ledgerId == action.ledgerId } ?: invalid("请选择本账本中的原支出")
                    Command.AddRefund(parent.id, action.amountMinor, action.occurrence, action.note)
                }
                NotificationMoneyAction.TRANSFER, NotificationMoneyAction.REPAYMENT -> {
                    val from = action.fromAccountId ?: invalid("请选择转出账户"); val to = action.toAccountId ?: invalid("请选择转入账户")
                    if (from == to) invalid("转出与转入账户必须不同")
                    if (funds.action == NotificationMoneyAction.REPAYMENT && state.accounts.none { it.id == to && it.type == AccountType.CREDIT }) invalid("还款的转入账户必须是信用账户")
                    Command.Finance(FinanceAction.SaveTransfer(AccountTransfer(env.id(), action.ledgerId, from, to, action.amountMinor, action.occurrence, action.note, createdAt = env.utcNow(), updatedAt = env.utcNow())))
                }
                else -> {
                    if (action.direction != funds.direction) invalid("收支方向与通知的实际资金动作不一致")
                    Command.SaveEntry(ledgerId = action.ledgerId, kind = funds.entryKind() ?: invalid("收支方向无效"), amountMinor = action.amountMinor,
                        categoryId = action.categoryId ?: invalid("请选择分类"), occurrence = action.occurrence, note = action.note, originKind = OriginKind.NOTIFICATION)
                }
            }
            val result = write(cmd); val targetId = result.resultIds.single()
            val booked = c.copy(status = NotificationCandidateStatus.BOOKED, entryId = targetId.takeUnless { funds.action in transferActions }, transferId = targetId.takeIf { funds.action in transferActions })
            val entries = if (funds.action != NotificationMoneyAction.REFUND) result.state.entries else result.state.entries.map {
                if (it.id == targetId) it.copy(originKind = OriginKind.NOTIFICATION) else it
            }
            Mutation(result.state.copy(entries = entries, notificationCandidates = result.state.notificationCandidates.map { if (it.id == c.id) booked else it }), listOf(targetId))
        }
        is NotificationAction.Ingest -> error("已处理入站来源")
    }
}

private val transferActions = setOf(NotificationMoneyAction.TRANSFER, NotificationMoneyAction.REPAYMENT)
private fun NotificationEvidence.entryKind() = when (action) {
    NotificationMoneyAction.PAYMENT -> EntryKind.EXPENSE
    NotificationMoneyAction.RECEIPT -> EntryKind.INCOME
    NotificationMoneyAction.REFUND -> EntryKind.REFUND
    else -> null
}
