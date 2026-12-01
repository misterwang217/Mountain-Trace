package com.example.shanji.dev.domain.track

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic truth replay only. Never changes the recorder's active profile or user originals. */
class RecordingAccuracyReplayTest {
    private data class Observation(val seconds: Long, val truth: Wgs84Coordinate, val sample: RecordedSample)
    private data class Replay(val kept: List<Observation>, val rejected: List<Observation>, val rmsM: Double, val distanceM: Double)
    private val session = "00000000-0000-0000-0000-000000000112"
    private fun coordinate(east: Double, north: Double) = Wgs84Coordinate(
        30.0 + Math.toDegrees(north / 6_371_008.8),
        120.0 + Math.toDegrees(east / (6_371_008.8 * cos(Math.toRadians(30.0)))),
    )
    private fun observation(index: Int, seconds: Long, east: Double, north: Double,
        errorEast: Double = 0.0, errorNorth: Double = 0.0): Observation {
        val truth = coordinate(east, north)
        val reported = coordinate(east + errorEast, north + errorNorth)
        return Observation(seconds, truth, RecordedSample(session, index.toLong() + 1, 0,
            reported.latitudeDeg, reported.longitudeDeg, 1_790_000_000_000L + seconds * 1000,
            1_000_000_000L + seconds * 1_000_000_000L, "gps", 8.0, null, null,
            1_790_000_000_000L + seconds * 1000))
    }
    private fun position(o: Observation) = Wgs84Coordinate(o.sample.latitudeDeg, o.sample.longitudeDeg)
    private fun replay(name: String, observations: List<Observation>, speed: Double? = null): Replay {
        val policy = HikingRecordingQualityPolicy.create().copy(
            parameterVersion = "offline-replay112/speed-${speed ?: "unset"}", maximumSpeedMps = speed)
        val kept = mutableListOf<Observation>()
        val rejected = mutableListOf<Observation>()
        val validator = RecordedSampleValidator()
        observations.forEach { o ->
            if (validator.decide(o.sample, kept.lastOrNull()?.sample, policy).status == SampleDecisionStatus.ACCEPTED) kept += o
            else rejected += o
        }
        val result = Replay(kept, rejected,
            sqrt(kept.sumOf { TrackAnalyzer.distanceM(position(it), it.truth).pow(2) } / kept.size),
            kept.zipWithNext().sumOf { (a, b) -> TrackAnalyzer.distanceM(position(a), position(b)) })
        println("REPLAY112 name=$name speed=${speed ?: "unset"} input=${observations.size} kept=${kept.size} rejected=${rejected.size} rmsM=${result.rmsM} distanceM=${result.distanceM}")
        return result
    }

    @Test fun isolatedReportedAccurateSpikeIsRejectedWithoutLosingLoopCorners() {
        val route = buildList<Pair<Double, Double>> {
            for (x in 0..20) add(x.toDouble() to 0.0)
            for (y in 1..10) add(20.0 to y.toDouble())
            for (x in 19 downTo 0) add(x.toDouble() to 10.0)
            for (y in 9 downTo 0) add(0.0 to y.toDouble())
        }
        val observations = route.mapIndexed { i, (x, y) -> observation(i, i.toLong(), x, y,
            if (i == 15) 80.0 else 0.0, if (i == 15) 60.0 else 0.0) }
        val originals = observations.map { it.sample.copy() }
        val baseline = replay("loop-single-spike", observations)
        assertEquals(observations.size, baseline.kept.size)
        assertTrue(baseline.rmsM > 10)
        listOf(3.0, 5.0, 8.0).forEach { speed ->
            val candidate = replay("loop-single-spike", observations, speed)
            assertEquals(listOf(observations[15]), candidate.rejected)
            assertEquals(listOf(20, 30, 50, 60), candidate.kept.filter { it.seconds in setOf(20L, 30L, 50L, 60L) }
                .map { it.seconds.toInt() })
            assertEquals(0.0, candidate.rmsM, 1e-6)
            assertEquals(60.0, candidate.distanceM, 0.01)
        }
        assertEquals(originals, observations.map { it.sample })
    }

    @Test fun slowHairpinAndLongGapEndpointsArePreserved() {
        val slow = (0..40).map { i -> observation(i, i * 5L,
            if (i <= 20) i.toDouble() else (40-i).toDouble(), if (i <= 20) 0.0 else 1.0) }
        val gap = listOf(observation(0, 0, 0.0, 0.0), observation(1, 5, 5.0, 0.0),
            observation(2, 125, 105.0, 0.0), observation(3, 130, 110.0, 0.0))
        listOf(3.0, 5.0, 8.0).forEach { speed ->
            assertEquals(slow, replay("slow-hairpin", slow, speed).kept)
            assertEquals(gap, replay("gap120s", gap, speed).kept)
        }
        // Preserved endpoints cannot recover the missing route during these 120 seconds.
        assertEquals(120L, gap[2].seconds-gap[1].seconds)
    }

    @Test fun constantBiasPassesEverySpeedGateAndRetainsTrueError() {
        val biased = (0..60).map { observation(it, it.toLong(), it.toDouble(), 0.0, errorEast = 30.0) }
        listOf(null, 3.0, 5.0, 8.0).forEach { speed ->
            val result = replay("constant-offset30m", biased, speed)
            assertEquals(biased, result.kept)
            assertEquals(30.0, result.rmsM, 0.01)
        }
    }

    @Test fun persistentOffsetEventuallyPassesBecauseTimeSinceAcceptedPointKeepsGrowing() {
        val observations = (0..120).map { observation(it, it.toLong(), it.toDouble(), 0.0,
            errorEast = if (it >= 15) 100.0 else 0.0) }
        listOf(3.0, 5.0, 8.0).forEach { speed ->
            val result = replay("persistent-offset-step100m", observations, speed)
            assertTrue(result.rejected.isNotEmpty())
            assertTrue(result.kept.any { it.seconds >= 15 })
            assertTrue(result.rmsM > 50)
        }
    }

    @Test fun fixedLowSpeedGateCanDiscardLegitimateFastMovement() {
        val observations = (0..10).map { observation(it, it.toLong(), it*6.0, 0.0) }
        assertEquals(observations, replay("fast-valid6mps", observations, 8.0).kept)
        listOf(3.0, 5.0).forEach { speed ->
            assertTrue(replay("fast-valid6mps", observations, speed).rejected.isNotEmpty())
        }
    }
}
