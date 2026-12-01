package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.HikingRecordingQualityPolicy
import java.util.Locale

/** Display-only age in the current registration; never infer a gap from UTC or a rejected fix. */
internal fun recordingValidFixAgeMessage(state: RecordUiState, nowElapsedNanos: Long): String? {
    if (state.activeSessionId.isNullOrBlank() || state.phase !in setOf(
            RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING)) return null
    val started = state.samplingStartedElapsedRealtimeNanos?.takeIf { it >= 0L && it <= nowElapsedNanos } ?: return null
    val accepted = state.lastAcceptedElapsedRealtimeNanos
    if (accepted != null && (accepted < started || accepted > nowElapsedNanos)) return null
    val seconds = (nowElapsedNanos - (accepted ?: started)) / 1_000_000_000L
    val age = if (accepted == null) "本次采样已等待 $seconds 秒，尚未确认新的有效定位点。"
        else "距上一个已保存定位点 $seconds 秒。"
    return age + if (seconds >= 30) " 当前未确认新增有效点，请留意定位环境；采样仍在等待，不会自动补点。" else ""
}

internal fun sampleRejectionMessage(reason: String?): String? = when (reason) {
    "startup_stabilizing" -> "正在稳定起步／恢复定位：连续精度不超过10米并观察至少15秒后才保存轨迹点；建议先停稳等待。"
    "mock_location" -> "收到模拟定位，本次样本未采纳；继续等待真实定位。"
    "location_observation_time" -> "定位时间不属于本次采样窗口，本次样本未采纳；继续等待新的定位。"
    "invalid_sample" -> "定位回执包含无效数据，本次样本未采纳；继续等待新的定位。"
    "elapsed_realtime_order" -> "定位回执时间顺序异常，本次样本未采纳；继续等待新的定位。"
    "horizontal_accuracy" -> "定位精度不足，本次样本未采纳；等待更准确的定位。"
    "horizontal_accuracy_missing" -> "定位回执缺少精度信息，本次样本未采纳。"
    "sampling_interval" -> "定位样本间隔过短，本次样本未采纳。"
    "speed_jump" -> "定位出现异常速度跳变，本次样本未采纳。"
    else -> null
}

internal fun recordingSampleLines(state: RecordUiState): List<String> {
    if (state.activeSessionId.isNullOrBlank() || state.phase !in setOf(
            RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING, RecordPhase.PAUSED,
        )) return emptyList()
    val accuracy = state.latestHorizontalAccuracyM?.takeIf { it.isFinite() && it >= 0.0 }
        ?.let { String.format(Locale.ROOT, "%.1f 米", it) } ?: "未知"
    val interval = state.lastSampleIntervalMs?.takeIf { it >= 0L }
        ?.let { String.format(Locale.ROOT, "%.1f 秒", it / 1000.0) }
        ?: "未知（首个回执尚不能确定间隔）"
    return buildList {
        add("最近定位回执水平精度：$accuracy")
        add("相邻定位回执间隔：$interval")
        val vertical = state.latestVerticalAccuracyM?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { String.format(Locale.ROOT, "%.1f 米", it) } ?: "未知"
        add("最近回执海拔精度估计：$vertical；数值越大，海拔越可能不稳定。")
        add("最近回执可能包含未采纳样本，不代表已保存点数或实时更新频率。")
        if (state.phase in setOf(RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING)) {
            val candidateLimit = HikingRecordingQualityPolicy.MAX_HORIZONTAL_ACCURACY_M.toString().removeSuffix(".0")
            add("当前精度候选目标：系统报告精度不超过${candidateLimit}米；实际位置偏差仍需实地核对。")
            add("起步或继续后先稳定定位：连续至少3次精度不超过10米，观察至少15秒；稳定前不保存轨迹点和这段行程。")
        }
        if (state.phase == RecordPhase.PAUSED) add("记录已暂停；以上为最近回执，不是实时定位。")
        state.sampleQualityMessage?.let { add("样本质量提示：$it") }
    }
}
