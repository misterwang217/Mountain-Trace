package com.example.shanji.dev.ui

import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.RecordedSampleValidator
import com.example.shanji.dev.domain.track.SampleDecisionStatus
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import org.junit.Assert.*
import org.junit.Test

class RecordingSampleInfoTest {
    @Test fun startupWarmupIsExplainedWithoutReportingFailure() {
        for (status in listOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING)) {
            val state = mapped(status, reason = "startup_stabilizing")
            assertNull(state.failure)
            assertTrue(state.sampleQualityMessage!!.contains("15秒"))
            assertTrue(recordingSampleLines(state).any { it.contains("不保存轨迹点") })
        }
    }
    @Test fun mockAndPreRegistrationReceiptsExplainRejectionWithoutHidingRealFailures() {
        listOf("mock_location" to "模拟定位", "location_observation_time" to "时间").forEach { (reason, message) ->
            listOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING).forEach { status ->
                val state = mapped(status, reason = reason)
                assertNull(state.failure)
                assertTrue(state.sampleQualityMessage!!.contains(message))
                assertTrue(state.sampleQualityMessage!!.contains("未采纳"))
                assertFalse(recordingSampleLines(state).joinToString().contains(reason))
            }
            assertEquals(RecordFailure.UNKNOWN, mapped(RecordingStatus.FAILED, reason = reason).failure)
            assertNull(mapped(RecordingStatus.PAUSED, reason = reason).sampleQualityMessage)
        }
    }

    @Test fun waitingAndRecordingExplainCandidateLimitWithoutClaimingPhysicalAccuracy() {
        listOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING).forEach { status ->
            val lines = recordingSampleLines(mapped(status))
            assertTrue(lines.any { it.contains("20米") && it.contains("系统报告") && it.contains("实地") })
        }
        assertFalse(recordingSampleLines(mapped(RecordingStatus.PAUSED)).any { it.contains("20米") })
    }

    private fun observation() = RecordedSample(
        sessionId = "00000000-0000-0000-0000-000000000001", sequence = 1, segmentIndex = 0,
        latitudeDeg = 30.0, longitudeDeg = 120.0, capturedAtMsUtc = 1_790_000_000_000,
        elapsedRealtimeNanos = 1_000_000_000, provider = "gps", horizontalAccuracyM = 8.0,
        altitudeM = null, verticalAccuracyM = null, receivedAtMsUtc = 1_790_000_000_050,
    )

    @Test fun invalidObservationIsExplainedWithoutTurningWaitingIntoFailure() {
        val decision = RecordedSampleValidator().decide(
            observation().copy(latitudeDeg = 91.0), null, SampleQualityPolicy(),
        )
        assertEquals(SampleDecisionStatus.REJECTED_INVALID, decision.status)
        val state = mapped(RecordingStatus.WAITING_FOR_FIRST_FIX, reason = decision.reason)
        assertEquals(RecordPhase.WAITING_FOR_FIRST_FIX, state.phase)
        assertNull(state.failure)
        assertTrue(state.sampleQualityMessage!!.contains("无效"))
        assertTrue(state.sampleQualityMessage!!.contains("未采纳"))
        assertFalse(recordingSampleLines(state).joinToString().contains(decision.reason))
    }

    @Test fun outOfOrderObservationIsExplainedButInternalInvariantsAndFailuresRemainVisible() {
        val previous = observation()
        val decision = RecordedSampleValidator().decide(
            previous.copy(sequence = 2), previous, SampleQualityPolicy(),
        )
        assertEquals(SampleDecisionStatus.REJECTED_ORDER, decision.status)
        val state = mapped(reason = decision.reason)
        assertEquals(RecordPhase.RECORDING, state.phase)
        assertNull(state.failure)
        assertTrue(state.sampleQualityMessage!!.contains("时间顺序"))
        assertTrue(state.sampleQualityMessage!!.contains("未采纳"))
        assertEquals(RecordFailure.UNKNOWN, mapped(RecordingStatus.FAILED, reason = decision.reason).failure)
        listOf("session_mismatch", "sequence_or_segment_order").forEach { reason ->
            assertEquals(RecordFailure.UNKNOWN, mapped(reason = reason).failure)
            assertNull(mapped(reason = reason).sampleQualityMessage)
        }
    }

    private fun mapped(
        status: RecordingStatus = RecordingStatus.RECORDING,
        accuracy: Double? = 8.25,
        interval: Long? = 1250L,
        reason: String? = null,
    ) = recordUiStateFromService(RecordingServiceState(
        sessionId = "sample-session", status = status,
        latestHorizontalAccuracyM = accuracy, lastSampleIntervalMs = interval, reasonCode = reason,
    ))

    @Test fun receiptFieldsPassThroughAndUseOneDecimal() {
        val state = mapped()
        assertEquals(8.25, state.latestHorizontalAccuracyM!!, 0.0)
        assertEquals(1250L, state.lastSampleIntervalMs)
        val lines = recordingSampleLines(state)
        assertTrue(lines.any { it.contains("8.3 米") })
        assertTrue(lines.any { it.contains("1.3 秒") })
        assertTrue(lines.any { it.contains("未采纳样本") && it.contains("已保存点数") && it.contains("实时更新频率") })
    }

    @Test fun verticalAccuracyIsReportedAsEstimateAndMissingIsUnknown() {
        val service = RecordingServiceState(sessionId = "sample-session", status = RecordingStatus.RECORDING,
            latestVerticalAccuracyM = 13.4)
        val ui = recordUiStateFromService(service)
        assertEquals(13.4, ui.latestVerticalAccuracyM!!, 0.0)
        assertTrue(recordingSampleLines(ui).any { it.contains("海拔精度估计") && it.contains("13.4 米") })
        assertTrue(recordingSampleLines(recordUiStateFromService(service.copy(latestVerticalAccuracyM = Double.NaN)))
            .any { it.contains("海拔精度估计") && it.contains("未知") })
    }

    @Test fun invalidNumbersBecomeUnknown() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.1).forEach {
            val state = mapped(accuracy = it, interval = -1L)
            assertNull(state.latestHorizontalAccuracyM)
            assertNull(state.lastSampleIntervalMs)
            assertTrue(recordingSampleLines(state).take(2).all { line -> line.contains("未知") })
        }
    }

    @Test fun missingFirstReceiptIntervalAndZeroAreHonest() {
        val first = recordingSampleLines(mapped(RecordingStatus.WAITING_FOR_FIRST_FIX, null, null))
        assertTrue(first[1].contains("首个回执尚不能确定"))
        val zero = recordingSampleLines(mapped(accuracy = 0.0, interval = 0L))
        assertTrue(zero[0].contains("0.0 米"))
        assertTrue(zero[1].contains("0.0 秒"))
    }

    @Test fun onlyKnownQualityReasonsAreNonfatalDuringSampling() {
        val reasons = listOf("horizontal_accuracy", "horizontal_accuracy_missing", "sampling_interval", "speed_jump")
        reasons.forEach { reason ->
            listOf(RecordingStatus.RECORDING, RecordingStatus.WAITING_FOR_FIRST_FIX).forEach { status ->
                val state = mapped(status, reason = reason)
                assertNull(state.failure)
                assertEquals(sampleRejectionMessage(reason), state.sampleQualityMessage)
                assertTrue(recordingSampleLines(state).last().startsWith("样本质量提示："))
                assertFalse(state.sampleQualityMessage!!.contains(reason))
            }
        }
        assertNull(sampleRejectionMessage(null))
        assertNull(sampleRejectionMessage("unknown/private/path"))
        assertEquals(RecordFailure.UNKNOWN, mapped(reason = "unknown/private/path").failure)
    }

    @Test fun storageFailureIsNotHiddenByReceiptFields() {
        val state = mapped(reason = "STORAGE_FAILURE")
        assertEquals(RecordFailure.STORAGE_FAILURE, state.failure)
        assertNull(state.sampleQualityMessage)
        assertNull(sampleRejectionMessage("STORAGE_FAILURE"))
    }

    @Test fun pausedReceiptIsExplicitlyNotLiveAndDoesNotSuppressFailure() {
        val state = mapped(RecordingStatus.PAUSED, reason = "speed_jump")
        assertEquals(RecordFailure.UNKNOWN, state.failure)
        assertNull(state.sampleQualityMessage)
        assertTrue(recordingSampleLines(state).any { it.contains("不是实时定位") })
        assertFalse(recordingSampleLines(mapped()).any { it.contains("记录已暂停") })
    }

    @Test fun inactivePhasesAndMissingSessionNeverShowReceipt() {
        val state = mapped()
        RecordPhase.entries.filterNot { it in setOf(RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING, RecordPhase.PAUSED) }
            .forEach { assertTrue(recordingSampleLines(state.copy(phase = it)).isEmpty()) }
        assertTrue(recordingSampleLines(state.copy(activeSessionId = null)).isEmpty())
        assertTrue(recordingSampleLines(state.copy(activeSessionId = "")).isEmpty())
        assertEquals(RecordFailure.UNKNOWN, mapped(RecordingStatus.FAILED, reason = "speed_jump").failure)
    }
}
