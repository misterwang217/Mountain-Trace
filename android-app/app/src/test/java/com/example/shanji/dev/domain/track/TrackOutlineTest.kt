package com.example.shanji.dev.domain.track

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackOutlineTest {
    @Test
    fun usesSharedLocalScaleAtEquatorAndCentersShorterAxis() {
        val outline = TrackOutlineBuilder.build(trackOf(listOf(
            -2.0 to -0.5,
            2.0 to -0.5,
            0.0 to 0.5,
        )))

        val points = outline.segments.single().points
        assertPoint(0.0, 0.625, points[0])
        assertPoint(1.0, 0.625, points[1])
        assertPoint(0.5, 0.375, points[2])
    }

    @Test
    fun keepsSegmentsIndependentAndRetainsEndpointsAndSingletons() {
        val track = trackOf(
            listOf(10.0 to 20.0, 11.0 to 21.0, 12.0 to 22.0),
            listOf(50.0 to 50.0),
            emptyList(),
        )

        val outline = TrackOutlineBuilder.build(track, maxDisplayPoints = 1)

        assertEquals(4, outline.sourcePointCount)
        assertEquals(3, outline.displayPointCount)
        assertEquals(listOf(2, 1), outline.segments.map { it.points.size })
        assertEquals(0.0f, outline.segments[0].points.first().x, 0.0f)
        assertEquals(0.05f, outline.segments[0].points.last().x, 1e-6f)
        assertEquals(1.0f, outline.segments[1].points.single().x, 0.0f)
    }

    @Test
    fun emptyTrackAndEmptySegmentsProduceNoDrawablePaths() {
        val outline = TrackOutlineBuilder.build(trackOf(emptyList(), emptyList()))

        assertTrue(outline.segments.isEmpty())
        assertEquals(0, outline.sourcePointCount)
        assertEquals(0, outline.displayPointCount)
    }

    @Test
    fun flatAxesAndRepeatedSingleCoordinateMapToCenter() {
        val horizontal = TrackOutlineBuilder.build(trackOf(listOf(
            -1.0 to 4.0,
            0.0 to 4.0,
            1.0 to 4.0,
        )))
        assertTrue(horizontal.segments.single().points.all { it.y == 0.5f })

        val vertical = TrackOutlineBuilder.build(trackOf(listOf(
            4.0 to -1.0,
            4.0 to 0.0,
            4.0 to 1.0,
        )))
        assertTrue(vertical.segments.single().points.all { it.x == 0.5f })

        val repeated = TrackOutlineBuilder.build(trackOf(listOf(5.0 to 8.0, 5.0 to 8.0)))
        assertTrue(repeated.segments.single().points.all { it.x == 0.5f && it.y == 0.5f })
    }

    @Test
    fun samplesOrderedInteriorPointsWithinBudgetAndPreservesEndpoints() {
        val outline = TrackOutlineBuilder.build(trackOf((0..10).map { (it / 10.0) to 0.0 }), 5)

        assertEquals(5, outline.displayPointCount)
        val xs = outline.segments.single().points.map { it.x }
        assertEquals(0.0f, xs.first(), 0.0f)
        assertEquals(1.0f, xs.last(), 0.0f)
        assertTrue(xs.zipWithNext().all { (left, right) -> left < right })
    }

    @Test
    fun boundsLargeTracksAndKeepsRequiredEndpointsAboveRequestedCap() {
        val largeTrack = trackOf((0 until 250_000).map { index ->
            (-120.0 + 240.0 * index / 249_999.0) to 30.0
        })
        val largeOutline = TrackOutlineBuilder.build(largeTrack)
        assertEquals(250_000, largeOutline.sourcePointCount)
        assertTrue(largeOutline.displayPointCount <= TrackOutlineBuilder.DEFAULT_MAX_DISPLAY_POINTS)
        assertEquals(0.0f, largeOutline.segments.single().points.first().x, 0.0f)
        assertEquals(1.0f, largeOutline.segments.single().points.last().x, 0.0f)

        val manySegments = trackOf(
            listOf(0.0 to 0.0, 1.0 to 0.0, 2.0 to 0.0),
            listOf(3.0 to 0.0),
            listOf(4.0 to 0.0, 5.0 to 0.0, 6.0 to 0.0, 7.0 to 0.0),
        )
        val endpointOnly = TrackOutlineBuilder.build(manySegments, maxDisplayPoints = 1)
        assertEquals(5, endpointOnly.displayPointCount)
        assertEquals(listOf(2, 1, 2), endpointOnly.segments.map { it.points.size })
    }

    @Test
    fun requiresPositiveDisplayPointLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            TrackOutlineBuilder.build(trackOf(emptyList()), maxDisplayPoints = 0)
        }
    }

    @Test
    fun invalidWgs84CoordinatesAreRejectedByTrackModel() {
        assertThrows(IllegalArgumentException::class.java) { Wgs84Coordinate(Double.NaN, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Wgs84Coordinate(0.0, Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { Wgs84Coordinate(91.0, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Wgs84Coordinate(0.0, 181.0) }
    }

    @Test fun gapSplitsBeforeSamplingWithoutChangingSourceOrElevation() {
        val raw = trackOf((0..4).map { it * 0.001 to 0.0 })
        val points = raw.segments.single().points.mapIndexed { index, point ->
            point.copy(timeStatus = SourceStatus.KNOWN, recordedAt = java.time.Instant.ofEpochSecond(listOf(0L, 30L, 61L, 61L, 60L)[index]),
                elevationM = 100.0 + index, elevationStatus = SourceStatus.KNOWN)
        }
        val track = raw.copy(segments = listOf(raw.segments.single().copy(points = points)))
        val snapshot = track.copy()
        val outline = TrackOutlineBuilder.build(track, maxDisplayPoints = 1, includeElevation = true)
        assertEquals(listOf(2, 1, 1, 1), outline.segments.map { it.points.size })
        assertEquals(1, outline.sourceSegmentCount)
        assertEquals(3, outline.discontinuityCount)
        assertEquals(5, outline.sourcePointCount)
        assertEquals(5, outline.displayPointCount)
        assertEquals(ElevationProfileBuilder.build(track), outline.elevationProfile)
        assertEquals(snapshot, track)
    }

    @Test fun unknownTimesDoNotInventGapsAndOriginalSegmentsRemainSeparate() {
        val track = trackOf(listOf(0.0 to 0.0, 0.001 to 0.0), listOf(0.002 to 0.0), emptyList())
        val outline = TrackOutlineBuilder.build(track)
        assertEquals(listOf(2, 1), outline.segments.map { it.points.size })
        assertEquals(2, outline.sourceSegmentCount)
        assertEquals(0, outline.discontinuityCount)
    }

    private fun assertPoint(expectedX: Double, expectedY: Double, actual: NormalizedTrackPoint) {
        assertEquals(expectedX, actual.x.toDouble(), 1e-6)
        assertEquals(expectedY, actual.y.toDouble(), 1e-6)
    }

    private fun trackOf(vararg rawSegments: List<Pair<Double, Double>>): Track {
        var sourceOrder = 0
        val segments = rawSegments.mapIndexed { segmentIndex, rawPoints ->
            TrackSegment(
                trackIndex = 0,
                segmentIndex = segmentIndex,
                sourceOrder = segmentIndex,
                points = rawPoints.mapIndexed { pointIndex, (longitude, latitude) ->
                    TrackPoint(
                        sourceOrder = sourceOrder++,
                        trackIndex = 0,
                        segmentIndex = segmentIndex,
                        pointIndex = pointIndex,
                        coordinate = Wgs84Coordinate(latitude, longitude),
                        elevationM = null,
                        elevationStatus = SourceStatus.SOURCE_MISSING,
                        recordedAt = null,
                        timeRaw = null,
                        timeStatus = SourceStatus.SOURCE_MISSING,
                    )
                },
            )
        }
        return Track(
            sourceSha256 = "0".repeat(64),
            originalName = null,
            segments = segments,
            sourceTrackCount = if (segments.isEmpty()) 0 else 1,
            qualityFlags = emptySet(),
        )
    }
}
