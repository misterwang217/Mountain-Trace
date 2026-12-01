package com.example.shanji.dev.recording.startup

import com.example.shanji.dev.recording.*
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/** Pure scheduling/ACK seams, never physical accuracy or real filesystem durability. */
class StartupObservationRuntimeTest {
    private val second = 1_000_000_000L
    private class Harness(val pendingLimit: Int = 16, val failFactory: Boolean = false, var failSchedule: Boolean = false, val failPublication: Boolean = false) {
        var time = 0L
        var authorized = true
        var failStore = false
        var ackTime: Long? = null
        var wrongAckIdentity = false
        var rejectExecution = false
        var failDispatch = false
        var publicationCalls = 0
        val tasks = ArrayList<Runnable>()
        val timers = ArrayList<Pair<Long, () -> Unit>>()
        val rows = ArrayList<StartupObservation>()
        val token = StartupWindowToken("session", 1, 0, 0, 0, 0, 20_000_000_000L)
        val runtime = StartupObservationRuntime(ExperimentalStartupPolicy(5.0, 15_000_000_000L, 20_000_000_000L, 8, 64), pendingLimit,
            { time }, { delay, task ->
                if (failSchedule) throw IllegalStateException("timer")
                timers.add(delay to task); val cancel: () -> Unit = {}; cancel
            }, { if (failDispatch) throw IllegalStateException("dispatcher"); it() },
            Executor { if (rejectExecution) throw IllegalStateException("queue"); tasks.add(it) },
            { window, guard ->
                if (failFactory) throw IllegalStateException("factory")
                val append: (StartupObservation) -> StartupStoreAppendResult = { row ->
                    if (failStore || !guard(window)) StartupStoreAppendResult(StartupStoreStatus.UNAVAILABLE, "WRITE_FAILED")
                    else { rows.add(row); StartupStoreAppendResult(StartupStoreStatus.ACKNOWLEDGED, "SYNTHETIC_SYNC",
                        StartupObservationWriteAck(window,
                            if (wrongAckIdentity) row.identity.copy(registrationEpoch = window.registrationEpoch + 1) else row.identity,
                            rows.size.toLong(), rows.size.toLong(), ackTime)) }
                }; append
            }, { authorized }, {
                publicationCalls++
                if (failPublication) throw IllegalStateException("publication")
            })
        init { runtime.start(token) }
        fun capture(at: Long = time, x: Double = 30.0) = runtime.capture { identity ->
            StartupObservation(identity, 0, at, at, x, 120.0, "gps", 5.0, false)
        }
        fun settle(packet: StartupCapturedObservation?, status: StartupInputDisposition = StartupInputDisposition.OBSERVED) =
            runtime.submitDecision(packet, status, status.name)
        fun drain() { while (tasks.isNotEmpty()) tasks.removeAt(0).run() }
    }

    @Test fun firstTimingUsesOriginalReceiptAndOnlyItsDeliveredAck() {
        val h = Harness(); h.time = 100
        val first = h.capture(at = 7); val second = h.capture(at = 8)
        assertEquals(0L, h.runtime.snapshot.firstObservationOrdinal)
        assertEquals(7L, h.runtime.snapshot.firstObservationReceivedElapsedNanos)
        assertNull(h.runtime.snapshot.firstObservationAckElapsedNanos)
        h.ackTime = 90; h.settle(second); h.drain()
        assertEquals(1, h.runtime.snapshot.ackCount)
        assertNull(h.runtime.snapshot.firstObservationAckElapsedNanos)
        h.ackTime = 120; h.settle(first); h.drain()
        assertEquals(120L, h.runtime.snapshot.firstObservationAckElapsedNanos)
    }

