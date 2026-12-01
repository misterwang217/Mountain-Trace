package com.example.shanji.dev.recording.startup

import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

/** Synthetic facts only. Consistency is deliberately not an accuracy assertion. */
class StartupObservationGateTest {
    private val second = 1_000_000_000L
    private val metersToDegrees = 180.0 / (PI * 6_371_008.8)
    private fun policy(cache: Int = 16, candidates: Int = 8) = ExperimentalStartupPolicy(5.0, 15 * second, 20 * second, candidates, cache)
    private fun token(epoch: Long = 1, segment: Int = 0, registered: Long = 0, duration: Long = 20 * second) =
        StartupWindowToken.withDuration("session", epoch, segment, registered, registered, registered, duration)
    private fun row(ordinal: Long, seconds: Long, x: Double = 0.0, y: Double = 0.0,
        window: StartupWindowToken = token()) = StartupObservation(
        StartupObservationIdentity(window.sessionId, window.registrationEpoch, ordinal), window.segmentIndex,
        seconds * second, seconds * second, y * metersToDegrees, x * metersToDegrees, "gps", 5.0, false)
    private fun feed(gate: StartupObservationGate, window: StartupWindowToken, row: StartupObservation) =
        gate.observe(window, row, row.receivedElapsedNanos)

    @Test fun stationaryAndImmediateLinearMotionAreLocallyConsistentWithoutClaimingAccuracy() {
        for (speed in listOf(0.0, 1.0, 3.0)) {
            val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
            for (i in 0L..2L) feed(gate, window, row(i, i * 5, i * 5 * speed))
            val result = gate.snapshot
            assertEquals(StartupObservationState.LOCALLY_CONSISTENT, result.observationState)
            assertEquals(3, result.cachedObservations.size)
            assertEquals(listOf(0L, 1L, 2L), result.confirmationIdentities.map { it.ordinal })
            assertEquals(StartupRetentionState.NOT_IMPLEMENTED, result.retentionState)
            assertTrue(result.reason.contains("NOT_ACCURACY"))
        }
    }

