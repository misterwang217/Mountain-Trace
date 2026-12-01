package com.example.shanji.dev.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.example.shanji.dev.data.SavedActivity

/** Searching and dismissing change only dialog state; selection requires an explicit existing ID. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MapActivityPicker(activities: List<SavedActivity>, selectedId: String?, busy: Boolean,
    onSelect: (String) -> Unit, onDismiss: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf(ActivitySourceFilter.ALL) }
    val choices = mapActivityChoices(activities, query, source)
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.fillMaxWidth().heightIn(max = maxHeight)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择地图路线", style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(value = query, onValueChange = { query = it },
                    label = { Text("搜索标题或原文件名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ActivitySourceFilter.entries.forEach { option ->
                        FilterChip(selected = source == option, onClick = { source = option },
                            label = { Text(option.label) })
                    }
                }
                Text("${choices.size} / ${activities.size} 条路线", style = MaterialTheme.typography.bodySmall)
                if (choices.isEmpty()) {
                    Text(if (activities.isEmpty()) "本机还没有可选活动。" else "没有符合条件的路线，请清除搜索或切换来源。")
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(choices, key = { it.activity.id }) { item ->
                        val selected = item.activity.id == selectedId
                        Surface(color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surface,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !busy,
                                onClick = { if (activities.any { it.activity.id == item.activity.id }) onSelect(item.activity.id) })) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(activityDisplayName(item.activity.title, item.activity.origin, item.asset.originalName),
                                    style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(dateLabel(item), style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text((when (item.activity.origin) {
                                    "gps_recording" -> "手机记录"
                                    "gpx_import" -> "GPX 导入"
                                    else -> "其他来源"
                                }) + " · 编号 ${item.activity.id.takeLast(8)}" + if (selected) " · 已选中" else "",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = query.isNotEmpty(), onClick = { query = "" }) { Text("清除搜索") }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                if (busy) Text("正在处理活动，完成后才能选择路线。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
