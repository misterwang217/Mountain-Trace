package com.example.shanji.dev.domain.track

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedTrackProjectorTest {
    @Test fun followingReferenceKeepsFullPointsWhenDisplayIsDownsampled() {
        val samples = (0..30).map { sample(it+1L, 0, 30.0, 120.0+it*0.00001, it*5000L) }
        val snapshot = samples.toList()
        val projection = RecordedTrackProjector.project(samples, maxDisplayPoints = 4, confirmSegmentStarts = true)
        val reference = checkNotNull(projection.followingTrack)
        assertEquals(31, reference.pointCount)
        assertEquals(4, projection.displayPointCount)
        assertEquals(samples.map { it.longitudeDeg }, reference.segments.flatMap { it.points }.map { it.coordinate.longitudeDeg })
        assertEquals(snapshot, samples)
    }

    @Test fun followingReferencePreservesMonotonicGapsWithoutInventingEdges() {
        val samples = listOf(sample(1,0,30.0,120.0,0),sample(2,0,30.0,120.00001,5000),
            sample(3,0,30.0,120.00002,40000),sample(4,0,30.0,120.00003,45000))
        val projection = RecordedTrackProjector.project(samples, confirmSegmentStarts = true)
        assertEquals(listOf(2,2), checkNotNull(projection.followingTrack).segments.map { it.points.size })
        assertEquals(4, projection.sourcePointCount)
        assertEquals(1, projection.segmentCount)
    }

    @Test fun unassessedLegacyAndDisabledConfirmationCannotEnableRecordedFollowing() {
        val samples = listOf(sample(1,0,30.0,120.0,0),sample(2,0,30.0,120.00001,5000))
        assertNull(RecordedTrackProjector.project(samples).followingTrack)
        assertNull(RecordedTrackProjector.project(samples, confirmSegmentStarts = true,
            guardContinuousJumps = false).followingTrack)
        assertNull(RecordedTrackProjector.project(samples.map { it.copy(horizontalAccuracyM = 100.0) },
            confirmSegmentStarts = true).followingTrack)
    }

    private val sessionId = "00000000-0000-0000-0000-000000000501"

    @Test fun confirmedStartupProjectionKeepsRawSinglePointAndRebuildsAfterNewSegment() {
        val original = listOf(sample(1, 0, 0.0, 0.006, 0), sample(2, 0, 0.0, 0.0001, 5000),
            sample(3, 0, 0.0, 0.00012, 10000), sample(4, 1, 0.0, 0.0002, 15000))
        val single = RecordedTrackProjector.project(original.take(1), confirmSegmentStarts = true)
        assertEquals(1, single.sourcePointCount); assertEquals(0, single.displayPointCount)
        assertEquals(1, single.outline.recoveryUnconfirmedPointCount)
        val pending = RecordedTrackProjector.project(original, confirmSegmentStarts = true)
        assertEquals(4, pending.sourcePointCount); assertEquals(2, pending.segmentCount)
        assertEquals(2, pending.displayPointCount)
        assertTrue(pending.distance.value!! > 600)
        val completed = original + sample(5, 1, 0.0, 0.00022, 20000)
        val result = RecordedTrackProjector.project(completed, confirmSegmentStarts = true)
        assertEquals(listOf(2, 2), result.displayTrack!!.segments.map { it.size })
        assertEquals(1, result.outline.recoveryUnconfirmedPointCount)
        assertFalse(checkNotNull(result.followingTrack).segments.flatMap { it.points }.any { it.coordinate.longitudeDeg == 0.006 })
        assertEquals(result, RecordedTrackProjector.project(completed.toList(), confirmSegmentStarts = true))
        assertEquals(0.006, original.first().longitudeDeg, 0.0)
    }

    @Test fun longMonotonicGapBreaksMapEvenWhenWallClockLooksContinuous() {
        val points = listOf(sample(1, 0, 0.0, 0.0, 1000),
            sample(2, 0, 0.0, 0.006, 2000).copy(elapsedRealtimeNanos = 161_000_000_000),
            sample(3, 0, 0.0, 0.0001, 3000).copy(elapsedRealtimeNanos = 226_000_000_000))
        val original = points.toList()
        val result = RecordedTrackProjector.project(points)
        assertEquals(listOf(1), result.displayTrack!!.segments.map { it.size })
        assertEquals(0, result.displayTrack.discontinuityCount)
        assertEquals(3, result.displayTrack.sourcePointCount)
        assertEquals(1, result.displayTrack.displayPointCount)
        assertEquals(2, result.displayTrack.recoveryUnconfirmedPointCount)
        // Drawing fragments must not change original segment counts or analysis.
        assertEquals(listOf(1), result.outline.segments.map { it.points.size })
        assertEquals(0, result.outline.discontinuityCount)
        assertEquals(1, result.segmentCount)
        assertTrue(result.distance.value!! > 1200)
        assertEquals(original, points)
    }

    @Test fun wallClockJumpCannotBreakAContinuousMonotonicRecordingMap() {
        val points = listOf(sample(1, 0, 0.0, 0.0, 1000),
            sample(2, 0, 0.0, 0.0001, 900000).copy(elapsedRealtimeNanos = 6_000_000_000))
        val result = RecordedTrackProjector.project(points)
        assertEquals(listOf(2), result.displayTrack!!.segments.map { it.size })
        assertEquals(0, result.displayTrack.discontinuityCount)
        assertEquals(listOf(2), result.outline.segments.map { it.points.size })
        assertEquals(0, result.outline.discontinuityCount)
    }

    @Test fun continuityBoundaryAndPauseSegmentsArePreserved() {
        val points = listOf(sample(1, 0, 0.0, 0.0, 0), sample(2, 0, 0.0, 0.0001, 30000),
            sample(3, 0, 0.0, 0.0002, 60001), sample(4, 1, 0.0, 0.0003, 61000))
        val result = RecordedTrackProjector.project(points)
        assertEquals(listOf(2, 1), result.displayTrack!!.segments.map { it.size })
        assertEquals(0, result.displayTrack.discontinuityCount)
        assertEquals(2, result.segmentCount)
    }

    @Test fun fragmentedRecordingMapCannotExceedEndpointBudget() {
        val points = (0..4).map { sample(it+1L, 0, 0.0, it*0.0001, it*31000L) }
        val result = RecordedTrackProjector.project(points, maxDisplayPoints = 2)
        assertEquals(1, result.displayTrack!!.displayPointCount)
        assertEquals(4, result.displayTrack.recoveryUnconfirmedPointCount)
        assertEquals(5, result.sourcePointCount)
        assertEquals(listOf(1), result.outline.segments.map { it.points.size })
        assertEquals(1, result.segmentCount)
        assertEquals(4, result.outline.recoveryUnconfirmedPointCount)
    }

    @Test
    fun handlesZeroAndSinglePointSessionsWithAnalyzerMetricSemantics() {
        val empty = RecordedTrackProjector.project(emptyList())
        assertEquals(0, empty.sourcePointCount)
        assertEquals(0, empty.segmentCount)
        assertNull(empty.distance.value)
        assertEquals("insufficient_points", empty.distance.missingReason)
        assertNull(empty.totalTime.value)

        val single = RecordedTrackProjector.project(listOf(sample(1, 0, 31.0, 121.0, 1_000)))
        assertEquals(1, single.sourcePointCount)
        assertEquals(1, single.segmentCount)
        assertEquals(0.0, single.distance.value!!, 0.0)
        assertEquals(0.0, single.totalTime.value!!, 0.0)
        assertEquals(1, single.displayPointCount)
    }

    @Test
    fun keepsSegmentsSeparateAndMatchesAnalyzerDistanceRule() {
        val samples = listOf(
            sample(1, 0, 0.0, 0.0, 1_000),
            sample(2, 0, 0.0, 0.001, 2_000),
            sample(3, 2, 1.0, 1.0, 3_000),
            sample(4, 2, 1.0, 1.001, 4_000),
        )

        val projection = RecordedTrackProjector.project(samples)

        assertEquals(2, projection.segmentCount)
        assertEquals(listOf(2, 2), projection.outline.segments.map { it.points.size })
        val expectedDistance = TrackAnalyzer.distanceM(Wgs84Coordinate(0.0, 0.0), Wgs84Coordinate(0.0, 0.001)) +
            TrackAnalyzer.distanceM(Wgs84Coordinate(1.0, 1.0), Wgs84Coordinate(1.0, 1.001))
        assertEquals(expectedDistance, projection.distance.value!!, 1e-8)
        assertEquals(3.0, projection.totalTime.value!!, 0.0)
        assertEquals(listOf(2, 2), projection.displayTrack!!.segments.map { it.size })
        assertEquals(samples.map { Wgs84Coordinate(it.latitudeDeg, it.longitudeDeg) },
            projection.displayTrack.segments.flatten())
    }

    @Test
    fun preservesUnknownTimeAndAltitudeMetrics() {
        val unknownTime = RecordedTrackProjector.project(listOf(
            sample(1, 0, 31.0, 121.0, 2_000, altitudeM = 100.0),
            sample(2, 0, 31.001, 121.0, 1_000, altitudeM = 105.0),
        ))
        assertNull(unknownTime.totalTime.value)
        assertEquals("non_monotonic_time", unknownTime.totalTime.missingReason)

        val unknownAltitude = RecordedTrackProjector.project(listOf(
            sample(1, 0, 31.0, 121.0, 1_000),
            sample(2, 0, 31.001, 121.0, 2_000),
        ))
        assertNull(unknownAltitude.minimumAltitude.value)
        assertEquals("source_missing", unknownAltitude.minimumAltitude.missingReason)
        assertNull(unknownAltitude.maximumAltitude.value)
        assertNull(unknownAltitude.elevationGain.value)
        assertEquals("incomplete_source", unknownAltitude.elevationGain.missingReason)
    }

    @Test
    fun outlineRespectsBuilderCapAndRetainsEndpoints() {
        val samples = (0 until 20).map { index ->
            sample(index + 1L, 0, 30.0, 120.0 + index * 0.001, index * 1_000L)
        }

        val projection = RecordedTrackProjector.project(samples, maxDisplayPoints = 4)

        assertEquals(20, projection.sourcePointCount)
        assertEquals(4, projection.displayPointCount)
        assertTrue(projection.outline.segments.single().points.first().x < 0.001f)
        assertTrue(projection.outline.segments.single().points.last().x > 0.999f)
        assertEquals(4, projection.displayTrack!!.displayPointCount)
        assertEquals(Wgs84Coordinate(samples.first().latitudeDeg, samples.first().longitudeDeg),
            projection.displayTrack.segments.single().first())
        assertEquals(Wgs84Coordinate(samples.last().latitudeDeg, samples.last().longitudeDeg),
            projection.displayTrack.segments.single().last())
    }

    @Test fun manySegmentsKeepOutlineWhenMapEndpointBudgetCannotFit() {
        val samples = (0 until 5).map { index -> sample(index + 1L, index, 30.0, 120.0, index * 1000L) }
        val projection = RecordedTrackProjector.project(samples, maxDisplayPoints = 4)
        assertEquals(5, projection.segmentCount)
        assertNull(projection.displayTrack)
        assertEquals(5, projection.outline.sourcePointCount)
        assertEquals(0.0, projection.distance.value!!, 0.0)
    }

    @Test fun cornerPreservationChangesOnlyDisplayAndKeepsFullSourceMetrics() {
        val coordinates = listOf(Wgs84Coordinate(0.0, 0.0), Wgs84Coordinate(0.0, 0.001),
            Wgs84Coordinate(0.001, 0.001)) + List(98) { Wgs84Coordinate(0.001, 0.001) }
        val samples = coordinates.mapIndexed { index, coordinate ->
            sample(index + 1L, 0, coordinate.latitudeDeg, coordinate.longitudeDeg,
                index * 1_000L, altitudeM = 100.0 + index)
        }
        val snapshot = samples.toList()
        val reduced = RecordedTrackProjector.project(samples, maxDisplayPoints = 3)
        val full = RecordedTrackProjector.project(samples, maxDisplayPoints = 101)
        assertEquals(coordinates.take(3), reduced.displayTrack!!.segments.single())
        assertEquals(101, reduced.sourcePointCount)
        assertEquals(full.distance, reduced.distance)
        assertEquals(full.totalTime, reduced.totalTime)
        assertEquals(full.minimumAltitude, reduced.minimumAltitude)
        assertEquals(full.maximumAltitude, reduced.maximumAltitude)
        assertEquals(full.elevationGain, reduced.elevationGain)
        assertEquals(snapshot, samples)
        assertEquals(coordinates, full.displayTrack!!.segments.single())
    }

    @Test fun snapshotRebuildConfirmsRecoveryWithoutLosingOriginalPointsOrMetrics() {
        val original = listOf(sample(1, 0, 0.0, 0.0, 0),
            sample(2, 0, 0.0, 0.006, 160000),
            sample(3, 0, 0.0, 0.0001, 225000),
            sample(4, 0, 0.0, 0.00012, 230000))
        val waiting = RecordedTrackProjector.project(original.take(3))
        assertEquals(3, waiting.sourcePointCount)
        assertEquals(2, waiting.outline.recoveryUnconfirmedPointCount)
        val resumed = RecordedTrackProjector.project(original)
        val rebuilt = RecordedTrackProjector.project(original.toList())
        assertEquals(resumed, rebuilt)
        assertEquals(4, resumed.sourcePointCount)
        assertEquals(1, resumed.segmentCount)
        assertEquals(1, resumed.outline.recoveryUnconfirmedPointCount)
        assertEquals(listOf(1, 2), resumed.displayTrack!!.segments.map { it.size })
        assertEquals(original.filterIndexed { i, _ -> i != 1 }.map { Wgs84Coordinate(it.latitudeDeg, it.longitudeDeg) },
            resumed.displayTrack.segments.flatten())
        assertTrue(resumed.distance.value!! > 1200)
        assertEquals(230.0, resumed.totalTime.value!!, 0.0)
        assertEquals(4, original.size)
        assertEquals(0.006, original[1].longitudeDeg, 0.0)
    }

    @Test fun endSnapshotRetainsUnconfirmedTailAndLegacyQualityKeepsOriginalDisplay() {
        val points = listOf(sample(1, 0, 0.0, 0.0, 0), sample(2, 0, 0.0, 0.006, 40000))
        val ended = RecordedTrackProjector.project(points)
        assertEquals(2, ended.sourcePointCount)
        assertEquals(1, ended.displayPointCount)
        assertEquals(1, ended.outline.recoveryUnconfirmedPointCount)
        val legacy = RecordedTrackProjector.project(points.map { it.copy(horizontalAccuracyM = 135.0) })
        assertEquals(2, legacy.displayPointCount)
        assertEquals(0, legacy.outline.recoveryUnconfirmedPointCount)
        assertEquals(ended.distance, legacy.distance)
    }

    @Test fun productionProjectionWithholdsContinuousSpikeButKeepsRawMetricsAndRebuilds() {
        val raw = listOf(sample(1,0,0.0,0.0,0), sample(2,0,0.0,0.0001,5000),
            sample(3,0,0.0,0.006,10000), sample(4,0,0.0,0.00012,15000),
            sample(5,0,0.0,0.00014,20000))
        val snapshot = raw.toList()
        val legacy = RecordedTrackProjector.project(raw)
        val waiting = RecordedTrackProjector.project(raw.take(3), confirmSegmentStarts = true)
        assertEquals(2, waiting.displayPointCount)
        val guarded = RecordedTrackProjector.project(raw, confirmSegmentStarts = true)
        assertEquals(5, guarded.sourcePointCount)
        assertEquals(4, guarded.displayPointCount)
        assertEquals(1, guarded.outline.recoveryUnconfirmedPointCount)
        assertEquals(listOf(2,2), guarded.displayTrack!!.segments.map { it.size })
        assertFalse(guarded.displayTrack.segments.flatten().any { it.longitudeDeg == 0.006 })
        assertEquals(legacy.distance, guarded.distance)
        assertEquals(legacy.totalTime, guarded.totalTime)
        assertEquals(snapshot, raw)
        assertEquals(guarded, RecordedTrackProjector.project(raw.toList(), confirmSegmentStarts = true))
    }

    private fun sample(
        sequence: Long,
        segmentIndex: Int,
        latitude: Double,
        longitude: Double,
        capturedAtMs: Long,
        altitudeM: Double? = null,
    ) = RecordedSample(
        sessionId = sessionId,
        sequence = sequence,
        segmentIndex = segmentIndex,
        latitudeDeg = latitude,
        longitudeDeg = longitude,
        capturedAtMsUtc = capturedAtMs,
        elapsedRealtimeNanos = capturedAtMs * 1_000_000,
        provider = "gps",
        horizontalAccuracyM = 5.0,
        altitudeM = altitudeM,
        verticalAccuracyM = if (altitudeM == null) null else 8.0,
        receivedAtMsUtc = capturedAtMs,
    )
}
