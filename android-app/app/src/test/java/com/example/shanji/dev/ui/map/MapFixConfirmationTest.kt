package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.*
import org.junit.Test

class MapFixConfirmationTest {
    private fun fix(lon: Double = 120.0, accuracy: Float = 8f) =
        MapLocationFix(Wgs84Coordinate(30.0, lon), accuracy, false)

    @Test fun resetRequiresANewPairAndCanBeRepeatedWhileEmpty() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 0, 0))
        gate.reset()
        gate.reset()
        assertFalse(gate.observe(fix(), 1_000_000_000, 1_000_000_000))
        assertTrue(gate.observe(fix(), 2_000_000_000, 2_000_000_000))
    }

    @Test fun delayedPoorQualityObservationDoesNotClearANewerCandidate() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 2_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(accuracy = 80f), 1_000_000_000, 2_000_000_000))
        assertTrue(gate.observe(fix(), 3_000_000_000, 3_000_000_000))
    }

    @Test fun olderGoodObservationCannotSeedAPairAfterANewerPoorObservation() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(accuracy = 80f), 2_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(), 1_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(), 3_000_000_000, 3_000_000_000))
        assertTrue(gate.observe(fix(), 4_000_000_000, 4_000_000_000))
    }

    @Test fun duplicatePoorQualityObservationDoesNotClearTheOriginalCandidate() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 2_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(accuracy = 80f), 2_000_000_000, 2_000_000_000))
        assertTrue(gate.observe(fix(), 3_000_000_000, 3_000_000_000))
    }

    @Test fun firstFixWaitsAndDistinctConsistentObservationConfirms() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 0, 0))
        assertFalse(gate.observe(fix(), 0, 1_000_000_000))
        assertTrue(gate.observe(fix(120.00001), 1_000_000_000, 1_000_000_000))
    }
    @Test fun returningFromSixHundredMetreCandidateReanchorsRatherThanLocksOut() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(120.006), 0, 0))
        assertFalse(gate.observe(fix(), 5_000_000_000, 5_000_000_000))
        assertTrue(gate.observe(fix(120.00001), 10_000_000_000, 10_000_000_000))
    }
    @Test fun sixtyFiveSecondRecoveryCannotUseExpiredOutlier() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(120.006), 0, 0))
        assertFalse(gate.observe(fix(), 65_000_000_000, 65_000_000_000))
        assertTrue(gate.observe(fix(), 70_000_000_000, 70_000_000_000))
    }
    @Test fun burstAndOutOfOrderObservationsCannotConfirm() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 2_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(), 1_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(), 2_500_000_000, 2_500_000_000))
        assertTrue(gate.observe(fix(), 3_000_000_000, 3_000_000_000))
    }
    @Test fun poorQualityResetsAndStaleFutureFixesDoNotConfirm() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(), 0, 0))
        assertFalse(gate.observe(fix(accuracy = 21f), 1_000_000_000, 1_000_000_000))
        assertFalse(gate.observe(fix(), 2_000_000_000, 2_000_000_000))
        assertFalse(gate.observe(fix(), 4_000_000_000, 3_000_000_000))
        assertFalse(gate.observe(fix(), 3_000_000_000, 14_000_000_000))
        assertFalse(gate.observe(fix(), 15_000_000_000, 15_000_000_000))
    }
    @Test fun continuousBiasCannotBeCertifiedAsTruth() {
        val gate = MapFixConfirmation()
        assertFalse(gate.observe(fix(120.006), 0, 0))
        assertTrue(gate.observe(fix(120.006), 1_000_000_000, 1_000_000_000))
        // Pair consistency is not a reference-based accuracy certificate.
    }
}
