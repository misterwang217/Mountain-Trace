package com.example.shanji.dev.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.data.activityOverview

/** Uses the full matched snapshot. Search text, titles, notes, filenames and coordinates are omitted. */
internal fun historySelectionSummaryText(matched: List<SavedActivity>, period: String,
    source: String, hasSearch: Boolean, incomplete: Boolean): String = buildString {
    val overview = activityOverview(matched)
    appendLine("山迹 · 筛选活动统计")
    appendLine("日期：$period")
    appendLine("来源：$source")
    if (hasSearch) appendLine("已应用文字搜索（摘要不包含搜索内容）。")
    appendLine("匹配 ${matched.size} 项；可纳入统计 ${overview.activityCount} 项。")
    listOf("distance" to "距离", "elevation_gain" to "累计爬升", "total_time" to "总时长").forEach { (key,label) ->
        val total = overview.metrics.getValue(key)
        appendLine("$label：${overviewMetricText(total,key)}（有数值 ${total.knownCount} 项，未知 ${total.unknownCount} 项）")
    }
    if (overview.excludedCount > 0) appendLine("${overview.excludedCount} 项未纳入统计（原件不可用、未完成或已归档）。")
    if (overview.fallbackDateCount > 0) appendLine("${overview.fallbackDateCount} 项使用导入/记录日期，不代表实际徒步日期。")
    if (incomplete) appendLine("刷新尚未完成；以上仅为当前已读取档案。")
    appendLine("统计覆盖全部匹配活动，不受列表显示数量影响。")
    append(ACTIVITY_STATISTICS_POLICY)
}

@Composable
internal fun HistorySelectionSummaryDialog(text: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var feedback by remember(text) { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onClose, title = { Text("预览筛选统计摘要") }, text = {
        Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("只包含统计与筛选范围，不包含活动标题、备注、搜索内容、照片或轨迹。复制后其他应用可能看到这些文字，请先确认预览。")
            SelectionContainer { Text(text) }
            OutlinedButton(onClick = {
                feedback = try {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("山迹筛选统计",text))
                    "统计摘要已复制。"
                } catch (_: Exception) { "复制失败，请重试。" }
            }) { Text("复制统计摘要") }
            feedback?.let { Text(it) }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("关闭") } })
}
