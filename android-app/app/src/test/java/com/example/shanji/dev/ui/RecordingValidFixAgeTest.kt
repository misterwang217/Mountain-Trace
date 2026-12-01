package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class RecordingValidFixAgeTest {
    private fun state(accepted: Long? = null) = RecordUiState(
        activeSessionId = "synthetic", phase = RecordPhase.RECORDING,
        samplingStartedElapsedRealtimeNanos = 1_000_000_000L,
        lastAcceptedElapsedRealtimeNanos = accepted,
    )

    @Test fun firstFixWaitAndThirtySecondBoundaryAreExplicit() {
        assertFalse(recordingValidFixAgeMessage(state(), 30_000_000_000L)!!.contains("请留意"))
        val message = recordingValidFixAgeMessage(state(), 31_000_000_000L)!!
        assertTrue(message.contains("已等待 30 秒"))
        assertTrue(message.contains("尚未确认新的有效定位点"))
        assertTrue(message.contains("不会自动补点"))
    }

    @Test fun rejectedCallbackFactsDoNotResetAgeAndNextAcceptedFixDoes() {
        val before = state(2_000_000_000L)
        val rejected = before.copy(latestHorizontalAccuracyM = 150.0, lastSampleIntervalMs = 1000L,
            sampleQualityMessage = "定位精度不足")
        assertEquals(recordingValidFixAgeMessage(before, 40_000_000_000L),
            recordingValidFixAgeMessage(rejected, 40_000_000_000L))
        assertTrue(recordingValidFixAgeMessage(rejected, 40_000_000_000L)!!.contains("38 秒"))
        val accepted = rejected.copy(lastAcceptedElapsedRealtimeNanos = 39_000_000_000L)
        assertEquals("距上一个已保存定位点 1 秒。", recordingValidFixAgeMessage(accepted, 40_000_000_000L))
    }

    @Test fun pausedRecoveryAndTerminalStatesDoNotAccumulateARecordingGap() {
        for (phase in RecordPhase.entries.filter { it != RecordPhase.RECORDING && it != RecordPhase.WAITING_FOR_FIRST_FIX }) {
            assertNull(recordingValidFixAgeMessage(state().copy(phase = phase), 100_000_000_000L))
        }
        assertEquals("本次采样已等待 1 秒，尚未确认新的有效定位点。",
            recordingValidFixAgeMessage(state().copy(samplingStartedElapsedRealtimeNanos = 99_000_000_000L), 100_000_000_000L))
    }

    @Test fun missingFutureNegativeAndPreviousRegistrationTimesRemainUnknown() {
        assertNull(recordingValidFixAgeMessage(state().copy(activeSessionId = null), 10_000_000_000L))
        assertNull(recordingValidFixAgeMessage(state().copy(samplingStartedElapsedRealtimeNanos = null), 10_000_000_000L))
        assertNull(recordingValidFixAgeMessage(state().copy(samplingStartedElapsedRealtimeNanos = -1L), 10_000_000_000L))
        assertNull(recordingValidFixAgeMessage(state(), 0L))
        assertNull(recordingValidFixAgeMessage(state(0L), 10_000_000_000L))
        assertNull(recordingValidFixAgeMessage(state(11_000_000_000L), 10_000_000_000L))
    }
}
