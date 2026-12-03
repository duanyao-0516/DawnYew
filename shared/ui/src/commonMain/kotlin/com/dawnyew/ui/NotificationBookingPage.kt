package com.dawnyew.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dawnyew.core.*
import com.dawnyew.presentation.AppController

internal fun NotificationMoneyAction.label(): String = when (this) {
    NotificationMoneyAction.PAYMENT -> "扣款"
    NotificationMoneyAction.RECEIPT -> "到账"
    NotificationMoneyAction.REFUND -> "退款"
    NotificationMoneyAction.TRANSFER -> "转账"
    NotificationMoneyAction.REPAYMENT -> "还款"
}

internal fun NotificationEvidence.sourceLabel() = when (source) {
    NotificationSource.ALIPAY -> "支付宝"
    NotificationSource.WECHAT -> "微信支付"
    NotificationSource.BANK -> "银行 App"
    NotificationSource.SMS -> "短信通知"
}

internal fun NotificationEvidence.summary() = listOfNotNull(
    sourceLabel(), merchant, accountTail?.let { "尾号 $it" }, occurrence?.replace('T', ' ') ?: "未提供交易时间"
).joinToString(" · ")

@Composable
fun NotificationBookingPage(data: LedgerState, controller: AppController, sourceSettings: @Composable () -> Unit) {
    val state by controller.ui.collectAsState()
    val pendingOperation by controller.pendingOperation.collectAsState()
    val busy = state.busy || pendingOperation != null
    var reviewing by remember(data.datasetId) { mutableStateOf<String?>(null) }
    var showHistory by remember(data.datasetId) { mutableStateOf(false) }
    val pending = remember(data.notificationCandidates) { data.notificationCandidates.filter { it.status == NotificationCandidateStatus.PENDING }.asReversed() }
    val booked = remember(data.notificationCandidates) { data.notificationCandidates.filter { it.status == NotificationCandidateStatus.BOOKED }.asReversed() }
    val active = pending.firstOrNull { it.id == reviewing }
    if (active != null) {
        key(active.id) {
            NotificationReview(data, active, controller.environment.localNow(), busy, onDismiss = { reviewing = null }) { action, orderId, finish ->
                controller.reviewNotificationWithOrder(data.datasetId, data.contentVersion, action, orderId, finish) { ids ->
                    if (action is NotificationAction.Merge) reviewing = ids.firstOrNull()
                    if (action is NotificationAction.Book || action is NotificationAction.Link || action is NotificationAction.Ignore) reviewing = null
                }
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            SettingsSection("待核对 · ${pending.size}") {
                if (pending.isEmpty()) SettingsText("暂无待核对通知", "选好来源后，符合条件的扣款和到账通知会出现在这里。")
            }
        }
        items(pending, key = { it.id }) { candidate ->
            val evidence = candidate.evidence.first()
            Surface(shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                SettingItem("${evidence.action.label()}　¥${Money.format(evidence.amountMinor)}",
                    evidence.summary() + if (candidate.evidence.size > 1) " · ${candidate.evidence.size} 条来源" else "",
                    value = "核对", enabled = !busy, onClick = { reviewing = candidate.id })
            }
        }
        item { sourceSettings() }
        if (booked.isNotEmpty()) {
            item { SettingsSection("已处理") { SettingItem("已关联账目", value = if (showHistory) "收起" else "${booked.size} 笔", onClick = { showHistory = !showHistory }) } }
            if (showHistory) items(booked, key = { it.id }) { candidate ->
                val entry = candidate.entryId?.let { id -> data.entries.find { it.id == id } }
                val transfer = candidate.transferId?.let { id -> data.transfers.find { it.id == id } }
                val evidence = candidate.evidence.first()
                val exists = entry?.active == true || transfer?.active == true
                SettingItem("${evidence.action.label()}　¥${Money.format(entry?.amountMinor ?: transfer?.amountMinor ?: evidence.amountMinor)}",
                    evidence.summary(), value = if (exists) "查看账目" else "已移除",
                    enabled = exists, onClick = {
                        if (entry != null) controller.finance.open("账单详情", entry.id)
                        else if (transfer != null) controller.finance.open("转账详情", transfer.id)
                    })
            }
        }
    }
}

@Composable
internal fun NotificationPicker(title: String, options: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(title)
            Text(options.firstOrNull { it.first == selected }?.second ?: "请选择", modifier = Modifier.widthIn(max = 200.dp))
        }
    }
    if (open) {
        var search by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(title) }, text = {
            Column {
                if (options.size > 12) OutlinedTextField(search, { search = it }, label = { Text("搜索") }, singleLine = true)
                if (options.isEmpty()) Text("当前账本没有可选项目")
                LazyColumn(Modifier.heightIn(max = 350.dp)) {
                    items(options.filter { it.second.contains(search, ignoreCase = true) }, key = { it.first }) { (id, name) ->
                        Row(Modifier.fillMaxWidth().clickable { onSelect(id); open = false }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected == id, onClick = null)
                            Spacer(Modifier.width(8.dp)); Text(name)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { open = false }) { Text("关闭") } })
    }
}
