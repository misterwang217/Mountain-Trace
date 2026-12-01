package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal fun shouldShowHomeRecordNotice(state: RecordUiState): Boolean = when {
    state.hasRecoverableSession || state.recoveryCheckPending -> true
    state.phase in setOf(RecordPhase.COMPLETED, RecordPhase.EMPTY_STOPPED) -> false
    else -> state.activeSessionId != null || state.phase in setOf(RecordPhase.STARTING,
        RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING, RecordPhase.PAUSED,
        RecordPhase.STOPPING, RecordPhase.RECOVERY_REQUIRED)
}

internal fun homeRecordEntryLabel(state: RecordUiState): String = when {
    state.phase == RecordPhase.RECOVERY_REQUIRED || state.hasRecoverableSession -> "查看记录恢复状态"
    shouldShowHomeRecordNotice(state) -> "查看当前记录"
    else -> "前往记录页"
}

@Composable
internal fun HomeRecordCard(state: RecordUiState, onOpenRecording: () -> Unit) {
    val hasNotice = shouldShowHomeRecordNotice(state)
    val presentation = presentRecordState(state)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onOpenRecording, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.medium) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    HikeIcon()
                    Text(if (hasNotice) homeRecordEntryLabel(state) else "开始记录", style = MaterialTheme.typography.titleMedium)
                }
                Text("›", Modifier.align(Alignment.CenterEnd), style = MaterialTheme.typography.titleLarge)
            }
        }
        if (hasNotice) {
            Text("当前记录 · ${presentation.statusLabel}", style = MaterialTheme.typography.titleSmall)
            Text(presentation.message, style = MaterialTheme.typography.bodySmall)
            recoveryMetadataLines(state).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            presentation.checkpoint?.let {
                Text("已确认保存 ${it.savedPointCount} 个点；这不是已经完成的活动。", style = MaterialTheme.typography.bodySmall)
            }
            presentation.failureMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        if (hasNotice) Text("未完成记录不计入活动统计。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
