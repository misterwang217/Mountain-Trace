package com.example.shanji.dev.ui

import android.content.Intent
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.domain.track.SummaryStatus

internal fun activitySummaryText(item: SavedActivity, includeNotes: Boolean = false): String = buildString {
    appendLine(item.activity.title ?: activityName(item.activity.origin, null))
    appendLine(dateLabel(item.activity.dateLocal, item.activity.dateSource,
        item.activity.timezoneId?.takeIf { it.isNotBlank() } ?: "时区未知", item.activity.origin))
    val available = item.summary.status == SummaryStatus.USABLE || item.summary.status == SummaryStatus.PARTIAL
    listOf(
        Triple("distance", "距离", "m"),
        Triple("elevation_gain", "累计爬升", "m"),
        Triple("total_time", "总时长", "s"),
        Triple("moving_time", "移动时长", "s"),
    ).forEach { (key, label, unit) ->
        val metric = item.summary.metrics[key]
        val text = if (!available || metric == null || metric.unit != unit ||
            (metric.value != null && metric.value < 0)) "未知" else metricText(metric)
        appendLine("$label：$text")
    }
    if (item.asset.state != "ready") appendLine("已保存历史摘要；原件不可用。")
    if (includeNotes && !item.activity.notes.isNullOrBlank()) {
        appendLine("备注：")
        appendLine(item.activity.notes)
    }
    append("来自已保存档案，不包含轨迹文件或照片。")
}

internal fun activitySummaryShareIntent(text: String): Intent = Intent(Intent.ACTION_SEND).apply {
    type = "text/plain"
    putExtra(Intent.EXTRA_TEXT, text)
}
