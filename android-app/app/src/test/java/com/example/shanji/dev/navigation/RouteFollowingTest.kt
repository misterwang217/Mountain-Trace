package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.*
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

/** Independent local synthetic frames; no actual user trace or calibrated GPS truth. */
class RouteFollowingTest {
    private val degreesPerMeter = 180.0 / (PI * 6_371_008.8)
    private fun coordinate(x: Double, y: Double) = Wgs84Coordinate(y * degreesPerMeter, x * degreesPerMeter)
    private fun track(vararg segments: List<Pair<Double, Double>>): Track {
        var order = 0
        return Track("synthetic", null, segments.mapIndexed { segment, coordinates ->
            TrackSegment(0, segment, segment, coordinates.mapIndexed { i, xy ->
                TrackPoint(order++, 0, segment, i, coordinate(xy.first, xy.second),
                    null, SourceStatus.SOURCE_MISSING, null, null, SourceStatus.SOURCE_MISSING)
            })
        }, 1, emptySet())
    }
    private fun line() = track(listOf(0.0 to 0.0, 200.0 to 0.0))
    private fun snapshot(x: Double, y: Double = 0.0, seconds: Long = 0,
        accuracy: Float? = 5f, generation: Long = 1, id: String? = null,
        status: NavigationStatus = NavigationStatus.UNCERTAIN) = NavigationSnapshot(NavigationFix(
        coordinate(x, y), seconds * 1_000_000_000L, seconds * 1_000_000_000L,
        NavigationFixSource.SYSTEM_GPS, generation, reportedAccuracyMeters = accuracy,
        algorithmVersion = "synthetic", observationId = id), status, "SYNTHETIC")
    private fun engine(route: Track = line(), preferred: RouteDirection = RouteDirection.UNKNOWN) =
        RouteFollowingEngine(RouteFollowingIndex.fromTrack(route), preferredDirection = preferred)

    @Test fun straightForwardAndReverseRemainUncalibratedAndPreserveFixIdentity() {
        val forward = engine()
        forward.update(snapshot(20.0, seconds = 0))
        val source = snapshot(50.0, seconds = 6, generation = 2)
        val result = forward.update(source)
        assertSame(source.fix, result.fix)
        assertEquals(RouteFollowingStatus.MATCHED, result.status)
        assertEquals(RouteDirection.FORWARD, result.direction)
        assertEquals(50.0, result.progressMeters!!, 1e-6)
        assertEquals(150.0, result.remainingMeters!!, 1e-6)
        val reverse = engine()
        reverse.update(snapshot(160.0))
        val reversed = reverse.update(snapshot(130.0, seconds = 6))
        assertEquals(RouteDirection.REVERSE, reversed.direction)
        assertEquals(130.0, reversed.remainingMeters!!, 1e-6)
    }

    @Test fun preferredDirectionIsPlannedTargetNotMeasuredMotion() {
        val result = engine(preferred = RouteDirection.REVERSE).update(snapshot(50.0))
        assertEquals(RouteDirection.UNKNOWN, result.direction)
        assertEquals(50.0, result.remainingMeters!!, 1e-6)
        assertNull(engine().update(snapshot(50.0)).remainingMeters)
    }

    @Test fun fullDensePointsAndTurnVertexDoNotManufactureAlternativeRoutes() {
        val dense = track((0..100).map { it.toDouble() to 0.0 })
        assertEquals(RouteFollowingStatus.MATCHED, engine(dense).update(snapshot(50.0)).status)
        val turn = track(listOf(0.0 to 0.0, 50.0 to 0.0, 50.0 to 50.0))
        val result = engine(turn).update(snapshot(50.0, 0.0))
        assertFalse(result.ambiguity)
        assertEquals(50.0, result.progressMeters!!, 1e-6)
        assertEquals(RouteFollowingStatus.MATCHED, result.status)
    }

