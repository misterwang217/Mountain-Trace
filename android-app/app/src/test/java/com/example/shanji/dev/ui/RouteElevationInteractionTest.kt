package com.example.shanji.dev.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test

class RouteElevationInteractionTest {
    @Test fun shortRangeControlsAndPinchFollowDistanceOrderWithoutChangingSavedOrdinals() {
        assertEquals(ElevationRange.FULL, ElevationRange.entries[4])
        assertEquals("100 m", elevationRangeLabel(ElevationRange.HUNDRED_METRES))
        assertEquals("200 m", elevationRangeLabel(ElevationRange.TWO_HUNDRED_METRES))
        assertEquals("全程", elevationRangeLabel(ElevationRange.FULL))
        assertEquals(ElevationRange.HUNDRED_METRES, elevationRangeOptions.first())
        assertEquals(ElevationRange.FULL, elevationRangeOptions.last())
        elevationRangeOptions.zipWithNext().forEach { (small, large) ->
            assertEquals(large, adjacentElevationRange(small, 1))
            assertEquals(small, adjacentElevationRange(large, -1))
        }
        assertEquals(ElevationRange.HUNDRED_METRES, adjacentElevationRange(ElevationRange.HUNDRED_METRES, -1))
        assertEquals(ElevationRange.FULL, adjacentElevationRange(ElevationRange.FULL, 1))
    }
    @Test fun explicitFocusCentersSelectedPointAndPreservesZoomAndOriginalIdentity() {
        val analysis = analysis(listOf(point(0, 30.0, 120.0), point(1, 30.0, 120.01), point(2, 30.0, 120.0)))
        val selected = analysis.positionOnSegment(0, 1, 0.5)!!
        val geometry = ElevationMapGeometry(analysis)
        val size = IntSize(400, 250)
        val initial = ElevationMapViewport(4f, 210f, -140f)
        val before = geometry.screen(selected.coordinate, initial, size)
        val focused = initial.center(before, size.width.toFloat(), size.height.toFloat())
        assertEquals(initial.scale, focused.scale, 0f)
        val centered = geometry.screen(selected.coordinate, focused, size)
        assertEquals(200f, centered.x, 0.001f)
        assertEquals(125f, centered.y, 0.001f)
        assertEquals(focused, focused.center(centered, 400f, 250f))
        assertEquals(initial, initial.center(before, 0f, 0f))
        assertEquals(selected, analysis.positionOnSegment(selected.segmentOrdinal, selected.startPointIndex, selected.fraction))
    }

    @Test fun parentClaimCancelsMapPanAndTapUntilNextGesture() {
        val gesture = ElevationMapSelectionGesture(10f)
        assertFalse(gesture.update(Offset(2f, 6f), consumed = true))
        assertFalse(gesture.update(Offset(30f, 40f), consumed = false))
        assertFalse(gesture.canTap)
        val finalPassClaim = ElevationMapSelectionGesture(10f)
        finalPassClaim.cancel()
        assertFalse(finalPassClaim.update(Offset(30f, 0f), consumed = false))
        assertFalse(finalPassClaim.canTap)
    }

    @Test fun mapPanAcceptsBothAxesAndReleaseCannotBecomeTap() {
        for (delta in listOf(Offset(20f, 2f), Offset(2f, 20f))) {
            val gesture = ElevationMapSelectionGesture(10f)
            assertTrue(gesture.canTap)
            assertFalse(gesture.update(Offset(2f, 2f), consumed = false))
            assertTrue(gesture.update(delta, consumed = false))
            assertTrue(gesture.update(Offset.Zero, consumed = false))
            assertFalse(gesture.canTap)
        }
        val releaseOutsideSlop = ElevationMapSelectionGesture(10f)
        releaseOutsideSlop.update(Offset(30f, 0f), consumed = false)
        assertFalse(releaseOutsideSlop.canTap)
    }

    @Test fun verticalChartScrollNeverSelectsOrFallsThroughToTap() {
        val gesture = ElevationChartSelectionGesture(10f)
        assertFalse(gesture.update(Offset(2f, 6f), consumed = false))
        assertFalse(gesture.update(Offset(3f, 20f), consumed = false))
        assertFalse(gesture.update(Offset(30f, 22f), consumed = false))
        assertFalse(gesture.update(Offset.Zero, consumed = false))
        assertFalse(gesture.canTap)
    }

    @Test fun horizontalChartDragSelectsOnlyAfterSlopAndNeverAddsTap() {
        val gesture = ElevationChartSelectionGesture(10f)
        assertTrue(gesture.canTap)
        assertFalse(gesture.update(Offset(5f, 2f), consumed = false))
        assertTrue(gesture.update(Offset(12f, 3f), consumed = false))
        assertTrue(gesture.update(Offset(45f, 4f), consumed = false))
        assertFalse(gesture.canTap)
        gesture.cancel() // Also used when a second finger appears; lifting it cannot resume selection.
        assertFalse(gesture.update(Offset(60f, 3f), consumed = false))
    }

