package com.example.shanji.dev.domain.track

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** Known synthetic ground truth; this is not a measurement of any user's route. */
class ElevationReferenceBenchmarkTest {
    private fun track(heights: List<Double>): Track = Track("synthetic-reference", null,
        listOf(TrackSegment(0, 0, 0, heights.mapIndexed { i, z ->
            TrackPoint(i, 0, 0, i, Wgs84Coordinate(0.0, i * .00005), z,
                SourceStatus.KNOWN, null, null, SourceStatus.SOURCE_MISSING)
        })), 1, emptySet())

    private fun compare(name: String, reference: List<Double>, measured: List<Double>): Pair<Double, Double> {
        require(reference.size == measured.size)
        fun totals(values: List<Double>): Pair<Double, Double> {
            var up = 0.0
            var down = 0.0
            values.zipWithNext().forEach { (a, b) -> if (b >= a) up += b - a else down += a - b }
            return up to down
        }
        val truth = totals(reference)
        val raw = totals(measured)
        val source = track(measured)
        val analysis = RouteElevationAnalysis.build(source)
        val result = analysis.metrics(analysis.window(0.0, ElevationRange.FULL))
        val up = result.ascentM!!
        val down = result.descentM!!
        val recording = analyzeRecordedTrack(source).metrics.getValue("elevation_gain")
        assertEquals(up, recording.value!!, 1e-8)
        assertEquals(measured, source.segments.single().points.map { it.elevationM })
        println("ELEVATION_REFERENCE,$name,${truth.first},${truth.second},${raw.first},${raw.second},$up,$down")
        return up to down
    }

    @Test fun flatSmallNoiseAndEndpointSpikeAreSuppressed() {
        val noise = List(60) { if (it % 4 < 2) 100.0 else 102.0 }
        val flat = compare("flat_2m_noise", List(60) { 100.0 }, noise)
        assertEquals(0.0, flat.first, 1e-8)
        assertEquals(0.0, flat.second, 1e-8)
        val spike = compare("flat_start_spike", List(30) { 100.0 }, listOf(125.0) + List(29) { 100.0 })
        assertEquals(0.0, spike.first, 1e-8)
        assertEquals(0.0, spike.second, 1e-8)
    }

    @Test fun gentleClimbAndDescentRetainFullHeight() {
        val uphill = List(41) { 100.0 + it * .5 }
        val up = compare("gentle_20m_up", uphill, uphill)
        assertEquals(20.0, up.first, 1e-8)
        assertEquals(0.0, up.second, 1e-8)
        val downhill = uphill.reversed()
        val down = compare("gentle_20m_down", downhill, downhill)
        assertEquals(0.0, down.first, 1e-8)
        assertEquals(20.0, down.second, 1e-8)
    }

    @Test fun noisyGentleClimbStaysWithinOneMetreOfReference() {
        val truth = List(101) { 100.0 + it * .2 }
        val measured = truth.mapIndexed { i, z ->
            z + if (i == 0 || i == truth.lastIndex) 0.0 else if (i % 2 == 0) -.4 else .4
        }
        val result = compare("gentle_20m_with_noise", truth, measured)
        assertTrue(abs(result.first - 20.0) <= 1.0)
        assertTrue(result.second <= 1.0)
    }

    @Test fun tenMetreRoundTripRetainsBothDirections() {
        val up = List(21) { 100.0 + it * .5 }
        val truth = up + listOf(110.0, 110.0) + up.reversed()
        val result = compare("ten_metre_round_trip", truth, truth)
        assertEquals(10.0, result.first, 1e-8)
        assertEquals(10.0, result.second, 1e-8)
    }

    @Test fun slowBiasAndLargeNoiseRemainKnownLimitations() {
        val flat = List(41) { 100.0 }
        val drift = compare("LIMIT_flat_10m_drift", flat, List(41) { 100.0 + it * .25 })
        assertEquals(10.0, drift.first, 1e-8)
        val noise = List(60) { if (it % 4 < 2) 100.0 else 104.0 }
        val large = compare("LIMIT_flat_4m_noise", List(60) { 100.0 }, noise)
        assertTrue(large.first > 0.0)
        assertTrue(large.second > 0.0)
    }

    @Test fun genuineSmallHillCanBeLostBelowThreshold() {
        val truth = listOf(100.0, 100.0, 102.0, 102.0, 100.0, 100.0)
        val result = compare("LIMIT_real_2m_hill", truth, truth)
        assertEquals(0.0, result.first, 1e-8)
        assertEquals(0.0, result.second, 1e-8)
    }
}
