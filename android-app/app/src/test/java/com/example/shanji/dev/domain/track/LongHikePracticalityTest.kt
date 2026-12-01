package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

/** Algorithm accumulation only; synthetic routes do not establish field accuracy. */
class LongHikePracticalityTest {
    @Test fun tenHourRecordingDistanceDoesNotDependOnDisplaySampling() {
        val samples = (0..1800).map { i ->
            val seconds = i * 20L
            RecordedSample("00000000-0000-0000-0000-000000000601", i + 1L, 0, 0.0, i * .0002,
                1_790_000_000_000 + seconds * 1000, seconds * 1_000_000_000,
                "gps", 5.0, null, null, 1_790_000_000_000 + seconds * 1000)
        }
        val original = samples.toList()
        val sparse = RecordedTrackProjector.project(samples, 64, confirmSegmentStarts = true)
        val detailed = RecordedTrackProjector.project(samples, 512, confirmSegmentStarts = true)
        assertEquals(detailed.distance.value!!, sparse.distance.value!!, 1e-8)
        assertTrue(sparse.distance.value!! in 39900.0..40200.0)
        assertEquals(1800, sparse.outline.recordedDistanceAudit!!.totalConnectionCount)
        assertEquals(original, samples)
        println("LONG_DURATION,hours=10,raw_points=${samples.size},distance_m=${sparse.distance.value}")
    }

    private fun segment(index: Int, longitudeOffset: Double = 0.0, flat: Boolean = false) =
        TrackSegment(index, 0, 0, (0..2000).map { i ->
            val height = if (flat) 100.0 else 100.0 + (if (i <= 1000) i else 2000 - i)
            TrackPoint(i, index, 0, i, Wgs84Coordinate(0.0, longitudeOffset + i * .00009), height,
                SourceStatus.KNOWN, null, null, SourceStatus.SOURCE_MISSING)
        })

    @Test fun twentyKilometreClimbAndReturnAccumulatesWithoutChangingSource() {
        val source = Track("long-synthetic", null, listOf(segment(0)), 1, emptySet())
        val original = source.segments.single().points.map { it.elevationM }
        val summary = analyzeRecordedTrack(source)
        val analysis = RouteElevationAnalysis.build(source)
        val metrics = analysis.metrics(analysis.window(0.0, ElevationRange.FULL))
        // The production median filter rounds the one-sample summit; allow its 1m edge effect.
        assertEquals(1000.0, metrics.ascentM!!, 1.0)
        assertEquals(1000.0, metrics.descentM!!, 1.0)
        assertEquals(metrics.ascentM!!, summary.metrics.getValue("elevation_gain").value!!, 1e-6)
        assertEquals(original, source.segments.single().points.map { it.elevationM })
        val distance = summary.metrics.getValue("distance").value!!
        assertTrue("Equatorial 0.18 degree arc is about 20km: $distance", distance in 19900.0..20100.0)
        println("LONG_HIKE,distance_m=$distance,ascent_m=${metrics.ascentM},descent_m=${metrics.descentM}")
    }

    @Test fun twoLongFlatSegmentsDoNotBridgeTheGeographicGap() {
        val one = Track("one", null, listOf(segment(0, flat = true)), 1, emptySet())
        val split = Track("split", null, listOf(segment(0, flat = true), segment(1, 5.0, true)), 1, emptySet())
        val first = analyzeRecordedTrack(one)
        val result = analyzeRecordedTrack(split)
        assertEquals(first.metrics.getValue("distance").value!! * 2,
            result.metrics.getValue("distance").value!!, 1e-5)
        assertEquals(0.0, result.metrics.getValue("elevation_gain").value!!, 1e-8)
    }
}
