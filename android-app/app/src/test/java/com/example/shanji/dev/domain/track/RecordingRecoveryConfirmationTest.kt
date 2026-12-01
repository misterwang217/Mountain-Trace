package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class RecordingRecoveryConfirmationTest {
    private fun point(seq: Long, seconds: Long, lon: Double = 0.0, segment: Int = 0) = RecordedSample(
        "00000000-0000-4000-8000-000000000139", seq, segment, 0.0, lon,
        seconds * 1000, seconds * 1_000_000_000, "gps", 5.0, null, null, seconds * 1000)
    private fun RecordingRecoveryConfirmation.feed(p: RecordedSample) = observe(p, p.elapsedRealtimeNanos)

    @Test fun startupWindowIncludesCadenceJitterButDoesNotExtendRecoveryWindow() {
        val gate = RecordingRecoveryConfirmation(confirmSegmentStarts = true)
        val a = point(1, 0); val b = point(2, 15)
        gate.feed(a); assertEquals(listOf(a, b), gate.feed(b).confirmedSamples)
        val recovered = point(3, 60); gate.feed(recovered)
        val oldRecovery = gate.feed(point(4, 71))
        assertEquals(RecoveryConfirmationStatus.REPLACED, oldRecovery.status)
        assertSame(recovered, oldRecovery.unconfirmedSample)
        val outside = RecordingRecoveryConfirmation(confirmSegmentStarts = true)
        outside.feed(a)
        assertEquals(RecoveryConfirmationStatus.REPLACED,
            outside.feed(point(2, 15).copy(elapsedRealtimeNanos = 15_000_000_001L)).status)
    }

    @Test fun startupSpikeDoesNotAnchorReturnedPositionAndPendingTailNeverPromotes() {
        val gate = RecordingRecoveryConfirmation(confirmSegmentStarts = true)
        val spike = point(1, 0, 0.006)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(spike).status)
        val back = point(2, 5, 0.0001)
        assertSame(spike, gate.feed(back).unconfirmedSample)
        assertEquals(listOf(back, point(3, 10, 0.00012)), gate.feed(point(3, 10, 0.00012)).confirmedSamples)
        val newStart = point(4, 15, segment = 1)
        assertTrue(gate.feed(newStart).confirmedSamples.isEmpty())
        val expired = gate.expire(45_000_000_000)
        assertSame(newStart, expired.unconfirmedSample)
        assertTrue(expired.confirmedSamples.isEmpty())
    }

    @Test fun startupConfirmationStillCannotDetectConsistentBiasOrGuaranteeFastMotionDisplay() {
        val biased = RecordingRecoveryConfirmation(confirmSegmentStarts = true)
        val a = point(1, 0, 0.01); val b = point(2, 5, 0.01001)
        biased.feed(a); assertEquals(listOf(a, b), biased.feed(b).confirmedSamples)
        val fast = RecordingRecoveryConfirmation(confirmSegmentStarts = true)
        assertTrue(fast.feed(point(1, 0)).confirmedSamples.isEmpty())
        assertTrue(fast.feed(point(2, 1, 0.001)).confirmedSamples.isEmpty())
        assertTrue(fast.feed(point(3, 2, 0.002)).confirmedSamples.isEmpty())
    }

    @Test fun thirtySecondsIsContinuousAndLongerGapWaits() {
        val gate = RecordingRecoveryConfirmation()
        gate.feed(point(1, 0))
        assertEquals(RecoveryConfirmationStatus.CONTINUOUS, gate.feed(point(2, 30)).status)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(point(3, 61)).status)
    }

    @Test fun legitimateRelocationPreservesBothOriginalCandidatesAndTurn() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val a = point(2, 160, 0.006); val b = point(3, 165, 0.00602)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(a).status)
        val confirmed = gate.feed(b)
        assertEquals(RecoveryConfirmationStatus.CONFIRMED, confirmed.status)
        assertSame(a, confirmed.confirmedSamples[0]); assertSame(b, confirmed.confirmedSamples[1])
        val turn = point(4, 170, 0.00598).copy(latitudeDeg = 0.00002)
        assertEquals(listOf(turn), gate.feed(turn).confirmedSamples)
    }

    @Test fun isolatedGapOutlierExpiresAndCannotLockOutReturnedPoints() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val spike = point(2, 160, 0.006); gate.feed(spike)
        val back = point(3, 225, 0.0001)
        val expired = gate.feed(back)
        assertEquals(RecoveryConfirmationStatus.EXPIRED, expired.status)
        assertSame(spike, expired.unconfirmedSample)
        val next = point(4, 230, 0.00012)
        assertEquals(listOf(back, next), gate.feed(next).confirmedSamples)
    }

    @Test fun disagreementReanchorsWithinFreshWindow() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val spike = point(2, 40, 0.006); gate.feed(spike)
        val back = point(3, 45, 0.0001)
        assertSame(spike, gate.feed(back).unconfirmedSample)
        assertEquals(listOf(back, point(4, 50, 0.00012)), gate.feed(point(4, 50, 0.00012)).confirmedSamples)
    }

    @Test fun timeoutNeedsNoLaterCallbackAndNeverPublishesLonePoint() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val pending = point(2, 40); gate.feed(pending)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.expire(69_999_999_999).status)
        val expired = gate.expire(70_000_000_000)
        assertEquals(RecoveryConfirmationStatus.EXPIRED, expired.status)
        assertSame(pending, expired.unconfirmedSample); assertTrue(expired.confirmedSamples.isEmpty())
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(point(3, 71)).status)
    }

    @Test fun invalidDuplicateStaleAndPoorQualityDoNotDestroyCandidate() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val pending = point(2, 40); gate.feed(pending)
        assertEquals(RecoveryConfirmationStatus.IGNORED, gate.feed(pending).status)
        assertEquals(RecoveryConfirmationStatus.IGNORED, gate.feed(point(3, 41).copy(horizontalAccuracyM = 100.0)).status)
        assertEquals(RecoveryConfirmationStatus.IGNORED, gate.observe(point(3, 41), 52_000_000_000).status)
        assertEquals(RecoveryConfirmationStatus.IGNORED, gate.observe(point(3, 41), 40_000_000_000).status)
        assertEquals(RecoveryConfirmationStatus.IGNORED, gate.feed(point(3, 41).copy(latitudeDeg = Double.NaN)).status)
        val next = point(4, 45)
        assertEquals(listOf(pending, next), gate.feed(next).confirmedSamples)
    }

    @Test fun utcJumpDoesNotChangeRecoveryContinuity() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val next = point(2, 5).copy(capturedAtMsUtc = 900000)
        assertEquals(listOf(next), gate.feed(next).confirmedSamples)
    }

    @Test fun newSegmentReleasesOldCandidateWithoutJoiningOrChangingIt() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val pending = point(2, 40); gate.feed(pending)
        val next = point(3, 45, segment = 1)
        val result = gate.feed(next)
        assertSame(pending, result.unconfirmedSample)
        assertEquals(listOf(next), result.confirmedSamples)
    }

    @Test fun persistentBiasAndContinuousJumpAreExplicitLimitations() {
        val gate = RecordingRecoveryConfirmation(); gate.feed(point(1, 0))
        val jump = point(2, 5, 0.006)
        assertEquals(listOf(jump), gate.feed(jump).confirmedSamples)
        val a = point(3, 40, 0.012); val b = point(4, 45, 0.01201)
        gate.feed(a)
        assertEquals(listOf(a, b), gate.feed(b).confirmedSamples)
    }

    @Test fun continuousSpikeWaitsAndReturnedObservationsConfirmWithoutPublishingSpike() {
        val gate = RecordingRecoveryConfirmation(guardContinuousJumps = true)
        val start = point(1, 0); gate.feed(start)
        val spike = point(2, 5, 0.006)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(spike).status)
        val back = point(3, 10, 0.0001)
        val replaced = gate.feed(back)
        assertSame(spike, replaced.unconfirmedSample)
        assertTrue(replaced.confirmedSamples.isEmpty())
        val next = point(4, 15, 0.00012)
        assertEquals(listOf(back, next), gate.feed(next).confirmedSamples)
    }

    @Test fun continuousPendingTailExpiresWithoutPromotionAndConsistentRelocationCanPass() {
        val gate = RecordingRecoveryConfirmation(guardContinuousJumps = true)
        gate.feed(point(1, 0))
        val jump = point(2, 5, 0.006); gate.feed(jump)
        assertSame(jump, gate.expire(35_000_000_000).unconfirmedSample)
        val relocated = point(3, 40, 0.006); gate.feed(relocated)
        val nearby = point(4, 45, 0.00601)
        assertEquals(listOf(relocated, nearby), gate.feed(nearby).confirmedSamples)
    }

    @Test fun continuousTurnsAreKeptAndVeryFastMovementWaitsInsteadOfBeingDeleted() {
        val gate = RecordingRecoveryConfirmation(guardContinuousJumps = true)
        gate.feed(point(1, 0))
        val east = point(2, 5, 0.0001)
        val north = point(3, 10, 0.0001).copy(latitudeDeg = 0.0001)
        assertEquals(listOf(east), gate.feed(east).confirmedSamples)
        assertEquals(listOf(north), gate.feed(north).confirmedSamples)
        val fast = point(4, 11, 0.001)
        assertEquals(RecoveryConfirmationStatus.WAITING, gate.feed(fast).status)
        assertTrue(gate.expire(41_000_000_000).confirmedSamples.isEmpty())
    }
}
