package com.example.shanji.dev.ui

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ImportGateTest {
    @Test fun historyRefreshGateCoalescesRequestsAndPreservesBusyGuard() {
        val gate = ImportRefreshGate()

        // Initial ImportScreenState.loading is true, but a new gate still allows init's first refresh.
        assertTrue(gate.begin(busy = false))
        assertFalse(gate.begin(busy = false))
        gate.finish()
        assertFalse(gate.begin(busy = true))
        assertTrue(gate.begin(busy = false))
        gate.finish()
    }

    @Test fun cancellationBeforeCommitPreventsSaving() {
        val gate = ImportGate()
        gate.begin()
        assertTrue(gate.cancel())
        assertThrows(CancellationException::class.java) { gate.checkCancelled() }
        assertThrows(CancellationException::class.java) { gate.beginCommit() }
    }

    @Test fun commitBeforeCancellationCannotReportCancelled() {
        val gate = ImportGate()
        gate.begin()
        gate.beginCommit()
        assertFalse(gate.cancel())
        gate.finish()
    }

    @Test fun simultaneousCancelAndCommitHaveExactlyOneWinner() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val gate = ImportGate()
                gate.begin()
                val start = CountDownLatch(1)
                val cancelled = pool.submit<Boolean> { start.await(); gate.cancel() }
                val committed = pool.submit<Boolean> {
                    start.await()
                    try { gate.beginCommit(); true } catch (_: CancellationException) { false }
                }
                start.countDown()
                assertNotEquals(cancelled.get(5, TimeUnit.SECONDS), committed.get(5, TimeUnit.SECONDS))
            }
        } finally { pool.shutdownNow() }
    }
}
