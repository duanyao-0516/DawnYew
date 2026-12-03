package com.dawnyew.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dawnyew.core.*
import com.dawnyew.presentation.deferredNotificationMatches

@Composable
internal fun NotificationReview(data: LedgerState, candidate: NotificationCandidate, now: String, busy: Boolean,
                               onDismiss: () -> Unit, submitChoice: (NotificationAction, String?, Boolean) -> Unit) {
    val original = candidate.evidence.first()
    val sourceTime = candidate.evidence.mapNotNull { it.occurrence }.distinct().singleOrNull().orEmpty()
    var amountText by remember { mutableStateOf(Money.format(original.amountMinor)) }
    var timeText by remember(sourceTime) { mutableStateOf(sourceTime.replace('T', ' ')) }
    var note by remember { mutableStateOf(original.merchant.orEmpty()) }
    val ledgers = data.ledgers.filterNot { it.archived }
    var ledger by remember { mutableStateOf(ledgers.singleOrNull()?.id) }
    val direction = original.direction
    val categories = data.categories.filter { it.ledgerId == ledger && it.enabled && it.direction == direction }
    var category by remember(ledger, direction) {
        mutableStateOf(categories.singleOrNull()?.id ?: categories.find { it.name == if (direction == Direction.INCOME) "其他收入" else "其他支出" }?.id)
    }
    var expense by remember(ledger) { mutableStateOf<String?>(null) }
    var from by remember(ledger) { mutableStateOf<String?>(null) }
    var to by remember(ledger) { mutableStateOf<String?>(null) }
    val accounts = data.accounts.filter { !it.archived && it.ledgerId == ledger && data.obligations.none { o -> o.virtualAccountId == it.id } }
    val amount = runCatching { Money.parse(amountText) }.getOrNull()
    val occurrence = timeText.trim().replace(' ', 'T')
    val validTime = isValidOccurrence(occurrence) && occurrence <= now
    val ordinary = original.action == NotificationMoneyAction.PAYMENT || original.action == NotificationMoneyAction.RECEIPT
    val refund = original.action == NotificationMoneyAction.REFUND
    val matches = remember(data.contentVersion, candidate.id, amount, occurrence) {
        data.notificationMatches(candidate.id, amount, occurrence.takeIf(::isValidOccurrence))
    }
    var confirmedSeparate by remember(matches, amount, occurrence) { mutableStateOf(false) }
    var confirmIgnore by remember { mutableStateOf(false) }
    val orders = remember(data, candidate, ledger, amount, occurrence) {
        data.deferredNotificationMatches(candidate, ledger, amount, occurrence)
    }
    var chosenOrder by remember(data.contentVersion, ledger, amount, occurrence, orders) { mutableStateOf<String?>(null) }
    var reviewedOrder by remember(data.contentVersion, ledger, amount, occurrence, orders) { mutableStateOf(false) }
    var finishOrder by remember(chosenOrder, reviewedOrder) { mutableStateOf(false) }
    fun submit(action: NotificationAction) = submitChoice(action, null, false)
    val hasBookedMatches = matches.entries.isNotEmpty() || matches.transfers.isNotEmpty()
    val canBook = (orders.isEmpty() || reviewedOrder) && amount != null && validTime && ledger != null && when {
        ordinary -> category != null && direction != null
        refund -> expense != null
        else -> from != null && to != null && from != to
    } && matches.candidates.isEmpty() && (!hasBookedMatches || confirmedSeparate)

    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("核对${original.action.label()}通知") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            candidate.evidence.forEach { e ->
                Text("${e.summary()} · ¥${Money.format(e.amountMinor)}", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(amountText, { amountText = it.take(12); confirmedSeparate = false }, label = { Text("人民币金额") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(timeText, { timeText = it.take(19) }, label = { Text("交易时间") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("YYYY-MM-DD HH:mm:ss") },
                supportingText = { if (!validTime) Text("请按凭证补全实际交易时间，精确到秒。") })
            NotificationPicker("账本", ledgers.map { it.id to it.name }, ledger) { ledger = it }
            when {
                ordinary -> {
                    Text(if (direction == Direction.INCOME) "资金方向 · 收入" else "资金方向 · 支出", style = MaterialTheme.typography.bodyMedium)
                    NotificationPicker("分类", categories.map { it.id to it.name }, category) { category = it }
                }
                refund -> {
                    Text("这笔退款会关联到原支出。", style = MaterialTheme.typography.bodySmall)
                    val expenses = data.entries.filter { it.ledgerId == ledger && it.active && it.kind == EntryKind.EXPENSE }
                        .sortedByDescending { it.occurrence }.map { it.id to "${it.localDate}　¥${Money.format(it.amountMinor)} ${it.note}" }
                    NotificationPicker("原支出", expenses, expense) { expense = it }
                }
                else -> {
                    Text("按两个账户之间的资金划转记录。", style = MaterialTheme.typography.bodySmall)
                    NotificationPicker("转出账户", accounts.filter { it.id != to }.map { it.id to it.name }, from) { from = it }
                    NotificationPicker("转入账户", accounts.filter { it.id != from && (original.action != NotificationMoneyAction.REPAYMENT || it.type == AccountType.CREDIT) }.map { it.id to it.name }, to) { to = it }
                }
            }
            DeferredMatchPicker(data, orders, amount, chosenOrder, reviewedOrder, finishOrder) { id, finish ->
                chosenOrder = id; reviewedOrder = true; finishOrder = finish
            }
            OutlinedTextField(note, { note = it.take(500) }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth(), maxLines = 2)
            if (matches.candidates.isNotEmpty() || hasBookedMatches) {
                HorizontalDivider()
                Text("可能是同一笔", style = MaterialTheme.typography.titleSmall)
                matches.candidates.forEach { other ->
                    val e = other.evidence.first()
                    Text("${e.action.label()} ¥${Money.format(e.amountMinor)} · ${e.summary()}")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = !busy && e.action == original.action && e.direction == direction && e.amountMinor == original.amountMinor, onClick = { submit(NotificationAction.Merge(candidate.id, other.id)) }) { Text("同一笔") }
                        TextButton(enabled = !busy, onClick = { submit(NotificationAction.Separate(candidate.id, other.id)) }) { Text("两笔不同交易") }
                    }
                }
                matches.entries.forEach { entry ->
                    val description = entry.occurrence.replace('T', ' ') + "　¥" + Money.format(entry.amountMinor) +
                        "　" + (data.categories.find { it.id == entry.categoryId }?.name ?: "") + " " + entry.note
                    Text(description)
                    val matchingKind = when (entry.kind) {
                        EntryKind.INCOME -> original.action == NotificationMoneyAction.RECEIPT
                        EntryKind.EXPENSE -> original.action == NotificationMoneyAction.PAYMENT
                        EntryKind.REFUND -> refund
                    }
                    val recorded = data.entryDetails.find { it.entryId == entry.id }?.recorded != false
                    val alreadyLinked = data.deferredLinks.any { it.entryId == entry.id }
                    val linkOrders = remember(data, candidate, entry) {
                        if (alreadyLinked) emptyList() else data.deferredNotificationMatches(candidate, entry.ledgerId, entry.amountMinor, entry.occurrence)
                    }
                    var linkOrder by remember(data.contentVersion, entry.id, linkOrders) { mutableStateOf<String?>(null) }
                    var linkReviewed by remember(data.contentVersion, entry.id, linkOrders) { mutableStateOf(false) }
                    var linkFinish by remember(linkOrder) { mutableStateOf(false) }
                    if (entry.active && recorded && matchingKind && entry.amountMinor == original.amountMinor && linkOrders.isNotEmpty())
                        DeferredMatchPicker(data, linkOrders, entry.amountMinor, linkOrder, linkReviewed, linkFinish) { id, finish ->
                            linkOrder = id; linkReviewed = true; linkFinish = finish
                        }
                    TextButton(enabled = !busy && entry.active && recorded && matchingKind && entry.amountMinor == original.amountMinor &&
                        (linkOrders.isEmpty() || linkReviewed), onClick = { submitChoice(NotificationAction.Link(candidate.id, entry.id), linkOrder, linkFinish) }) {
                        Text(when { !entry.active -> "已在回收站"; !recorded -> "尚未入账，请先记入流水"; else -> "关联这笔已记账目" })
                    }
                }
                matches.transfers.forEach { transfer ->
                    Text("${transfer.occurrence.replace('T', ' ')}　转账 ¥${Money.format(transfer.amountMinor)}")
                    val compatible = original.action != NotificationMoneyAction.REPAYMENT ||
                        data.accounts.any { it.id == transfer.toAccountId && it.type == AccountType.CREDIT }
                    TextButton(enabled = !busy && transfer.active && transfer.recorded && compatible && !ordinary && !refund &&
                        transfer.amountMinor == original.amountMinor, onClick = { submit(NotificationAction.Link(candidate.id, transfer.id, transfer = true)) }) {
                        Text(when { !transfer.active -> "已在回收站"; !transfer.recorded -> "尚未入账，请先记入流水"; !compatible -> "转入账户与还款通知不符"; else -> "关联这笔转账" })
                    }
                }
                if (hasBookedMatches) FilterChip(selected = confirmedSeparate, onClick = { confirmedSeparate = !confirmedSeparate }, label = { Text("以上账目均为其他交易") })
            }
            TextButton(enabled = !busy, onClick = { confirmIgnore = true }) { Text("忽略这条通知") }
        }
    }, confirmButton = {
        Button(enabled = !busy && canBook, onClick = {
            val value = amount ?: return@Button
            val ledgerId = ledger ?: return@Button
            submitChoice(NotificationAction.Book(candidate.id, value, occurrence, ledgerId, categoryId = category, direction = direction,
                expenseId = expense, fromAccountId = from, toAccountId = to, confirmedSeparate = confirmedSeparate, note = note), chosenOrder, finishOrder)
        }) { Text("确认入账") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("稍后核对") } })

    if (confirmIgnore) AlertDialog(onDismissRequest = { confirmIgnore = false }, title = { Text("忽略这条通知？") },
        text = { Text("这条通知会从待核对中移除，重复推送也会被忽略。") },
        confirmButton = { TextButton(onClick = { confirmIgnore = false; submit(NotificationAction.Ignore(candidate.id)) }) { Text("确定忽略") } },
        dismissButton = { TextButton(onClick = { confirmIgnore = false }) { Text("取消") } })
}
