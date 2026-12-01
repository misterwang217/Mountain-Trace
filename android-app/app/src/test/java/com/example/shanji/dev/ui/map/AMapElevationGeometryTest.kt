package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test

class AMapElevationGeometryTest {
    @Test fun convertedHitReturnsOriginalEdgeAndInterpolatedHeight() {
        val analysis = analysis(listOf(listOf(point(0, 120.0), point(1, 120.01))))
        val before = analysis.samples.map { it.coordinate }
        var conversions = 0
        val geometry = AMapElevationGeometry(analysis) { conversions++; AMapDisplayCoordinate(it.latitudeDeg + 0.004, it.longitudeDeg + 0.006) }
        val hit = geometry.hit(AMapDisplayCoordinate(30.004, 120.011), AMapDisplayCoordinate(30.004, 120.0112))!!
        assertEquals(0, hit.startPointIndex)
        assertEquals(0.5, hit.fraction, 0.0001)
        assertEquals(50.0, hit.rawElevationM!!, 0.01)
        assertEquals(120.005, hit.coordinate.longitudeDeg, 0.000001)
        assertEquals(120.011, geometry.coordinate(hit).longitude, 0.000001)
        assertEquals(before, analysis.samples.map { it.coordinate })
        assertEquals(2, conversions) // Interaction never invokes conversion again.
        assertNull(geometry.hit(AMapDisplayCoordinate(31.0, 121.0), AMapDisplayCoordinate(31.0, 121.0002)))
        assertEquals(2, conversions)
    }

    @Test fun segmentGapsAreNotSelectableAndRetracesKeepSourceIdentity() {
        val analysis = analysis(listOf(listOf(point(0, 120.0), point(1, 120.01), point(2, 120.0)),
            listOf(point(0, 121.0), point(1, 121.01))))
        val geometry = AMapElevationGeometry(analysis) { AMapDisplayCoordinate(it.latitudeDeg, it.longitudeDeg) }
        val outward = geometry.hit(AMapDisplayCoordinate(30.0, 120.005), AMapDisplayCoordinate(30.0, 120.0052))!!
        assertEquals(0, outward.segmentOrdinal)
        assertEquals(0, outward.startPointIndex)
        assertNull(geometry.hit(AMapDisplayCoordinate(30.0, 120.5), AMapDisplayCoordinate(30.0, 120.5002)))
        val returning = analysis.positionOnSegment(0, 1, 0.5)!!
        assertTrue(returning.distanceM > outward.distanceM)
        assertEquals(geometry.coordinate(outward).longitude, geometry.coordinate(returning).longitude, 0.000001)
        val other = geometry.hit(AMapDisplayCoordinate(30.0, 121.005), AMapDisplayCoordinate(30.0, 121.0052))!!
        assertEquals(1, other.segmentOrdinal)
    }

    @Test fun dateLineHitStaysOnTheShortOriginalEdge() {
        val analysis = analysis(listOf(listOf(point(0, 179.99), point(1, -179.99))))
        val geometry = AMapElevationGeometry(analysis) { AMapDisplayCoordinate(it.latitudeDeg, it.longitudeDeg) }
        val hit = geometry.hit(AMapDisplayCoordinate(30.0, 180.0), AMapDisplayCoordinate(30.0, -179.9998))!!
        assertEquals(0.5, hit.fraction, 0.001)
        assertEquals(180.0, kotlin.math.abs(geometry.coordinate(hit).longitude), 0.00001)
    }

    @Test fun reverseZoomUsesLogarithmicSdkUnitsAndRejectsInvalidScale() {
        assertEquals(-1f, elevationReverseZoomDelta(2f), 0.00001f)
        assertEquals(1f, elevationReverseZoomDelta(0.5f), 0.00001f)
        assertEquals(0f, elevationReverseZoomDelta(1f), 0f)
        for (value in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY))
            assertEquals(0f, elevationReverseZoomDelta(value), 0f)
    }

    private fun point(index: Int, longitude: Double) = TrackPoint(index, 0, 0, index,
        Wgs84Coordinate(30.0, longitude), index * 100.0, SourceStatus.KNOWN, null, null, SourceStatus.SOURCE_MISSING)
    private fun analysis(parts: List<List<TrackPoint>>) = RouteElevationAnalysis.build(Track("b".repeat(64), "synthetic.gpx",
        parts.mapIndexed { index, points -> TrackSegment(index, 0, index, points) }, parts.size, emptySet()))
}
