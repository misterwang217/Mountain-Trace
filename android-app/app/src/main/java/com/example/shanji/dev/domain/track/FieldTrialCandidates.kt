package com.example.shanji.dev.domain.track

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class FieldTrialMode { NONE, THREE_POINT_START, BEST_ACCURACY_15S, ACCURACY_10M }

data class FieldTrialSelection(
    val selectedSequences: Set<Long>,
    val pendingPointCount: Int,
    val omittedPointCount: Int,
    val mode: FieldTrialMode,
)

/**
 * Read-only field-trial display candidates. Reported accuracy is not measured position error.
 * Coordinates, stored samples, GPX and recorded statistics remain the caller's original data.
 */
object FieldTrialCandidates {
    private const val WINDOW_NANOS = 15_000_000_000L
    private const val START_RADIUS_M = 5.0

    fun evaluate(samples: List<RecordedSample>, mode: FieldTrialMode): FieldTrialSelection {
        // Preserve the legacy raw view, including snapshots not eligible for current experiments.
        if (mode == FieldTrialMode.NONE) return selection(samples, 0, mode, samples.size)
        validate(samples)
        if (samples.isEmpty()) return selection(emptyList(), 0, mode, 0)
        if (mode == FieldTrialMode.ACCURACY_10M) {
            return selection(samples.filter { it.horizontalAccuracyM?.let { accuracy -> accuracy <= 10.0 } == true },
                0, mode, samples.size)
        }

        // Only the first recorded segment participates in either startup experiment.
        val initial = samples.takeWhile { it.segmentIndex == samples.first().segmentIndex }
        val laterSegments = samples.drop(initial.size)
        return when (mode) {
            FieldTrialMode.THREE_POINT_START -> {
                val confirmationIndex = (2 until initial.size).firstOrNull { index ->
                    confirms(initial[index - 2], initial[index - 1], initial[index])
                }
                if (confirmationIndex == null) {
                    selection(laterSegments, initial.size, mode, samples.size)
                } else {
                    selection(initial.drop(confirmationIndex) + laterSegments, 0, mode, samples.size)
                }
            }
            FieldTrialMode.BEST_ACCURACY_15S -> {
                val firstElapsed = initial.first().elapsedRealtimeNanos
                // Subtract instead of adding a deadline, so Long.MAX_VALUE cannot wrap.
                val closed = initial.any { it.elapsedRealtimeNanos - firstElapsed >= WINDOW_NANOS }
                if (!closed) {
                    selection(laterSegments, initial.size, mode, samples.size)
                } else {
                    val window = initial.takeWhile { it.elapsedRealtimeNanos - firstElapsed <= WINDOW_NANOS }
                    // Strict improvement keeps the earliest observed point when accuracy ties.
                    var best: RecordedSample? = null
                    for (sample in window) {
                        val accuracy = sample.horizontalAccuracyM ?: continue
                        if (best == null || accuracy < best.horizontalAccuracyM!!) best = sample
                    }
                    val selected = listOfNotNull(best) + initial.drop(window.size) + laterSegments
                    selection(selected, 0, mode, samples.size)
                }
            }
            else -> error("Startup mode expected")
        }
    }

    private fun selection(selected: List<RecordedSample>, pending: Int, mode: FieldTrialMode, total: Int) =
        FieldTrialSelection(selected.mapTo(linkedSetOf()) { it.sequence }, pending,
            total - selected.size - pending, mode)

    /** Experimental modes fail closed on malformed data; NONE deliberately bypasses this gate. */
    private fun validate(samples: List<RecordedSample>) {
        val validator = RecordedSampleValidator()
        val policy = SampleQualityPolicy()
        for ((index, sample) in samples.withIndex()) {
            val decision = validator.decide(sample, samples.getOrNull(index - 1), policy)
            require(decision.status == SampleDecisionStatus.ACCEPTED) {
                "Invalid field-trial sample at index $index: ${decision.reason}"
            }
        }
    }

    private fun confirms(a: RecordedSample, b: RecordedSample, c: RecordedSample): Boolean =
        b.elapsedRealtimeNanos - a.elapsedRealtimeNanos in 1..WINDOW_NANOS &&
            c.elapsedRealtimeNanos - b.elapsedRealtimeNanos in 1..WINDOW_NANOS &&
            distanceM(a, b) <= START_RADIUS_M && distanceM(a, c) <= START_RADIUS_M &&
            distanceM(b, c) <= START_RADIUS_M

    private fun distanceM(a: RecordedSample, b: RecordedSample): Double {
        val latDelta = Math.toRadians(b.latitudeDeg - a.latitudeDeg)
        val lonDelta = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
        val h = sin(latDelta / 2).pow(2) + cos(Math.toRadians(a.latitudeDeg)) *
            cos(Math.toRadians(b.latitudeDeg)) * sin(lonDelta / 2).pow(2)
        return 6_371_008.8 * 2 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
