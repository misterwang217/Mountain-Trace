package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.*
import org.junit.Test

class NavigationFixTest {
    private fun fix() = NavigationFix(
        coordinateWgs84 = Wgs84Coordinate(30.0, 120.0),
        observedElapsedRealtimeNanos = 100L,
        receivedElapsedRealtimeNanos = 150L,
        source = NavigationFixSource.SYSTEM_GPS,
        generation = 7L,
        algorithmVersion = "system-gps/1",
    )
    private fun snapshot() = NavigationSnapshot(fix(), NavigationStatus.UNCERTAIN, "UNCALIBRATED")
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected invalid contract to be rejected") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun mapObservationNeedsNoRecordingSessionOrInventedQuality() {
        val observation = fix()
        assertNull(observation.sessionId)
        assertNull(observation.observationId)
        assertNull(observation.reportedAccuracyMeters)
        assertNull(observation.speedMetersPerSecond)
        assertNull(observation.bearingDegrees)
        assertEquals(NavigationFixSource.SYSTEM_GPS, observation.source)
        assertEquals(NavigationStatus.UNCERTAIN, snapshot().expireAt(150L, 50L).status)
    }

    @Test fun ageUsesObservationNotLateReceiptAndRetainsOriginalFix() {
        val source = snapshot()
        val stale = source.expireAt(151L, 50L)
        assertEquals(NavigationStatus.STALE, stale.status)
        assertSame(source.fix, stale.fix)
        assertEquals(100L, stale.fix!!.observedElapsedRealtimeNanos)
        assertEquals(150L, stale.fix!!.receivedElapsedRealtimeNanos)
        assertEquals(NavigationStatus.UNCERTAIN, source.status)
        assertSame(stale, stale.expireAt(200L, 50L))
    }

    @Test fun boundaryAndLargeMonotonicTimesDoNotOverflowOrRefresh() {
        val source = snapshot()
        assertSame(source, source.expireAt(150L, 50L))
        assertEquals(NavigationStatus.STALE, source.expireAt(Long.MAX_VALUE, 50L).status)
        assertSame(source, source.expireAt(Long.MAX_VALUE, Long.MAX_VALUE))
        val zero = source.copy(fix = fix().copy(observedElapsedRealtimeNanos = 0L,
            receivedElapsedRealtimeNanos = 0L))
        assertSame(zero, zero.expireAt(0L, 0L))
        assertEquals(NavigationStatus.STALE, zero.expireAt(1L, 0L).status)
    }

    @Test fun invalidFutureOrNegativeTimeFailsWithoutChangingSnapshot() {
        val source = snapshot()
        rejects { source.expireAt(-1L, 50L) }
        rejects { source.expireAt(150L, -1L) }
        rejects { source.expireAt(149L, 50L) }
        rejects { fix().copy(observedElapsedRealtimeNanos = -1L) }
        rejects { fix().copy(receivedElapsedRealtimeNanos = 99L) }
        assertEquals(NavigationStatus.UNCERTAIN, source.status)
    }

    @Test fun unavailableAndWaitingWithoutFixStayEmpty() {
        for (status in listOf(NavigationStatus.WAITING, NavigationStatus.UNAVAILABLE)) {
            val source = NavigationSnapshot(null, status, "NO_OBSERVATION")
            assertSame(source, source.expireAt(Long.MAX_VALUE, 0L))
        }
        rejects { NavigationSnapshot(null, NavigationStatus.UNCERTAIN, "NO_OBSERVATION") }
        rejects { NavigationSnapshot(null, NavigationStatus.STALE, "NO_OBSERVATION") }
    }

    @Test fun measurementDomainsPreserveUnknownAndRejectNonfinite() {
        val valid = fix().copy(reportedAccuracyMeters = 0f, speedMetersPerSecond = 0f,
            bearingDegrees = 359.999f)
        assertEquals(0f, valid.reportedAccuracyMeters!!, 0f)
        for (bad in listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            rejects { fix().copy(reportedAccuracyMeters = bad) }
            rejects { fix().copy(speedMetersPerSecond = bad) }
            rejects { fix().copy(bearingDegrees = bad) }
        }
        rejects { fix().copy(bearingDegrees = 360f) }
        assertEquals(0f, fix().copy(bearingDegrees = 0f).bearingDegrees!!, 0f)
    }

    @Test fun identityIsExplicitAndGenerationCannotBeNegative() {
        rejects { fix().copy(generation = -1L) }
        rejects { fix().copy(algorithmVersion = " ") }
        rejects { fix().copy(sessionId = "") }
        rejects { fix().copy(observationId = " ") }
        val next = fix().copy(generation = 8L, sessionId = "session", observationId = "obs")
        assertEquals(7L, fix().generation)
        assertEquals(8L, next.generation)
        assertEquals("session", next.sessionId)
    }

    @Test fun typedCoordinateAndReadOnlySourceRetainTheSameSnapshot() {
        rejects { Wgs84Coordinate(Double.NaN, 120.0) }
        rejects { Wgs84Coordinate(30.0, 181.0) }
        val current = snapshot()
        val source = object : NavigationPositionSource {
            override val navigationSnapshot: NavigationSnapshot get() = current
        }
        assertSame(current, source.navigationSnapshot)
        assertEquals(Wgs84Coordinate(30.0, 120.0), source.navigationSnapshot.fix!!.coordinateWgs84)
    }
}
