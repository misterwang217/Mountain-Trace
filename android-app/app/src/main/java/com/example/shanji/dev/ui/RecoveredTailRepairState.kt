package com.example.shanji.dev.ui

import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.data.RecoveryAction

/** Only called after the current request and session IDs match the service receipt. */
internal fun repairedRecoveryState(state: RecordUiState, inspection: RecoveryInspection): RecordUiState {
    val success = hasVerifiedCleanRecoveryInspection(state, inspection)
    return state.copy(
        phase = RecordPhase.RECOVERY_REQUIRED,
        recoveryCheckPending = false,
        recoveryInspection = if (success) inspection else null,
        recoveryRequestAction = null,
        recoveryRequestMessage = if (success) "日志尾部已修复，完整旧日志备份保留在本机。尚未继续或结束记录，请另行确认下一步。"
            else "日志尾部修复结果未确认完成，请重新检查已保存记录；不会自动继续或生成活动。",
        hasRecoverableSession = true,
        failure = if (success) null else state.failure,
    )
}

internal fun hasVerifiedCleanRecoveryInspection(state: RecordUiState, inspection: RecoveryInspection): Boolean {
    val cleanResult = when (inspection.status) {
        RecoveryInspectionStatus.READY -> inspection.durablePointCount != null && inspection.durablePointCount > 0L &&
            inspection.durableSequence != null && inspection.durableSequence >= inspection.durablePointCount &&
            inspection.validEntryCount != null && inspection.validEntryCount > 0 &&
            inspection.observedLastSequence == inspection.durableSequence && inspection.unconfirmedEntryCount == 0 &&
            inspection.allowedActions.containsAll(setOf(RecoveryAction.RESUME, RecoveryAction.FINISH))
        RecoveryInspectionStatus.ZERO_POINT -> canAbandonEmptyRecovery(inspection)
        else -> false
    }
    return cleanResult &&
        inspection.confirmedPrefixMatches == true && inspection.journalTail == JournalTail.CLEAN &&
        inspection.activeSlot == "primary" && inspection.inspectedRevision != null && inspection.inspectedRevision >= 0L &&
        inspection.journalFormatVersion != null && inspection.journalSizeBytes != null && inspection.journalSizeBytes > 0L &&
        inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
        inspection.sessionId == state.activeSessionId
}
