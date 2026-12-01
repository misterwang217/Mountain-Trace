package com.example.shanji.dev.domain.track

/** Experimental suggestions only. Used to derive a display from durable samples; never delays recorder persistence. */
enum class RecoveryConfirmationStatus { CONTINUOUS, WAITING, CONFIRMED, REPLACED, EXPIRED, IGNORED }

data class RecoveryConfirmationResult(
    val status: RecoveryConfirmationStatus,
    val confirmedSamples: List<RecordedSample> = emptyList(),
    val unconfirmedSample: RecordedSample? = null,
)

/** Bounded streaming candidate for gaps and optional segment starts; suggested points retain their original values.
 * It cannot certify position error, detect persistent bias, or preserve pending points across a crash.
 * Never connect this to durable acceptance without a raw-observation retention design.
 */
class RecordingRecoveryConfirmation(
    private val confirmSegmentStarts: Boolean = false,
    private val guardContinuousJumps: Boolean = false,
) {
    private var confirmed: RecordedSample? = null
    private var candidate: RecordedSample? = null
    private var awaitingSegmentStart = false
    private val validator = RecordedSampleValidator()
    private val policy = HikingRecordingQualityPolicy.create()

    fun observe(sample: RecordedSample, nowElapsedNanos: Long): RecoveryConfirmationResult {
        val previous = confirmed
        if (nowElapsedNanos < sample.elapsedRealtimeNanos ||
            nowElapsedNanos - sample.elapsedRealtimeNanos > FRESHNESS_NANOS ||
            validator.decide(sample, previous, policy).status != SampleDecisionStatus.ACCEPTED) {
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.IGNORED)
        }
        val anchor = candidate ?: previous
        if (anchor != null && (sample.sessionId != anchor.sessionId ||
                sample.segmentIndex < anchor.segmentIndex || sample.sequence <= anchor.sequence)) {
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.IGNORED)
        }
        val newSegment = anchor == null || sample.segmentIndex != anchor.segmentIndex
        if (newSegment || (previous == null && candidate == null)) {
            val abandoned = candidate
            if (confirmSegmentStarts) {
                awaitingSegmentStart = true
                confirmed = null
                candidate = sample
                return RecoveryConfirmationResult(RecoveryConfirmationStatus.WAITING, unconfirmedSample = abandoned)
            }
            awaitingSegmentStart = false
            candidate = null
            confirmed = sample
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.CONTINUOUS, listOf(sample), abandoned)
        }
        val pending = candidate
        if (pending != null && sample.elapsedRealtimeNanos <= pending.elapsedRealtimeNanos) {
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.IGNORED)
        }
        if (pending == null && previous != null && sample.elapsedRealtimeNanos - previous.elapsedRealtimeNanos <= GAP_NANOS &&
            (!guardContinuousJumps || consistent(previous, sample))) {
            confirmed = sample
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.CONTINUOUS, listOf(sample))
        }
        if (pending == null) {
            candidate = sample
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.WAITING)
        }
        val interval = sample.elapsedRealtimeNanos - pending.elapsedRealtimeNanos
        if (nowElapsedNanos - pending.elapsedRealtimeNanos >= TIMEOUT_NANOS) {
            candidate = sample
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.EXPIRED, unconfirmedSample = pending)
        }
        if (interval < MIN_INTERVAL_NANOS) return RecoveryConfirmationResult(RecoveryConfirmationStatus.IGNORED)
        val confirmationWindow = if (awaitingSegmentStart) START_CONFIRM_WINDOW_NANOS else FRESHNESS_NANOS
        if (nowElapsedNanos - pending.elapsedRealtimeNanos <= confirmationWindow &&
            consistent(pending, sample)) {
            awaitingSegmentStart = false
            candidate = null
            confirmed = sample
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.CONFIRMED, listOf(pending, sample))
        }
        candidate = sample
        return RecoveryConfirmationResult(RecoveryConfirmationStatus.REPLACED, unconfirmedSample = pending)
    }

    /** Display-only heuristic: two consistently biased observations can still pass. */
    private fun consistent(a: RecordedSample, b: RecordedSample): Boolean {
        val interval = b.elapsedRealtimeNanos - a.elapsedRealtimeNanos
        val allowance = a.horizontalAccuracyM!! + b.horizontalAccuracyM!! + 8.0 * interval / 1_000_000_000.0
        return TrackAnalyzer.distanceM(Wgs84Coordinate(a.latitudeDeg, a.longitudeDeg),
            Wgs84Coordinate(b.latitudeDeg, b.longitudeDeg)) <= allowance
    }

    /** Polling timeout never promotes a lone candidate. Retention is the caller's explicit duty. */
    fun expire(nowElapsedNanos: Long): RecoveryConfirmationResult {
        val pending = candidate ?: return RecoveryConfirmationResult(RecoveryConfirmationStatus.IGNORED)
        if (nowElapsedNanos < pending.elapsedRealtimeNanos ||
            nowElapsedNanos - pending.elapsedRealtimeNanos < TIMEOUT_NANOS) {
            return RecoveryConfirmationResult(RecoveryConfirmationStatus.WAITING)
        }
        candidate = null
        return RecoveryConfirmationResult(RecoveryConfirmationStatus.EXPIRED, unconfirmedSample = pending)
    }

    companion object {
        const val GAP_NANOS = 30_000_000_000L
        const val TIMEOUT_NANOS = 30_000_000_000L
        const val FRESHNESS_NANOS = 10_000_000_000L
        // Startup allows the observed 10-second observation cadence plus bounded interval variation.
        const val START_CONFIRM_WINDOW_NANOS = 15_000_000_000L
        const val MIN_INTERVAL_NANOS = 1_000_000_000L
    }
}
