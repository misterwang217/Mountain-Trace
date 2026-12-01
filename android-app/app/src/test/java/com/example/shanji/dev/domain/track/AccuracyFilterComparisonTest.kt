package com.example.shanji.dev.domain.track

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Metres in a local plane, synthetic truth only; no production dependency or stored-point rewrite. */
class AccuracyFilterComparisonTest {
    private data class XY(val x: Double, val y: Double) {
        operator fun plus(b: XY) = XY(x+b.x, y+b.y)
        operator fun minus(b: XY) = XY(x-b.x, y-b.y)
        operator fun times(scale: Double) = XY(x*scale, y*scale)
        fun distance(b: XY) = hypot(x-b.x, y-b.y)
    }
    private data class Fix(val time: Long, val segment: Int, val truth: XY, val raw: XY)
    private data class Metrics(val rms: Double, val p95: Double, val max: Double, val length: Double)
    private enum class Candidate { RAW, MEDIAN3_OFFLINE, KALMAN_Q4, KALMAN_Q64 }
    private fun boundary(a: Fix, b: Fix) = a.segment != b.segment || b.time-a.time > 30
    private fun filter(source: List<Fix>, candidate: Candidate): List<XY> {
        if (candidate == Candidate.RAW) return source.map { it.raw }
        if (candidate == Candidate.MEDIAN3_OFFLINE) return source.mapIndexed { i, fix ->
            if (i == 0 || i == source.lastIndex || boundary(source[i-1], fix) || boundary(fix, source[i+1])) fix.raw
            else {
                val neighbours = source.subList(i-1, i+2).map { it.raw }
                XY(neighbours.map { it.x }.sorted()[1], neighbours.map { it.y }.sorted()[1])
            }
        }
        // Explicit random-walk model, R=8m squared; Q is m²/s, not a production parameter.
        val q = if (candidate == Candidate.KALMAN_Q4) 4.0 else 64.0
        var estimate = source.first().raw
        var variance = 64.0
        return source.mapIndexed { i, fix ->
            if (i == 0 || boundary(source[i-1], fix)) {
                estimate = fix.raw
                variance = 64.0
            } else {
                variance += q * (fix.time-source[i-1].time)
                val gain = variance/(variance+64.0)
                estimate += (fix.raw-estimate)*gain
                variance *= 1-gain
            }
            estimate
        }
    }
    private fun metrics(source: List<Fix>, output: List<XY>): Metrics {
        assertEquals(source.size, output.size)
        val errors = source.indices.map { output[it].distance(source[it].truth) }.sorted()
        val length = (1 until source.size).filterNot { boundary(source[it-1], source[it]) }
            .sumOf { output[it-1].distance(output[it]) }
        return Metrics(sqrt(errors.sumOf { it*it }/errors.size), errors[ceil(errors.size*0.95).toInt()-1], errors.last(), length)
    }
    private fun compare(name: String, source: List<Fix>): Map<Candidate, Metrics> {
        val originals = source.map { it.copy() }
        return Candidate.entries.associateWith { candidate ->
            val result = metrics(source, filter(source, candidate))
            println("FILTER113 name=$name candidate=$candidate input=${source.size} output=${source.size} coverage=1.0 rmsM=${result.rms} p95M=${result.p95} maxM=${result.max} distanceM=${result.length}")
            assertEquals(originals, source)
            assertTrue(listOf(result.rms, result.p95, result.max, result.length).all { it.isFinite() })
            result
        }
    }
    private fun fix(i: Int, x: Double, y: Double, dx: Double = 0.0, dy: Double = 0.0,
        time: Long = i.toLong(), segment: Int = 0) = Fix(time, segment, XY(x,y), XY(x+dx,y+dy))