    @Test fun parentConsumedChartGestureCannotBecomeSelectionOrTap() {
        val gesture = ElevationChartSelectionGesture(10f)
        assertFalse(gesture.update(Offset(1f, 1f), consumed = true))
        assertFalse(gesture.update(Offset(30f, 1f), consumed = false))
        assertFalse(gesture.canTap)
        val parentClaimsAfterPendingDown = ElevationChartSelectionGesture(10f)
        assertFalse(parentClaimsAfterPendingDown.update(Offset.Zero, consumed = false))
        parentClaimsAfterPendingDown.cancel() // Parent consumption observed in the Final pointer pass.
        assertFalse(parentClaimsAfterPendingDown.canTap)
    }

    @Test fun pinchThresholdChangesOnlyOneAdjacentRangePerGesture() {
        val gesture = ElevationRangeGesture()
        assertEquals(0, gesture.update(1.05f))
        assertEquals(0, gesture.update(1.05f))
        assertEquals(1, gesture.update(1.08f))
        assertEquals(0, gesture.update(2f))
        assertEquals(0, gesture.update(0.1f))
        assertEquals(-1, ElevationRangeGesture().update(0.8f))
    }

    @Test fun reverseMapPinchPreservesGestureAnchorAndDoesNotResetPan() {
        val initial = ElevationMapViewport(2f, 30f, -10f)
        val updated = initial.transform(2f, Offset(160f, 120f), Offset.Zero, 200f, 200f)
        assertEquals(1f, updated.scale, 0f)
        assertEquals(45f, updated.x, 0f)
        assertEquals(5f, updated.y, 0f)
        assertEquals(0.15f, updated.transform(100f, Offset.Zero, Offset.Zero, 200f, 200f).scale, 0f)
    }

    @Test fun chartSelectionRevealsOffscreenPointWithoutChangingMapScale() {
        val initial = ElevationMapViewport(3f, 11f, 12f)
        val updated = initial.reveal(Offset(400f, -10f), 200f, 200f)
        assertEquals(3f, updated.scale, 0f)
        assertEquals(-213f, updated.x, 0f)
        assertEquals(46f, updated.y, 0f)
        assertEquals(initial, initial.reveal(Offset(100f, 100f), 200f, 200f))
    }

    @Test fun mapHitInterpolatesOriginalEdgeAndIgnoresOrdinaryMapArea() {
        val analysis = analysis(listOf(point(0, 30.0, 120.0), point(1, 30.0, 120.01)))
        val geometry = ElevationMapGeometry(analysis)
        val dimensions = IntSize(400, 250)
        val viewport = ElevationMapViewport(2f, 17f, -9f)
        val middle = analysis.positionOnSegment(0, 0, 0.5)!!
        val hit = geometry.hit(geometry.screen(middle.coordinate, viewport, dimensions), viewport, dimensions, 12f)!!
        assertEquals(0, hit.segmentOrdinal)
        assertEquals(0, hit.startPointIndex)
        assertEquals(0.5, hit.fraction, 0.00001)
        assertEquals(middle.distanceM, hit.distanceM, 0.01)
        assertEquals(50.0, hit.rawElevationM!!, 0.001)
        assertNull(geometry.hit(Offset(200f, 12f), viewport, dimensions, 12f))
    }

    @Test fun repeatedGeographicPositionKeepsSpecificEdgeDistanceIdentity() {
        val analysis = analysis(listOf(point(0, 30.0, 120.0), point(1, 30.0, 120.01), point(2, 30.0, 120.0)))
        val outward = analysis.positionOnSegment(0, 0, 0.5)!!
        val returning = analysis.positionOnSegment(0, 1, 0.5)!!
        assertEquals(outward.coordinate, returning.coordinate)
        assertTrue(returning.distanceM > outward.distanceM)
        assertNotEquals(outward.startPointIndex, returning.startPointIndex)
        val restored = analysis.positionOnSegment(returning.segmentOrdinal, returning.startPointIndex, returning.fraction)!!
        assertEquals(returning, restored)
        val geometry = ElevationMapGeometry(analysis)
        val size = IntSize(400, 250)
        val hit = geometry.hit(geometry.screen(outward.coordinate, ElevationMapViewport(), size), ElevationMapViewport(), size, 12f)!!
        assertEquals(0, hit.startPointIndex)
        assertEquals(outward.distanceM, hit.distanceM, 0.01)
    }

    private fun point(index: Int, lat: Double, lon: Double) = TrackPoint(index, 0, 0, index,
        Wgs84Coordinate(lat, lon), index * 100.0, SourceStatus.KNOWN, null, null, SourceStatus.SOURCE_MISSING)
    private fun analysis(points: List<TrackPoint>) = RouteElevationAnalysis.build(Track("a".repeat(64), "synthetic.gpx",
        listOf(TrackSegment(0, 0, 0, points)), 1, emptySet()))
}