    @Test fun wrongIdentityMissingAckAndBackwardsAckKeepFirstTimingUnknown() {
        val wrong = Harness(); wrong.wrongAckIdentity = true; wrong.ackTime = 9
        wrong.settle(wrong.capture(at = 7)); wrong.drain()
        assertEquals(0, wrong.runtime.snapshot.ackCount)
        assertNull(wrong.runtime.snapshot.firstObservationAckElapsedNanos)
        for (time in listOf(null, 6L)) {
            val h = Harness(); h.ackTime = time; h.settle(h.capture(at = 7)); h.drain()
            assertEquals(1, h.runtime.snapshot.ackCount)
            assertNull(h.runtime.snapshot.firstObservationAckElapsedNanos)
        }
        val failed = Harness(); failed.failStore = true; failed.ackTime = 9
        failed.settle(failed.capture(at = 7)); failed.drain()
        assertNull(failed.runtime.snapshot.firstObservationAckElapsedNanos)
    }

    @Test fun replacementClearsTimingAndOldAckCannotFillNewWindow() {
        val h = Harness(); h.ackTime = 9; h.settle(h.capture(at = 7))
        h.runtime.start(h.token.copy(registrationEpoch = 2))
        h.drain()
        assertNull(h.runtime.snapshot.firstObservationOrdinal)
        assertNull(h.runtime.snapshot.firstObservationReceivedElapsedNanos)
        assertNull(h.runtime.snapshot.firstObservationAckElapsedNanos)
        val captured = h.runtime.capture { id -> StartupObservation(id, 0, 10, 10, 30.0, 120.0, "gps", 5.0, false) }
        assertEquals(0L, h.runtime.snapshot.firstObservationOrdinal)
        assertEquals(10L, h.runtime.snapshot.firstObservationReceivedElapsedNanos)
        h.ackTime = 11; h.settle(captured); h.drain()
        assertEquals(11L, h.runtime.snapshot.firstObservationAckElapsedNanos)
    }