    @Test fun stationaryNoiseImprovesButMotionAndCornersNeedSeparateChecks() {
        val stationary = (0..60).map { fix(it,0.0,0.0, if (it%2==0) 6.0 else -6.0) }
        val stats = compare("stationary-alternating6m", stationary)
        assertTrue(stats.getValue(Candidate.KALMAN_Q4).rms < stats.getValue(Candidate.RAW).rms)
        assertTrue(stats.getValue(Candidate.KALMAN_Q64).rms < stats.getValue(Candidate.RAW).rms)
        val route = buildList<Fix> {
            for (i in 0..20) add(fix(size,i.toDouble(),0.0))
            for (i in 1..10) add(fix(size,20.0,i.toDouble()))
            for (i in 19 downTo 0) add(fix(size,i.toDouble(),10.0))
            for (i in 9 downTo 0) add(fix(size,0.0,i.toDouble()))
        }
        val corners = compare("clean-loop60m",route)
        assertEquals(60.0,corners.getValue(Candidate.RAW).length,1e-9)
        assertEquals(0.0,corners.getValue(Candidate.MEDIAN3_OFFLINE).rms,1e-9)
        assertTrue(corners.getValue(Candidate.KALMAN_Q4).rms>1.0)
        assertTrue(corners.getValue(Candidate.KALMAN_Q64).rms>0.0)
        assertTrue(corners.getValue(Candidate.KALMAN_Q4).length<60.0)
    }

    @Test fun medianRemovesIsolatedSpikeButDoesNotFixContinuousOffset() {
        val spike = (0..60).map { fix(it,it.toDouble(),0.0,if(it==15) 80.0 else 0.0,if(it==15) 60.0 else 0.0) }
        val results = compare("single-spike100m",spike)
        assertTrue(results.getValue(Candidate.MEDIAN3_OFFLINE).rms<results.getValue(Candidate.RAW).rms)
        val biased = (0..60).map { fix(it,it.toDouble(),0.0,30.0) }
        val bias = compare("constant-offset30m",biased)
        assertEquals(30.0,bias.getValue(Candidate.MEDIAN3_OFFLINE).rms,1e-9)
        // Smoothing changes the motion response, but cannot establish absolute truth from biased input.
        assertTrue(bias.values.all { it.rms>20.0 })
    }

    @Test fun persistentDriftAndInitialBadFixRemainVisibleAsFailures() {
        val drift = (0..120).map { fix(it,it.toDouble(),0.0,if(it>=15) 100.0 else 0.0) }
        val stats = compare("persistent-offset-step100m",drift)
        assertTrue(stats.values.all { it.rms>50.0 })
        val startup = (0..60).map { fix(it,it.toDouble(),0.0,if(it==0) 40.0 else 0.0) }
        val initial = compare("startup-bad-first40m",startup)
        assertTrue(initial.values.all { it.max>=40.0 })
    }

    @Test fun gapAndNewSegmentResetCandidatesWithoutConnectingOrInventingPoints() {
        val source = listOf(fix(0,0.0,0.0),fix(1,1.0,0.0),
            fix(2,100.0,0.0,time=121),fix(3,101.0,0.0,time=122),
            fix(4,200.0,0.0,time=123,segment=1),fix(5,201.0,0.0,time=124,segment=1))
        compare("gap120s-and-new-segment",source)
        Candidate.entries.forEach { candidate ->
            val output = filter(source,candidate)
            assertEquals(source[2].raw,output[2])
            assertEquals(source[4].raw,output[4])
            assertEquals(source.size,output.size)
            assertTrue(metrics(source,output).length<=3.0)
        }
    }

    @Test fun multiPointMedianCanEraseRealSharpTurn() {
        val turn = listOf(fix(0,0.0,0.0),fix(1,1.0,1.0),fix(2,2.0,0.0))
        val stats = compare("real-v-turn",turn)
        assertEquals(XY(1.0,0.0),filter(turn,Candidate.MEDIAN3_OFFLINE)[1])
        assertTrue(stats.getValue(Candidate.MEDIAN3_OFFLINE).rms>0.0)
        assertTrue(stats.getValue(Candidate.MEDIAN3_OFFLINE).length<stats.getValue(Candidate.RAW).length)
    }
}
