package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class DisplayPointSelectorTest {
    @Test fun stationaryTailRetainsCornerWithOneInteriorSlotInBothDisplays() {
        // Center this fixture on the equator so shared-scale projection has exact unit bounds.
        val coordinates = listOf(c(-0.5, 0.0), c(-0.5, 1.0), c(0.5, 1.0)) + List(98) { c(0.5, 1.0) }
        val track = track(coordinates)
        assertEquals(listOf(0, 1, 100), DisplayPointSelector.select(track.segments.single().points, 1))
        assertEquals(coordinates.take(3), MapDisplayTrackBuilder.build(track, 3).segments.single())
        val outline = TrackOutlineBuilder.build(track, 3)
        assertEquals(listOf(NormalizedTrackPoint(0f, 1f), NormalizedTrackPoint(1f, 1f),
            NormalizedTrackPoint(1f, 0f)), outline.segments.single().points)
        assertEquals(coordinates, track.segments.single().points.map { it.coordinate })
    }

    @Test fun shortTracksRemainExactIncludingRepeatedPointsAtDefaultBudgets() {
        for (size in listOf(27, 107)) {
            val coordinates = List(size) { c(30.0 + (it % 7) * 0.0001, 120.0 + (it % 3) * 0.0001) }
            val track = track(coordinates)
            assertEquals((0 until size).toList(), DisplayPointSelector.select(track.segments.single().points, size - 2))
            assertEquals(coordinates, MapDisplayTrackBuilder.build(track).segments.single())
            assertEquals(size, TrackOutlineBuilder.build(track).displayPointCount)
            assertEquals(TrackOutlineBuilder.build(track, size), TrackOutlineBuilder.build(track))
        }
    }

    @Test fun closedLoopWithOneInteriorSlotKeepsFarthestVertexAndBothEndpoints() {
        val points = track(listOf(c(0.0, 0.0), c(0.0, 1.0), c(1.0, 1.0), c(0.0, 0.0)))
            .segments.single().points
        assertEquals(listOf(0, 2, 3), DisplayPointSelector.select(points, 1))
        assertEquals(listOf(0, 3), DisplayPointSelector.select(points, 0))
    }

    @Test fun repeatedPointsProduceStableOrderedUniqueIndicesForEveryBudget() {
        val points = track(List(101) { c(30.0, 120.0) }).segments.single().points
        for (keep in 0..99) {
            val selected = DisplayPointSelector.select(points, keep)
            assertEquals(keep + 2, selected.size)
            assertEquals(0, selected.first())
            assertEquals(100, selected.last())
            assertTrue(selected.zipWithNext().all { (a, b) -> a < b })
            assertEquals(selected, DisplayPointSelector.select(points, keep))
        }
        assertEquals(listOf(0, 1, 100), DisplayPointSelector.select(points, 1))
    }

    @Test fun localDatelineCornerKeepsOriginalWgs84Coordinates() {
        val coordinates = listOf(c(0.0, 179.9), c(0.0, -179.9), c(0.2, -179.9)) + List(98) { c(0.2, -179.9) }
        assertEquals(coordinates.take(3), MapDisplayTrackBuilder.build(track(coordinates), 3).segments.single())
    }

    @Test fun emptySingletonAndPairPassThroughWithoutDuplicateIndices() {
        for (size in 0..2) {
            val points = track(List(size) { c(0.0, 0.0) }).segments.single().points
            assertEquals((0 until size).toList(), DisplayPointSelector.select(points, 0))
        }
    }

    @Test fun invalidInteriorBudgetsAreRejected() {
        val points = track(List(5) { c(0.0, 0.0) }).segments.single().points
        assertThrows(IllegalArgumentException::class.java) { DisplayPointSelector.select(points, -1) }
        assertThrows(IllegalArgumentException::class.java) { DisplayPointSelector.select(points, 4) }
    }

    private fun c(latitude: Double, longitude: Double) = Wgs84Coordinate(latitude, longitude)
    private fun track(coordinates: List<Wgs84Coordinate>) = Track(
        sourceSha256 = "a".repeat(64), originalName = null,
        segments = listOf(TrackSegment(0, 0, 0, coordinates.mapIndexed { index, coordinate ->
            TrackPoint(index, 0, 0, index, coordinate, null, SourceStatus.SOURCE_MISSING,
                null, null, SourceStatus.SOURCE_MISSING)
        })), sourceTrackCount = 1, qualityFlags = emptySet(),
    )
}
