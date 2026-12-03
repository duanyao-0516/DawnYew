package com.dawnyew.app.notificationbooking

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.dawnyew.core.NotificationSource
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NotificationSourceSettings(activity: FragmentActivity) {
    val sources = remember(activity) { NotificationBookingSources(activity) }
    val revision by NotificationBookingSignals.revision.collectAsState()
    val connected by NotificationBookingSignals.connected.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<NotificationSourceChoice?>(null) }
    val enabled = remember(refresh, revision) { sources.enabled }
    val granted = remember(refresh, revision) { sources.listenerGranted() }
    val alerted = remember(refresh, revision) { NotificationBookingAlerts.canAlert(activity) }
    val choices by produceState<List<NotificationSourceChoice>?>(null, refresh, revision) {
        value = withContext(Dispatchers.IO) { sources.choices() }
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        activity.lifecycle.addObserver(observer)
        NotificationBookingAlerts.ensureChannel(activity)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    val allowAlerts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    fun open(intent: Intent) {
        try { activity.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) { message = "请从系统设置打开 DawnYew 的通知权限。"; refresh++ }
        catch (_: SecurityException) { message = "手机未允许打开此设置，请从系统设置进入。"; refresh++ }
    }
    fun alertSettings() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !activity.getSharedPreferences("notification_permission_prompt", 0).getBoolean("attempted", false)) {
            activity.getSharedPreferences("notification_permission_prompt", 0).edit().putBoolean("attempted", true).apply()
            allowAlerts.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val global = !androidx.core.app.NotificationManagerCompat.from(activity).areNotificationsEnabled()
            open(Intent(if (global) Settings.ACTION_APP_NOTIFICATION_SETTINGS else Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, NotificationBookingAlerts.CHANNEL_ID))
        }
    }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("接收通知账单", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = { sources.setEnabled(it); refresh++ })
            }
            Text("仅处理你选中来源的交易通知，全部在手机上识别。每笔经你核对后写入账本。", style = MaterialTheme.typography.bodySmall)
            if (enabled) {
                HorizontalDivider()
                val hasSource = choices.orEmpty().any { it.verified }
                Text(when {
                    !granted -> "尚未授予通知使用权"
                    choices == null -> "正在检查通知来源…"
                    !hasSource -> "请选择并绑定通知来源"
                    connected -> "系统通知监听已连接"
                    else -> "已授权，等待系统连接"
                }, style = MaterialTheme.typography.bodyMedium)
                Text("系统授予的是通知使用权。DawnYew 先核验来源，对选中的应用解析通知，不访问短信收件箱。", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { open(sources.listenerSettingsIntent()) }) { Text(if (granted) "管理通知使用权" else "前往授权") }
                if (granted && hasSource) TextButton(onClick = {
                    NotificationBookingListener.retryActive(activity)
                    refresh++
                }) { Text(if (connected) "重新检查活动通知" else "重新连接监听") }
                TextButton(onClick = ::alertSettings) { Text(if (alerted) "管理待核对提醒" else "开启待核对提醒") }
                Text("首笔提醒后，两分钟内新到的交易静默更新。划掉提醒后仍可在本页核对。", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                Text("通知来源", style = MaterialTheme.typography.titleSmall)
                val available = choices
                if (available == null) Text("正在读取来源…", style = MaterialTheme.typography.bodySmall)
                else if (available.isEmpty()) Text("当前未找到支持的支付、银行或默认短信应用。", style = MaterialTheme.typography.bodySmall)
                available.orEmpty().forEach { choice ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(choice.label)
                            Text(when {
                                !choice.installed -> if (choice.selected) "应用已移除" else "当前系统用户未检测到此应用"
                                choice.selected && !choice.verified -> "来源身份已变更，请重新核对"
                                choice.verified -> "已绑定此安装签名"
                                else -> "未选择"
                            }, style = MaterialTheme.typography.bodySmall)
                        }
                        if (choice.installed || choice.selected) TextButton(onClick = { selected = choice }) { Text(if (choice.selected) "管理" else "选择") }
                    }
                    if (granted && choice.verified) {
                        val delivery = choice.lastDelivery
                        Text(if (delivery == null) "本次授权后尚未观察到此来源的系统通知" else {
                            val whenPosted = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(delivery.postedMillis))
                            val result = if (delivery.recognized) "已识别交易字段" else "已收到，缺少可核对的交易字段"
                            "最近系统通知 $whenPosted · $result"
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                    if (choice.verified && (choice.kind == NotificationSource.ALIPAY || choice.kind == NotificationSource.WECHAT)) {
                        TextButton(onClick = { open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, choice.packageName)) }) { Text("管理${choice.label}的系统通知") }
                    }
                }
                Text("接收后台扣款需要支付应用发布带有交易明细的系统通知。只有应用内账单、聊天或隐藏正文时，请打开支付账单后使用截图记账。", style = MaterialTheme.typography.bodySmall)
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
    selected?.let { choice ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("核对通知来源") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(choice.label, style = MaterialTheme.typography.titleMedium)
                Text(choice.packageName)
                if (choice.signingSha256.isNotEmpty()) {
                    Text("当前安装签名 · SHA-256", style = MaterialTheme.typography.labelMedium)
                    for (signature in choice.signingSha256) Text(signature, style = MaterialTheme.typography.bodySmall)
                }
                Text("确认是你信任的应用后绑定。更换签名或默认短信应用后，需要重新确认。")
            }
        }, confirmButton = {
            if (choice.installed && !choice.verified) TextButton(onClick = {
                message = if (sources.bind(choice)) null else "来源身份已变化，请重新选择。"
                refresh++; selected = null
            }) { Text("确认绑定") }
            else TextButton(onClick = { selected = null }) { Text("完成") }
        }, dismissButton = {
            TextButton(onClick = {
                if (choice.selected) sources.remove(choice.packageName)
                refresh++; selected = null
            }) { Text(if (choice.selected) "移除来源" else "取消") }
        })
    }
}
