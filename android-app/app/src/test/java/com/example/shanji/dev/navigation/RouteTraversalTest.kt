package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.*
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

/** Synthetic local geometry, not physical location accuracy or proof of route traversal. */
class RouteTraversalTest {
    private val scale = 180.0 / (PI * 6_371_008.8)
    private fun coordinate(x: Double, y: Double = 0.0) = Wgs84Coordinate(y * scale, x * scale)
    private fun route(vararg rows: List<Pair<Double, Double>>): Track {
        var order = 0
        return Track("synthetic", null, rows.mapIndexed { segment, coordinates ->
            TrackSegment(0, segment, segment, coordinates.mapIndexed { point, xy ->
                TrackPoint(order++, 0, segment, point, coordinate(xy.first, xy.second),
                    null, SourceStatus.SOURCE_MISSING, null, null, SourceStatus.SOURCE_MISSING)
            })
        }, 1, emptySet())
    }
    private fun line() = route(listOf(0.0 to 0.0, 200.0 to 0.0))
    private fun matched(progress: Double, seconds: Long, segment: Int = 0, edge: Int = 0,
        status: RouteFollowingStatus = RouteFollowingStatus.MATCHED, accuracy: Float? = 5f,
        generation: Long = 1L, id: String? = null, ambiguous: Boolean = false,
        x: Double = progress, y: Double = 0.0) = RouteFollowingResult(
        NavigationFix(coordinate(x, y), seconds * 1_000_000_000L, seconds * 1_000_000_000L,
            NavigationFixSource.SYSTEM_GPS, generation, reportedAccuracyMeters = accuracy,
            algorithmVersion = "synthetic", observationId = id), status,
        progressMeters = progress, crossTrackMeters = 0.0, ambiguity = ambiguous,
        reason = "SYNTHETIC", matchedSegmentIndex = segment, matchedEdgeIndex = edge)
    private fun x(coordinate: Wgs84Coordinate) = coordinate.longitudeDeg / scale
    private fun assertCoordinate(expected: Wgs84Coordinate, actual: Wgs84Coordinate) {
        assertEquals(expected.latitudeDeg, actual.latitudeDeg, 1e-12)
        assertEquals(expected.longitudeDeg, actual.longitudeDeg, 1e-12)
    }

