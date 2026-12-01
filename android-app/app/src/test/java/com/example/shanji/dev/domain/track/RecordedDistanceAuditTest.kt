package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class RecordedDistanceAuditTest {
    private fun sample(sequence: Long, seconds: Long, longitude: Double, segment: Int = 0) = RecordedSample(
        "00000000-0000-0000-0000-000000000501", sequence, segment, 0.0, longitude,
        1_790_000_000_000 + seconds * 1000, seconds * 1_000_000_000,
        "gps", 5.0, null, null, 1_790_000_000_000 + seconds * 1000,
    )
    private fun project(samples: List<RecordedSample>, cap: Int = 512) =
        RecordedTrackProjector.project(samples, cap, confirmSegmentStarts = true)

    @Test fun spikeDistancesRemainInRawMetricButAreFullyAttributedWithoutBridgingHiddenPoint() {
        val raw = listOf(sample(1,0,0.0), sample(2,5,0.0001), sample(3,10,0.006),
            sample(4,15,0.00012), sample(5,20,0.00014))
        val original = raw.toList()
        val result = project(raw)
        val audit = result.outline.recordedDistanceAudit!!
        assertEquals(4, audit.totalConnectionCount)
        assertEquals(2, audit.continuous.connectionCount)
        assertEquals(2, audit.unconfirmedEndpoint.connectionCount)
        assertEquals(0, audit.samplingGap.connectionCount)
        assertTrue(audit.uncertainDistanceM > 1200)
        // Only original 1->2 and 4->5, never an invented 2->4 bridge.
        assertEquals(TrackAnalyzer.distanceM(Wgs84Coordinate(0.0,0.0), Wgs84Coordinate(0.0,0.00012)),
            audit.continuous.distanceM, 1e-8)
        assertEquals(result.distance.value!!, audit.totalDistanceM, 1e-8)
        assertEquals(audit, result.displayTrack!!.recordedDistanceAudit)
        assertEquals(original, raw)
    }

    @Test fun gapsAndUnconfirmedEndpointsCannotDoubleCountTheSameConnection() {
        val result = project(listOf(sample(1,0,0.0),sample(2,5,0.0001),sample(3,160,0.006),
            sample(4,225,0.00012),sample(5,230,0.00014)))
        val audit = result.outline.recordedDistanceAudit!!
        assertEquals(2, audit.samplingGap.connectionCount)
        assertEquals(0, audit.unconfirmedEndpoint.connectionCount)
        assertEquals(4, audit.totalConnectionCount)
        assertEquals(result.distance.value!!, audit.totalDistanceM, 1e-8)
    }

    @Test fun gapThresholdUsesOriginalMonotonicTimeAndIsStrictlyGreaterThanThirtySeconds() {
        val base = listOf(sample(1,0,0.0),sample(2,5,0.00001),sample(3,35,0.00002),sample(4,65,0.00003))
        val boundary = project(base).outline.recordedDistanceAudit!!
        assertEquals(3, boundary.continuous.connectionCount)
        assertEquals(0, boundary.samplingGap.connectionCount)
        val shiftedUtc = base.mapIndexed { index, point -> point.copy(capturedAtMsUtc = index * 1_000_000L) }
        assertEquals(boundary, project(shiftedUtc).outline.recordedDistanceAudit)
        val gap = base.toMutableList().also { it[3] = it[3].copy(elapsedRealtimeNanos = 65_000_000_001L) }
        assertEquals(1, project(gap).outline.recordedDistanceAudit!!.samplingGap.connectionCount)
    }

    @Test fun newSegmentWithRestartedMonotonicClockNeverAddsDistanceBetweenSegments() {
        val raw = listOf(sample(1,0,0.0),sample(2,5,0.0001),
            sample(3,0,1.0,1),sample(4,5,1.0001,1))
        val audit = project(raw).outline.recordedDistanceAudit!!
        assertEquals(2, audit.totalConnectionCount)
        assertEquals(0, audit.uncertainConnectionCount)
        assertTrue(audit.totalDistanceM < 30)
    }

    @Test fun auditUsesAllOriginalEdgesWhenDisplayIsReducedOrMapBudgetCannotFit() {
        val raw = (0..19).map { sample(it+1L,it*5L,it*0.00001) }
        val full = project(raw)
        val reduced = project(raw,2)
        assertEquals(2, reduced.displayPointCount)
        assertEquals(19, reduced.outline.recordedDistanceAudit!!.continuous.connectionCount)
        assertEquals(full.outline.recordedDistanceAudit, reduced.outline.recordedDistanceAudit)
        val fragments = listOf(sample(1,0,0.0,0),sample(2,5,0.00001,0),
            sample(3,0,1.0,1),sample(4,5,1.00001,1))
        val noMap = project(fragments,2)
        assertNull(noMap.displayTrack)
        assertEquals(2, noMap.outline.recordedDistanceAudit!!.totalConnectionCount)
    }

    @Test fun legacyQualityAndDisabledConfirmationCannotClaimACleanAssessment() {
        val raw = listOf(sample(1,0,0.0),sample(2,5,0.0001))
        assertNull(project(raw.map { it.copy(horizontalAccuracyM = 135.0) }).outline.recordedDistanceAudit)
        assertNull(RecordedTrackProjector.project(raw).outline.recordedDistanceAudit)
        assertNull(RecordedTrackProjector.project(raw,confirmSegmentStarts=true,guardContinuousJumps=false).outline.recordedDistanceAudit)
        assertNull(project(raw.map { it.copy(horizontalAccuracyM = null) }).outline.recordedDistanceAudit)
    }

    @Test fun emptyAndPendingSinglePointHaveNoConnectionsRatherThanInventedMileage() {
        val empty = project(emptyList())
        val single = project(listOf(sample(1,0,0.0)))
        assertNull(empty.distance.value)
        assertEquals(0, empty.outline.recordedDistanceAudit!!.totalConnectionCount)
        assertEquals(0, single.outline.recordedDistanceAudit!!.totalConnectionCount)
        assertEquals(0.0, single.outline.recordedDistanceAudit!!.uncertainDistanceM, 0.0)
        assertEquals(1, single.outline.recoveryUnconfirmedPointCount)
    }

    @Test fun rebuiltSnapshotPromotesOnlyNewlyConfirmedEdgesAndPreservesRawDistance() {
        val start = listOf(sample(1,0,0.0),sample(2,5,0.0001),sample(3,40,0.0002))
        val pending = project(start).outline.recordedDistanceAudit!!
        assertEquals(1,pending.samplingGap.connectionCount)
        val completed = start + sample(4,45,0.00021)
        val result = project(completed)
        val rebuilt = project(completed.toList())
        assertEquals(result, rebuilt)
        assertEquals(2,result.outline.recordedDistanceAudit!!.continuous.connectionCount)
        assertEquals(result.distance.value!!,result.outline.recordedDistanceAudit!!.totalDistanceM,1e-8)
    }
}
