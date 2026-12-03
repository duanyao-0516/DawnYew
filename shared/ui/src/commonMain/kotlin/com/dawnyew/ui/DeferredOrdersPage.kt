package com.dawnyew.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dawnyew.core.*
import com.dawnyew.presentation.*

private fun DeferredStatus.label() = when (this) {
    DeferredStatus.PENDING -> "待扣款"
    DeferredStatus.PARTIAL -> "部分扣款"
    DeferredStatus.SETTLED -> "已结清"
    DeferredStatus.CANCELLED -> "已关闭"
}

private val DeferredOrder.displayName get() = merchant ?: platform ?: "先用后付订单"

@Composable internal fun DeferredOrdersPage(
    data: LedgerState, controller: AppController, platform: CapturePlatform, orderId: String?,
    ledgerIds: Set<String>, today: String, busy: Boolean,
) {
    val capture by controller.deferred.capture.collectAsState()
    val settings by platform.state.collectAsState()
    val balances = remember(data) { data.deferredBalances() }
    val open: (String) -> Unit = { controller.finance.open("待扣款", it) }
    val select: (DeferredAction, (List<String>) -> Unit) -> Unit = { action, done ->
        controller.deferred.apply(data.datasetId, data.contentVersion, action, done)
    }
    capture?.let { draft ->
        key(draft.fingerprint) {
            TrackOrderDialog(data, draft, ledgerIds, today, busy, settings.deferredReminderAllowed,
                platform::requestDeferredReminderPermission, controller.environment::id,
                onDismiss = { controller.deferred.clearCapture(draft) },
                onExisting = { id -> controller.deferred.clearCapture(draft); open(id) },
                onTrack = { order -> select(DeferredAction.Track(order)) { ids ->
                    controller.deferred.clearCapture(draft)
                    ids.firstOrNull()?.let(open)
                } })
        }
    }
    if (orderId != null) {
        val order = data.deferredOrders.find { it.id == orderId }
        if (order == null) EmptyState("找不到这笔待扣订单", "可返回列表查看当前账本。")
        else key(orderId) { DeferredDetail(data, order, balances.getValue(order.id), today, busy,
            settings.deferredReminderAllowed, platform::requestDeferredReminderPermission, select,
            onEntry = { controller.finance.open("账单详情", it) }) }
        return
    }
    var history by remember { mutableStateOf(false) }
    val orders = remember(data, balances, ledgerIds, history) {
        data.deferredOrders.filter { (ledgerIds.isEmpty() || it.ledgerId in ledgerIds) &&
            (history || balances.getValue(it.id).remainingMinor > 0) }
            .sortedWith(compareBy<DeferredOrder> { balances.getValue(it.id).remainingMinor == 0L }
                .thenBy { it.dueDate ?: "9999" }.thenByDescending { it.orderedOn }.thenBy { it.id })
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!history, { history = false }, label = { Text("待核对") })
                FilterChip(history, { history = true }, label = { Text("全部订单") })
            }
        }
        if (orders.isEmpty()) item { EmptyState(if (history) "暂无跟踪订单" else "目前没有待扣款", "在先用后付订单上点小猫，选择「跟踪这笔订单」。") }
        items(orders, key = { it.id }) { order ->
            val balance = balances.getValue(order.id)
            DashboardCard {
                BusinessRecordRow(order.displayName, listOfNotNull(balance.status.label(),
                    order.dueDate?.let { "预计 $it" } ?: "下单 ${order.orderedOn}",
                    data.ledgers.find { it.id == order.ledgerId }?.name).joinToString(" · "),
                    if (balance.remainingMinor > 0) balance.remainingMinor else balance.chargedMinor) { open(order.id) }
            }
        }
    }
}

