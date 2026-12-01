package com.example.shanji.dev.recording.startup

import java.util.Collections
import kotlin.math.*

/**
 * Serial, pure experimental observation sidecar. It does not gate the existing recorder.
 * Local consistency is not physical accuracy, and common coordinate bias is undetectable.
 * No persistence, write ACK, UI publication or timer scheduling is implemented.
 * One instance belongs to one session; use a new instance for another session.
 */
class StartupObservationGate(private val policy: ExperimentalStartupPolicy) {
    private var token: StartupWindowToken? = null
    private var state = StartupObservationState.NOT_STARTED
    private var retention = StartupRetentionState.NOT_IMPLEMENTED
    private var closed = false
    private var reason = "NOT_STARTED"
    private var inputReason: String? = null
    private var decisionTime: Long? = null
    private var residual: Double? = null
    private var confirmation = emptyList<StartupObservationIdentity>()
    private val originals = ArrayList<StartupObservation>()
    private val rolling = ArrayList<StartupObservation>(3)
    private var overflow = 0L
    private var lastEventTime: Long? = null
    private var highestOrdinal: Long? = null
    private var lastObservedTime: Long? = null
    private var firstCandidateTime: Long? = null
    private var candidateCount = 0
    private var ordinalGapDetected = false

    val snapshot: StartupObservationSnapshot get() = StartupObservationSnapshot(token, state, retention,
        immutableCopy(originals), overflow == 0L, overflow, immutableCopy(confirmation), residual,
        decisionTime, reason, inputReason, closed, ordinalGapDetected)

    fun start(window: StartupWindowToken, nowElapsedNanos: Long = window.registeredElapsedNanos): StartupObservationSnapshot {
        val prior = token
        // Changed clocks/deadline/segment cannot revive or extend the same registration.
        if (prior != null && (window.sessionId != prior.sessionId || window.registrationEpoch <= prior.registrationEpoch)) return snapshot
        if (nowElapsedNanos < window.registeredElapsedNanos || !validEventTime(nowElapsedNanos)) return snapshot
        token = window
        state = StartupObservationState.OBSERVING
        retention = StartupRetentionState.NOT_IMPLEMENTED
        closed = false
        reason = "OBSERVING_UNCONFIRMED"
        inputReason = null
        decisionTime = null
        residual = null
        confirmation = emptyList()
        originals.clear(); rolling.clear()
        overflow = 0L; highestOrdinal = null; lastObservedTime = null; firstCandidateTime = null; candidateCount = 0
        ordinalGapDetected = false
        lastEventTime = nowElapsedNanos
        expireIfDue(nowElapsedNanos)
        return snapshot
    }

    fun observe(window: StartupWindowToken, observation: StartupObservation, nowElapsedNanos: Long): StartupObservationSnapshot {
        if (window != token || closed || observation.identity.sessionId != window.sessionId ||
            observation.identity.registrationEpoch != window.registrationEpoch) return snapshot
        // Deadline priority uses only the processing clock, never an invalid receipt clock.
        val eventTimeValid = validEventTime(nowElapsedNanos)
        if (eventTimeValid) {
            lastEventTime = nowElapsedNanos
            expireIfDue(nowElapsedNanos)
        }
        // Preserve supplied current-registration facts even when their timing/coordinates are invalid.
        if (originals.size == policy.maximumCachedEnvelopes) {
            if (overflow < Long.MAX_VALUE) overflow++
            retention = StartupRetentionState.UNAVAILABLE
            fallback("MEMORY_ENVELOPE_OVERFLOW", validDecisionTime(nowElapsedNanos))
            inputReason = "MEMORY_ENVELOPE_OVERFLOW"
            rolling.clear()
            return snapshot
        }
        originals.add(observation.copy())
        if (!eventTimeValid || observation.receivedElapsedNanos < 0 || nowElapsedNanos < observation.receivedElapsedNanos) {
            inputReason = "INVALID_EVENT_OR_RECEIPT_TIME"
            rolling.clear()
            return snapshot
        }
        // A callback processed at the deadline cannot win against an external tick at that time.
        if (state != StartupObservationState.OBSERVING) return snapshot
        if (observation.segmentIndex != window.segmentIndex) {
            inputReason = "SEGMENT_CHANGED"
            fallback("SEGMENT_CHANGED", nowElapsedNanos)
            return snapshot
        }
        val previousOrdinal = highestOrdinal
        if (previousOrdinal != null && observation.identity.ordinal <= previousOrdinal) {
            inputReason = "DUPLICATE_OR_OUT_OF_ORDER_ORDINAL"; rolling.clear(); return snapshot
        }
        highestOrdinal = observation.identity.ordinal
        if (previousOrdinal != null && observation.identity.ordinal - previousOrdinal != 1L) {
            ordinalGapDetected = true
            inputReason = "ORIGINAL_ORDINAL_GAP"; fallback("ORIGINAL_ORDINAL_GAP", nowElapsedNanos); return snapshot
        }
        val invalid = invalidCandidateReason(observation, window)
        if (invalid != null) { inputReason = invalid; rolling.clear(); return snapshot }
        val time = observation.observedElapsedNanos!!
        val previousTime = lastObservedTime
        if (previousTime != null && time <= previousTime) {
            inputReason = "NON_INCREASING_OBSERVATION_TIME"; rolling.clear(); return snapshot
        }
        lastObservedTime = time
        if (previousTime != null && time - previousTime > policy.maximumNeighborGapNanos) {
            inputReason = "OBSERVATION_TIME_GAP"; fallback("OBSERVATION_TIME_GAP", nowElapsedNanos); return snapshot
        }
        if (firstCandidateTime == null) firstCandidateTime = time
        candidateCount++
        if (time - firstCandidateTime!! >= policy.observationWindowNanos || candidateCount >= policy.maximumCandidates) {
            fallback("OBSERVATION_BUDGET_REACHED", nowElapsedNanos); return snapshot
        }
        inputReason = "CANDIDATE_UNCONFIRMED"
        rolling.add(observation)
        if (rolling.size > 3) rolling.removeAt(0)
        if (rolling.size == 3) {
            val value = symmetricResidual(rolling)
            if (value == null) { inputReason = "LOCAL_MODEL_UNSUPPORTED"; rolling.clear() }
            else if (value <= policy.residualMeters) {
                state = StartupObservationState.LOCALLY_CONSISTENT
                reason = "SYMMETRIC_LOCAL_CONSISTENCY_NOT_ACCURACY"
                residual = value
                confirmation = rolling.map { it.identity }
                decisionTime = nowElapsedNanos
            }
        }
        return snapshot
    }

