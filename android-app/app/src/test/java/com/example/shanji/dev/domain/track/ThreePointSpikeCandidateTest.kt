package com.example.shanji.dev.domain.track

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class ThreePointSpikeCandidateTest {
    private val session = "00000000-0000-0000-0000-000000000114"
    private fun point(i: Int, east: Double, north: Double = 0.0, seconds: Long = i.toLong(), segment: Int = 0) =
        RecordedSample(session,i.toLong()+1,segment,
            30.0+Math.toDegrees(north/6_371_008.8),120.0+Math.toDegrees(east/(6_371_008.8*cos(Math.toRadians(30.0)))),
            1_790_000_000_000L+seconds*1000,1_000_000_000L+seconds*1_000_000_000L,"gps",8.0,null,null,
            1_790_000_000_000L+seconds*1000)
    private fun flagged(samples: List<RecordedSample>) = ThreePointSpikeCandidate.assess(samples)
        .filter { it.finding == ThreePointSpikeCandidate.Finding.SUSPECT_ISOLATED_SPIKE }.map { it.index }
    private fun record(name: String, samples: List<RecordedSample>, expected: List<Int>) {
        val originals = samples.map { it.copy() }
        val result = ThreePointSpikeCandidate.assess(samples)
        assertEquals(expected,flagged(samples))
        assertEquals(originals,samples)
        assertEquals(samples.size,result.size)
        println("SPIKE114 name=$name input=${samples.size} flagged=${flagged(samples).size} unassessed=${result.count { it.finding == ThreePointSpikeCandidate.Finding.UNASSESSED }} rawRetained=${samples.size}")
    }
    @Test fun isolatedSpikeHasLookaheadAndNeverRewritesSource() {
        val samples = (0..60).map { point(it,it.toDouble()+if(it==15) 80.0 else 0.0,if(it==15)60.0 else 0.0) }
        record("single-spike100m",samples,listOf(15))
        val finding = ThreePointSpikeCandidate.assess(samples)[15]
        assertEquals(1_000_000_000L,finding.lookaheadNanos)
        assertEquals("out_and_back",finding.reason)
    }
    @Test fun realCornersHairpinAndFastMovementRemainUnflagged() {
        record("real-v-turn",listOf(point(0,0.0),point(1,1.0,1.0),point(2,2.0)),emptyList())
        record("slow-hairpin",(0..40).map { point(it,if(it<=20)it.toDouble() else (40-it).toDouble(),
            if(it<=20)0.0 else 1.0,seconds=it*5L) },emptyList())
        record("valid-fast6mps",(0..10).map { point(it,it*6.0) },emptyList())
    }
    @Test fun constantAndPersistentOffsetAreNotMistakenForIsolatedSpikes() {
        record("constant-offset30m",(0..60).map { point(it,it+30.0) },emptyList())
        record("persistent-step100m",(0..120).map { point(it,it.toDouble()+if(it>=15)100.0 else 0.0) },emptyList())
    }
    @Test fun gapAndSegmentBoundariesAreNotCompared() {
        val gap = listOf(point(0,0.0),point(1,100.0),point(2,2.0,seconds=121))
        record("gap120s",gap,emptyList())
        assertEquals("gap",ThreePointSpikeCandidate.assess(gap)[1].reason)
        val split = listOf(point(0,0.0),point(1,100.0),point(2,2.0,segment=1))
        record("segment-boundary",split,emptyList())
        assertEquals("boundary",ThreePointSpikeCandidate.assess(split)[1].reason)
    }
    @Test fun shortInputFirstAndLastPointsHaveNoFutureEvidence() {
        assertTrue(ThreePointSpikeCandidate.assess(emptyList()).isEmpty())
        listOf(listOf(point(0,100.0)),listOf(point(0,0.0),point(1,100.0))).forEach { samples ->
            assertTrue(ThreePointSpikeCandidate.assess(samples).all { it.finding==ThreePointSpikeCandidate.Finding.UNASSESSED })
        }
    }
    @Test fun invalidOrderingQualityAndIdentityRemainUnassessed() {
        val samples = listOf(point(0,0.0),point(1,100.0),point(2,2.0))
        listOf(samples[1].copy(horizontalAccuracyM=null),samples[1].copy(horizontalAccuracyM=21.0),
            samples[1].copy(latitudeDeg=Double.NaN),samples[1].copy(sessionId="invalid"),
            samples[1].copy(sequence=1),samples[1].copy(elapsedRealtimeNanos=samples[0].elapsedRealtimeNanos)).forEach { middle ->
            assertEquals(ThreePointSpikeCandidate.Finding.UNASSESSED,ThreePointSpikeCandidate.assess(listOf(samples[0],middle,samples[2]))[1].finding)
        }
    }
    @Test fun samplingCadenceCanHideSpikeDespiteSamePositionError() {
        val samples = listOf(point(0,0.0,seconds=0),point(1,20.0,seconds=5),point(2,2.0,seconds=10))
        record("missed-small-spike-at5s",samples,emptyList())
        assertEquals(ThreePointSpikeCandidate.Finding.NO_ISOLATED_SPIKE_EVIDENCE,ThreePointSpikeCandidate.assess(samples)[1].finding)
    }
    @Test fun actualOutAndBackCanAlsoBeFlaggedSoFlagsMustNotDeletePoints() {
        // Physically fast excursion has exactly the same observations as a GPS jump; no truth is available to the rule.
        record("real-fast-out-and-back",listOf(point(0,0.0),point(1,100.0),point(2,0.0)),listOf(1))
    }
}
