package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.activityOverview
import com.example.shanji.dev.data.ActivityOverview
import com.example.shanji.dev.data.ActivityMetricTotal
import java.time.YearMonth

@Composable
internal fun MonthlyOverviewCard(state: ImportScreenState, month: YearMonth? = null) {
    val overview = remember(state.activities, month) { activityOverview(state.activities, month) }
    val scope = if (month == null) "累计" else "本月"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (month == null) "累计概览" else "本月概览 · $month", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            when {
                state.loading && state.activities.isEmpty() -> Text("正在读取${scope}活动…")
                state.error != null && state.activities.isEmpty() -> Text("档案读取失败，暂不显示${scope}统计。")
                else -> {
                    Text("${overview.activityCount} 项可纳入统计的活动")
                    if (overview.activityCount > 0) {
                        ActivityOverviewMetrics(overview)
                    } else Text("${scope}暂无可纳入统计的活动，不以零值代替未知指标。")
                    if (overview.excludedCount > 0) Text("另有 ${overview.excludedCount} 项未纳入${scope}统计（原件不可用、未完成或已归档）；历史记录不删除。")
                    if (month != null && overview.fallbackDateCount > 0) Text("${overview.fallbackDateCount} 项使用导入/记录日期归月，不代表源轨迹的实际徒步日期。")
                    if (state.loading || state.error != null) Text("以上为当前已读取档案，刷新尚未完成。")
                }
            }
            Text((if (month != null) "按档案保存的本地日期归月；" else "") + ACTIVITY_STATISTICS_POLICY, style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal const val ACTIVITY_STATISTICS_POLICY = "仅纳入已完成、未归档且原件状态可用的活动；每项指标单独统计已知与未知。"

internal fun overviewMetricText(total: ActivityMetricTotal, key: String): String =
    totalText(KnownTotal(total.value, total.knownCount, total.knownCount + total.unknownCount, total.partial,
        total.estimatedCount), key)

@Composable
internal fun ActivityOverviewMetrics(overview: ActivityOverview) {
    listOf("distance" to "距离", "elevation_gain" to "爬升", "total_time" to "时长").forEach { (key, label) ->
        val total = overview.metrics.getValue(key)
        Text("$label：${overviewMetricText(total, key)}", fontWeight = FontWeight.SemiBold)
        Text("有数值 ${total.knownCount} 项 · 未知 ${total.unknownCount} 项", style = MaterialTheme.typography.bodySmall)
    }
}
