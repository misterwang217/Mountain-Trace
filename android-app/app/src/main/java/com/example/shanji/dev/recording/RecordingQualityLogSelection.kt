package com.example.shanji.dev.recording

/** Writer-owned diagnostic selection. Never used to decide whether a location is persisted. */
internal class RecordingQualityLogSelection {
    private var rejectedWindow: Pair<String, Long>? = null
    private var lastRejectedReceiptNanos: Long? = null
    private var lastRejectedReason: String? = null

    fun shouldLog(sessionId: String, registration: Long, receivedAtNanos: Long, accepted: Boolean, reason: String? = null): Boolean {
        if (receivedAtNanos < 0) return false
        // Every accepted observation gets an offer, including during a dense rejected burst.
        if (accepted) return true
        val window = sessionId to registration
        if (rejectedWindow != window) {
            rejectedWindow = window
            lastRejectedReceiptNanos = null
            lastRejectedReason = null
        }
        val previous = lastRejectedReceiptNanos
        if (previous != null && (receivedAtNanos < previous ||
                (reason == lastRejectedReason && receivedAtNanos - previous < REJECTED_INTERVAL_NANOS))) return false
        lastRejectedReceiptNanos = receivedAtNanos
        lastRejectedReason = reason
        return true
    }

    companion object { const val REJECTED_INTERVAL_NANOS = 5_000_000_000L }
}