    @Test fun parallelReturnAndCrossingAreAmbiguousWithoutHistoryForcingSelection() {
        val parallel = track(listOf(0.0 to 0.0, 100.0 to 0.0, 100.0 to 6.0, 0.0 to 6.0))
        val matcher = engine(parallel)
        val result = matcher.update(snapshot(30.0, 3.0))
        assertEquals(RouteFollowingStatus.AMBIGUOUS, result.status)
        assertNull(result.progressMeters)
        val cross = track(listOf(-50.0 to -50.0, 50.0 to 50.0, -50.0 to 50.0, 50.0 to -50.0))
        val crossing = engine(cross)
        crossing.update(snapshot(-30.0, -30.0))
        assertTrue(crossing.update(snapshot(0.0, 0.0, seconds = 5)).ambiguity)
    }

    @Test fun loopStartEndAndExactFoldBackAreAmbiguous() {
        val loop = track(listOf(0.0 to 0.0, 50.0 to 0.0, 50.0 to 50.0, 0.0 to 50.0, 0.0 to 0.0))
        assertTrue(engine(loop).update(snapshot(0.0)).ambiguity)
        val fold = track(listOf(0.0 to 0.0, 100.0 to 0.0, 0.0 to 0.0))
        assertTrue(engine(fold).update(snapshot(40.0)).ambiguity)
    }

    @Test fun independentGpxSegmentsAreNeverBridgedOrGivenGlobalProgress() {
        val separated = track(listOf(0.0 to 0.0, 20.0 to 0.0), listOf(80.0 to 0.0, 100.0 to 0.0))
        val atSecond = engine(separated).update(snapshot(90.0))
        assertEquals(1, atSecond.matchedSegmentIndex)
        assertEquals(10.0, atSecond.progressMeters!!, 1e-6)
        val gap = engine(separated).update(snapshot(50.0))
        assertTrue(gap.ambiguity)
        assertNull(gap.progressMeters)
    }