    @Test fun commonCoordinateOffsetCannotBeDetectedAsPhysicalError() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        for (i in 0L..2L) feed(gate, window, row(i, i * 5, 500.0 + 5 * i, 200.0))
        assertEquals(StartupObservationState.LOCALLY_CONSISTENT, gate.snapshot.observationState)
        assertEquals(500.0 * metersToDegrees, gate.snapshot.cachedObservations.first().longitudeDeg!!, 0.0)
    }

    @Test fun turningWindowRemainsUnconfirmedAndDeadlinePreservesItsPrefix() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        feed(gate, window, row(0, 0)); feed(gate, window, row(1, 5, 10.0)); feed(gate, window, row(2, 10, 10.0, 10.0))
        assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
        gate.tick(window, 20 * second)
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, gate.snapshot.observationState)
        assertEquals(3, gate.snapshot.cachedObservations.size)
    }

    @Test fun isolatedSpikeIsNotReplacedAndLaterOriginalTripleCanConfirm() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        val rows = listOf(row(0, 0), row(1, 2, 25.0), row(2, 4), row(3, 6), row(4, 8))
        for (r in rows.take(3)) feed(gate, window, r)
        assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
        for (r in rows.drop(3)) feed(gate, window, r)
        assertEquals(listOf(2L, 3L, 4L), gate.snapshot.confirmationIdentities.map { it.ordinal })
        assertEquals(rows, gate.snapshot.cachedObservations)
        assertEquals(25.0 * metersToDegrees, rows[1].longitudeDeg!!, 0.0)
    }

    @Test fun zeroCallbacksRequireExplicitTickAndNeverInventAnObservation() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        gate.tick(window, 19 * second)
        assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
        gate.tick(window, 20 * second)
        assertEquals("EXPLICIT_DEADLINE_UNCONFIRMED", gate.snapshot.reason)
        assertTrue(gate.snapshot.cachedObservations.isEmpty())
        assertEquals(StartupRetentionState.NOT_IMPLEMENTED, gate.snapshot.retentionState)
    }

    @Test fun deadlineEqualityFallbackWinsInBothCallbackTickOrders() {
        for (tickFirst in listOf(false, true)) {
            val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
            feed(gate, window, row(0, 0)); feed(gate, window, row(1, 5))
            if (tickFirst) gate.tick(window, 20 * second)
            feed(gate, window, row(2, 20))
            if (!tickFirst) gate.tick(window, 20 * second)
            assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, gate.snapshot.observationState)
            assertTrue(gate.snapshot.confirmationIdentities.isEmpty())
            assertEquals(3, gate.snapshot.cachedObservations.size)
        }
    }

    @Test fun duplicateStartCannotExtendDeadlineOrReviveEndedIdentity() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        feed(gate, window, row(0, 1))
        val altered = window.copy(buttonElapsedNanos = second, serviceElapsedNanos = second,
            registeredElapsedNanos = second, deadlineElapsedNanos = 40 * second, segmentIndex = 1)
        gate.start(altered)
        assertEquals(window, gate.snapshot.token)
        assertEquals(1, gate.snapshot.cachedObservations.size)
        gate.end(window, 2 * second)
        val ended = gate.snapshot
        gate.start(altered, 3 * second)
        assertEquals(ended, gate.snapshot)
    }

    @Test fun explicitNewRegistrationRebuildsAndOldTokenOperationsDoNothing() {
        val gate = StartupObservationGate(policy()); val first = token(); gate.start(first)
        feed(gate, first, row(0, 1)); gate.end(first, 2 * second)
        val next = token(2, 1, 3 * second); gate.start(next)
        val before = gate.snapshot
        gate.observe(first, row(1, 4), 4 * second); gate.tick(first, 50 * second); gate.end(first, 50 * second); gate.start(first)
        assertEquals(before, gate.snapshot)
        feed(gate, next, row(0, 4, window = next))
        assertEquals(1, gate.snapshot.cachedObservations.size)
        assertEquals(2L, gate.snapshot.cachedObservations[0].identity.registrationEpoch)
    }

    @Test fun otherSessionRequiresNewGateAndMismatchedEnvelopeIsIgnored() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        val before = gate.snapshot
        gate.start(window.copy(sessionId = "other", registrationEpoch = 2), second)
        gate.observe(window, row(0, 1).copy(identity = StartupObservationIdentity("other", 1, 0)), second)
        assertEquals(before, gate.snapshot)
    }

    @Test fun invalidFactsAreCachedButCannotSupplyCandidateTriple() {
        val bad = listOf<(StartupObservation) -> StartupObservation>(
            { it.copy(provider = "") }, { it.copy(provider = "network") }, { it.copy(isMock = true) },
            { it.copy(reportedAccuracyMeters = null) }, { it.copy(reportedAccuracyMeters = Double.NaN) },
            { it.copy(reportedAccuracyMeters = -1.0) }, { it.copy(latitudeDeg = Double.POSITIVE_INFINITY) },
            { it.copy(disposition = StartupInputDisposition.REJECTED) }, { it.copy(observedElapsedNanos = null) })
        for (mutate in bad) {
            val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
            feed(gate, window, row(0, 0)); val invalid = mutate(row(1, 5)); feed(gate, window, invalid)
            feed(gate, window, row(2, 10)); feed(gate, window, row(3, 15))
            assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
            assertEquals(invalid, gate.snapshot.cachedObservations[1])
            assertTrue(gate.snapshot.confirmationIdentities.isEmpty())
        }
    }

    @Test fun preRegistrationAndFutureMeasurementTimesAreNotCandidates() {
        for (observed in listOf(4 * second, 7 * second)) {
            val gate = StartupObservationGate(policy()); val window = token(registered = 5 * second); gate.start(window)
            val input = row(0, 6, window = window).copy(observedElapsedNanos = observed)
            feed(gate, window, input)
            assertEquals(input, gate.snapshot.cachedObservations.single())
            assertTrue(gate.snapshot.lastInputReason!!.contains(if (observed < 5 * second) "PRE_REGISTRATION" else "FUTURE"))
        }
    }

    @Test fun processingTimeCannotPrecedeReceiptOrMoveBackward() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        gate.observe(window, row(0, 5), 4 * second)
        assertEquals("INVALID_EVENT_OR_RECEIPT_TIME", gate.snapshot.lastInputReason)
        gate.tick(window, 10 * second)
        val before = gate.snapshot
        gate.tick(window, -1); gate.tick(window, 9 * second)
        assertEquals(before, gate.snapshot)
        gate.observe(window, row(1, 6), 6 * second)
        assertEquals(2, gate.snapshot.cachedObservations.size)
        assertTrue(gate.snapshot.confirmationIdentities.isEmpty())
    }

    @Test fun duplicateAndOutOfOrderOrdinalsDoNotBecomeConfirmationEvidence() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        feed(gate, window, row(1, 0)); feed(gate, window, row(1, 2)); feed(gate, window, row(0, 4))
        assertEquals("DUPLICATE_OR_OUT_OF_ORDER_ORDINAL", gate.snapshot.lastInputReason)
        feed(gate, window, row(2, 6)); feed(gate, window, row(3, 8))
        assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
        assertEquals(5, gate.snapshot.cachedObservations.size)
    }

    @Test fun ordinalAndTimeGapsFailWithoutCompressingOriginalNeighbors() {
        for (indexGap in listOf(true, false)) {
            val gate = StartupObservationGate(policy()); val window = token(duration = 50 * second); gate.start(window)
            feed(gate, window, row(0, 0))
            feed(gate, window, row(if (indexGap) 2 else 1, if (indexGap) 5 else 16))
            assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, gate.snapshot.observationState)
            assertEquals(if (indexGap) "ORIGINAL_ORDINAL_GAP" else "OBSERVATION_TIME_GAP", gate.snapshot.reason)
            assertEquals(indexGap, gate.snapshot.ordinalGapDetected)
            assertTrue(gate.snapshot.cachedReceivedEnvelopesComplete)
        }
    }

    @Test fun equalOrDecreasingObservedTimeIsNotAnIndependentObservation() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        feed(gate, window, row(0, 5))
        gate.observe(window, row(1, 6).copy(observedElapsedNanos = 5 * second), 6 * second)
        assertEquals("NON_INCREASING_OBSERVATION_TIME", gate.snapshot.lastInputReason)
        feed(gate, window, row(2, 7)); feed(gate, window, row(3, 8))
        assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
    }

    @Test fun segmentChangeNeverConfirmsAcrossPauseBoundary() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        feed(gate, window, row(0, 0)); feed(gate, window, row(1, 5))
        feed(gate, window, row(2, 10).copy(segmentIndex = 1))
        assertEquals("SEGMENT_CHANGED", gate.snapshot.reason)
        assertEquals(3, gate.snapshot.cachedObservations.size)
    }

    @Test fun pointAndObservationSpanLimitsWinBeforeConsistency() {
        val gate = StartupObservationGate(policy(candidates = 3)); val window = token(); gate.start(window)
        for (i in 0L..2L) feed(gate, window, row(i, i * 5))
        assertEquals("OBSERVATION_BUDGET_REACHED", gate.snapshot.reason)
        val spanGate = StartupObservationGate(policy().copy(observationWindowNanos = 10 * second))
        spanGate.start(window)
        for (i in 0L..2L) feed(spanGate, window, row(i, i * 5))
        assertEquals("OBSERVATION_BUDGET_REACHED", spanGate.snapshot.reason)
    }

    @Test fun memoryOverflowIsExplicitAndDoesNotClaimDurableOrCompletePreservation() {
        val gate = StartupObservationGate(policy(cache = 3, candidates = 3)); val window = token(); gate.start(window)
        for (i in 0L..3L) feed(gate, window, row(i, i * 2))
        assertEquals(3, gate.snapshot.cachedObservations.size)
        assertEquals(1L, gate.snapshot.overflowEnvelopeCount)
        assertFalse(gate.snapshot.cachedReceivedEnvelopesComplete)
        assertEquals(StartupRetentionState.UNAVAILABLE, gate.snapshot.retentionState)
    }

    @Test fun snapshotsHaveNoMutableListAliasAndInputsRemainUnchanged() {
        val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
        val input = row(0, 0); feed(gate, window, input); val first = gate.snapshot
        feed(gate, window, row(1, 5))
        assertEquals(listOf(input), first.cachedObservations)
        assertEquals(input, gate.snapshot.cachedObservations.first())
        try { (first.cachedObservations as MutableList<StartupObservation>).clear(); fail("must be unmodifiable") }
        catch (_: UnsupportedOperationException) { }
        assertEquals(2, gate.snapshot.cachedObservations.size)
    }

    @Test fun longOverflowAndInvalidPolicyAreRejectedWhileLargeAbsoluteTimesKeepPrecision() {
        try { token(registered = Long.MAX_VALUE - 1, duration = 2); fail("overflow") }
        catch (_: ArithmeticException) { }
        try { policy().copy(residualMeters = Double.NaN); fail("invalid policy") }
        catch (_: IllegalArgumentException) { }
        val start = Long.MAX_VALUE - 30 * second
        val window = token(registered = start)
        val gate = StartupObservationGate(policy()); gate.start(window)
        for (i in 0L..2L) {
            val time = start + i * second
            gate.observe(window, row(i, 0, window = window).copy(observedElapsedNanos = time, receivedElapsedNanos = time), time)
        }
        assertEquals(StartupObservationState.LOCALLY_CONSISTENT, gate.snapshot.observationState)
        assertEquals(start + 2 * second, gate.snapshot.decisionElapsedNanos)
    }

    @Test fun invalidReceiptCannotPreventLegalDeadlineAndUtcFactsAreNotTimerInputs() {
        for (receipt in listOf(-1L, 21 * second)) {
            val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
            val input = row(100, 0).copy(receivedElapsedNanos = receipt,
                observedAtUtcMillis = Long.MAX_VALUE, receivedAtUtcMillis = -1)
            gate.observe(window, input, 20 * second)
            assertEquals("EXPLICIT_DEADLINE_UNCONFIRMED", gate.snapshot.reason)
            assertEquals(20 * second, gate.snapshot.decisionElapsedNanos)
            assertEquals(input, gate.snapshot.cachedObservations.single())
            assertTrue(gate.snapshot.cachedReceivedEnvelopesComplete)
            assertFalse(gate.snapshot.ordinalGapDetected)
        }
    }

    @Test fun unsupportedPolarOrDatelineGeometryCannotCertifyLocalConsistency() {
        for (polar in listOf(true, false)) {
            val gate = StartupObservationGate(policy()); val window = token(); gate.start(window)
            for (i in 0L..2L) feed(gate, window, row(i, i * 5).copy(latitudeDeg = if (polar) 89.0 else 0.0,
                longitudeDeg = if (polar) 0.0 else if (i == 0L) 179.9 else -179.9))
            assertEquals(StartupObservationState.OBSERVING, gate.snapshot.observationState)
            assertEquals("LOCAL_MODEL_UNSUPPORTED", gate.snapshot.lastInputReason)
        }
    }
}
