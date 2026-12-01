package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.data.activityOverview

/** Takes the complete filtered snapshot, before the list's display-more limit. */
@Composable
internal fun HistorySelectionOverviewCard(state: ImportScreenState, matched: List<SavedActivity>,
    period: String = "全部日期", source: String = "全部", hasSearch: Boolean = false) {
    val overview = remember(matched) { activityOverview(matched) }
    var previewText by remember { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("筛选结果概览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("匹配 ${matched.size} 项 · 可纳入统计 ${overview.activityCount} 项")
            if (overview.activityCount > 0) ActivityOverviewMetrics(overview)
            else Text("当前结果没有可纳入统计的活动，不以零值代替未知指标。")
            if (overview.excludedCount > 0) {
                Text("另有 ${overview.excludedCount} 项未纳入统计（原件不可用、未完成或已归档）；活动仍在结果列表中。")
            }
            if (overview.fallbackDateCount > 0) {
                Text("${overview.fallbackDateCount} 项使用导入/记录日期，不代表源轨迹的实际徒步日期。")
            }
            if (state.loading || state.error != null) Text("以上基于当前已读取档案，刷新尚未完成。")
            Text("统计覆盖全部匹配活动，不受“显示更多”影响。$ACTIVITY_STATISTICS_POLICY",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                // Freeze the preview at the user's click; background refresh must not replace copied text.
                previewText = historySelectionSummaryText(matched, period, source, hasSearch, state.loading || state.error != null)
            }) { Text("预览并复制统计摘要") }
        }
    }
    previewText?.let { HistorySelectionSummaryDialog(it, onClose = { previewText = null }) }
}
