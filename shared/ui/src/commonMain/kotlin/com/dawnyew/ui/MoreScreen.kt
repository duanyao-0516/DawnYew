package com.dawnyew.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dawnyew.core.PanelCatalog
import com.dawnyew.core.PanelSurface

private val utilityEntries = listOf(
    "调色盘" to "RGB、十六进制色值与点选颜色",
    "尺子" to "双侧厘米刻度，支持实物校准",
    "噪音测量" to "本机麦克风声级与参考校准",
    "做个决定" to "添加选项，随机选出一个",
    "石头剪刀布" to "双人对坐，同时揭晓",
    "MBTI 测试" to "93题，离线查看类型与维度得分",
    "SBTI 测试" to "31–32题，离线查看娱乐人格与十五维评分",
)

@Composable internal fun MorePage(summaries: Map<String, String> = emptyMap(), onOpen: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Text("往来管理", style = MaterialTheme.typography.titleMedium) }
        item { FeatureGrid(listOf("借入", "借出", "报销", "往来").map { it to summaries[it] }, onOpen = onOpen) }
        item { Text("计划与工具", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.titleMedium) }
        item {
            FeatureGrid(
                listOf(
                    "周期" to summaries["周期"],
                    "待扣款" to "先用后付订单",
                    "预算" to summaries["预算"],
                    "存钱" to summaries["存钱"],
                    "主页面板" to "${PanelCatalog.definitions(PanelSurface.HOME).size} 个可选面板",
                    "统计面板" to "${PanelCatalog.definitions(PanelSurface.STATISTICS).size} 个可选面板",
                    "工具箱" to "日常实用工具",
                ),
                onOpen = onOpen,
            )
        }
    }
}

@Composable internal fun ToolboxPage(onOpen: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp)) {
        item { SettingsSection {
            utilityEntries.forEachIndexed { index, (title, description) ->
                if (index > 0) SettingsDivider()
                SettingItem(title, description, onClick = { onOpen(title) })
            }
        } }
    }
}
