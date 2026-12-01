package com.example.shanji.dev.recording

import com.example.shanji.dev.recording.startup.*
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

internal enum class StartupRuntimeRetention { PENDING_ACK, ACKNOWLEDGED_PREFIX, UNAVAILABLE }
internal data class StartupCapturedObservation(val window: StartupWindowToken, val original: StartupObservation)
internal data class StartupObservationRuntimeSnapshot(
    val window: StartupWindowToken? = null,
    val observation: StartupObservationSnapshot = StartupObservationSnapshot(),
    val retentionStatus: StartupRuntimeRetention = StartupRuntimeRetention.PENDING_ACK,
    val receivedCount: Int = 0,
    val ackCount: Int = 0,
    val pendingCount: Int = 0,
    val gapDetected: Boolean = false,
    val closed: Boolean = false,
    val reason: String = "NOT_STARTED",
    val firstObservationOrdinal: Long? = null,
    val firstObservationReceivedElapsedNanos: Long? = null,
    val firstObservationAckElapsedNanos: Long? = null
)

/**
 * Debug experiment only. Main-thread serial gate/timer, separate bounded diagnostic writer.
 * No physical accuracy claims, coordinate edits or influence on recorder acceptance.
 * Enqueue/capture is not ACK. Completed storage frames cover supplied facts, not all GPS.
 */