@Composable private fun TrackOrderDialog(
    data: LedgerState, draft: DeferredCaptureDraft, ledgerIds: Set<String>, today: String, busy: Boolean,
    allowed: Boolean, authorize: () -> Unit, newId: () -> String, onDismiss: () -> Unit, onExisting: (String) -> Unit, onTrack: (DeferredOrder) -> Unit,
) {
    val id = remember { newId() }
    val ledgers = data.ledgers.filterNot { it.archived }
    var ledger by remember { mutableStateOf(ledgers.firstOrNull { it.id in ledgerIds }?.id ?: ledgers.firstOrNull()?.id) }
    var amount by remember { mutableStateOf(draft.expectedMinor?.let(Money::format).orEmpty()) }
    var merchant by remember { mutableStateOf(draft.merchant.orEmpty()) }
    var ordered by remember { mutableStateOf(draft.orderedDate) }
    var due by remember { mutableStateOf(draft.dueDate) }
    var remind by remember { mutableStateOf(false) }
    val minor = runCatching { Money.parse(amount) }.getOrNull()
    val similar = remember(data, ledger, minor, ordered, merchant) {
        data.deferredOrders.filter { it.ledgerId == ledger && it.expectedMinor == minor && it.orderedOn == ordered &&
            (merchant.isBlank() || it.merchant == null || it.merchant == merchant.trim()) }
    }
    var separate by remember(similar) { mutableStateOf(false) }
    val valid = (similar.isEmpty() || separate) && minor != null && ledger != null && ordered?.let { it <= today && (due == null || due!! >= it) } == true
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("跟踪这笔订单") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("扣款发生后再计入实际支出。", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(amount, { amount = it.take(12) }, label = { Text("预计扣款金额（元）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(merchant, { merchant = it.take(80) }, label = { Text("商家（选填）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            NotificationPicker("账本", ledgers.map { it.id to it.name }, ledger) { ledger = it }
            OrderDateRow("下单日期", ordered, today, latest = today) { ordered = it }
            if (ordered == null) Text("请核对原订单的下单日期。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (similar.isNotEmpty()) {
                Text("可能已经跟踪过", style = MaterialTheme.typography.titleSmall)
                similar.forEach { match ->
                    TextButton(enabled = !busy, onClick = { onExisting(match.id) }) {
                        Text("查看 · ${match.displayName} · ${match.dueDate ?: match.orderedOn}")
                    }
                }
                FilterChip(separate, { separate = !separate }, label = { Text("已核实，这是另一张订单") })
            }
            draft.countdown?.let { Text("截图中的倒计时 · $it", style = MaterialTheme.typography.bodySmall) }
            ReminderFields(ordered, today, due, remind, allowed, authorize, { due = it; if (it == null) remind = false }, { remind = it })
        }
    }, confirmButton = { Button(enabled = valid && !busy, onClick = {
        onTrack(DeferredOrder(id, requireNotNull(ledger), requireNotNull(minor), requireNotNull(ordered), merchant.trim().ifBlank { null },
            draft.platform, draft.orderReference, draft.accountScope, draft.fingerprint, draft.countdown, due, remind))
    }) { Text("跟踪这笔订单") } }, dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } })
}

@Composable private fun ReminderFields(ordered: String?, today: String, due: String?, remind: Boolean, allowed: Boolean,
                                      authorize: () -> Unit, setDate: (String?) -> Unit, setRemind: (Boolean) -> Unit) {
    OrderDateRow("预计扣款日", due, today, earliest = ordered, optional = true, change = setDate)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("到期提醒我核对", Modifier.weight(1f))
        Switch(remind, setRemind, enabled = due != null, modifier = Modifier.semantics { contentDescription = "到期提醒开关" })
    }
    if (due != null && ordered != null && due < ordered)
        Text("预计扣款日早于下单日期，请重新选择。", color = MaterialTheme.colorScheme.error)
    if (remind && !allowed) TextButton(onClick = authorize) { Text("开启系统通知以接收到期提醒") }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun OrderDateRow(title: String, date: String?, today: String, earliest: String? = null,
                                      latest: String? = null, optional: Boolean = false, change: (String?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    TextButton(onClick = { choosing = true }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title); Text(date ?: if (optional) "未设置" else "选择日期")
        }
    }
    if (choosing) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = date?.let(::dateToUtcMillis),
            initialDisplayedMonthMillis = dateToUtcMillis(date ?: today), yearRange = 1..9999)
        val selected = picker.selectedDateMillis?.let(::utcMillisToDate)
        DatePickerDialog(onDismissRequest = { choosing = false }, confirmButton = {
            TextButton(enabled = selected != null && (earliest == null || selected >= earliest) && (latest == null || selected <= latest),
                onClick = { change(selected); choosing = false }) { Text("选用日期") }
        }, dismissButton = {
            Row {
                if (optional) TextButton(onClick = { change(null); choosing = false }) { Text("清除") }
                TextButton(onClick = { choosing = false }) { Text("取消") }
            }
        }) { DatePicker(picker, title = { Text(title, Modifier.padding(start = 24.dp, top = 16.dp)) }) }
    }
}

