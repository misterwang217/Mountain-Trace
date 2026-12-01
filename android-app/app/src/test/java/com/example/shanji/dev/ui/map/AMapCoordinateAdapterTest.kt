package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AMapCoordinateAdapterTest {
    @Test
    fun rejectsNonfiniteOrOutOfRangeSdkOutputsWithoutChangingSource() {
        val source = Wgs84Coordinate(30.0, 120.0)
        val invalid = listOf(
            Double.NaN to 120.0, Double.POSITIVE_INFINITY to 120.0,
            Double.NEGATIVE_INFINITY to 120.0, 30.0 to Double.NaN,
            30.0 to Double.POSITIVE_INFINITY, 30.0 to Double.NEGATIVE_INFINITY,
            90.000001 to 120.0, -90.000001 to 120.0,
            30.0 to 180.000001, 30.0 to -180.000001,
        )
        invalid.forEach { (latitude, longitude) ->
            try {
                AMapCoordinateAdapter.convert(source) { AMapDisplayCoordinate(latitude, longitude) }
                fail("Invalid SDK coordinate must be rejected")
            } catch (error: IllegalArgumentException) {
                assertEquals("invalid_map_display_coordinate", error.message)
            }
            assertEquals(30.0, source.latitudeDeg, 0.0)
            assertEquals(120.0, source.longitudeDeg, 0.0)
        }
    }

    @Test
    fun acceptsFiniteCoordinateBoundariesWithoutClampingOrRounding() {
        listOf(-90.0 to -180.0, 90.0 to 180.0, 0.0 to 0.0, 30.123456789 to 120.987654321)
            .forEach { (latitude, longitude) ->
                val result = AMapDisplayCoordinate(latitude, longitude)
                assertEquals(latitude, result.latitude, 0.0)
                assertEquals(longitude, result.longitude, 0.0)
            }
    }

    @Test
    fun invalidPointStopsConversionAndNeverReturnsPartialTrack() {
        val sources = listOf(Wgs84Coordinate(30.0, 120.0), Wgs84Coordinate(30.1, 120.1),
            Wgs84Coordinate(30.2, 120.2))
        val seen = mutableListOf<Wgs84Coordinate>()
        try {
            AMapCoordinateAdapter.convert(listOf(sources)) {
                seen += it
                AMapDisplayCoordinate(if (it === sources[1]) Double.NaN else it.latitudeDeg, it.longitudeDeg)
            }
            fail("No partial track may be returned")
        } catch (_: IllegalArgumentException) {
            assertEquals(2, seen.size)
            assertTrue(seen.none { it === sources[2] })
        }
    }

    @Test
    fun convertsEachPointOnceAndKeepsSegmentsAndOrder() {
        val first = listOf(Wgs84Coordinate(31.2, 121.4), Wgs84Coordinate(31.3, 121.5))
        val second = listOf(Wgs84Coordinate(30.0, 120.0))
        val segments = listOf(first, second)
        val seen = mutableListOf<Wgs84Coordinate>()

        val converted = AMapCoordinateAdapter.convert(segments) { source ->
            seen += source
            AMapDisplayCoordinate(source.latitudeDeg + 0.01, source.longitudeDeg + 0.01)
        }

        assertEquals(3, seen.size)
        assertSame(first[0], seen[0])
        assertSame(first[1], seen[1])
        assertSame(second[0], seen[2])
        assertEquals(2, converted.size)
        assertEquals(2, converted[0].size)
        assertEquals(1, converted[1].size)
        assertEquals(31.21, converted[0][0].latitude, 1e-9)
        assertEquals(121.51, converted[0][1].longitude, 1e-9)
        assertEquals(31.2, first[0].latitudeDeg, 0.0)
        assertEquals(121.4, first[0].longitudeDeg, 0.0)
    }

    @Test
    fun preservesEmptySegmentsAndDoesNotCallConverterForThem() {
        var conversions = 0

        val result = AMapCoordinateAdapter.convert(listOf(emptyList(), listOf(Wgs84Coordinate(0.0, 0.0)))) {
            conversions++
            AMapDisplayCoordinate(it.latitudeDeg, it.longitudeDeg)
        }

        assertEquals(listOf(0, 1), result.map { it.size })
        assertEquals(1, conversions)
    }
}
