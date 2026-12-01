package com.example.shanji.dev.ui

import com.example.shanji.dev.navigation.RouteFollowingStatus.*
import com.example.shanji.dev.navigation.*
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.domain.track.Track
import com.example.shanji.dev.domain.track.TrackPoint
import com.example.shanji.dev.domain.track.TrackSegment
import com.example.shanji.dev.domain.track.SourceStatus
import org.junit.Assert.*
import org.junit.Test

class RouteFollowingAlertTest {
    private fun freshOff(seconds: Long) = evidence(OFF_ROUTE, seconds, distance = 80.0)
    private fun offGate(): RouteFollowingAlertGate = RouteFollowingAlertGate().also {
        it.update("a:1", true, evidence(WAITING), true)
        assertTrue(it.update("a:1", true, freshOff(0), true))
    }
    @Test fun continuingDepartureRepeatsOnlyEveryThirtySeconds() {
        val gate = offGate()
        for (seconds in 5L..90L step 5) {
            assertEquals("at $seconds", seconds % 30L == 0L,
                gate.update("a:1", true, freshOff(seconds), true))
        }
    }
    @Test fun invalidEvidenceRequiresNewContinuousDepartureBeforeRepeating() {
        val invalid = listOf(evidence(STALE, 20), evidence(UNAVAILABLE, 20), evidence(AMBIGUOUS, 20),
            freshOff(20).copy(ambiguity = true), evidence(OFF_ROUTE, 20, distance = 80.0, accuracy = 50f),
            freshOff(20).copy(fix = null), freshOff(20).copy(crossTrackMeters = 10.0))
        for (bad in invalid) {
            val gate = offGate()
            for (seconds in 5L..15L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
            assertFalse(gate.update("a:1", true, bad, true))
            for (seconds in 25L..50L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
            assertTrue(gate.update("a:1", true, freshOff(55), true))
        }
    }
    @Test fun duplicateFixAndLongGapCannotTriggerPeriodicReplay() {
        val gate = offGate()
        for (seconds in 5L..25L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
        repeat(10) { assertFalse(gate.update("a:1", true, freshOff(25), true)) }
        assertTrue(gate.update("a:1", true, freshOff(30), true))
        assertFalse(gate.update("a:1", true, freshOff(90), true))
        for (seconds in 95L..115L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
        assertTrue(gate.update("a:1", true, freshOff(120), true))
    }
    @Test fun mutedRepeatIsConsumedWithoutImmediateReplayOnEnable() {
        val gate = offGate()
        for (seconds in 5L..30L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), false))
        assertFalse(gate.update("a:1", true, freshOff(30), true))
        for (seconds in 35L..55L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
        assertTrue(gate.update("a:1", true, freshOff(60), true))
    }
    @Test fun confirmedReturnAllowsNextDepartureWithoutWaitingForRepeatInterval() {
        val gate = offGate()
        assertFalse(gate.update("a:1", true, evidence(MATCHED, 5), true))
        assertFalse(gate.update("a:1", true, evidence(MATCHED, 10), true))
        assertTrue(gate.update("a:1", true, freshOff(15), true))
    }
    @Test fun stoppingAndChangingRouteCannotReplayPeriodicReminder() {
        val gate = offGate()
        for (seconds in 5L..25L step 5) assertFalse(gate.update("a:1", true, freshOff(seconds), true))
        assertFalse(gate.update("a:1", false, freshOff(30), true))
        assertFalse(gate.update("a:1", false, freshOff(60), true))
        assertFalse(gate.update("b:1", true, freshOff(65), true))
        assertFalse(gate.update("b:1", true, freshOff(65), true))
    }
    @Test fun engineMatchAfterMissingPositionsDoesNotRearmOldDeparture() {
        val points = listOf(120.0, 120.002).mapIndexed { i, lon ->
            TrackPoint(i, 0, 0, i, Wgs84Coordinate(30.0, lon), null,
                SourceStatus.SOURCE_MISSING, null, null, SourceStatus.SOURCE_MISSING)
        }
        val track = Track("a".repeat(64), "route.gpx", listOf(TrackSegment(0, 0, 0, points)), 1, emptySet())
        val engine = RouteFollowingEngine(RouteFollowingIndex.fromTrack(track))
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, null, true)
        fun update(seconds: Long, latitude: Double): Boolean {
            val fix = evidence(MATCHED, seconds).fix!!.copy(coordinateWgs84 = Wgs84Coordinate(latitude, 120.001))
            val result = engine.update(NavigationSnapshot(fix, NavigationStatus.UNCERTAIN, "test"))
            return gate.update("a:1", true, result, true)
        }
        assertFalse(update(0, 30.001))
        assertFalse(update(5, 30.001))
        assertTrue(update(10, 30.001))
        // A fresh match after a gap is ~20m away: inside entry, outside return band.
        assertFalse(update(30, 30.00018))
        assertFalse(update(35, 30.001))
        assertFalse(update(40, 30.001))
        assertFalse(update(45, 30.001))
    }
    @Test fun looseMatchAfterGapCannotRearmDepartureReminder() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(WAITING), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        for (seconds in listOf(15L, 20L, 25L)) {
            assertFalse(gate.update("a:1", true, evidence(MATCHED, seconds, distance = 20.0), true))
        }
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE, 30), true))
    }

    @Test fun oneNearObservationAndRecompositionCannotCertifyReturn() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(WAITING), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        val near = evidence(MATCHED, 5)
        repeat(3) { assertFalse(gate.update("a:1", true, near, true)) }
        assertFalse(gate.update("a:1", true, near, false))
        assertFalse(gate.update("a:1", true, near, true))
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE, 10), true))
    }

    @Test fun invalidEvidenceAndLongGapBreakReturnConfirmation() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(WAITING), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        gate.update("a:1", true, evidence(MATCHED, 1), true)
        gate.update("a:1", true, evidence(QUALITY_INSUFFICIENT, 2), true)
        gate.update("a:1", true, evidence(MATCHED, 3), true)
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE, 4), true))
        gate.update("a:1", true, evidence(MATCHED, 5), true)
        gate.update("a:1", true, evidence(MATCHED, 20), true)
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE, 21), true))
        gate.update("a:1", true, evidence(MATCHED, 22), true)
        gate.update("a:1", true, evidence(MATCHED, 27), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE, 32), true))
    }

    @Test fun ambiguousOrInaccurateMatchedResultCannotRearm() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(WAITING), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        gate.update("a:1", true, evidence(MATCHED, 1), true)
        gate.update("a:1", true, evidence(MATCHED, 6).copy(ambiguity = true), true)
        gate.update("a:1", true, evidence(MATCHED, 11, accuracy = 50f), true)
        gate.update("a:1", true, evidence(MATCHED, 16).copy(fix = null), true)
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE, 21), true))
    }
    private fun evidence(status: RouteFollowingStatus, seconds: Long = 0, distance: Double = 0.0,
        accuracy: Float = 8f) = RouteFollowingResult(
        NavigationFix(Wgs84Coordinate(30.0, 120.0), seconds * 1_000_000_000L,
            seconds * 1_000_000_000L, NavigationFixSource.SYSTEM_GPS, seconds,
            reportedAccuracyMeters = accuracy, algorithmVersion = "test"), status,
        crossTrackMeters = distance, reason = "test")

    @Test fun firstOldOffRouteStateDoesNotAlert() {
        val gate = RouteFollowingAlertGate()
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
    }
    @Test fun newDepartureAlertsOnceAndConfirmedReturnAllowsAnotherEpisode() {
        val gate = RouteFollowingAlertGate()
        assertFalse(gate.update("a:1", true, evidence(WAITING), true))
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        assertFalse(gate.update("a:1", true, evidence(MATCHED, 1), true))
        assertFalse(gate.update("a:1", true, evidence(MATCHED, 6), true))
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
    }
    @Test fun mutingConsumesEpisodeAndEnablingDoesNotReplay() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(MATCHED), true)
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), false))
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
    }
    @Test fun invalidOrAmbiguousEvidenceDoesNotCertifyReturn() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(MATCHED), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        for (status in listOf(STALE, UNAVAILABLE, QUALITY_INSUFFICIENT, AMBIGUOUS, WAITING)) {
            assertFalse(gate.update("a:1", true, evidence(status), true))
            assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        }
    }
    @Test fun inactiveAndBackgroundStateNeverAlertsOrReplaysOnReturn() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(MATCHED), true)
        assertFalse(gate.update("a:1", false, evidence(OFF_ROUTE), true))
        assertFalse(gate.update("a:1", true, evidence(OFF_ROUTE), true))
    }
    @Test fun stopAndNewSessionSuppressInheritedDeparture() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(MATCHED), true)
        assertTrue(gate.update("a:1", true, evidence(OFF_ROUTE), true))
        assertFalse(gate.update(null, false, null, true))
        assertFalse(gate.update("a:2", true, evidence(OFF_ROUTE), true))
        gate.update("a:2", true, evidence(MATCHED, 1), true)
        gate.update("a:2", true, evidence(MATCHED, 6), true)
        assertTrue(gate.update("a:2", true, evidence(OFF_ROUTE), true))
    }
    @Test fun routeChangeCannotReplayAnotherRoutesOldStatus() {
        val gate = RouteFollowingAlertGate()
        gate.update("a:1", true, evidence(MATCHED), true)
        assertFalse(gate.update("b:1", true, evidence(OFF_ROUTE), true))
    }
}
