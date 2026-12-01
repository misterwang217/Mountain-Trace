package com.example.shanji.dev.recording

import org.junit.Assert.*
import org.junit.Test

class RecordingStartFixGateTest {
    @Test fun replayOfFieldStartupTimingWaitsPastMissingPressureAndInitialPoints() {
        // Sanitized receipt offsets/accuracies only: no coordinates or raw track fixture.
        val runs = listOf(
            Triple(listOf(0L, 5016, 10015, 15015, 20015), listOf(8.167, 3.877, 3.790, 3.790, 3.790), 4),
            Triple(listOf(0L, 5000, 10001, 15000, 20000), listOf(4.643, 4.027, 3.790, 3.790, 3.790), 4),
            Triple(listOf(0L, 5334, 10334, 15334, 20334), listOf(5.098, 3.790, 3.790, 3.790, 3.790), 4),
            Triple(listOf(0L, 4520, 9520, 14520, 19520), listOf(4.332, 5.283, 3.795, 3.790, 3.790), 5),
        )
        for ((times, accuracies, expected) in runs) {
            val gate = RecordingStartFixGate()
            val firstReady = times.indices.first { index ->
                val observed = times[index] * 1_000_000L
                gate.observe(observed, observed + 20_000_000L, accuracies[index])
            } + 1
            assertEquals(expected, firstReady)
            assertTrue("The missing pressure was only at point 1", firstReady > 1)
        }
    }
    private fun fix(gate: RecordingStartFixGate, seconds: Long, accuracy: Double? = 8.0,
        ageMs: Long = 20) = gate.observe(seconds * 1_000_000_000L,
            seconds * 1_000_000_000L + ageMs * 1_000_000L, accuracy)

    @Test fun firstThreePointsDoNotPassBeforeFifteenSeconds() {
        val gate = RecordingStartFixGate()
        assertFalse(fix(gate, 0, 8.167))
        assertFalse(fix(gate, 5, 3.877))
        assertFalse(fix(gate, 10, 3.790))
        assertTrue(fix(gate, 15, 3.790))
        assertTrue(gate.ready)
    }

    @Test fun elapsedTimeAloneDoesNotReplaceConsecutiveRecentObservations() {
        val gate = RecordingStartFixGate()
        assertFalse(fix(gate, 0))
        assertFalse(fix(gate, 30)) // A gap restarts the observation run.
        assertFalse(fix(gate, 35))
        assertFalse(fix(gate, 40))
        assertFalse(fix(gate, 45))
        assertTrue(fix(gate, 50))
    }

    @Test fun poorMissingOrStaleAccuracyRestartsTheRun() {
        for (bad in listOf<Double?>(null, 10.1, Double.NaN, -1.0)) {
            val gate = RecordingStartFixGate()
            fix(gate, 0); fix(gate, 5); assertFalse(fix(gate, 10, bad))
            assertFalse(fix(gate, 15)); assertFalse(fix(gate, 20)); assertFalse(fix(gate, 25))
            assertTrue(fix(gate, 30))
        }
        val gate = RecordingStartFixGate()
        assertFalse(fix(gate, 0, ageMs = 2001))
        assertFalse(fix(gate, 5)); assertFalse(fix(gate, 10)); assertFalse(fix(gate, 15))
        assertTrue(fix(gate, 20))
    }

    @Test fun duplicateOrFutureTimesCannotCompleteReadiness() {
        val gate = RecordingStartFixGate()
        assertFalse(fix(gate, 0)); assertFalse(fix(gate, 5))
        assertFalse(fix(gate, 5)); assertFalse(fix(gate, 10, ageMs = -1))
        assertFalse(fix(gate, 15)); assertFalse(fix(gate, 20)); assertFalse(fix(gate, 25))
        assertTrue(fix(gate, 30))
    }

    @Test fun readyStateDoesNotApplyStartupAccuracyToLaterWalkingAndResetRequiresWarmupAgain() {
        val gate = RecordingStartFixGate()
        listOf(0L, 5L, 10L, 15L).forEach { fix(gate, it, 10.0) }
        assertTrue(gate.ready)
        assertTrue(fix(gate, 20, 19.0))
        gate.reset()
        assertFalse(fix(gate, 25)); assertFalse(fix(gate, 30)); assertFalse(fix(gate, 35))
        assertTrue(fix(gate, 40))
    }
}
