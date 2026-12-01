package com.example.shanji.dev.recording.startup

/** Experimental input contract only. Not connected to recording, storage or UI. */
data class StartupObservationIdentity(val sessionId: String, val registrationEpoch: Long, val ordinal: Long) {
    init {
        require(sessionId.isNotBlank() && sessionId.length <= 128)
        require(registrationEpoch >= 0 && ordinal >= 0)
    }
}

enum class StartupInputDisposition { OBSERVED, REJECTED, INVALID }

/** Original supplied facts, including invalid facts; no coordinate replacement or durable sequence. */
data class StartupObservation(
    val identity: StartupObservationIdentity,
    val segmentIndex: Int,
    val observedElapsedNanos: Long?,
    val receivedElapsedNanos: Long,
    val latitudeDeg: Double?,
    val longitudeDeg: Double?,
    val provider: String?,
    val reportedAccuracyMeters: Double?,
    val isMock: Boolean,
    val disposition: StartupInputDisposition = StartupInputDisposition.OBSERVED,
    val sourceReason: String? = null,
    val observedAtUtcMillis: Long? = null,
    val receivedAtUtcMillis: Long? = null
)

/** Caller supplies every experimental threshold; none is a production calibration. */
data class ExperimentalStartupPolicy(
    val residualMeters: Double,
    val maximumNeighborGapNanos: Long,
    val observationWindowNanos: Long,
    /** Reaching this count degrades before attempting confirmation, including a budget of three. */
    val maximumCandidates: Int,
    val maximumCachedEnvelopes: Int
) {
    init {
        require(residualMeters.isFinite() && residualMeters > 0 && residualMeters <= 1000)
        require(maximumNeighborGapNanos > 0 && observationWindowNanos > 0)
        require(maximumCandidates in 3..256)
        require(maximumCachedEnvelopes in maximumCandidates..1024)
    }
}

data class StartupWindowToken(
    val sessionId: String,
    val registrationEpoch: Long,
    val segmentIndex: Int,
    val buttonElapsedNanos: Long,
    val serviceElapsedNanos: Long,
    val registeredElapsedNanos: Long,
    val deadlineElapsedNanos: Long
) {
    init {
        require(sessionId.isNotBlank() && sessionId.length <= 128)
        require(registrationEpoch >= 0 && segmentIndex >= 0)
        require(buttonElapsedNanos >= 0 && serviceElapsedNanos >= buttonElapsedNanos)
        require(registeredElapsedNanos >= serviceElapsedNanos && deadlineElapsedNanos > registeredElapsedNanos)
    }
    companion object {
        /** Exact addition: an overflowing deadline is rejected rather than wrapped. */
        fun withDuration(sessionId: String, registrationEpoch: Long, segmentIndex: Int,
            buttonElapsedNanos: Long, serviceElapsedNanos: Long, registeredElapsedNanos: Long,
            durationNanos: Long): StartupWindowToken {
            require(durationNanos > 0)
            return StartupWindowToken(sessionId, registrationEpoch, segmentIndex, buttonElapsedNanos,
                serviceElapsedNanos, registeredElapsedNanos, Math.addExact(registeredElapsedNanos, durationNanos))
        }
    }
}

enum class StartupObservationState { NOT_STARTED, OBSERVING, LOCALLY_CONSISTENT, UNCONFIRMED_FALLBACK }
enum class StartupRetentionState { NOT_IMPLEMENTED, UNAVAILABLE }

data class StartupObservationSnapshot(
    val token: StartupWindowToken? = null,
    val observationState: StartupObservationState = StartupObservationState.NOT_STARTED,
    val retentionState: StartupRetentionState = StartupRetentionState.NOT_IMPLEMENTED,
    /** Bounded, detached memory copies only. This is never a persistence acknowledgement. */
    val cachedObservations: List<StartupObservation> = emptyList(),
    /** Only envelopes actually supplied to this window; not complete source-stream coverage. */
    val cachedReceivedEnvelopesComplete: Boolean = true,
    val overflowEnvelopeCount: Long = 0,
    val confirmationIdentities: List<StartupObservationIdentity> = emptyList(),
    val confirmationResidualMeters: Double? = null,
    val decisionElapsedNanos: Long? = null,
    val reason: String = "NOT_STARTED",
    val lastInputReason: String? = null,
    val closed: Boolean = false,
    /** The first source ordinal is unknown; this flag only detects later missing ordinals. */
    val ordinalGapDetected: Boolean = false
)
