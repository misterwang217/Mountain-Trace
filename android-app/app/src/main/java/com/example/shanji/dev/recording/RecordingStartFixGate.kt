package com.example.shanji.dev.recording

/** Prospective registration warm-up. Never buffers or edits durable track points. */
internal class RecordingStartFixGate(
    private val minimumSpanNanos: Long = 15_000_000_000L,
    private val requiredFixes: Int = 3,
    private val maximumAccuracyM: Double = 10.0,
) {
    private var first: Long? = null
    private var previous: Long? = null
    private var count = 0
    var ready = false
        private set

    fun observe(observedNanos: Long, receivedNanos: Long, accuracyM: Double?): Boolean {
        if (ready) return true
        val old = previous
        if (accuracyM == null || !accuracyM.isFinite() || accuracyM !in 0.0..maximumAccuracyM ||
            observedNanos < 0 || receivedNanos < observedNanos ||
            receivedNanos - observedNanos > 2_000_000_000L ||
            (old != null && (observedNanos <= old || observedNanos - old > 10_000_000_000L))) {
            reset()
            return false
        }
        if (first == null) first = observedNanos
        previous = observedNanos
        count++
        ready = count >= requiredFixes && observedNanos - checkNotNull(first) >= minimumSpanNanos
        return ready
    }

    fun reset() { first = null; previous = null; count = 0; ready = false }
}
