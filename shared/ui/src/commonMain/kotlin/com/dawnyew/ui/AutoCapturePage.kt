package com.dawnyew.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.dawnyew.presentation.CapturePlatform
import com.dawnyew.presentation.FloatingNotificationKind
import com.dawnyew.presentation.FloatingWindowState

@Composable internal fun AutoCapturePage(platform: CapturePlatform, onChooseImage: () -> Unit, openNotificationBooking: (() -> Unit)? = null) {
    val state by platform.state.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsSection("悬浮记账") {
            SettingItem("显示悬浮球", if (state.floatingBallStyle.expandBeforeCapture) "点按展开，再点截屏。拖动可调整停靠位置。" else "点按截屏，拖动可调整停靠位置。",
                onClick = { platform.setFloatingCapture(!state.floatingEnabled) }, trailing = {
                    CompactFinanceSwitch(state.floatingEnabled, platform::setFloatingCapture, modifier = Modifier.semantics { contentDescription = "全局悬浮记账开关" })
                })
            if (state.floatingEnabled) {
                SettingsDivider()
                val windowStatus = when (state.floatingWindowState) {
                    FloatingWindowState.OFF -> "已关闭"
                    FloatingWindowState.PAUSED -> "已手动暂停"
                    FloatingWindowState.FULLSCREEN_HIDDEN -> "全屏期间已隐藏"
                    FloatingWindowState.PERMISSION_REQUIRED -> "需要无障碍授权"
                    FloatingWindowState.WAITING_FOR_SERVICE -> "等待系统连接"
                    FloatingWindowState.LOCKED -> "息屏或锁屏，已暂停"
                    FloatingWindowState.WAITING_FOR_WINDOW -> "窗口尚未显示"
                    FloatingWindowState.BALL_VISIBLE -> "悬浮球已显示"
                    FloatingWindowState.PROCESSING -> "正在处理截图"
                    FloatingWindowState.REVIEW_VISIBLE -> "核对面板已显示"
                }
                SettingItem("悬浮窗口状态", state.floatingMessage ?: "锁屏时暂停，解锁后恢复。点此检查截屏与通知权限。",
                    value = windowStatus, onClick = platform::checkFloatingConnection)
                SettingsDivider()
                val paused = state.floatingWindowState == FloatingWindowState.PAUSED
                SettingItem(if (paused) "恢复悬浮球" else "暂停悬浮球",
                    if (paused) "按当前设置重新显示悬浮球。" else "暂时收起悬浮球，可在此恢复。",
                    onClick = { platform.setFloatingPaused(!paused) })
            }
            SettingsDivider()
            SettingItem("添加截屏记账按钮", "可放在下拉快捷设置中，和静音按钮放在一起。小猫没出现时，点它并确认系统截屏授权，即可识别当前页面。",
                value = if (state.screenTileAdded) "已添加" else "添加", onClick = { platform.requestTile(false) })
            if (state.floatingWindowState == FloatingWindowState.WAITING_FOR_SERVICE) {
                SettingsText("授权已开启，系统正在连接", "可先用下拉的「截屏记账」。若一直未恢复，点「悬浮窗口状态」可直接进入系统设置，重新开启本版本的悬浮记账服务。")
            }
            SettingsDivider()
            SettingItem("高置信账单自动保存", "仅当成功状态、收支与交易时间清晰，且金额与标明人民币的实收或实付金额一致，才可自动保存。结果通知需设为高重要性，保存后可从通知撤销。",
                onClick = { platform.setFloatingAutoBook(!state.floatingAutoBook) }, trailing = {
                    CompactFinanceSwitch(state.floatingAutoBook, platform::setFloatingAutoBook)
                })
            SettingsDivider()
            SettingsText("核对账单", "截图仅在手机内存中离线处理。收到待核对通知后可查看、修改或确认账目；金额或收支不明确时需手动补全。")
        }
        if (openNotificationBooking != null) SettingsSection("通知记账") {
            SettingItem("通知账单", "选择支付宝、银行或短信通知来源，核对到账和扣款。", onClick = openNotificationBooking)
        }
        FloatingBallSettings(state.floatingBallStyle, platform::updateFloatingBallStyle)
        SettingsSection("后台与通知") {
            val statusLabel = when {
                !state.floatingEnabled -> "浮球已关闭"
                !state.floatingStatusNotificationAllowed -> "系统通知已关闭"
                state.floatingStatusNotificationPosted -> "已发布"
                state.floatingStatusNotificationHidden -> "已手动隐藏"
                else -> "尚未发布"
            }
            SettingItem("常驻通知", "划掉这条静默通知后，悬浮球仍可使用。再次开启悬浮球会恢复通知。",
                value = statusLabel, onClick = { platform.openFloatingNotificationSettings(FloatingNotificationKind.SERVICE) })
            if (state.floatingEnabled && state.floatingStatusNotificationAllowed && !state.floatingStatusNotificationPosted) {
                SettingsDivider()
                SettingItem("重新显示通知", "在通知栏显示悬浮球的暂停、恢复和关闭操作。", onClick = platform::restoreFloatingStatusNotification)
            }
            SettingsDivider()
            SettingItem("状态通知权限", "管理系统通知权限和「悬浮球运行状态」渠道。",
                value = if (state.floatingStatusNotificationAllowed) "已允许" else "去开启",
                onClick = { platform.openFloatingNotificationSettings(FloatingNotificationKind.SERVICE) })
            SettingsDivider()
            SettingItem("待核对提醒", "允许弹出通知后，可直接从通知确认或打开面板修改。免打扰和系统通知设置会影响弹出。", value = state.floatingAlertStatus,
                onClick = { platform.openFloatingNotificationSettings(FloatingNotificationKind.REVIEW) })
            SettingsDivider()
            SettingItem("自动入账结果", "频道关闭或降为普通提醒时，每笔账单都需核对。免打扰与系统设置会影响提醒方式。",
                value = state.floatingAutoResultStatus, onClick = { platform.openFloatingNotificationSettings(FloatingNotificationKind.AUTOMATIC_RESULTS) })
            SettingsDivider()
            SettingItem("后台保护", when {
                state.floatingProtectionRunning -> "正在运行。在支持划除的系统上，划掉状态通知会结束保护。"
                state.floatingProtectionNeedsResume -> "系统已停止服务。点此恢复，或关闭右侧开关。"
                state.floatingProtectionEnabled -> "已开启，恢复悬浮球后继续保护。"
                else -> "使用一条静默通知维持悬浮记账，可在此关闭。"
            }, onClick = { platform.setFloatingProtection(state.floatingProtectionNeedsResume || !state.floatingProtectionEnabled) }, trailing = {
                CompactFinanceSwitch(state.floatingProtectionEnabled, platform::setFloatingProtection, modifier = Modifier.semantics { contentDescription = "后台保护开关" })
            })
            SettingsDivider()
            SettingItem("后台运行设置", "重启解锁后系统会重新连接已授权服务。若手机限制后台，可在系统设置中允许本应用自启动、调整耗电限制。", onClick = platform::openAppSettings)
        }
        SettingsSection("自动记账") {
            SettingItem("识别新系统截图", "开启后使用系统截图快捷键。识别结果通过通知打开核对；启用应用锁时，解锁后才读取图片。",
                onClick = { platform.setAutomaticCapture(!state.automaticRunning) }, trailing = {
                    CompactFinanceSwitch(state.automaticRunning, platform::setAutomaticCapture, modifier = Modifier.semantics { contentDescription = "自动识别截图开关" })
                })
            SettingsDivider()
            SettingItem("添加自动记账开关", "从通知栏直接开启或停止截图监听", value = if (state.automaticTileAdded) "已添加" else "添加", onClick = { platform.requestTile(true) })
            SettingsDivider()
            SettingItem("系统权限", "${if (state.mediaPermission) "照片已允许" else "需要允许读取全部照片"} · ${if (state.notificationPermission) "通知已允许" else "需要允许通知"}", onClick = platform::openAppSettings)
            SettingsText("运行状态", when {
                state.automaticPaused -> "等待解锁后继续；不会读取锁定状态下的图片。"
                state.automaticRunning -> "正在监听新截图，可随时从本页或运行通知停止。"
                else -> "未开启。只有主动开启后才监听新截图，不扫描历史照片。"
            })
        }
        SettingsSection("识图记账") {
            SettingItem("选择本地截图", "也可以在系统截图预览或相册中点分享，选择 DawnYew。", onClick = onChooseImage)
        }
        state.message?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(12.dp))
    }
}
