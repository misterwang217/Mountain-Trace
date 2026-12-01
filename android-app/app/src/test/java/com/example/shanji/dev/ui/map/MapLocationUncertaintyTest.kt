package com.example.shanji.dev.ui.map

import com.amap.api.maps.model.LatLng
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the bundled SDK's actual circle options, not a mocked metre/pixel conversion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MapLocationUncertaintyTest {
    @Test fun cameraShowsBroaderContextForLargerUncertaintyAndZeroIsNotTreatedAsExact() {
        fun zoom(accuracy: Float) = mapLocationZoom(MapLocationFix(Wgs84Coordinate(30.0, 120.0), accuracy, false))
        val estimates = listOf(8f, 80f, 800f, 8000f)
        val zooms = estimates.map(::zoom)
        assertTrue(zooms.zipWithNext().all { (smaller, larger) -> smaller > larger })
        assertTrue(zoom(0f) < zoom(8f))
        assertTrue(zooms.all { it in 3f..19f })
    }

    @Test fun usesAlreadyConvertedMarkerCenterAndLeavesOriginalFixUntouched() {
        val original = Wgs84Coordinate(30.0, 120.0)
        val fix = MapLocationFix(original, 8.5f, false)
        var conversions = 0
        val converted = AMapCoordinateAdapter.convert(original) {
            conversions++
            AMapDisplayCoordinate(30.002, 120.004)
        }
        val markerCenter = LatLng(converted.latitude, converted.longitude)
        val options = checkNotNull(mapLocationUncertaintyOptions(markerCenter, fix))
        assertEquals(markerCenter, options.center)
        assertEquals(8.5, options.radius, 0.0)
        assertEquals(1, conversions)
        assertEquals(original, fix.coordinate)
        assertEquals(30.0, original.latitudeDeg, 0.0)
        assertEquals(120.0, original.longitudeDeg, 0.0)
    }

    @Test fun approximateRangeIsMetresAndNotShrunkToPreciseGpsThreshold() {
        val options = checkNotNull(mapLocationUncertaintyOptions(LatLng(30.0, 120.0),
            MapLocationFix(Wgs84Coordinate(30.0, 120.0), 1500f, true)))
        assertEquals(1500.0, options.radius, 0.0)
        assertTrue(options.zIndex < 0f)
    }

    @Test fun zeroAccuracyDoesNotCreateAnExactPositionArea() {
        assertNull(mapLocationUncertaintyOptions(LatLng(30.0, 120.0),
            MapLocationFix(Wgs84Coordinate(30.0, 120.0), 0f, false)))
    }
}
