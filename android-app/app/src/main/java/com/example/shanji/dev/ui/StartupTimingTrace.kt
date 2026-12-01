package com.example.shanji.dev.ui

import com.example.shanji.dev.recording.RecordingServiceState

/** Current-process facts for one exact source observation, never screen-render or precision proof. */
data class StartupTimingTrace(
    val sessionId: String,
    val registrationEpoch: Long,
    val segmentIndex: Int,
    val observationOrdinal: Long,
    val receivedElapsedNanos: Long,
    val syncedElapsedNanos: Long?,
    val statePublishedElapsedNanos: Long?,
    val stateReceivedByModelElapsedNanos: Long?,
)

internal fun startupTimingTrace(state: RecordingServiceState, modelReceipt: Long?): StartupTimingTrace? {
    val scope = startupObservationPresentation(state) ?: return null
    if (state.startupObservationState == "DISABLED" || state.startupObservationCount <= 0 ||
        state.startupAckCount !in 0..state.startupObservationCount ||
        state.startupRetentionStatus !in setOf("PENDING_ACK", "ACKNOWLEDGED_PREFIX", "UNAVAILABLE")) return null
    val ordinal = state.startupFirstObservationOrdinal?.takeIf { it >= 0 } ?: return null
    val received = state.startupFirstReceivedElapsedNanos?.takeIf { it >= 0 } ?: return null
    val ack = state.startupFirstAckElapsedNanos?.takeIf { state.startupAckCount > 0 && it >= received }
    val published = state.startupStatePublishedElapsedNanos?.takeIf { it >= (ack ?: received) }
    // Without a valid publication fact this cannot measure publication-to-model delivery.
    val model = modelReceipt?.takeIf { published != null && it >= published }
    return StartupTimingTrace(scope.sessionId, scope.registrationEpoch, scope.segmentIndex,
        ordinal, received, ack, published, model)
}