internal class StartupObservationRuntime(
    private val policy: ExperimentalStartupPolicy,
    private val maxPending: Int,
    private val now: () -> Long,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val postMain: (() -> Unit) -> Unit,
    private val writer: Executor,
    private val appendFactory: (StartupWindowToken, (StartupWindowToken) -> Boolean) -> ((StartupObservation) -> StartupStoreAppendResult),
    private val authorized: (StartupWindowToken) -> Boolean,
    private val onSnapshot: (StartupObservationRuntimeSnapshot) -> Unit = {}
) {
    init { require(maxPending in 1..64) }
    @Volatile private var window: StartupWindowToken? = null
    @Volatile private var writeAllowed = false
    // Workers can only flag their own immutable scope; gate and queue mutations stay on main.
    private class DispatchScope(val token: StartupWindowToken) {
        val failure = AtomicReference<String?>(null)
    }
    @Volatile private var dispatchScope: DispatchScope? = null
    @Volatile private var publishedSnapshot = StartupObservationRuntimeSnapshot()
    val snapshot: StartupObservationRuntimeSnapshot
        get() {
            val value = publishedSnapshot
            val scope = dispatchScope ?: return value
            val failure = scope.failure.get()?.takeIf { scope.token == value.window } ?: return value
            val observation = value.observation
            return value.copy(observation = observation.copy(
                observationState = if (observation.observationState == StartupObservationState.OBSERVING)
                    StartupObservationState.UNCONFIRMED_FALLBACK else observation.observationState,
                closed = true, reason = failure), retentionStatus = StartupRuntimeRetention.UNAVAILABLE,
                pendingCount = 0, gapDetected = true, closed = true, reason = failure)
        }
    private var gate = StartupObservationGate(policy)
    private var captureOpen = false
    private var ordinal = 0L
    private var ordinalExhausted = false
    private var received = 0
    private var acked = 0
    private var queued = 0
    private var gap = false
    private var unavailable = false
    private var firstObservationOrdinal: Long? = null
    private var firstObservationReceivedElapsedNanos: Long? = null
    private var firstObservationAckElapsedNanos: Long? = null
    private var reason = "NOT_STARTED"
    private var cancelTimer: (() -> Unit)? = null
    private var append: ((StartupObservation) -> StartupStoreAppendResult)? = null
    private val waiting = LinkedHashMap<Long, StartupObservation>()

    fun start(token: StartupWindowToken) {
        consumeDispatchFailure()
        if (window?.let { it.sessionId == token.sessionId && token.registrationEpoch <= it.registrationEpoch } == true) return
        close("WINDOW_REPLACED")
        window = token; dispatchScope = DispatchScope(token); gate = StartupObservationGate(policy)
        ordinal = 0; ordinalExhausted = false; received = 0; acked = 0; queued = 0
        gap = false; unavailable = false; waiting.clear()
        firstObservationOrdinal = null; firstObservationReceivedElapsedNanos = null; firstObservationAckElapsedNanos = null
        captureOpen = true; writeAllowed = true; reason = "EXPERIMENT_UNCALIBRATED"
        try {
            gate.start(token, now())
            append = appendFactory(token) { candidate -> candidate == window && dispatchScope?.failure?.get() == null && writeAllowed && runCatching { authorized(candidate) }.getOrDefault(false) }
            arm(token)
        } catch (_: Exception) { failRuntime("STARTUP_RUNTIME_UNAVAILABLE") }
        publish()
    }

    /** Called at receipt on main. All facts copied before recorder writer scheduling. */
    fun capture(factory: (StartupObservationIdentity) -> StartupObservation): StartupCapturedObservation? {
        consumeDispatchFailure()
        val token = window ?: return null
        if (!captureOpen) return null
        if (now() >= token.deadlineElapsedNanos) { deadline(token); return null }
        if (!runCatching { authorized(token) }.getOrDefault(false)) { close("ACCESS_OR_IDENTITY_REVOKED"); return null }
        if (received < Int.MAX_VALUE) received++ else markUnavailable("RECEIPT_COUNT_EXHAUSTED")
        if (ordinalExhausted) { markUnavailable("ORDINAL_EXHAUSTED"); publish(); return null }
        val id = StartupObservationIdentity(token.sessionId, token.registrationEpoch, ordinal)
        if (ordinal == Long.MAX_VALUE) ordinalExhausted = true else ordinal++
        if (waiting.size >= maxPending) { markUnavailable("RECORDER_DECISION_QUEUE_OVERFLOW"); publish(); return null }
        val raw = try { factory(id).copy() } catch (_: Exception) { markUnavailable("RAW_FACT_CAPTURE_FAILED"); publish(); return null }
        if (raw.identity != id || raw.segmentIndex != token.segmentIndex) { markUnavailable("RAW_FACT_IDENTITY_MISMATCH"); publish(); return null }
        if (firstObservationOrdinal == null) {
            firstObservationOrdinal = id.ordinal
            firstObservationReceivedElapsedNanos = raw.receivedElapsedNanos
        }
        waiting[id.ordinal] = raw
        publish()
        return StartupCapturedObservation(token, raw)
    }

    /** Recorder writer calls this in finally. Exceptions never escape to recording. */
    fun submitDecision(captured: StartupCapturedObservation?, disposition: StartupInputDisposition, recorderReason: String?) {
        if (captured == null) return
        val scope = dispatchScope?.takeIf { it.token == captured.window } ?: return
        dispatch(scope, "RECORDER_DECISION_DISPATCH_FAILED") { settle(captured, disposition, recorderReason) }
    }

    private fun settle(captured: StartupCapturedObservation, disposition: StartupInputDisposition, recorderReason: String?) {
        consumeDispatchFailure()
        val token = window ?: return
        if (captured.window != token || !writeAllowed || waiting[captured.original.identity.ordinal] != captured.original) return
        waiting.remove(captured.original.identity.ordinal)
        val original = captured.original.copy(disposition = disposition, sourceReason = recorderReason)
        val at = now()
        if (captureOpen && at >= token.deadlineElapsedNanos) deadline(token)
        if (captureOpen) runCatching { gate.observe(token, original, at) }.onFailure { markUnavailable("GATE_FAILURE") }
        // A late recorder decision is retained, but the ended gate never confirms it retrospectively.
        if (queued >= maxPending) { markUnavailable("STORAGE_QUEUE_OVERFLOW"); publish(); return }
        val target = append
        if (target == null) { markUnavailable("STORE_UNAVAILABLE"); publish(); return }
        val scope = dispatchScope ?: return
        queued++
        try {
            writer.execute {
                val result = runCatching {
                    if (scope.failure.get() != null || !writeAllowed || window != token || !authorized(token))
                        StartupStoreAppendResult(StartupStoreStatus.UNAVAILABLE, "ACCESS_OR_IDENTITY_REVOKED")
                    else target(original)
                }.getOrElse { StartupStoreAppendResult(StartupStoreStatus.UNAVAILABLE, "STORE_EXCEPTION") }
                dispatch(scope, "STORAGE_RESULT_DISPATCH_FAILED") {
                    if (window != token || !writeAllowed) return@dispatch
                    if (queued > 0) queued--
                    if (result.status == StartupStoreStatus.ACKNOWLEDGED && result.ack?.window == token && result.ack?.identity == original.identity) {
                        if (acked < Int.MAX_VALUE) acked++ else markUnavailable("ACK_COUNT_EXHAUSTED")
                        if (original.identity.ordinal == firstObservationOrdinal) {
                            val receipt = firstObservationReceivedElapsedNanos
                            firstObservationAckElapsedNanos = result.ack?.syncedElapsedNanos
                                ?.takeIf { receipt != null && it >= receipt }
                        }
                    } else markUnavailable(result.reason)
                    publish()
                }
            }
        } catch (_: Exception) { queued--; markUnavailable("STORAGE_QUEUE_OVERFLOW") }
        publish()
    }

    fun close(why: String, at: Long = now()) {
        consumeDispatchFailure()
        if (window == null) return
        captureOpen = false; writeAllowed = false
        runCatching { cancelTimer?.invoke() }; cancelTimer = null
        if (waiting.isNotEmpty() || queued > 0) markUnavailable("LIFECYCLE_CLOSED_WITH_UNACKNOWLEDGED_FACTS")
        waiting.clear()
        runCatching { gate.end(window!!, at) }
        reason = why
        publish()
    }

    private fun arm(token: StartupWindowToken) {
        val delay = token.deadlineElapsedNanos - now()
        cancelTimer = schedule(delay.coerceAtLeast(0)) { deadline(token) }
    }
    private fun deadline(token: StartupWindowToken) {
        consumeDispatchFailure()
        if (window != token || !captureOpen) return
        val at = now()
        if (at < token.deadlineElapsedNanos) {
            try { arm(token) } catch (_: Exception) { failRuntime("DEADLINE_REARM_FAILED"); publish() }
            return
        }
        runCatching { gate.tick(token, at); gate.end(token, at) }
        captureOpen = false
        cancelTimer = null
        reason = if (received == 0) "NO_GPS_CALLBACK_EXPLICIT_TIMEOUT" else "EXPLICIT_TIMEOUT_NO_LATE_CONFIRMATION"
        publish()
    }
    private fun dispatch(scope: DispatchScope, failureReason: String, action: () -> Unit) {
        try {
            postMain {
                if (dispatchScope !== scope) return@postMain
                consumeDispatchFailure()
                if (scope.failure.get() == null) {
                    try { action() } catch (_: Exception) { failRuntime(failureReason); publish() }
                }
            }
        } catch (_: Exception) {
            // No main dispatcher: do not touch the gate, waiting map or counters from this worker.
            scope.failure.compareAndSet(null, failureReason)
        }
    }

    private fun consumeDispatchFailure() {
        val failure = dispatchScope?.failure?.get() ?: return
        if (writeAllowed || captureOpen || waiting.isNotEmpty() || queued > 0) {
            failRuntime(failure)
            publish()
        }
    }

    private fun failRuntime(why: String) {
        captureOpen = false; writeAllowed = false
        runCatching { cancelTimer?.invoke() }; cancelTimer = null
        waiting.clear(); queued = 0; append = null
        runCatching { window?.let { gate.end(it, now().coerceAtLeast(it.registeredElapsedNanos)) } }
        markUnavailable(why)
    }

    private fun markUnavailable(why: String) { unavailable = true; gap = true; reason = why }
    private fun publish() {
        val retention = if (unavailable) StartupRuntimeRetention.UNAVAILABLE else if (acked > 0 && waiting.isEmpty() && queued == 0)
            StartupRuntimeRetention.ACKNOWLEDGED_PREFIX else StartupRuntimeRetention.PENDING_ACK
        publishedSnapshot = StartupObservationRuntimeSnapshot(window, gate.snapshot, retention, received, acked,
            waiting.size + queued, gap || gate.snapshot.ordinalGapDetected, !captureOpen, reason,
            firstObservationOrdinal, firstObservationReceivedElapsedNanos, firstObservationAckElapsedNanos)
        runCatching { onSnapshot(snapshot) }
    }
}
