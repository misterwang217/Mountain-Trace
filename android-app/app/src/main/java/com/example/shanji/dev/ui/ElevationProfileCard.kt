package com.example.shanji.dev.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.domain.track.ElevationProfile
import java.util.Locale

@Composable
internal fun ElevationProfileCard(profile: ElevationProfile) {
    Text("海拔曲线", style = MaterialTheme.typography.titleMedium)
    if (profile.knownPointCount == 0) {
        Text("原轨迹没有可用海拔，不能绘制曲线。")
        return
    }
    val label = String.format(Locale.ROOT, "原始海拔范围 %.1f—%.1f 米 · 有海拔 %d/%d 点",
        profile.minimumM, profile.maximumM, profile.knownPointCount, profile.sourcePointCount)
    Text(label, style = MaterialTheme.typography.bodySmall)
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(160.dp).semantics { contentDescription = "海拔曲线，$label" }) {
        val inset = 8.dp.toPx()
        fun position(point: com.example.shanji.dev.domain.track.NormalizedTrackPoint) =
            Offset(inset + point.x * (size.width - inset * 2), inset + point.y * (size.height - inset * 2))
        profile.segments.forEach { points ->
            points.zipWithNext().forEach { (start, end) -> drawLine(color, position(start), position(end), 2.dp.toPx()) }
            if (points.size == 1) drawCircle(color, 3.dp.toPx(), position(points.single()))
        }
    }
    Text("横轴为轨迹点顺序，不是距离或时间；缺失海拔及轨迹分段处断开。最多展示512点并保留全局极值，仅供复盘，不重新计算爬升。",
        style = MaterialTheme.typography.bodySmall)
}
