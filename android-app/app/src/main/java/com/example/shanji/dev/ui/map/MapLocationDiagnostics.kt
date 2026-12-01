package com.example.shanji.dev.ui.map

/** Request-local callback decisions, not calibrated accuracy or recording coverage.
 * accepted: GPS callback completing confirmation; rejected: invalid/quality-rejected callback;
 * unknown: pending GPS confirmation, network display-only, or unsupported source.
 * longestGapNanos is the request-local longest wait without a new valid GPS candidate,
 * including start/tail waits; it freezes at cancellation/completion.
 * No expected sampling rate, recording coverage, or position truth is inferred.
 */
data class MapLocationDiagnostics(
    val requestGeneration: Long,
    val observedCallbacks: Long = 0,
    val accepted: Long = 0,
    val rejected: Long = 0,
    val unknown: Long = 0,
    val longestGapNanos: Long? = null,
    val lastRejectionReason: String? = null,
    val gpsProviderEnabled: Boolean? = null,
)
