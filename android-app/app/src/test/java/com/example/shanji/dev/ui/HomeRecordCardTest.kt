package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class HomeRecordCardTest {
    @Test fun activePhasesShowNoticeEvenBeforeSessionIdArrives() {
        listOf(RecordPhase.STARTING, RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING,
            RecordPhase.PAUSED, RecordPhase.STOPPING, RecordPhase.RECOVERY_REQUIRED).forEach {
            assertTrue(shouldShowHomeRecordNotice(RecordUiState(phase = it)))
        }
    }

    @Test fun idleAndCompletedDoNotInventAnUnfinishedRecord() {
        assertFalse(shouldShowHomeRecordNotice(RecordUiState(phase = RecordPhase.COMPLETED,
            activeSessionId = "completed-receipt")))
        assertFalse(shouldShowHomeRecordNotice(RecordUiState(phase = RecordPhase.EMPTY_STOPPED,
            activeSessionId = "old-session")))
        listOf(RecordPhase.IDLE, RecordPhase.COMPLETED, RecordPhase.EMPTY_STOPPED,
            RecordPhase.PERMISSION_REQUIRED, RecordPhase.LOCATION_DISABLED).forEach {
            val state = RecordUiState(phase = it)
            assertFalse(shouldShowHomeRecordNotice(state))
            assertEquals("前往记录页", homeRecordEntryLabel(state))
        }
    }

    @Test fun failedActiveSessionAndPendingRecoveryStayVisible() {
        val failed = RecordUiState(phase = RecordPhase.FAILED, activeSessionId = "unfinished")
        assertTrue(shouldShowHomeRecordNotice(failed))
        assertEquals("查看当前记录", homeRecordEntryLabel(failed))
        assertTrue(shouldShowHomeRecordNotice(RecordUiState(recoveryCheckPending = true)))
        assertEquals("查看记录恢复状态", homeRecordEntryLabel(RecordUiState(hasRecoverableSession = true)))
        assertEquals("查看记录恢复状态", homeRecordEntryLabel(RecordUiState(phase = RecordPhase.RECOVERY_REQUIRED)))
    }

    @Test fun homeUsesConfirmedPresentationWithoutOfferingControlActions() {
        val state = RecordUiState(phase = RecordPhase.PAUSED, activeSessionId = "unfinished",
            checkpoint = DurableRecordCheckpoint(12, 8, 1))
        assertEquals("查看当前记录", homeRecordEntryLabel(state))
        assertEquals(8L, presentRecordState(state).checkpoint?.savedPointCount)
        assertEquals(RecordPhase.PAUSED, state.phase)
    }
}