    @Test fun firstObservationDoesNotPaintFromStartAndSecondPaintsOnlyTheirInterval() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        assertNull(tracker.update(matched(50.0, 0)).overlay)
        val source = matched(60.0, 5, generation = 2)
        val snapshot = tracker.update(source)
        assertEquals(10.0, snapshot.confirmedMeters, 1e-6)
        assertEquals(50.0, x(snapshot.overlay!!.segments.single().first()), 1e-6)
        assertEquals(60.0, x(snapshot.overlay!!.segments.single().last()), 1e-6)
        assertEquals(coordinate(60.0), source.fix!!.coordinateWgs84)
    }

    @Test fun reverseAndRetracingUseIntervalUnionWithoutDoubleCounting() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        tracker.update(matched(60.0, 0))
        assertEquals(10.0, tracker.update(matched(50.0, 5)).confirmedMeters, 1e-6)
        assertEquals(10.0, tracker.update(matched(60.0, 10)).confirmedMeters, 1e-6)
        val extended = tracker.update(matched(70.0, 15))
        assertEquals(20.0, extended.confirmedMeters, 1e-6)
        assertEquals(1, extended.overlay!!.segments.size)
    }

    @Test fun interruptionAndLongGapKeepCoveredIntervalsButNeverFillTheHole() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        tracker.update(matched(20.0, 0)); tracker.update(matched(30.0, 5))
        tracker.update(matched(35.0, 6, status = RouteFollowingStatus.STALE))
        assertEquals(10.0, tracker.update(matched(50.0, 7)).confirmedMeters, 1e-6)
        val separated = tracker.update(matched(60.0, 12))
        assertEquals(20.0, separated.confirmedMeters, 1e-6)
        assertEquals(2, separated.overlay!!.segments.size)
        assertEquals(30.0, x(separated.overlay!!.segments.first().last()), 1e-6)
        assertEquals(50.0, x(separated.overlay!!.segments.last().first()), 1e-6)
        assertEquals(20.0, tracker.update(matched(80.0, 23)).confirmedMeters, 1e-6)
        assertEquals(30.0, tracker.update(matched(90.0, 28)).confirmedMeters, 1e-6)
    }

    @Test fun ambiguityQualityOffRouteAndUnavailableAllBreakOnlyTheAnchor() {
        for (status in listOf(RouteFollowingStatus.AMBIGUOUS, RouteFollowingStatus.QUALITY_INSUFFICIENT,
            RouteFollowingStatus.OFF_ROUTE, RouteFollowingStatus.UNAVAILABLE)) {
            val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
            tracker.update(matched(20.0, 0)); tracker.update(matched(30.0, 5))
            tracker.update(matched(35.0, 6, status = status))
            assertEquals(10.0, tracker.update(matched(50.0, 7)).confirmedMeters, 1e-6)
        }
    }

    @Test fun crossSegmentNeverBridgesEvenWhenCoordinatesMeet() {
        val index = RouteFollowingIndex.fromTrack(route(
            listOf(0.0 to 0.0, 20.0 to 0.0), listOf(20.0 to 0.0, 40.0 to 0.0)))
        val tracker = RouteTraversalTracker(index)
        tracker.update(matched(10.0, 0)); tracker.update(matched(20.0, 5))
        assertEquals(10.0, tracker.update(matched(0.0, 6, segment = 1, x = 20.0)).confirmedMeters, 1e-6)
        val both = tracker.update(matched(10.0, 11, segment = 1, x = 30.0))
        assertEquals(20.0, both.confirmedMeters, 1e-6)
        assertEquals(2, both.overlay!!.segments.size)
    }

    @Test fun duplicatesOldTimesAndGenerationDoNotProduceCoverage() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        val source = matched(20.0, 0, id = "one")
        tracker.update(source)
        assertEquals(0.0, tracker.update(source).confirmedMeters, 0.0)
        assertEquals(0.0, tracker.update(matched(30.0, 5, id = "one")).confirmedMeters, 0.0)
        assertEquals(10.0, tracker.update(matched(30.0, 6, id = "two", generation = 2)).confirmedMeters, 1e-6)
        assertEquals(10.0, tracker.update(matched(40.0, 7, generation = 1)).confirmedMeters, 1e-6)
        assertEquals(10.0, tracker.update(matched(50.0, 8, generation = 3)).confirmedMeters, 1e-6)
    }

    @Test fun wideUncertaintyCannotAllowLargeJumpAndZeroMotionAddsNothing() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        tracker.update(matched(20.0, 0, accuracy = 10f))
        assertEquals(0.0, tracker.update(matched(80.0, 5, accuracy = 10f)).confirmedMeters, 0.0)
        assertEquals(0.0, tracker.update(matched(80.0, 6)).confirmedMeters, 0.0)
        assertEquals(0.0, tracker.update(matched(90.0, 7, accuracy = 25f)).confirmedMeters, 0.0)
        assertEquals(0.0, tracker.update(matched(100.0, 8)).confirmedMeters, 0.0)
        assertEquals(10.0, tracker.update(matched(110.0, 13)).confirmedMeters, 1e-6)
    }

    @Test fun overlayIncludesOriginalTurnAndPartialEndpointsWithoutDiagonalShortcut() {
        val index = RouteFollowingIndex.fromTrack(route(listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 10.0)))
        val tracker = RouteTraversalTracker(index)
        tracker.update(matched(5.0, 0))
        val turned = tracker.update(matched(15.0, 5, edge = 1, x = 10.0, y = 5.0))
        val points = turned.overlay!!.segments.single()
        assertEquals(3, points.size)
        assertCoordinate(coordinate(10.0), points[1])
        assertCoordinate(coordinate(5.0), points.first())
        assertCoordinate(coordinate(10.0, 5.0), points.last())
        assertEquals(10.0, turned.confirmedMeters, 1e-6)
    }

    @Test fun displayBudgetFreezesPreviousOverlayAndNeverSamplesAcrossUnpaintedGaps() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()), maximumDisplayPoints = 4)
        tracker.update(matched(10.0, 0)); tracker.update(matched(20.0, 5))
        tracker.update(matched(30.0, 6, status = RouteFollowingStatus.STALE))
        tracker.update(matched(40.0, 7)); val previous = tracker.update(matched(50.0, 12))
        assertEquals(4, previous.overlay!!.displayPointCount)
        tracker.update(matched(55.0, 13, status = RouteFollowingStatus.AMBIGUOUS))
        tracker.update(matched(70.0, 14))
        val limited = tracker.update(matched(80.0, 19))
        assertTrue(limited.limited)
        assertSame(previous.overlay, limited.overlay)
        assertEquals(previous.confirmedMeters, limited.confirmedMeters, 0.0)
        assertEquals("LIMITED_DISPLAY_BUDGET", limited.reason)
        assertSame(limited, tracker.update(matched(90.0, 24)))
        assertFalse(tracker.update(matched(10.0, 25), trackingEpoch = 1).limited)
    }

    @Test fun intervalBudgetAndDenseOriginalGeometryFailWithoutTruncatingCoverage() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()), maximumIntervals = 1)
        tracker.update(matched(10.0, 0)); val previous = tracker.update(matched(20.0, 5))
        tracker.update(matched(25.0, 6, status = RouteFollowingStatus.OFF_ROUTE))
        tracker.update(matched(40.0, 7))
        assertTrue(tracker.update(matched(50.0, 12)).limited)
        assertSame(previous.overlay, tracker.update(matched(60.0, 17)).overlay)
        val dense = route((0..10).map { it.toDouble() to 0.0 })
        val bounded = RouteTraversalTracker(RouteFollowingIndex.fromTrack(dense), maximumDisplayPoints = 3)
        bounded.update(matched(0.0, 0))
        val stopped = bounded.update(matched(10.0, 5, edge = 9))
        assertTrue(stopped.limited)
        assertNull(stopped.overlay)
        assertEquals(0.0, stopped.confirmedMeters, 0.0)
    }

    @Test fun staleObservationPreventsLaterOldMatchedCallbacksFromAnchoring() {
        val tracker = RouteTraversalTracker(RouteFollowingIndex.fromTrack(line()))
        tracker.update(matched(10.0, 0))
        tracker.update(matched(30.0, 10, status = RouteFollowingStatus.STALE))
        assertEquals("DUPLICATE_OBSERVATION", tracker.update(matched(25.0, 8)).reason)
        assertEquals(0.0, tracker.update(matched(40.0, 12)).confirmedMeters, 0.0)
    }

    @Test fun evidenceDisplayFieldsExistOnlyForFreshUsableMatchingResults() {
        val engine = RouteFollowingEngine(RouteFollowingIndex.fromTrack(line()))
        fun nav(x: Double, y: Double, time: Long) = NavigationSnapshot(matched(x, time, x = x, y = y).fix,
            NavigationStatus.UNCERTAIN, "SYNTHETIC")
        val inside = engine.update(nav(50.0, 0.0, 0))
        assertEquals(25.0, inside.deviationThresholdMeters!!, 0.0)
        assertEquals(0, inside.outsideObservationCount)
        assertEquals(1, engine.update(nav(50.0, 50.0, 1)).outsideObservationCount)
        assertEquals(2, engine.update(nav(50.0, 50.0, 3)).outsideObservationCount)
        val outside = engine.update(nav(50.0, 50.0, 6))
        assertEquals(RouteFollowingStatus.OFF_ROUTE, outside.status)
        assertEquals(3, outside.outsideObservationCount)
        assertEquals(25.0, outside.deviationThresholdMeters!!, 0.0)
        val unavailable = engine.update(NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "GPS_DISABLED"))
        assertNull(unavailable.deviationThresholdMeters)
        assertEquals(0, unavailable.outsideObservationCount)
    }
}
