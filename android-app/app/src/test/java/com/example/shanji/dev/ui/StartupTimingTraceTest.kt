package com.example.shanji.dev.ui

import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import org.junit.Assert.*
import org.junit.Test

class StartupTimingTraceTest {
    private fun state() = RecordingServiceState("s", RecordingStatus.RECORDING, segmentIndex = 2,
        startupObservationState = "OBSERVING", startupRetentionStatus = "ACKNOWLEDGED_PREFIX",
        startupObservationCount = 1, startupAckCount = 1, startupWindowSessionId = "s",
        startupRegistrationEpoch = 7, currentRegistrationEpoch = 7, startupSegmentIndex = 2,
        startupFirstObservationOrdinal = 0, startupFirstReceivedElapsedNanos = 10,
        startupFirstAckElapsedNanos = 20, startupStatePublishedElapsedNanos = 30)

    @Test fun exactObservationKeepsIndependentStageFacts() {
        val trace = startupTimingTrace(state(), 40)!!
        assertEquals("s", trace.sessionId); assertEquals(7L, trace.registrationEpoch)
        assertEquals(2, trace.segmentIndex); assertEquals(0L, trace.observationOrdinal)
        assertEquals(10L, trace.receivedElapsedNanos); assertEquals(20L, trace.syncedElapsedNanos)
        assertEquals(30L, trace.statePublishedElapsedNanos); assertEquals(40L, trace.stateReceivedByModelElapsedNanos)
    }
    @Test fun oldBroadcastAndMissingSourceFactsStayUnknown() {
        assertNull(startupTimingTrace(RecordingServiceState("s", RecordingStatus.RECORDING), 40))
        assertNull(startupTimingTrace(state().copy(startupFirstObservationOrdinal = null), 40))
        assertNull(startupTimingTrace(state().copy(startupFirstReceivedElapsedNanos = null), 40))
    }
    @Test fun staleSessionGenerationAndSegmentNeverShowTiming() {
        for (s in listOf(state().copy(startupWindowSessionId = "old"),
            state().copy(currentRegistrationEpoch = 8), state().copy(startupSegmentIndex = 3)))
            assertNull(startupTimingTrace(s, 40))
    }
    @Test fun unsyncedAndUnavailableSuffixNeverInventAnAck() {
        val trace = startupTimingTrace(state().copy(startupAckCount = 0,
            startupRetentionStatus = "PENDING_ACK", startupFirstAckElapsedNanos = null), 40)!!
        assertNull(trace.syncedElapsedNanos); assertEquals(30L, trace.statePublishedElapsedNanos)
        assertNull(startupTimingTrace(state().copy(startupAckCount = 0), 40)!!.syncedElapsedNanos)
    }
    @Test fun invalidOrderingSuppressesOnlyUnsupportedStageFacts() {
        assertNull(startupTimingTrace(state().copy(startupFirstAckElapsedNanos = 9), 40)!!.syncedElapsedNanos)
        val badPublish = startupTimingTrace(state().copy(startupStatePublishedElapsedNanos = 19), 40)!!
        assertEquals(20L, badPublish.syncedElapsedNanos)
        assertNull(badPublish.statePublishedElapsedNanos); assertNull(badPublish.stateReceivedByModelElapsedNanos)
        assertNull(startupTimingTrace(state(), 29)!!.stateReceivedByModelElapsedNanos)
    }
    @Test fun realZeroIsKeptButMissingClockDoesNotBecomeZero() {
        val zero = state().copy(startupFirstReceivedElapsedNanos = 0,
            startupFirstAckElapsedNanos = 0, startupStatePublishedElapsedNanos = 0)
        assertEquals(0L, startupTimingTrace(zero, 0)!!.stateReceivedByModelElapsedNanos)
        assertNull(startupTimingTrace(zero, null)!!.stateReceivedByModelElapsedNanos)
    }
    @Test fun invalidCountsAndDisabledObservationCannotCertifyTiming() {
        assertNull(startupTimingTrace(state().copy(startupAckCount = 2), 40))
        assertNull(startupTimingTrace(state().copy(startupObservationState = "DISABLED"), 40))
    }
}