    fun tick(window: StartupWindowToken, nowElapsedNanos: Long): StartupObservationSnapshot {
        if (window != token || closed || !validEventTime(nowElapsedNanos)) return snapshot
        lastEventTime = nowElapsedNanos
        expireIfDue(nowElapsedNanos)
        return snapshot
    }

    fun end(window: StartupWindowToken, nowElapsedNanos: Long): StartupObservationSnapshot {
        if (window != token || closed || !validEventTime(nowElapsedNanos)) return snapshot
        lastEventTime = nowElapsedNanos
        expireIfDue(nowElapsedNanos)
        fallback("ENDED_UNCONFIRMED", nowElapsedNanos)
        closed = true
        rolling.clear()
        return snapshot
    }

    private fun validEventTime(now: Long) = now >= 0 && (lastEventTime == null || now >= lastEventTime!!)
    private fun validDecisionTime(now: Long): Long? = if (validEventTime(now)) now else null
    private fun expireIfDue(now: Long) { if (now >= token!!.deadlineElapsedNanos) fallback("EXPLICIT_DEADLINE_UNCONFIRMED", now) }
    private fun fallback(why: String, now: Long?) {
        if (state != StartupObservationState.OBSERVING) return
        state = StartupObservationState.UNCONFIRMED_FALLBACK
        reason = why; decisionTime = now; rolling.clear()
    }

    private fun invalidCandidateReason(o: StartupObservation, window: StartupWindowToken): String? = when {
        o.disposition != StartupInputDisposition.OBSERVED -> "SOURCE_REJECTED_OR_INVALID"
        o.provider != "gps" -> "NOT_GPS"
        o.isMock -> "MOCK_OBSERVATION"
        o.reportedAccuracyMeters == null || !o.reportedAccuracyMeters.isFinite() || o.reportedAccuracyMeters < 0 -> "UNKNOWN_OR_INVALID_REPORTED_ACCURACY"
        o.latitudeDeg == null || o.longitudeDeg == null || !o.latitudeDeg.isFinite() || !o.longitudeDeg.isFinite() ||
            o.latitudeDeg !in -90.0..90.0 || o.longitudeDeg !in -180.0..180.0 -> "INVALID_COORDINATE"
        o.observedElapsedNanos == null || o.observedElapsedNanos < window.registeredElapsedNanos -> "MISSING_OR_PRE_REGISTRATION_OBSERVATION_TIME"
        o.observedElapsedNanos > o.receivedElapsedNanos -> "FUTURE_OBSERVATION_TIME"
        else -> null
    }

    private fun symmetricResidual(rows: List<StartupObservation>): Double? {
        val origin = rows[0]
        if (rows.any { abs(it.latitudeDeg!!) >= 85.0 || abs(it.longitudeDeg!! - origin.longitudeDeg!!) > 180.0 }) return null
        val scale = PI / 180.0 * 6_371_008.8
        val xy = rows.map { (it.longitudeDeg!! - origin.longitudeDeg!!) * scale * cos(origin.latitudeDeg!! * PI / 180.0) to
            (it.latitudeDeg!! - origin.latitudeDeg!!) * scale }
        if (xy.any { hypot(it.first, it.second) > 100_000 }) return null
        val base = origin.observedElapsedNanos!!
        val times = rows.map { (it.observedElapsedNanos!! - base).toDouble() }
        var maximum = 0.0
        for (target in 0..2) {
            val others = (0..2).filter { it != target }
            val a = others[0]; val b = others[1]
            val fraction = (times[target] - times[a]) / (times[b] - times[a])
            val predictedX = xy[a].first + fraction * (xy[b].first - xy[a].first)
            val predictedY = xy[a].second + fraction * (xy[b].second - xy[a].second)
            maximum = max(maximum, hypot(xy[target].first - predictedX, xy[target].second - predictedY))
        }
        return maximum.takeIf { it.isFinite() }
    }

    private fun <T> immutableCopy(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
}
