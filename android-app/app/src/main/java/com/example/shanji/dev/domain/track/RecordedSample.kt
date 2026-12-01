package com.example.shanji.dev.domain.track

import java.util.UUID
import kotlin.math.*

const val RECORDED_SAMPLE_CONTRACT_VERSION = "recorded-sample/1.0.0-draft"

/** Device observations are not GPX import points. Times retain their distinct device meanings. */
data class RecordedSample(
    val sessionId: String,
    val sequence: Long,
    val segmentIndex: Int,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val capturedAtMsUtc: Long,
    val elapsedRealtimeNanos: Long,
    val provider: String,
    val horizontalAccuracyM: Double?,
    val altitudeM: Double?,
    val verticalAccuracyM: Double?,
    val receivedAtMsUtc: Long,
    val pressure: PressureObservation? = null,
)

enum class SampleDecisionStatus { ACCEPTED, REJECTED_INVALID, REJECTED_ORDER, REJECTED_QUALITY_POLICY, DEFERRED }

data class SampleDecision(val status: SampleDecisionStatus, val reason: String, val parameterVersion: String)

/** Null thresholds remain unset. Recorder-supplied candidates must be versioned and field-calibrated;
 * a candidate threshold alone does not establish true position accuracy.
 */
data class SampleQualityPolicy(
    val parameterVersion: String = "recording-quality/unset-draft",
    val maxHorizontalAccuracyM: Double? = null,
    val minimumIntervalMs: Long? = null,
    val maximumSpeedMps: Double? = null,
) {
    init {
        require(parameterVersion.isNotBlank())
        require(maxHorizontalAccuracyM == null || maxHorizontalAccuracyM.isFinite() && maxHorizontalAccuracyM > 0)
        require(minimumIntervalMs == null || minimumIntervalMs > 0)
        require(maximumSpeedMps == null || maximumSpeedMps.isFinite() && maximumSpeedMps > 0)
    }
}

/** Provisional future-receipt profile, shared with its UI explanation; not a true-error guarantee. */
object HikingRecordingQualityPolicy {
    const val MAX_HORIZONTAL_ACCURACY_M = 20.0
    const val VERSION = "foreground-gps/hiking-20m-startup15s-10m-candidate-v2"

    fun create() = SampleQualityPolicy(
        parameterVersion = VERSION,
        maxHorizontalAccuracyM = MAX_HORIZONTAL_ACCURACY_M,
    )
}

class RecordedSampleValidator {
    fun decide(sample: RecordedSample, previousAccepted: RecordedSample?, policy: SampleQualityPolicy): SampleDecision {
        fun result(status: SampleDecisionStatus, reason: String) = SampleDecision(status, reason, policy.parameterVersion)
        if (!valid(sample)) return result(SampleDecisionStatus.REJECTED_INVALID, "invalid_sample")
        if (previousAccepted != null) {
            if (sample.sessionId != previousAccepted.sessionId) return result(SampleDecisionStatus.REJECTED_INVALID, "session_mismatch")
            if (sample.sequence <= previousAccepted.sequence || sample.segmentIndex < previousAccepted.segmentIndex) {
                return result(SampleDecisionStatus.REJECTED_ORDER, "sequence_or_segment_order")
            }
            if (sample.segmentIndex == previousAccepted.segmentIndex &&
                sample.elapsedRealtimeNanos <= previousAccepted.elapsedRealtimeNanos) {
                return result(SampleDecisionStatus.REJECTED_ORDER, "elapsed_realtime_order")
            }
        }
        policy.maxHorizontalAccuracyM?.let { maximum ->
            val accuracy = sample.horizontalAccuracyM
                ?: return result(SampleDecisionStatus.DEFERRED, "horizontal_accuracy_missing")
            if (accuracy > maximum) return result(SampleDecisionStatus.REJECTED_QUALITY_POLICY, "horizontal_accuracy")
        }
        if (previousAccepted != null && sample.segmentIndex == previousAccepted.segmentIndex) {
            val intervalNanos = sample.elapsedRealtimeNanos - previousAccepted.elapsedRealtimeNanos
            policy.minimumIntervalMs?.let { minimum ->
                if (intervalNanos / 1_000_000.0 < minimum) {
                    return result(SampleDecisionStatus.REJECTED_QUALITY_POLICY, "sampling_interval")
                }
            }
            policy.maximumSpeedMps?.let { maximum ->
                if (distanceM(previousAccepted, sample) / (intervalNanos / 1_000_000_000.0) > maximum) {
                    return result(SampleDecisionStatus.REJECTED_QUALITY_POLICY, "speed_jump")
                }
            }
        }
        return result(SampleDecisionStatus.ACCEPTED, "accepted")
    }

    private fun valid(sample: RecordedSample): Boolean {
        if (runCatching { UUID.fromString(sample.sessionId).toString() }.getOrNull() != sample.sessionId) return false
        if (sample.sequence < 1 || sample.segmentIndex < 0 || sample.provider.isBlank()) return false
        if (sample.capturedAtMsUtc < 0 || sample.receivedAtMsUtc < 0 || sample.elapsedRealtimeNanos < 0) return false
        if (!sample.latitudeDeg.isFinite() || sample.latitudeDeg !in -90.0..90.0) return false
        if (!sample.longitudeDeg.isFinite() || sample.longitudeDeg !in -180.0..180.0) return false
        if (sample.horizontalAccuracyM?.let { !it.isFinite() || it < 0 } == true) return false
        if (sample.altitudeM?.isFinite() == false) return false
        if (sample.verticalAccuracyM?.let { !it.isFinite() || it < 0 } == true) return false
        if (sample.pressure?.let {
                sample.elapsedRealtimeNanos - it.elapsedRealtimeNanos !in 0..PressureObservationBuffer.MAX_AGE_NANOS
            } == true) return false
        return true
    }

    private fun distanceM(a: RecordedSample, b: RecordedSample): Double {
        val latDelta = Math.toRadians(b.latitudeDeg - a.latitudeDeg)
        val lonDelta = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
        val h = sin(latDelta / 2).pow(2) + cos(Math.toRadians(a.latitudeDeg)) *
            cos(Math.toRadians(b.latitudeDeg)) * sin(lonDelta / 2).pow(2)
        return 6_371_008.8 * 2 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