@Composable private fun DeferredDetail(
    data: LedgerState, order: DeferredOrder, balance: DeferredBalance, today: String, busy: Boolean,
    allowed: Boolean, authorize: () -> Unit, apply: (DeferredAction, (List<String>) -> Unit) -> Unit, onEntry: (String) -> Unit,
) {
    var editReminder by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf(false) }
    var cancel by remember { mutableStateOf(false) }
    val linked = remember(data, order.id) { data.deferredLinks.filter { it.orderId == order.id }.mapTo(mutableSetOf()) { it.entryId } }
    val activity = remember(data, linked) {
        val unrecorded = data.entryDetails.filterNot { it.recorded }.mapTo(mutableSetOf()) { it.entryId }
        data.entries.filter { it.active && it.id !in unrecorded && (it.id in linked || it.parentExpenseId in linked) }
            .sortedByDescending { it.occurrence }
    }
    val writable = !busy && data.ledgers.any { it.id == order.ledgerId && !it.archived } && balance.remainingMinor > 0
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { DashboardCard {
            CardHeading(order.displayName, balance.status.label())
            DetailFact("预计扣款", "¥${Money.format(order.expectedMinor)}")
            DetailFact("已扣款", "¥${Money.format(balance.chargedMinor)}")
            if (balance.refundedMinor > 0) DetailFact("已退款", "¥${Money.format(balance.refundedMinor)}")
            DetailFact("剩余待核", "¥${Money.format(balance.remainingMinor)}")
        } }
        item { DashboardCard {
            DetailFact("下单日期", order.orderedOn)
            DetailFact("账本", data.ledgers.find { it.id == order.ledgerId }?.name.orEmpty())
            order.platform?.let { DetailFact("平台", it) }
            order.countdown?.let { DetailFact("原图倒计时", it) }
            DetailFact("预计扣款日", order.dueDate ?: "未设置")
            if (balance.remainingMinor > 0) {
                DetailFact("到期提醒", if (!order.remind) "关闭" else if (allowed) "已开启" else "系统通知未开启")
                TextButton(enabled = writable, onClick = { editReminder = true }) { Text("设置扣款日与提醒") }
                if (order.remind && !allowed) TextButton(onClick = authorize) { Text("开启系统通知") }
            }
            order.cancelledOn?.let { DetailFact("关闭日期", it) }
        } }
        item { DashboardCard {
            CardHeading("实际流水", "${activity.size} 笔")
            if (activity.isEmpty()) Text("还没有关联扣款。", style = MaterialTheme.typography.bodySmall)
            activity.forEach { entry ->
                BusinessRecordRow(if (entry.kind == EntryKind.REFUND) "退款" else "实际扣款",
                    listOf(entry.occurrence.replace('T', ' '), entry.note).filter { it.isNotBlank() }.joinToString(" · "),
                    entry.amountMinor) { onEntry(entry.id) }
            }
            if (writable) OutlinedButton(onClick = { link = true }) { Text("关联已记支出") }
        } }
        if (writable) item { TextButton(onClick = { cancel = true }) { Text("关闭剩余待扣") } }
    }
    if (editReminder) {
        var due by remember { mutableStateOf(order.dueDate) }
        var remind by remember { mutableStateOf(order.remind) }
        AlertDialog(onDismissRequest = { editReminder = false }, title = { Text("扣款日与提醒") }, text = {
            Column { ReminderFields(order.orderedOn, today, due, remind, allowed, authorize, {
                due = it; if (it == null) remind = false
            }, { remind = it }) }
        }, confirmButton = { TextButton(enabled = !busy && (due == null || due!! >= order.orderedOn),
            onClick = { apply(DeferredAction.SetReminder(order.id, due, remind)) { editReminder = false } }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { editReminder = false }) { Text("取消") } })
    }
    if (cancel) {
        var closedOn by remember { mutableStateOf<String?>(today) }
        val earliest = activity.filter { it.kind == EntryKind.EXPENSE }.maxOfOrNull { it.localDate } ?: order.orderedOn
        AlertDialog(onDismissRequest = { cancel = false }, title = { Text("关闭剩余待扣？") }, text = { Column {
            Text("从关闭日期起停止提醒和待扣统计。已发生的扣款仍保留在账本中。")
            OrderDateRow("关闭日期", closedOn, today, earliest = earliest, latest = today) { closedOn = it }
        } }, confirmButton = { TextButton(enabled = !busy && closedOn != null && closedOn!! in earliest..today, onClick = {
            apply(DeferredAction.Cancel(order.id, requireNotNull(closedOn))) { cancel = false }
        }) { Text("确认关闭") } }, dismissButton = { TextButton(onClick = { cancel = false }) { Text("返回") } })
    }
    if (link) {
        val expenses = remember(data, order) {
            val assigned = data.deferredLinks.mapTo(mutableSetOf()) { it.entryId }
            val unrecorded = data.entryDetails.filterNot { it.recorded }.mapTo(mutableSetOf()) { it.entryId }
            data.entries.filter { it.active && it.ledgerId == order.ledgerId && it.kind == EntryKind.EXPENSE &&
                it.id !in assigned && it.id !in unrecorded && it.localDate in order.orderedOn..today }.sortedByDescending { it.occurrence }
        }
        var selected by remember(data.contentVersion) { mutableStateOf<String?>(null) }
        var finish by remember(selected) { mutableStateOf(false) }
        val entry = expenses.find { it.id == selected }
        AlertDialog(onDismissRequest = { link = false }, title = { Text("关联已记支出") }, text = { Column {
            Text("选择这张订单实际扣款的流水。确认关联后沿用这笔支出。")
            NotificationPicker("实际扣款", expenses.map { it.id to "${it.occurrence.replace('T', ' ')} · ¥${Money.format(it.amountMinor)} ${it.note}" }, selected) { selected = it }
            if (expenses.isEmpty()) Text("本账本没有可关联的支出。", style = MaterialTheme.typography.bodySmall)
            if (entry != null && entry.amountMinor < balance.remainingMinor) FinalDebitSwitch(finish) { finish = it }
        } }, confirmButton = { TextButton(enabled = !busy && entry != null, onClick = {
            apply(DeferredAction.LinkExisting(order.id, requireNotNull(entry).id, finish)) { link = false }
        }) { Text("确认关联") } }, dismissButton = { TextButton(onClick = { link = false }) { Text("取消") } })
    }
}

