package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.domain.track.RecordedDistanceAudit

/** Shared by durable live snapshots, verified history, and the map; no corrected mileage. */
internal fun recordedDistanceAuditLines(audit: RecordedDistanceAudit?): List<String> {
    if (audit == null) return listOf("距离连接检查暂不可用；不能据此认定没有缺测或未确认位置。原始距离保持。")
    fun distance(value: Double) = metricText(Metric.known(value, "m"))
    val lines = mutableListOf("原始点连线构成（共 ${audit.totalConnectionCount} 条连接）：")
    lines += "连续且两端已确认：${distance(audit.continuous.distanceM)} · ${audit.continuous.connectionCount} 条"
    if (audit.samplingGap.connectionCount > 0) {
        lines += "跨越超过30秒缺测：${distance(audit.samplingGap.distanceM)} · ${audit.samplingGap.connectionCount} 条"
    }
    if (audit.unconfirmedEndpoint.connectionCount > 0) {
        lines += "其余未确认点相关连接：${distance(audit.unconfirmedEndpoint.distanceM)} · ${audit.unconfirmedEndpoint.connectionCount} 条"
    }
    if (audit.uncertainConnectionCount > 0) {
        lines += "原始距离中有 ${distance(audit.uncertainDistanceM)} 来自缺测或未确认点相关连接，不能当作实际走过的里程；重叠原因只计一次。"
    }
    lines += "这是原始连线的分解，不是校正里程。连续片段仍可能整体偏移，缺测期间实际路线未知；原轨迹与活动统计保持。"
    return lines
}
