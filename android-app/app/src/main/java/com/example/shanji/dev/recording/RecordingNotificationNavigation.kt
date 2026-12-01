package com.example.shanji.dev.recording

import android.content.Context
import android.content.Intent
import com.example.shanji.dev.MainActivity

const val ACTION_OPEN_RECORDING = "com.example.shanji.dev.OPEN_RECORDING"

internal fun recordingNotificationOpenIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java)
        .setAction(ACTION_OPEN_RECORDING)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

internal fun shouldOpenRecordingFromNotification(intent: Intent?): Boolean =
    intent?.action == ACTION_OPEN_RECORDING

internal fun recordingNotificationText(state: RecordingServiceState?): String {
    val status = when (state?.status) {
        RecordingStatus.WAITING_FOR_FIRST_FIX -> "等待有效定位"
        RecordingStatus.PAUSED -> "已暂停"
        RecordingStatus.STARTING -> "启动中"
        RecordingStatus.STOPPING -> "正在保存"
        RecordingStatus.RECORDING -> "记录中"
        RecordingStatus.RECOVERY_REQUIRED -> "需要恢复检查"
        else -> "查看记录状态"
    }
    return "$status · 已安全保存 ${(state?.durablePointCount ?: 0L).coerceAtLeast(0L)} 点"
}