@Composable private fun FinalDebitSwitch(finish: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("这笔是最后一次扣款", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(finish, change)
    }
}

@Composable internal fun DeferredMatchPicker(data: LedgerState, matches: List<DeferredOrder>, amount: Long?,
                                             selected: String?, reviewed: Boolean, finish: Boolean, change: (String?, Boolean) -> Unit) {
    if (matches.isEmpty()) return
    val balances = remember(data, matches) { data.deferredBalances() }
    Text("这笔支出对应哪张订单？", style = MaterialTheme.typography.titleSmall)
    val other = ""
    val grouped = matches.groupBy { order ->
        listOfNotNull(order.merchant, order.platform, "${order.orderedOn} 下单",
            order.dueDate?.let { "预计 $it" }, "预计 ¥${Money.format(order.expectedMinor)}",
            "剩余 ¥${Money.format(balances.getValue(order.id).remainingMinor)}").joinToString(" · ")
    }
    val ambiguous = grouped.values.any { it.size > 1 }
    val options = grouped.mapNotNull { (label, orders) -> orders.singleOrNull()?.let { it.id to label } }
    if (ambiguous) Text("有多张订单的可见信息完全相同。可以先保存支出，核实后从订单详情关联。", style = MaterialTheme.typography.bodySmall)
    NotificationPicker("先用后付订单", options + (other to if (ambiguous) "先不关联订单" else "另一笔消费"),
        selected ?: other.takeIf { reviewed }) { change(it.ifEmpty { null }, false) }
    val balance = balances[selected]
    if (balance != null) {
        Text("预计 ¥${Money.format(balance.expectedMinor)} · 已扣 ¥${Money.format(balance.chargedMinor)} · 剩余 ¥${Money.format(balance.remainingMinor)}",
            style = MaterialTheme.typography.bodySmall)
        if (amount != null && amount < balance.remainingMinor) FinalDebitSwitch(finish) { change(selected, it) }
    }
}

@Composable internal fun DeferredPeriodCard(data: LedgerState, scope: QueryScope, today: String,
                                           onPeriod: (DateRange) -> Unit, onOrder: (String) -> Unit) {
    val asOf = minOf(today, scope.endDate)
    val rows = remember(data, asOf, scope.ledgerIds) {
        val balances = data.deferredBalances(asOf)
        data.deferredOrders.filter { (scope.ledgerIds.isEmpty() || it.ledgerId in scope.ledgerIds) && it.orderedOn <= asOf }
            .map { it to balances.getValue(it.id).remainingMinor }.filter { it.second > 0 }.sortedBy { it.first.orderedOn }
    }
    var expanded by remember(scope, rows) { mutableStateOf(false) }
    DashboardCard {
        CardHeading("期末待扣款", "单列展示，实际扣款按发生日期计入支出。")
        DateRangeSelector(scope.startDate, scope.endDate, today, onPeriod)
        if (scope.startDate > today) {
            Text("所选区间尚未开始。", style = MaterialTheme.typography.bodySmall)
            return@DashboardCard
        }
        Text("截至 $asOf · ${rows.size} 笔", style = MaterialTheme.typography.bodySmall)
        FinanceAmount(rows.fold(0L) { sum, row -> Money.add(sum, row.second) }, large = true)
        if (rows.isNotEmpty()) TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起订单" else "查看期末待扣明细") }
        if (expanded) rows.forEach { (order, remaining) ->
            BusinessRecordRow(order.displayName, "${order.orderedOn} 下单", remaining) { onOrder(order.id) }
        }
    }
}
