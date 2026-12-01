package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class LocalRecordingViewportTest {
    private fun track(vararg points: Wgs84Coordinate) = MapDisplayTrack(listOf(points.toList()), points.size, points.size)
    private val start = Wgs84Coordinate(23.0, 113.0)
    private val near = Wgs84Coordinate(23.0001, 113.0001)
    private val far = Wgs84Coordinate(23.01, 113.01)
    @Test fun newPointsDoNotMoveExistingPositionAndOnlyExplicitFitExpands() {
        val viewport = LocalRecordingViewport()
        val first = viewport.update(track(start, near))!!
        val before = first.project(start)
        val grown = track(start, near, far)
        assertSame(first, viewport.update(grown))
        assertEquals(before, viewport.update(grown)!!.project(start))
        assertNull(first.project(far))
        val fitted = viewport.fit(grown)!!
        assertNotSame(first, fitted)
        assertNotNull(fitted.project(far))
        assertSame(fitted, viewport.update(grown))
    }
    @Test fun emptyLoadDoesNotPreventFirstPointAndNewSessionHasIndependentViewport() {
        val viewport = LocalRecordingViewport()
        assertNull(viewport.update(track()))
        val first = viewport.update(track(start))!!
        assertSame(first, viewport.update(track(start, near)))
        val next = LocalRecordingViewport().update(track(far))!!
        assertNull(next.project(start))
        assertNotNull(next.project(far))
    }
}
