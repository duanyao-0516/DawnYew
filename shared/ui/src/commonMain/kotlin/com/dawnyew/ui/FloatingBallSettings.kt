package com.dawnyew.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import com.dawnyew.presentation.FloatingBallStyle
import kotlin.math.roundToInt
import com.dawnyew.ui.resources.Res
import com.dawnyew.ui.resources.floating_cat
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun FloatingBallSettings(style: FloatingBallStyle, update: ((FloatingBallStyle) -> FloatingBallStyle) -> Unit) {
    var exactHeight by rememberSaveable { mutableStateOf<String?>(null) }
    exactHeight?.let { text ->
        val value = text.takeIf { it.matches(Regex("\\d{1,3}(?:[.]\\d)?")) }?.toFloatOrNull()?.takeIf { it in 0f..100f }
        AlertDialog(onDismissRequest = { exactHeight = null }, title = { Text("停靠高度") }, text = {
            OutlinedTextField(value = text, onValueChange = { exactHeight = it.take(5) }, label = { Text("距可移动区域顶部（%）") },
                supportingText = { Text("可输入 0 至 100，保留一位小数。") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }, confirmButton = {
            TextButton(enabled = value != null, onClick = {
                value?.let { percent -> update { it.copy(verticalFraction = percent / 100f) } }
                exactHeight = null
            }) { Text("确定") }
        }, dismissButton = { TextButton(onClick = { exactHeight = null }) { Text("取消") } })
    }
    SettingsSection("悬浮球外观与操作") {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            val preview: @Composable () -> Unit = {
                FloatingBallPreview(style) { right, height -> update { it.copy(onRight = right, verticalFraction = height) } }
            }
            val controls: @Composable () -> Unit = {
                BallSlider("半径", "${formatTenths((style.radiusDp * 10).roundToInt())} dp", style.radiusDp,
                    FloatingBallStyle.MIN_RADIUS_DP..FloatingBallStyle.MAX_RADIUS_DP, steps = 39) { radius ->
                    update { it.copy(radiusDp = radius) }
                }
                BallSlider("贴边不透明度", percentage(style.opacity), style.opacity, 0f..1f, steps = 99) { opacity ->
                    update { it.copy(opacity = opacity) }
                }
                BallSlider("贴边展示比例", percentage(style.visibleFraction), style.visibleFraction,
                    FloatingBallStyle.MIN_VISIBLE_FRACTION..1f, steps = 74) { fraction ->
                    update { it.copy(visibleFraction = fraction) }
                }
                BallSlider("停靠高度", percentage(style.verticalFraction), style.verticalFraction, 0f..1f, steps = 999,
                    editValue = { exactHeight = percentage(style.verticalFraction).removeSuffix("%") }) { height ->
                    update { it.copy(verticalFraction = height) }
                }
            }
            if (maxWidth < 290.dp || LocalDensity.current.fontScale > 1.35f) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) { preview(); controls() }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    preview()
                    Column(Modifier.weight(1f)) { controls() }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("停靠方向", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            for ((right, label) in listOf(false to "左侧", true to "右侧")) {
                FilterChip(selected = style.onRight == right, onClick = { update { it.copy(onRight = right) } }, label = { Text(label) })
            }
        }
        Text("拖动预览可调整位置。展示 50% 时小猫露出一半，100% 时整只可见。", Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (style.opacity == 0f) {
            Text("贴边时完全透明，仍可点按。打开此设置或点常驻通知，可调高不透明度。", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SettingsDivider()
        SettingItem("点两次截屏", "第一次点按展开悬浮球，再点一次截屏。关闭后点按一次即可截屏。",
            onClick = { update { it.copy(expandBeforeCapture = !it.expandBeforeCapture) } }, trailing = {
                CompactFinanceSwitch(style.expandBeforeCapture, { on -> update { it.copy(expandBeforeCapture = on) } },
                    modifier = Modifier.semantics { contentDescription = "点两次截屏" })
            })
        SettingsDivider()
        SettingItem("沉浸式全屏时隐藏", "隐藏系统栏的全屏应用可自动收起悬浮球，退出后恢复。其他场景可从常驻通知暂停或恢复。",
            onClick = { update { it.copy(hideWhenFullscreen = !it.hideWhenFullscreen) } }, trailing = {
                CompactFinanceSwitch(style.hideWhenFullscreen, { on -> update { it.copy(hideWhenFullscreen = on) } },
                    modifier = Modifier.semantics { contentDescription = "沉浸式全屏时隐藏" })
            })
    }
}

private fun percentage(value: Float): String {
    return formatTenths((value * 1000).roundToInt()) + "%"
}

private fun formatTenths(value: Int) = if (value % 10 == 0) "${value / 10}" else "${value / 10}.${value % 10}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BallSlider(label: String, formatted: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int,
                       editValue: (() -> Unit)? = null, change: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        val action = if (editValue == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "输入精确高度", onClick = editValue)
        Text(formatted, action, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
    Slider(value = value, onValueChange = change, valueRange = range, steps = steps,
        track = { state -> SliderDefaults.Track(state, drawTick = { _, _ -> }) },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label })
}

@Composable
private fun FloatingBallPreview(style: FloatingBallStyle, move: (Boolean, Float) -> Unit) {
    val currentMove by rememberUpdatedState(move)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Box(Modifier.size(104.dp, 206.dp).clip(shape).background(colors.surfaceContainerLow).border(1.dp, colors.outlineVariant, shape)
        .semantics { contentDescription = "悬浮球位置预览，${if (style.onRight) "右侧" else "左侧"}，距顶部${percentage(style.verticalFraction)}" }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                // The fraction applies to the available travel of the 48 dp touch target.
                val margin = 24.dp.toPx()
                fun place(point: Offset) {
                    val height = ((point.y - margin) / (size.height - 2 * margin).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    currentMove(point.x >= size.width / 2f, (height * 1000).roundToInt() / 1000f)
                }
                down.consume()
                place(down.position)
                do {
                    val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (point.isConsumed) break
                    point.consume()
                    place(point.position)
                } while (point.pressed)
            }
        }) {
        Canvas(Modifier.fillMaxSize()) {
            drawLine(colors.outlineVariant, Offset(size.width * .42f, 7.dp.toPx()), Offset(size.width * .58f, 7.dp.toPx()),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            val inset = 10.dp.toPx()
            drawRoundRect(colors.surface, Offset(inset, 30.dp.toPx()), Size(size.width - 2 * inset, 104.dp.toPx()), CornerRadius(8.dp.toPx()))
            for (row in 0..2) {
                val y = (50 + 30 * row).dp.toPx()
                drawLine(colors.outlineVariant, Offset(18.dp.toPx(), y), Offset(size.width * .65f, y), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            }
            drawLine(colors.outlineVariant, Offset(size.width * .35f, size.height - 6.dp.toPx()), Offset(size.width * .65f, size.height - 6.dp.toPx()),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
        val sticker = painterResource(Res.drawable.floating_cat)
        Canvas(Modifier.fillMaxSize().alpha(style.opacity)) {
            val side = (style.radiusDp * 2).dp.toPx()
            val exposed = side * style.visibleFraction
            val inset = (style.touchSizeDp / 2).dp.toPx()
            val y = inset + style.verticalFraction * (size.height - 2 * inset)
            withTransform({
                translate(if (style.onRight) size.width - exposed else exposed, y - side / 2)
                if (!style.onRight) scale(-1f, 1f, Offset.Zero)
            }) { with(sticker) { draw(Size(side, side)) } }
        }
    }
}
