package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.ui.MapTrackLoadGate
import org.junit.Assert.*
import org.junit.Test

class MapLocationDisplayTest {
    @Test fun pollingPositionDoesNotRepostAnUnconsumedExplicitIntent() {
        val waiting = mapCameraRenderDecision(false, true, false, true, true, 1, 2, 1,
            positionIntentChanged = false)
        assertEquals(MapCameraIntent.NONE, waiting.intent)
        assertFalse(waiting.invalidate)
        assertEquals(1L, waiting.consumedId)
    }

    @Test fun automaticPositionRefreshKeepsCameraAndDoesNotCancelPendingExplicitWork() {
        val refresh = mapCameraRenderDecision(false, true, false, true, true, 1, 2, 2)
        assertEquals(MapCameraIntent.NONE, refresh.intent)
        assertFalse(refresh.invalidate)
        assertEquals(2L, refresh.consumedId)
        val explicit = mapCameraRenderDecision(false, true, false, true, true, 1, 3, 2)
        assertEquals(MapCameraIntent.POSITION, explicit.intent)
        assertTrue(explicit.invalidate)
        val cleared = mapCameraRenderDecision(false, true, false, true, false, 1, 2, 2)
        assertEquals(MapCameraIntent.NONE, cleared.intent)
        assertTrue(cleared.invalidate)
    }

    @Test fun recreatedSurfaceFitsRouteWhenClearedPositionIdIsNewer() {
        val first = mapCameraDecision(true, false, true, false, 1, 2, -1)
        assertEquals(MapCameraIntent.ROUTE, first.intent)
        assertTrue(first.invalidate)
        assertEquals(2L, first.consumedId)
        val update = mapCameraDecision(true, false, true, false, 1, 2, first.consumedId)
        assertEquals(MapCameraIntent.NONE, update.intent)
        assertFalse(update.invalidate)
        // An existing surface keeps its camera when the transient fix is cleared.
        assertEquals(MapCameraIntent.NONE, mapCameraDecision(false, true, true, false, 1, 2, 2).intent)
        // A still-present later fix remains the owner of a newly created camera.
        assertEquals(MapCameraIntent.POSITION, mapCameraDecision(true, true, true, true, 1, 2, -1).intent)
    }

    @Test fun recreatedSurfaceWaitsForRouteDataBeforeItsFirstFit() {
        val empty = mapCameraDecision(true, false, false, false, 1, 2, -1)
        assertEquals(MapCameraIntent.NONE, empty.intent)
        assertEquals(-1L, empty.consumedId)
        val loaded = mapCameraDecision(true, false, true, false, 1, 2, empty.consumedId)
        assertEquals(MapCameraIntent.ROUTE, loaded.intent)
        assertEquals(2L, loaded.consumedId)
        assertEquals(MapCameraIntent.NONE, mapCameraDecision(true, false, false, false, 1, 2, -1).intent)
    }
    @Test fun positionConversionIsOnceAndDoesNotChangeSourceWgs84() {
        val original = Wgs84Coordinate(30.0, 120.0)
        var calls = 0
        val display = AMapCoordinateAdapter.convert(original) {
            calls++
            AMapDisplayCoordinate(it.latitudeDeg + 0.01, it.longitudeDeg + 0.02)
        }
        assertEquals(1, calls)
        assertEquals(30.01, display.latitude, 1e-9)
        assertEquals(120.02, display.longitude, 1e-9)
        assertEquals(Wgs84Coordinate(30.0, 120.0), original)
    }

    @Test fun locationIntentInvalidatesOldRouteCameraButOrdinaryRouteUpdateKeepsIt() {
        val gate = MapTrackLoadGate()
        assertEquals(MapCameraIntent.ROUTE, mapCameraDecision(true, false, true, false, 1, 0, 0).intent)
        val route = gate.begin()
        assertEquals(MapCameraIntent.POSITION, mapCameraDecision(false, true, true, true, 1, 2, 1).intent)
        val position = gate.begin()
        assertFalse(gate.isCurrent(route))
        // Production NONE does not increment the gate: the already posted position survives.
        val update = mapCameraDecision(true, false, true, true, 1, 2, 2)
        assertEquals(MapCameraIntent.NONE, update.intent)
        assertFalse(update.invalidate)
        assertTrue(gate.isCurrent(position))
        assertEquals(MapCameraIntent.POSITION, mapCameraDecision(false, true, true, true, 1, 3, 2).intent)
        val sameCoordinateNewRequest = gate.begin()
        assertFalse(gate.isCurrent(position))
        assertTrue(gate.isCurrent(sameCoordinateNewRequest))
    }

    @Test fun explicitRouteAfterPositionWaitsForRealDataThenFitsWithoutRemovingPosition() {
        val pending = mapCameraDecision(true, false, false, true, 3, 2, 2)
        assertEquals(MapCameraIntent.NONE, pending.intent)
        assertTrue(pending.invalidate)
        assertEquals(2L, pending.consumedId)
        val loaded = mapCameraDecision(true, false, true, true, 3, 2, pending.consumedId)
        assertEquals(MapCameraIntent.ROUTE, loaded.intent)
        assertTrue(loaded.invalidate)
        assertEquals(3L, loaded.consumedId)
        val ordinaryNewPoints = mapCameraDecision(true, false, true, true, 3, 2, 3)
        assertEquals(MapCameraIntent.NONE, ordinaryNewPoints.intent)
        assertFalse(ordinaryNewPoints.invalidate)
        // Re-selecting the same route is explicit even though its geometry is equal.
        assertEquals(MapCameraIntent.ROUTE, mapCameraDecision(false, false, true, true, 4, 2, 3).intent)
    }

    @Test fun firstRouteCanFitOnceWithoutInventingAnExplicitRequest() {
        val empty = mapCameraDecision(true, false, false, false, 0, 0, -1)
        assertEquals(-1L, empty.consumedId)
        val first = mapCameraDecision(true, false, true, false, 0, 0, empty.consumedId)
        assertEquals(MapCameraIntent.ROUTE, first.intent)
        assertEquals(0L, first.consumedId)
        val nextCheckpoint = mapCameraDecision(true, false, true, false, 0, 0, first.consumedId)
        assertEquals(MapCameraIntent.NONE, nextCheckpoint.intent)
        assertFalse(nextCheckpoint.invalidate)
    }

    @Test fun laterPositionWinsOverDelayedRouteAndClearNeverReplaysOldPositionIntent() {
        val pending = mapCameraDecision(true, false, false, true, 3, 2, 2)
        val position = mapCameraDecision(false, true, false, true, 3, 4, pending.consumedId)
        assertEquals(MapCameraIntent.POSITION, position.intent)
        val oldRouteCompletes = mapCameraDecision(true, false, true, true, 3, 4, position.consumedId)
        assertEquals(MapCameraIntent.NONE, oldRouteCompletes.intent)
        assertFalse(oldRouteCompletes.invalidate)
        val cleared = mapCameraDecision(true, false, false, true, 5, 4, 4)
        assertEquals(MapCameraIntent.NONE, cleared.intent)
        assertTrue(cleared.invalidate)
        assertEquals(4L, cleared.consumedId)
    }
}
