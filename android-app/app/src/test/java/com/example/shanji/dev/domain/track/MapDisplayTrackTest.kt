package com.example.shanji.dev.domain.track

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MapDisplayTrackTest {
    @Test fun knownHistoricalGapsSplitBeforeSamplingWithoutChangingSource() {
        val raw = track(listOf(List(5) { coordinate(it) }))
        val times = listOf(0L, 30000L, 60001L, 60001L, 50000L)
        val source = raw.copy(segments = raw.segments.map { seg -> seg.copy(points = seg.points.mapIndexed { i,p ->
            p.copy(recordedAt = java.time.Instant.ofEpochMilli(times[i]), timeStatus = SourceStatus.KNOWN)
        }) })
        val before = source.segments.map { it.points.toList() }
        val result = MapDisplayTrackBuilder.build(source)
        assertEquals(listOf(2, 1, 1, 1), result.segments.map { it.size })
        assertEquals(3, result.discontinuityCount)
        assertEquals(5, result.displayPointCount)
        assertEquals(before, source.segments.map { it.points })
        assertNull(MapDisplayTrackBuilder.buildOrNull(source, 4))
    }

    @Test fun historicalUnknownTimesKeepExistingPresentationWithoutClaimingContinuity() {
        val source = track(listOf(List(3) { coordinate(it) }))
        val result = MapDisplayTrackBuilder.build(source)
        assertEquals(listOf(3), result.segments.map { it.size })
        assertEquals(0, result.discontinuityCount)
    }
    @Test fun longStationaryTailCannotMakeDefaultMapSamplingSkipTheOnlyCorner() {
        val start = Wgs84Coordinate(30.0, 120.0)
        val corner = Wgs84Coordinate(30.0, 120.001)
        val end = Wgs84Coordinate(30.001, 120.001)
        val coordinates = listOf(start, corner, end) + List(4_998) { end }
        val source = track(listOf(coordinates))
        val display = MapDisplayTrackBuilder.build(source)
        assertEquals(5_001, display.sourcePointCount)
        assertEquals(2_000, display.displayPointCount)
        assertTrue("Display must retain the actual bend despite a dense stationary tail",
            display.segments.single().contains(corner))
        assertEquals(coordinates, source.segments.single().points.map { it.coordinate })
    }
    @Test fun oversizedEndpointBudgetRetainsEveryLocalSegmentWithoutAnSdkTrack() {
        val source = track(List(1_001) { index -> listOf(coordinate(index * 2), coordinate(index * 2 + 1)) })
        assertNull(MapDisplayTrackBuilder.buildOrNull(source, maxDisplayPoints = 3_000))
        val outline = TrackOutlineBuilder.build(source)
        assertEquals(1_001, outline.segments.size)
        assertEquals(2_002, outline.displayPointCount)
        assertTrue(outline.segments.all { it.points.size == 2 })
    }

    @Test fun optionalBuildPreservesExactBudgetEmptySegmentsAndValidation() {
        val source = track(listOf(emptyList(), listOf(coordinate(0)), listOf(coordinate(1), coordinate(2))))
        assertNull(MapDisplayTrackBuilder.buildOrNull(source, 2))
        assertEquals(MapDisplayTrackBuilder.build(source, 3), MapDisplayTrackBuilder.buildOrNull(source, 3))
        assertEquals(MapDisplayTrack(emptyList(), 0, 0), MapDisplayTrackBuilder.buildOrNull(track(listOf(emptyList())), 1))
        assertThrows(IllegalArgumentException::class.java) { MapDisplayTrackBuilder.buildOrNull(source, 0) }
    }

    @Test fun keepsSegmentsAndEndpointsWithoutChangingWgs84Coordinates() {
        val first = listOf(coordinate(0), coordinate(1), coordinate(2))
        val second = listOf(coordinate(3), coordinate(4))
        val track = track(listOf(first, second))
        val sourceSegmentsBefore = track.segments.map { segment -> segment.points.map { it.coordinate } }

        val display = MapDisplayTrackBuilder.build(track, maxDisplayPoints = 4)

        assertEquals(5, display.sourcePointCount)
        assertEquals(4, display.displayPointCount)
        assertEquals(listOf(listOf(first.first(), first.last()), second), display.segments)
        assertEquals(sourceSegmentsBefore, track.segments.map { segment -> segment.points.map { it.coordinate } })
    }

    @Test fun buildRespectsGlobalPointLimitAndKeepsEverySegmentEndpoint() {
        val segments = (0 until 3).map { segmentIndex ->
            (0 until 1_000).map { pointIndex -> coordinate(segmentIndex * 1_000 + pointIndex) }
        }
        val display = MapDisplayTrackBuilder.build(track(segments), maxDisplayPoints = 2_500)

        assertEquals(3_000, display.sourcePointCount)
        assertTrue(display.displayPointCount <= 2_000)
        assertEquals(display.displayPointCount, display.segments.sumOf { it.size })
        display.segments.forEachIndexed { index, points ->
            assertEquals(segments[index].first(), points.first())
            assertEquals(segments[index].last(), points.last())
        }
    }

    @Test fun rejectsBudgetTooSmallToKeepSegmentEndpoints() {
        val track = track(List(3) { segmentIndex ->
            listOf(coordinate(segmentIndex * 2), coordinate(segmentIndex * 2 + 1))
        })

        val error = assertThrows(IllegalArgumentException::class.java) {
            MapDisplayTrackBuilder.build(track, maxDisplayPoints = 5)
        }

        assertTrue(error.message.orEmpty().contains("cannot preserve endpoints"))
    }

    private fun track(segments: List<List<Wgs84Coordinate>>) = Track(
        sourceSha256 = "a".repeat(64),
        originalName = "map-fixture.gpx",
        segments = segments.mapIndexed { segmentIndex, coordinates ->
            TrackSegment(
                trackIndex = 0,
                segmentIndex = segmentIndex,
                sourceOrder = segmentIndex,
                points = coordinates.mapIndexed { pointIndex, coordinate ->
                    TrackPoint(
                        sourceOrder = segmentIndex * 1_000 + pointIndex,
                        trackIndex = 0,
                        segmentIndex = segmentIndex,
                        pointIndex = pointIndex,
                        coordinate = coordinate,
                        elevationM = null,
                        elevationStatus = SourceStatus.SOURCE_MISSING,
                        recordedAt = null,
                        timeRaw = null,
                        timeStatus = SourceStatus.SOURCE_MISSING,
                    )
                },
            )
        },
        sourceTrackCount = 1,
        qualityFlags = emptySet(),
    )

    private fun coordinate(index: Int) = Wgs84Coordinate(
        latitudeDeg = -40.0 + index * 0.0001,
        longitudeDeg = 100.0 + index * 0.0001,
    )
}
