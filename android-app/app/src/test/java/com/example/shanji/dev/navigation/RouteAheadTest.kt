package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.*
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class RouteAheadTest {
    private val scale = 180.0 / (PI * 6_371_008.8)
    private fun p(x: Double, y: Double = 0.0) = Wgs84Coordinate(y * scale, x * scale)
    private fun index(vararg parts: List<Pair<Double, Double>>): RouteFollowingIndex {
        var order = 0
        return RouteFollowingIndex.fromTrack(Track("synthetic", null, parts.mapIndexed { segment, coordinates ->
            TrackSegment(0, segment, segment, coordinates.mapIndexed { i, xy ->
                TrackPoint(order++, 0, segment, i, p(xy.first, xy.second), null,
                    SourceStatus.SOURCE_MISSING, null, null, SourceStatus.SOURCE_MISSING)
            })
        }, 1, emptySet()))
    }
    private fun result(progress: Double = 20.0) = RouteFollowingResult(
        NavigationFix(p(progress), 0L, 0L, NavigationFixSource.SYSTEM_GPS, 1L,
            reportedAccuracyMeters = 5f, algorithmVersion = "synthetic"),
        RouteFollowingStatus.MATCHED, progressMeters = progress, crossTrackMeters = 0.0,
        reason = "SYNTHETIC", matchedSegmentIndex = 0, matchedEdgeIndex = 0)
    private fun line() = index(listOf(0.0 to 0.0, 200.0 to 0.0))
    @Test fun forwardWindowStartsAtMatchAndEnds120MetersAhead() {
        val ahead = line().ahead(result(), RouteDirection.FORWARD, 0L)!!
        assertEquals(120.0, ahead.distanceMeters, .01)
        assertEquals(p(20.0).longitudeDeg, ahead.track.segments.single().first().longitudeDeg, 1e-9)
        assertEquals(p(140.0).longitudeDeg, ahead.track.segments.single().last().longitudeDeg, 1e-9)
        assertEquals(90f, ahead.bearing, .01f)
    }
    @Test fun reverseKeepsChosenDirectionRatherThanInferredMovement() {
        val ahead = line().ahead(result(150.0).copy(direction = RouteDirection.FORWARD), RouteDirection.REVERSE, 0L)!!
        assertEquals(p(150.0).longitudeDeg, ahead.track.segments.single().first().longitudeDeg, 1e-9)
        assertEquals(p(30.0).longitudeDeg, ahead.track.segments.single().last().longitudeDeg, 1e-9)
        assertEquals(270f, ahead.bearing, .01f)
    }
    @Test fun preservesBendInsteadOfDrawingShortcut() {
        val ahead = index(listOf(0.0 to 0.0, 60.0 to 0.0, 60.0 to 120.0)).ahead(result(), RouteDirection.FORWARD, 0L)!!
        assertEquals(3, ahead.track.displayPointCount)
        assertEquals(p(60.0).longitudeDeg, ahead.track.segments.single()[1].longitudeDeg, 1e-9)
        assertEquals(0f, ahead.bearing, .01f)
    }
    @Test fun neverCrossesSegmentGapAndStopsAtEnd() {
        val index = index(listOf(0.0 to 0.0, 50.0 to 0.0), listOf(500.0 to 0.0, 800.0 to 0.0))
        assertEquals(30.0, index.ahead(result(), RouteDirection.FORWARD, 0L)!!.distanceMeters, .01)
        assertNull(index.ahead(result(50.0), RouteDirection.FORWARD, 0L))
        assertNull(index.ahead(result(0.0), RouteDirection.REVERSE, 0L))
    }
    @Test fun uncertainStaleAndDistantMatchesHaveNoSuggestedBranch() {
        val index = line(); val result = result()
        for (status in RouteFollowingStatus.entries.filter { it != RouteFollowingStatus.MATCHED })
            assertNull(index.ahead(result.copy(status = status), RouteDirection.FORWARD, 0L))
        assertNull(index.ahead(result.copy(ambiguity = true), RouteDirection.FORWARD, 0L))
        assertNull(index.ahead(result.copy(crossTrackMeters = 30.0), RouteDirection.FORWARD, 0L))
        assertNull(index.ahead(result, RouteDirection.UNKNOWN, 0L))
        assertNull(index.ahead(result, RouteDirection.FORWARD, 10_000_000_001L))
        assertNull(index.ahead(result, RouteDirection.FORWARD, -1L))
    }
    @Test fun requiresQualityAndValidProgressInSameSegment() {
        val index = line(); val result = result()
        for (accuracy in listOf(null, 0f, 26f)) assertNull(index.ahead(result.copy(
            fix = result.fix!!.copy(reportedAccuracyMeters = accuracy)), RouteDirection.FORWARD, 0L))
        for (progress in listOf(null, -1.0, 201.0, Double.NaN))
            assertNull(index.ahead(result.copy(progressMeters = progress), RouteDirection.FORWARD, 0L))
        assertNull(index.ahead(result.copy(matchedSegmentIndex = 7), RouteDirection.FORWARD, 0L))
    }
    @Test fun denseRouteHasBoundedDisplayAndUnchangedOriginalResult() {
        val index = index((0..2000).map { it / 10.0 to 0.0 }); val result = result()
        val ahead = index.ahead(result, RouteDirection.FORWARD, 0L)!!
        assertEquals(256, ahead.track.displayPointCount)
        assertEquals(p(140.0).longitudeDeg, ahead.track.segments.single().last().longitudeDeg, 1e-9)
        assertEquals(20.0, result.progressMeters!!, 0.0)
        assertEquals(120.0, index.ahead(result, RouteDirection.FORWARD, 0L)!!.distanceMeters, .01)
    }
}
