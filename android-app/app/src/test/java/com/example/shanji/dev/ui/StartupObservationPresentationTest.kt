package com.example.shanji.dev.ui

import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import org.junit.Assert.*
import org.junit.Test

class StartupObservationPresentationTest {
    private fun state() = RecordingServiceState("session", RecordingStatus.RECORDING,
        segmentIndex = 2, startupObservationState = "OBSERVING", startupRetentionStatus = "PENDING_ACK",
        startupObservationCount = 4, startupAckCount = 2, startupWindowSessionId = "session",
        startupRegistrationEpoch = 7, currentRegistrationEpoch = 7, startupSegmentIndex = 2)
    private fun text(state: RecordingServiceState) = startupObservationPresentation(state)!!.let {
        it.title + "\n" + it.lines.joinToString("\n")
    }
    @Test fun observingReportsWindowCountsWithoutClaimingWholeGpsStreamOrSavedRecordingPoints() {
        val result = text(state())
        assertTrue(result.contains("启动观察中"))
        assertTrue(result.contains("本次启动收到的位置：4条"))
        assertTrue(result.contains("已确认保存的原始位置：2条"))
        assertTrue(result.contains("2条尚未确认保存"))
        assertTrue(result.contains("不能代表整段活动都已完整保存"))
        assertFalse(result.contains("精度已达标"))
    }
    @Test fun localConsistencyExplicitlyDoesNotGuaranteeAccuracy() {
        val result = text(state().copy(startupObservationState = "LOCALLY_CONSISTENT",
            startupRetentionStatus = "ACKNOWLEDGED_PREFIX", startupAckCount = 4))
        assertTrue(result.contains("局部一致（不保证精度）"))
        assertTrue(result.contains("已确认保存的原始位置：4条"))
        assertFalse(result.contains("尚未确认保存"))
    }
    @Test fun deadlineExitIsUnconfirmedAndKeepsZeroObservationTruth() {
        val result = text(state().copy(startupObservationState = "UNCONFIRMED_FALLBACK",
            startupObservationCount = 0, startupAckCount = 0, startupReason = "EXPLICIT_DEADLINE_UNCONFIRMED"))
        assertTrue(result.contains("已退出观察")); assertTrue(result.contains("等待时间已到"))
        assertTrue(result.contains("本次启动收到的位置：0条"))
        assertFalse(result.contains("定位失败"))
    }
    @Test fun gapAndFailedRetentionRemainVisibleEvenWhenLocallyConsistent() {
        val result = text(state().copy(startupObservationState = "LOCALLY_CONSISTENT",
            startupRetentionStatus = "UNAVAILABLE", startupObservationGap = true))
        assertTrue(result.contains("不保证精度")); assertTrue(result.contains("保存遇到问题"))
        assertTrue(result.contains("本次启动位置数据有缺口")); assertTrue(result.contains("其余不能视为已保存"))
    }
    @Test fun ackPrefixDoesNotPromoteUnacknowledgedSuffix() {
        val result = text(state().copy(startupRetentionStatus = "ACKNOWLEDGED_PREFIX"))
        assertTrue(result.contains("已确认保存的原始位置：2条"))
        assertTrue(result.contains("其余2条尚未确认保存"))
    }
    @Test fun oldSessionEpochSegmentAndMissingScopeAreHidden() {
        val current = state()
        for (stale in listOf(current.copy(startupWindowSessionId = "other"),
            current.copy(sessionId = null), current.copy(startupRegistrationEpoch = 6),
            current.copy(currentRegistrationEpoch = null), current.copy(startupSegmentIndex = 1),
            current.copy(startupRegistrationEpoch = null), current.copy(startupRegistrationEpoch = -1),
            current.copy(startupSegmentIndex = null), current.copy(startupSegmentIndex = -1, segmentIndex = -1))) {
            assertNull(startupObservationPresentation(stale))
        }
    }
    @Test fun legacyAndUnknownObservationStatesDoNotInventAStartupResult() {
        assertNull(startupObservationPresentation(RecordingServiceState("session", RecordingStatus.RECORDING)))
        assertNull(startupObservationPresentation(state().copy(startupObservationState = "NEW_UNKNOWN_STATE")))
        assertNull(startupObservationPresentation(state().copy(startupObservationState = "NOT_STARTED")))
    }
    @Test fun invalidCountsOrUnknownRetentionNeverClaimSavedCounts() {
        for (invalid in listOf(state().copy(startupAckCount = 5), state().copy(startupObservationCount = -1),
            state().copy(startupAckCount = -1), state().copy(startupRetentionStatus = "UNKNOWN"))) {
            val result = text(invalid)
            assertTrue(result.contains("暂不可核对")); assertFalse(result.contains("已确认保存的原始位置"))
        }
    }
    @Test fun lifecycleExitUsesPlainLanguageWithoutExposingInternalReasonCodes() {
        val result = text(state().copy(startupObservationState = "UNCONFIRMED_FALLBACK",
            startupReason = "SECRET_INTERNAL_STATE_CODE"))
        assertTrue(result.contains("本次启动观察已结束"))
        assertFalse(result.contains("SECRET_INTERNAL_STATE_CODE"))
    }
    @Test fun disabledWindowDoesNotTurnMissingObservationReceiptIntoAZeroCountClaim() {
        val result = text(state().copy(startupObservationState = "DISABLED", startupRetentionStatus = "UNAVAILABLE",
            startupReason = "MISSING_OR_INVALID_COMMAND_CLOCK", startupObservationCount = 0, startupAckCount = 0))
        assertTrue(result.contains("启动观察未启用"))
        assertTrue(result.contains("不能确认收到或保存的启动位置数量"))
        assertFalse(result.contains("位置：0条"))
        assertTrue(result.contains("正常记录仍按现有规则进行"))
    }
    @Test fun uiMappingReplacesOldSummaryAndPreservesIndependentSavedCheckpointCount() {
        val observed = state().copy(durableSequence = 9, durablePointCount = 9)
        val mapped = recordUiStateFromService(observed)
        assertEquals(9L, mapped.checkpoint!!.savedPointCount)
        assertNotNull(mapped.startupObservationPresentation)
        val legacy = RecordingServiceState("session", RecordingStatus.RECORDING)
        assertNull(mergeRecordUiStateFromService(legacy, mapped).startupObservationPresentation)
        assertNull(recordUiStateFromService(observed.copy(currentRegistrationEpoch = 8)).startupObservationPresentation)
    }
}
