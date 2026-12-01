package com.example.shanji.dev.ui

import com.example.shanji.dev.recording.RecordingServiceState

/** Read-only statements about the current startup sidecar, separate from saved recording points. */
data class StartupObservationPresentation(
    val sessionId: String,
    val registrationEpoch: Long,
    val segmentIndex: Int,
    val title: String,
    val lines: List<String>,
)

internal fun startupObservationPresentation(state: RecordingServiceState): StartupObservationPresentation? {
    val session = state.sessionId ?: return null
    val epoch = state.startupRegistrationEpoch ?: return null
    val segment = state.startupSegmentIndex ?: return null
    if (session.isBlank() || state.startupWindowSessionId != session || epoch < 0 || segment < 0 ||
        state.currentRegistrationEpoch != epoch || segment != state.segmentIndex) return null
    val title = when (state.startupObservationState) {
        "OBSERVING" -> "启动观察中"
        "LOCALLY_CONSISTENT" -> "启动观测局部一致（不保证精度）"
        "UNCONFIRMED_FALLBACK" -> "启动尚未确认，已退出观察"
        "DISABLED" -> "启动观察未启用"
        else -> return null
    }
    if (state.startupObservationState == "DISABLED") {
        return StartupObservationPresentation(session, epoch, segment, title,
            listOf("本次启动观察信息不完整，暂未启用；不能确认收到或保存的启动位置数量。",
                "正常记录仍按现有规则进行。"))
    }
    val observed = state.startupObservationCount
    val acknowledged = state.startupAckCount
    val knownRetention = state.startupRetentionStatus in setOf("PENDING_ACK", "ACKNOWLEDGED_PREFIX", "UNAVAILABLE")
    if (observed < 0 || acknowledged < 0 || acknowledged > observed || !knownRetention) {
        return StartupObservationPresentation(session, epoch, segment, "启动观察状态暂不可核对",
            listOf("当前不能确认启动位置的保存数量；请以记录页的已安全保存点数为准。"))
    }
    val lines = buildList {
        add("本次启动收到的位置：${observed}条")
        add("已确认保存的原始位置：${acknowledged}条")
        when (state.startupRetentionStatus) {
            "PENDING_ACK" -> add("仍有${observed - acknowledged}条尚未确认保存。")
            "ACKNOWLEDGED_PREFIX" -> if (acknowledged < observed) add("其余${observed - acknowledged}条尚未确认保存。")
            "UNAVAILABLE" -> add("启动位置保存遇到问题；已确认保存的部分保留，其余不能视为已保存。")
        }
        if (state.startupObservationGap) add("本次启动位置数据有缺口，不能认为已完整保留。")
        if (state.startupObservationState == "UNCONFIRMED_FALLBACK") {
            add(when {
                state.startupReason?.contains("DEADLINE") == true || state.startupReason?.contains("TIMEOUT") == true ->
                    "等待时间已到，本次启动未能确认局部一致。"
                else -> "本次启动观察已结束，未确认局部一致。"
            })
        }
        add("以上只统计本次启动期间收到的位置，不能代表整段活动都已完整保存。")
    }
    return StartupObservationPresentation(session, epoch, segment, title, lines)
}
