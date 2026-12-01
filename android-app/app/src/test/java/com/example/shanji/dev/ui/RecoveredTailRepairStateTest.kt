package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.recording.RecordingStatus
import org.junit.Assert.*
import org.junit.Test

class RecoveredTailRepairStateTest {
    private val tail = RecoveryInspection("session", 4, "recoverable", "primary", 1, 1, 0,
        "v1", JournalTail.PARTIAL, 2, 2, true, 1, 128, "a".repeat(64),
        RecoveryInspectionStatus.TAIL_REPAIRABLE, setOf(RecoveryAction.REPAIR_TAIL), "DAMAGED_TAIL")
    private fun state(inspection: RecoveryInspection = tail) = RecordUiState(
        controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED,
        activeSessionId = "session", hasRecoverableSession = true, recoveryInspection = inspection,
    )

    @Test fun freshTailOffersOnlyRepairAndReinspectionWithoutLocationPermission() {
        val current = state()
        assertEquals(listOf(RecordAction.REPAIR_RECOVERED_TAIL, RecordAction.CHECK_RECOVERY),
            recoveryActions(current).map { it.action })
        assertTrue(canConfirmRecordAction(current, RecordAction.REPAIR_RECOVERED_TAIL))
        assertFalse(canConfirmRecordAction(current, RecordAction.RESUME_RECOVERED))
        assertFalse(canConfirmRecordAction(current, RecordAction.FINISH_RECOVERED))
    }

    @Test fun unsafeOrOldReceiptCannotOpenRepairEntry() {
        val invalid = listOf(tail.copy(confirmedPrefixMatches = false), tail.copy(inspectedRevision = null),
            tail.copy(inspectedRevision = -1), tail.copy(journalSizeBytes = null), tail.copy(journalSizeBytes = -1),
            tail.copy(journalSizeBytes = 0), tail.copy(journalTail = JournalTail.CLEAN, unconfirmedEntryCount = 0),
            tail.copy(journalSha256 = "bad"), tail.copy(activeSlot = null),
            tail.copy(status = RecoveryInspectionStatus.CORRUPT), tail.copy(allowedActions = emptySet()))
        invalid.forEach { assertFalse(canRepairRecoveredTail(state(it))) }
        assertFalse(canRepairRecoveredTail(state().copy(activeSessionId = "other")))
        assertFalse(canRepairRecoveredTail(state().copy(recoveryCheckPending = true)))
        assertFalse(canRepairRecoveredTail(state().copy(recoveryInspection = null)))
        assertFalse(canRepairRecoveredTail(state().copy(phase = RecordPhase.RECORDING)))
    }

    @Test fun repairClickRequiresSecondConfirmationAndExplainsBackupBoundary() {
        val direct = mutableListOf<RecordAction>()
        val confirmations = mutableListOf<RecordAction>()
        handleAction(RecordAction.REPAIR_RECOVERED_TAIL, direct::add, confirmations::add)
        assertTrue(direct.isEmpty())
        assertEquals(listOf(RecordAction.REPAIR_RECOVERED_TAIL), confirmations)
        assertTrue(REPAIR_TAIL_CONFIRMATION_TEXT.contains("完整旧日志备份"))
        assertTrue(REPAIR_TAIL_CONFIRMATION_TEXT.contains("不包含在个人档案包"))
        assertTrue(REPAIR_TAIL_CONFIRMATION_TEXT.contains("不会自动开始、结束记录或新增活动"))
    }

    @Test fun cleanReadyReceiptStaysInRecoveryAndNeedsAnotherDecision() {
        val ready = tail.copy(status = RecoveryInspectionStatus.READY, journalTail = JournalTail.CLEAN,
            unconfirmedEntryCount = 0, validEntryCount = 1, observedLastSequence = 1,
            allowedActions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH))
        val result = repairedRecoveryState(state().copy(recoveryCheckPending = true, recoveryInspection = null), ready)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, result.phase)
        assertEquals(ready, result.recoveryInspection)
        assertFalse(result.recoveryCheckPending)
        assertTrue(result.recoveryRequestMessage!!.contains("已修复"))
        assertFalse(result.recoveryRequestMessage!!.contains("活动已保存"))
        assertFalse(recoveryActions(result).any { it.action == RecordAction.REPAIR_RECOVERED_TAIL })
        assertTrue(canConfirmRecordAction(result, RecordAction.FINISH_RECOVERED))
    }

    @Test fun zeroPointRepairAllowsOnlySeparateEmptyAbandonmentConfirmation() {
        val zero = tail.copy(status = RecoveryInspectionStatus.ZERO_POINT, journalTail = JournalTail.CLEAN,
            durablePointCount = 0, durableSequence = 0, validEntryCount = 0, observedLastSequence = null,
            unconfirmedEntryCount = 0, allowedActions = setOf(RecoveryAction.ABANDON_EMPTY))
        val result = repairedRecoveryState(state(), zero)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, result.phase)
        assertTrue(canConfirmRecordAction(result, RecordAction.ABANDON_EMPTY_RECOVERED))
        assertFalse(result.emptyRecordAbandoned)
        assertFalse(canConfirmRecordAction(result, RecordAction.FINISH_RECOVERED))
    }

    @Test fun failedOrChangedResultDiscardsReceiptAndCannotClaimSuccess() {
        listOf(tail, tail.copy(status = RecoveryInspectionStatus.CHANGED),
            tail.copy(status = RecoveryInspectionStatus.READY, journalTail = JournalTail.CORRUPT),
            tail.copy(status = RecoveryInspectionStatus.ZERO_POINT),
            tail.copy(status = RecoveryInspectionStatus.READY, sessionId = "other")).forEach {
            val result = repairedRecoveryState(state(), it)
            assertNull(result.recoveryInspection)
            assertFalse(result.recoveryCheckPending)
            assertTrue(result.recoveryRequestMessage!!.contains("未确认完成"))
            assertFalse(canConfirmRecordAction(result, RecordAction.REPAIR_RECOVERED_TAIL))
            assertEquals(listOf(RecordAction.CHECK_RECOVERY), recoveryActions(result).map { action -> action.action })
        }
        RecordingStatus.entries.forEach {
            assertFalse(recoveryRequestResolvedByState(RecoveryAction.REPAIR_TAIL, it))
        }
        assertFalse(matchesRecoveryReceipt("old", "new", "session", "session"))
        assertFalse(matchesRecoveryReceipt("new", "new", "other", "session"))
    }
}