    @Test fun offRouteRequiresThreeIndependentObservationsAndFiveSecondSpan() {
        val matcher = engine()
        assertEquals(RouteFollowingStatus.QUALITY_INSUFFICIENT, matcher.update(snapshot(50.0, 50.0, 0)).status)
        assertEquals(RouteFollowingStatus.QUALITY_INSUFFICIENT, matcher.update(snapshot(50.0, 50.0, 2, generation = 2)).status)
        assertEquals(RouteFollowingStatus.QUALITY_INSUFFICIENT, matcher.update(snapshot(50.0, 50.0, 4, generation = 3)).status)
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 50.0, 5, generation = 4)).status)
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 5.0, 6, generation = 5)).status)
        assertEquals(RouteFollowingStatus.MATCHED, matcher.update(snapshot(50.0, 5.0, 7, generation = 6)).status)
    }

    @Test fun oneSpikeThenReturnDoesNotEnterOffRouteOrInventDirection() {
        val matcher = engine()
        matcher.update(snapshot(20.0))
        assertNotEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(180.0, 80.0, 1)).status)
        val back = matcher.update(snapshot(22.0, 0.0, 2))
        assertEquals(RouteFollowingStatus.MATCHED, back.status)
        assertEquals(RouteDirection.UNKNOWN, back.direction)
    }

    @Test fun repeatedTimeAndObservationIdentityDoNotAccumulateOffRouteEvidence() {
        val matcher = engine()
        matcher.update(snapshot(50.0, 50.0, 0, id = "one"))
        assertEquals("DUPLICATE_OR_OLD_OBSERVATION", matcher.update(snapshot(50.0, 50.0, 0)).reason)
        assertEquals("DUPLICATE_OR_OLD_OBSERVATION", matcher.update(snapshot(50.0, 50.0, 5, id = "one")).reason)
        assertNotEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 50.0, 6, id = "two")).status)
    }

    @Test fun gapAndNewTrackingEpochResetEvidenceWithoutRejectingNewRequestGenerations() {
        val matcher = engine()
        matcher.update(snapshot(50.0, 50.0, 0, generation = 1))
        matcher.update(snapshot(50.0, 50.0, 3, generation = 2))
        val afterGap = matcher.update(snapshot(50.0, 50.0, 14, generation = 3))
        assertNotEquals(RouteFollowingStatus.OFF_ROUTE, afterGap.status)
        assertEquals(RouteDirection.UNKNOWN, afterGap.direction)
        assertNull(afterGap.progressMeters)
        assertNotEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 50.0, 17, generation = 4), 1L).status)
        assertEquals("OLD_GENERATION", matcher.update(snapshot(50.0, 50.0, 20, generation = 1), 1L).reason)
    }

    @Test fun staleUnavailableAndWideOrUnknownAccuracyClearEvidenceAndFineHints() {
        for (interruption in listOf(
            snapshot(50.0, 50.0, 4, status = NavigationStatus.STALE),
            snapshot(50.0, 50.0, 4, accuracy = null),
            snapshot(50.0, 50.0, 4, accuracy = 100f),
            NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "GPS_DISABLED"))) {
            val matcher = engine()
            matcher.update(snapshot(50.0, 50.0, 0))
            matcher.update(snapshot(50.0, 50.0, 3))
            val interrupted = matcher.update(interruption)
            assertNull(interrupted.progressMeters)
            assertNull(interrupted.crossTrackMeters)
            assertNotEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 50.0, 6)).status)
        }
    }

    @Test fun reportedUncertaintyControlsPolicyThresholdButDoesNotCertifyTruth() {
        val matcher = engine()
        matcher.update(snapshot(50.0, 50.0, 0, accuracy = 20f))
        matcher.update(snapshot(50.0, 50.0, 3, accuracy = 20f))
        val result = matcher.update(snapshot(50.0, 50.0, 6, accuracy = 20f))
        assertEquals(RouteFollowingStatus.MATCHED, result.status) // 50m is below the 60m software entry threshold.
        assertTrue(result.reason.contains("UNCALIBRATED"))
    }

    @Test fun shortOutsideSpikeHasNoFineProgressUntilIndependentDeviationEvidence() {
        val matcher = engine(preferred = RouteDirection.FORWARD)
        val outside = matcher.update(snapshot(50.0, 100.0))
        assertEquals(RouteFollowingStatus.QUALITY_INSUFFICIENT, outside.status)
        assertEquals("OFF_ROUTE_PENDING", outside.reason)
        assertNull(outside.progressMeters)
        assertNull(outside.remainingMeters)
        assertNull(outside.matchedEdgeIndex)
        assertEquals(100.0, outside.crossTrackMeters!!, 1e-6)
        assertEquals(RouteFollowingStatus.MATCHED, matcher.update(snapshot(50.0, 0.0, 1)).status)
        val tinyFold = track(listOf(0.0 to 0.0, 10.0 to 0.0, 0.0 to 0.0))
        assertTrue(engine(tinyFold).update(snapshot(4.0, accuracy = 8f)).ambiguity)
    }

    @Test fun subdividedStraightDepartureUsesWholeRouteDistanceDespiteAmbiguousProjections() {
        // Equivalent local frame to route216's two nearly collinear 85m/20m edges.
        for (route in listOf(track(listOf(0.0 to 0.0, 85.0 to 0.0, 105.0 to 0.0)),
            track((0..105).map { it.toDouble() to 0.0 }))) {
            for (distance in listOf(45.0, 70.0)) {
                val matcher = engine(route)
                for (second in listOf(0L, 2L, 5L)) {
                    val result = matcher.update(snapshot(68.0, distance, second, accuracy = 5f))
                    assertEquals(if (second == 5L) RouteFollowingStatus.OFF_ROUTE else RouteFollowingStatus.QUALITY_INSUFFICIENT, result.status)
                    assertTrue(result.ambiguity)
                    assertEquals(distance, result.crossTrackMeters!!, 1e-6)
                    assertEquals(25.0, result.deviationThresholdMeters!!, 1e-6)
                    assertNull(result.progressMeters)
                    assertNull(result.remainingMeters)
                    assertNull(result.matchedSegmentIndex)
                    assertNull(result.matchedEdgeIndex)
                    assertEquals(RouteDirection.UNKNOWN, result.direction)
                }
            }
        }
    }

    @Test fun confirmedDepartureSurvivesLaterAmbiguousFarRouteProjections() {
        val matcher = engine(track(listOf(0.0 to 0.0, 85.0 to 0.0, 105.0 to 0.0)))
        matcher.update(snapshot(20.0, 45.0, 0))
        matcher.update(snapshot(20.0, 45.0, 2))
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(20.0, 45.0, 5)).status)
        val ambiguousFar = matcher.update(snapshot(68.0, 70.0, 6))
        assertEquals(RouteFollowingStatus.OFF_ROUTE, ambiguousFar.status)
        assertTrue(ambiguousFar.ambiguity)
        assertNull(ambiguousFar.matchedEdgeIndex)
    }

    @Test fun departureEvidenceDoesNotRequireSelectingSameIndependentRouteSegment() {
        val route = track(listOf(0.0 to 0.0, 100.0 to 0.0), listOf(0.0 to 200.0, 100.0 to 200.0))
        val matcher = engine(route)
        assertEquals(RouteFollowingStatus.MATCHED, matcher.update(snapshot(50.0, 0.0, 0)).status)
        matcher.update(snapshot(50.0, 80.0, 1))
        matcher.update(snapshot(50.0, 120.0, 3))
        val outside = matcher.update(snapshot(50.0, 100.0, 6))
        assertEquals(RouteFollowingStatus.OFF_ROUTE, outside.status)
        assertTrue(outside.ambiguity)
        assertNull(outside.matchedSegmentIndex)
        assertEquals(100.0, outside.crossTrackMeters!!, 1e-6)
    }

    @Test fun anyNearRouteSegmentPreventsWholeRouteDeparture() {
        val matcher = engine(track(listOf(0.0 to 0.0, 100.0 to 0.0), listOf(0.0 to 70.0, 100.0 to 70.0)))
        for (second in listOf(0L, 2L, 5L)) {
            val result = matcher.update(snapshot(50.0, 70.0, second))
            assertEquals(RouteFollowingStatus.MATCHED, result.status)
            assertEquals(0.0, result.crossTrackMeters!!, 1e-6)
        }
    }

    @Test fun ambiguousReturnCannotEndDepartureUntilTwoUnambiguousNearObservations() {
        val matcher = engine(track(listOf(0.0 to 0.0, 100.0 to 0.0, 0.0 to 0.0,
            0.0 to 100.0, 100.0 to 100.0)))
        matcher.update(snapshot(40.0, -45.0, 0))
        matcher.update(snapshot(40.0, -45.0, 2))
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(40.0, -45.0, 5)).status)
        for (second in 6L..8L) {
            val ambiguousNear = matcher.update(snapshot(40.0, 0.0, second))
            assertEquals(RouteFollowingStatus.OFF_ROUTE, ambiguousNear.status)
            assertTrue(ambiguousNear.ambiguity)
            assertNull(ambiguousNear.progressMeters)
            assertNull(ambiguousNear.matchedEdgeIndex)
        }
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(40.0, -45.0, 9)).status)
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 100.0, 10)).status)
        // A position outside the return threshold interrupts the two-point return.
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 85.0, 11)).status)
        assertEquals(RouteFollowingStatus.OFF_ROUTE, matcher.update(snapshot(50.0, 100.0, 12)).status)
        val returned = matcher.update(snapshot(50.0, 100.0, 13))
        assertEquals(RouteFollowingStatus.MATCHED, returned.status)
        assertFalse(returned.ambiguity)
        assertNotNull(returned.matchedEdgeIndex)
        assertEquals("OFF_ROUTE_PENDING", matcher.update(snapshot(40.0, -45.0, 14)).reason)
    }

    @Test fun farAmbiguousProjectionsStillRespectAccuracyThresholdAndObservationGap() {
        val route = track(listOf(0.0 to 0.0, 85.0 to 0.0, 105.0 to 0.0))
        for (distance in listOf(45.0, 70.0)) {
            val matcher = engine(route)
            for (second in listOf(0L, 2L, 5L)) {
                assertNotEquals(RouteFollowingStatus.OFF_ROUTE,
                    matcher.update(snapshot(68.0, distance, second, accuracy = 25f)).status)
            }
        }
        val matcher = engine(route)
        matcher.update(snapshot(68.0, 70.0, 0))
        matcher.update(snapshot(68.0, 70.0, 2))
        val afterGap = matcher.update(snapshot(68.0, 70.0, 13))
        assertEquals("OFF_ROUTE_PENDING", afterGap.reason)
        assertEquals(1, afterGap.outsideObservationCount)
    }

    @Test fun recentIdentityWindowIsBoundedWithoutPermanentlyStoppingLongRuns() {
        val matcher = engine()
        for (i in 0..270) {
            assertEquals(RouteFollowingStatus.MATCHED,
                matcher.update(snapshot(50.0, seconds = i.toLong(), id = "observation-$i")).status)
        }
        assertEquals("DUPLICATE_OR_OLD_OBSERVATION",
            matcher.update(snapshot(50.0, seconds = 271, id = "observation-270")).reason)
    }

    @Test fun unsupportedModelsAndSourcePointGapsFailClosedWithoutSimplification() {
        val highLatitude = line().copy(segments = listOf(TrackSegment(0, 0, 0, listOf(
            line().segments[0].points[0].copy(coordinate = Wgs84Coordinate(86.0, 0.0)),
            line().segments[0].points[1].copy(coordinate = Wgs84Coordinate(86.0, 0.001))))))
        assertEquals(RouteFollowingStatus.UNAVAILABLE, engine(highLatitude).update(snapshot(50.0)).status)
        val dateline = line().copy(segments = listOf(TrackSegment(0, 0, 0, listOf(
            line().segments[0].points[0].copy(coordinate = Wgs84Coordinate(0.0, 179.99)),
            line().segments[0].points[1].copy(coordinate = Wgs84Coordinate(0.0, -179.99))))))
        assertNotNull(RouteFollowingIndex.fromTrack(dateline).unsupportedReason)
        val missing = line().copy(segments = listOf(line().segments[0].copy(points = listOf(
            line().segments[0].points[0], line().segments[0].points[1].copy(pointIndex = 2)))))
        assertEquals("ROUTE_POINT_IDENTITY_GAP", RouteFollowingIndex.fromTrack(missing).unsupportedReason)
        assertNotNull(RouteFollowingIndex.fromTrack(track(listOf(0.0 to 0.0, 30_000.0 to 0.0))).unsupportedReason)
    }

    @Test fun pointBudgetAndZeroLengthRoutesCannotProduceFineProgress() {
        val original = line()
        val point = original.segments[0].points[0]
        val huge = original.copy(segments = listOf(original.segments[0].copy(points = List(RouteFollowingIndex.MAX_POINTS + 1) { point })))
        assertEquals("ROUTE_TOO_LARGE", RouteFollowingIndex.fromTrack(huge).unsupportedReason)
        assertEquals("NO_ROUTE_EDGES", RouteFollowingIndex.fromTrack(track(listOf(0.0 to 0.0, 0.0 to 0.0))).unsupportedReason)
    }

    @Test fun routeAndObservationAreUnchangedAndDelayedOldMeasurementCannotBeUsed() {
        val original = line()
        val before = original.copy(segments = original.segments.map { it.copy(points = it.points.toList()) })
        val source = snapshot(50.0)
        val matcher = engine(original)
        matcher.update(source)
        val delayed = source.copy(fix = source.fix!!.copy(observedElapsedRealtimeNanos = 1L,
            receivedElapsedRealtimeNanos = 11_000_000_001L))
        assertEquals(RouteFollowingStatus.STALE, matcher.update(delayed).status)
        assertEquals(before, original)
        assertEquals(coordinate(50.0, 0.0), source.fix!!.coordinateWgs84)
    }
}
