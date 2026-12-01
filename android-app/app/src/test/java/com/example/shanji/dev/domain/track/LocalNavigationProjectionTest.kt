package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class LocalNavigationProjectionTest {
    private val a = Wgs84Coordinate(30.0, 120.0)
    private val b = Wgs84Coordinate(30.001, 120.001)
    private fun track(segments: List<List<Wgs84Coordinate>>) = MapDisplayTrack(segments,
        segments.sumOf { it.size }, segments.sumOf { it.size })
    @Test fun gpsAndReferenceUseSameWgs84AndFixedViewport() {
        val route = track(listOf(listOf(a,b)))
        val projection = LocalNavigationProjection.from(route)!!
        val before = projection.segments(route)
        assertEquals(before[0][0], projection.project(a))
        assertEquals(before[0][1], projection.project(b))
        assertTrue(projection.project(a)!!.y > projection.project(b)!!.y)
        assertNull(projection.project(Wgs84Coordinate(31.0,121.0)))
        assertEquals(before, projection.segments(route))
    }
    @Test fun referenceAndCoverageDoNotBridgeSegmentsOrOffscreenGaps() {
        val route = track(listOf(listOf(a,b),listOf(a,b)))
        val projection = LocalNavigationProjection.from(route)!!
        assertEquals(2, projection.segments(route).size)
        val coverage = track(listOf(listOf(a,Wgs84Coordinate(31.0,121.0),b)))
        assertEquals(listOf(1,1),projection.segments(coverage).map { it.size })
    }
    @Test fun emptySinglePointAndUnconfirmedRecoveryCannotOfferNavigation() {
        assertNull(LocalNavigationProjection.from(track(emptyList())))
        assertFalse(LocalNavigationProjection.from(track(listOf(listOf(a))))!!.navigationSafe)
        assertFalse(LocalNavigationProjection.from(track(listOf(listOf(a,b)))
            .copy(recoveryUnconfirmedPointCount=1))!!.navigationSafe)
        assertFalse(LocalNavigationProjection.from(track(listOf(listOf(a,b)))
            .copy(recoveryDisplayUnavailable=true))!!.navigationSafe)
    }
    @Test fun dateLineAndPolarRoutesFailClosed() {
        assertNull(LocalNavigationProjection.from(track(listOf(listOf(
            Wgs84Coordinate(30.0,179.9),Wgs84Coordinate(30.0,-179.9))))))
        assertNull(LocalNavigationProjection.from(track(listOf(listOf(
            Wgs84Coordinate(85.0,120.0),Wgs84Coordinate(85.1,120.0))))))
    }
}