    @Test fun noCallbacksExpireOnExplicitTimerWithoutWriterWork() {
        val h = Harness(); h.time = 20 * second; h.timers[0].second()
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, h.runtime.snapshot.observation.observationState)
        assertEquals("NO_GPS_CALLBACK_EXPLICIT_TIMEOUT", h.runtime.snapshot.reason)
        assertEquals(0, h.runtime.snapshot.receivedCount); assertEquals(0, h.runtime.snapshot.ackCount)
        assertTrue(h.tasks.isEmpty()); assertNull(h.capture())
    }
    @Test fun timerDoesNotWaitForBlockedStoreAndEnqueueIsNotAck() {
        val h = Harness(); h.settle(h.capture())
        assertEquals(0, h.runtime.snapshot.ackCount); assertEquals(1, h.runtime.snapshot.pendingCount)
        h.time = 20 * second; h.timers[0].second()
        assertTrue(h.runtime.snapshot.closed)
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, h.runtime.snapshot.observation.observationState)
        h.drain(); assertEquals(1, h.runtime.snapshot.ackCount)
    }
    @Test fun lateRecorderDecisionsAreSavedWithoutRetrospectiveConfirmation() {
        val h = Harness(); val packets = (0..2).map { h.time = it * 5 * second; h.capture() }
        h.time = 20 * second; h.timers[0].second()
        packets.forEach { h.settle(it) }; h.drain()
        assertEquals(3, h.rows.size); assertEquals(3, h.runtime.snapshot.ackCount)
        assertTrue(h.runtime.snapshot.observation.confirmationIdentities.isEmpty())
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, h.runtime.snapshot.observation.observationState)
    }
    @Test fun finalRejectedOriginalFactsAreStoredButNeverCandidates() {
        val h = Harness()
        val packet = h.capture(x = Double.NaN); h.settle(packet, StartupInputDisposition.REJECTED); h.drain()
        assertTrue(h.rows.single().latitudeDeg!!.isNaN())
        assertEquals(StartupInputDisposition.REJECTED, h.rows.single().disposition)
        assertTrue(h.runtime.snapshot.observation.confirmationIdentities.isEmpty())
    }
    @Test fun threeTimelyDecisionsCanShowOnlyUncalibratedLocalConsistency() {
        val h = Harness()
        repeat(3) { h.time = it * 5 * second; h.settle(h.capture()); h.drain() }
        assertEquals(StartupObservationState.LOCALLY_CONSISTENT, h.runtime.snapshot.observation.observationState)
        assertEquals(3, h.runtime.snapshot.ackCount)
        assertTrue(h.runtime.snapshot.observation.reason.contains("NOT_ACCURACY"))
    }
    @Test fun outcomeQueueOverflowIsExplicitAndDoesNotRenumberCallbacks() {
        val h = Harness(1); val first = h.capture(); h.time = second; assertNull(h.capture())
        h.settle(first); h.drain(); h.time = 2 * second; val third = h.capture(); h.settle(third); h.drain()
        assertEquals(listOf(0L, 2L), h.rows.map { it.identity.ordinal })
        assertEquals(3, h.runtime.snapshot.receivedCount)
        assertTrue(h.runtime.snapshot.gapDetected)
        assertEquals(StartupRuntimeRetention.UNAVAILABLE, h.runtime.snapshot.retentionStatus)
    }
    @Test fun storeQueueOverflowAndWriteFailureCannotPretendCompleteRetention() {
        val h = Harness(1); h.settle(h.capture()); h.time = second; h.settle(h.capture())
        assertTrue(h.runtime.snapshot.gapDetected); assertEquals(0, h.runtime.snapshot.ackCount)
        h.drain(); assertEquals(1, h.runtime.snapshot.ackCount)
        val failure = Harness(); failure.failStore = true; failure.settle(failure.capture()); failure.drain()
        assertEquals(StartupRuntimeRetention.UNAVAILABLE, failure.runtime.snapshot.retentionStatus)
        assertEquals(0, failure.runtime.snapshot.ackCount)
        val execution = Harness(); execution.rejectExecution = true; execution.settle(execution.capture())
        assertTrue(execution.runtime.snapshot.gapDetected)
    }
    @Test fun closeRevokesQueuedWritesAndOldTimerAckAndDecisionCannotPolluteResume() {
        val h = Harness(); val old = h.capture(); h.settle(old); val oldTimer = h.timers[0].second
        h.runtime.close("PAUSED"); h.time = second
        val next = h.token.copy(registrationEpoch = 2, segmentIndex = 1, registeredElapsedNanos = second, deadlineElapsedNanos = 21 * second)
        h.runtime.start(next); val snapshot = h.runtime.snapshot
        oldTimer(); h.settle(old); h.drain()
        assertEquals(snapshot, h.runtime.snapshot); assertTrue(h.rows.isEmpty())
    }
    @Test fun permissionLossRecheckedAtWriterAndPendingCloseDeclaresGap() {
        val h = Harness(); h.settle(h.capture()); h.authorized = false; h.drain()
        assertEquals(0, h.runtime.snapshot.ackCount); assertTrue(h.runtime.snapshot.gapDetected)
        val pending = Harness(); pending.capture(); pending.runtime.close("DESTROYED")
        assertTrue(pending.runtime.snapshot.closed); assertTrue(pending.runtime.snapshot.gapDetected)
    }
    @Test fun earlyTimerReschedulesAndRepeatedRegistrationCannotExtendDeadline() {
        val h = Harness(); h.time = 19 * second; h.timers[0].second()
        assertEquals(second, h.timers.last().first); assertFalse(h.runtime.snapshot.closed)
        h.runtime.start(h.token.copy(deadlineElapsedNanos = 40 * second))
        assertEquals(h.token, h.runtime.snapshot.window)
        h.time = 20 * second; h.timers.last().second(); assertTrue(h.runtime.snapshot.closed)
    }

    private fun assertUnavailableAndEnded(h: Harness, reason: String) {
        val value = h.runtime.snapshot
        assertEquals(StartupRuntimeRetention.UNAVAILABLE, value.retentionStatus)
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, value.observation.observationState)
        assertTrue(value.closed); assertTrue(value.observation.closed); assertTrue(value.gapDetected)
        assertEquals(0, value.pendingCount); assertEquals(reason, value.reason)
    }

    @Test fun failedDecisionDispatchIsImmediatelyVisibleAndConsumedOnlyOnMainEntry() {
        val h = Harness(); val packet = h.capture(); h.failDispatch = true
        val publications = h.publicationCalls
        val worker = Thread { h.settle(packet) }; worker.start(); worker.join()
        // Read-only projection is immediate. The worker never publishes or mutates the serial gate.
        assertUnavailableAndEnded(h, "RECORDER_DECISION_DISPATCH_FAILED")
        assertEquals(publications, h.publicationCalls)
        assertNull(h.capture())
        assertTrue(h.publicationCalls > publications)
        assertTrue(h.tasks.isEmpty()); assertEquals(0, h.runtime.snapshot.ackCount)
    }

    @Test fun failedStorageResultDispatchCannotLeaveQueuedAckOrObservingState() {
        val h = Harness(); h.settle(h.capture()); h.failDispatch = true
        val publications = h.publicationCalls
        val worker = Thread { h.drain() }; worker.start(); worker.join()
        assertUnavailableAndEnded(h, "STORAGE_RESULT_DISPATCH_FAILED")
        assertEquals(publications, h.publicationCalls)
        assertEquals(0, h.runtime.snapshot.ackCount)
        assertEquals(1, h.rows.size) // A write without delivered ACK never claims retention.
        h.failDispatch = false; h.timers[0].second()
        assertUnavailableAndEnded(h, "STORAGE_RESULT_DISPATCH_FAILED")
    }

    @Test fun initializationAndEarlyRearmFailuresEndTheGate() {
        assertUnavailableAndEnded(Harness(failFactory = true), "STARTUP_RUNTIME_UNAVAILABLE")
        assertUnavailableAndEnded(Harness(failSchedule = true), "STARTUP_RUNTIME_UNAVAILABLE")
        val h = Harness(); h.time = second; h.failSchedule = true; h.timers[0].second()
        assertUnavailableAndEnded(h, "DEADLINE_REARM_FAILED")
        assertNull(h.capture())
    }

    @Test fun failedOldStorageDispatchAndDecisionCannotPoisonReplacementWindow() {
        val h = Harness(); val old = h.capture(); h.settle(old)
        h.time = second
        val next = h.token.copy(registrationEpoch = 2, segmentIndex = 1,
            registeredElapsedNanos = second, deadlineElapsedNanos = 21 * second)
        h.runtime.start(next); val clean = h.runtime.snapshot
        h.failDispatch = true; h.drain(); h.settle(old)
        assertEquals(clean, h.runtime.snapshot)
        h.failDispatch = false; h.time = 21 * second; h.timers.last().second()
        assertFalse(h.runtime.snapshot.gapDetected)
        assertEquals(StartupRuntimeRetention.PENDING_ACK, h.runtime.snapshot.retentionStatus)
    }

    @Test fun failedCurrentDispatchDoesNotCarryIntoNextScopeAndPublicationFailureIsIsolated() {
        val h = Harness(failPublication = true); h.failDispatch = true; h.settle(h.capture())
        assertUnavailableAndEnded(h, "RECORDER_DECISION_DISPATCH_FAILED")
        h.failDispatch = false; h.time = second
        val next = h.token.copy(registrationEpoch = 2, registeredElapsedNanos = second, deadlineElapsedNanos = 21 * second)
        h.runtime.start(next)
        assertFalse(h.runtime.snapshot.gapDetected); assertFalse(h.runtime.snapshot.closed)
        h.settle(h.capture()); h.drain()
        assertEquals(1, h.runtime.snapshot.ackCount)
        assertEquals(StartupRuntimeRetention.ACKNOWLEDGED_PREFIX, h.runtime.snapshot.retentionStatus)
    }
}
