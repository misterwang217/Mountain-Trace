package com.example.shanji.dev.ui

import com.example.shanji.dev.data.JournalTail
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun recoveryTimeText(timestampMs: Long?, zone: ZoneId): String {
    if (timestampMs == null || timestampMs < 0) return "未知（尚无确认时间）"
    return runCatching {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
            .format(Instant.ofEpochMilli(timestampMs).atZone(zone)) + "（${zone.id}）"
    }.getOrElse { "未知（时间不可显示）" }
}

internal fun recoveryMetadataLines(state: RecordUiState, zone: ZoneId = ZoneId.systemDefault()): List<String> {
    if (state.phase != RecordPhase.RECOVERY_REQUIRED || state.recoveryCheckPending) return emptyList()
    val inspection = state.recoveryInspection?.takeIf { it.sessionId == state.activeSessionId } ?: return emptyList()
    val lines = mutableListOf(
        "会话开始时间：${recoveryTimeText(inspection.startedAtMs, zone)}",
        "最后检查点时间：${recoveryTimeText(inspection.lastCheckpointAtMs, zone)}",
        "已保存前缀校验：${when (inspection.confirmedPrefixMatches) { true -> "已核对一致"; false -> "不一致"; null -> "尚未确认" }}",
        "日志尾部：${when (inspection.journalTail) { JournalTail.CLEAN -> "完整"; null -> "尚未确认"; else -> "存在异常，需进一步处理" }}",
        "时间来自设备时钟并按当前设备时区显示；检查点时间不是最后 GPS 点的时间，也不表示轨迹精度已验证。",
    )
    if (inspection.startedAtMs != null && inspection.lastCheckpointAtMs != null &&
        inspection.lastCheckpointAtMs < inspection.startedAtMs) {
        lines += "检查点时间早于会话开始时间，设备时钟可能发生变化；不据此推算记录耗时。"
    }
    return lines
}
