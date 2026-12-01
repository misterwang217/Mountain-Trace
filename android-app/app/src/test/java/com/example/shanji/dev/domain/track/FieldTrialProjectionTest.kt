package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class FieldTrialProjectionTest {
    private fun sample(n: Long, second: Long, x: Double, accuracy: Double = 5.0, segment: Int = 0) = RecordedSample(
        sessionId = "00000000-0000-0000-0000-000000000501", sequence = n, segmentIndex = segment,
        latitudeDeg = 0.0, longitudeDeg = x / 111195.0, capturedAtMsUtc = second * 1000,
        elapsedRealtimeNanos = second * 1_000_000_000, provider = "gps", horizontalAccuracyM = accuracy,
        altitudeM = null, verticalAccuracyM = null, receivedAtMsUtc = second * 1000)

    @Test fun allCandidatesKeepOriginalMetricsAndSamples() {
        val raw = listOf(sample(1, 0, 21.0, 13.4), sample(2, 9, 0.0), sample(3, 14, 0.2), sample(4, 19, 0.3), sample(5, 24, 8.0))
        val snapshot = raw.toList()
        val baseline = RecordedTrackProjector.project(raw)
        for (mode in FieldTrialMode.entries.filter { it != FieldTrialMode.NONE }) {
            val candidate = RecordedTrackProjector.project(raw, confirmSegmentStarts = true, fieldTrialMode = mode)
            assertEquals(baseline.distance, candidate.distance)
            assertEquals(baseline.totalTime, candidate.totalTime)
            assertEquals(baseline.elevationGain, candidate.elevationGain)
            assertEquals(baseline.sourcePointCount, candidate.sourcePointCount)
            assertEquals(baseline.segmentCount, candidate.segmentCount)
            assertEquals(0, candidate.outline.recoveryUnconfirmedPointCount)
            assertNull(candidate.outline.recordedDistanceAudit)
        }
        assertEquals(snapshot, raw)
        assertNull(baseline.fieldTrialSelection)
        assertEquals(baseline, RecordedTrackProjector.project(raw, fieldTrialMode = FieldTrialMode.NONE))
    }

    @Test fun removedMiddlePointsNeverConnectAcrossGap() {
        val raw = listOf(sample(1, 0, 0.0), sample(2, 5, 1.0, 13.0), sample(3, 10, 2.0), sample(4, 15, 3.0))
        val candidate = RecordedTrackProjector.project(raw, fieldTrialMode = FieldTrialMode.ACCURACY_10M)
        assertEquals(listOf(1, 2), candidate.displayTrack!!.segments.map { it.size })
        assertEquals(4, candidate.sourcePointCount)
        assertEquals(3, candidate.displayPointCount)
        assertEquals(setOf(1L, 3L, 4L), candidate.fieldTrialSelection!!.selectedSequences)
    }

    @Test fun startupNeedsConfirmationButLeavesLaterPauseSegmentVisible() {
        val raw = listOf(sample(1, 0, 0.0), sample(2, 5, 1.0), sample(3, 10, 2.0), sample(4, 20, 12.0, segment = 1))
        val waiting = RecordedTrackProjector.project(raw.take(2), fieldTrialMode = FieldTrialMode.THREE_POINT_START)
        assertEquals(0, waiting.displayPointCount)
        assertEquals(2, waiting.fieldTrialSelection!!.pendingPointCount)
        val confirmed = RecordedTrackProjector.project(raw, fieldTrialMode = FieldTrialMode.THREE_POINT_START)
        assertEquals(setOf(3L, 4L), confirmed.fieldTrialSelection!!.selectedSequences)
        assertEquals(listOf(1, 1), confirmed.displayTrack!!.segments.map { it.size })
    }

    @Test fun bestWindowWaitsForObservationAndDoesNotBackfillDiscardedPoints() {
        val raw = listOf(sample(1, 0, 20.0, 13.0), sample(2, 9, 0.0, 8.0), sample(3, 14, 0.3, 4.0), sample(4, 19, 0.5, 3.0))
        val pending = RecordedTrackProjector.project(raw.take(3), fieldTrialMode = FieldTrialMode.BEST_ACCURACY_15S)
        assertEquals(0, pending.displayPointCount)
        val released = RecordedTrackProjector.project(raw, fieldTrialMode = FieldTrialMode.BEST_ACCURACY_15S)
        assertEquals(setOf(3L, 4L), released.fieldTrialSelection!!.selectedSequences)
        assertEquals(2, released.displayPointCount)
    }
}
