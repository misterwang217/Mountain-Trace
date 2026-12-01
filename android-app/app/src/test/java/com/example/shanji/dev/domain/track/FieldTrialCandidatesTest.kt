package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class FieldTrialCandidatesTest {
    private val session = "00000000-0000-0000-0000-000000000001"
    private fun sample(sequence: Long, seconds: Long = sequence - 1, meters: Double = 0.0,
        accuracy: Double? = 5.0, segment: Int = 0) = RecordedSample(
        session, sequence, segment, Math.toDegrees(meters / 6_371_008.8), 0.0,
        1_790_000_000_000L + seconds * 1000, seconds * 1_000_000_000L,
        "gps", accuracy, null, null, 1_790_000_000_010L + seconds * 1000,
    )

    private fun evaluate(samples: List<RecordedSample>, mode: FieldTrialMode) =
        FieldTrialCandidates.evaluate(samples, mode)

    @Test fun rawModePreservesAllLegacySamplesAndEmptyModesAreSafe() {
        val legacy = listOf(sample(1).copy(latitudeDeg = Double.NaN, horizontalAccuracyM = -1.0),
            sample(2).copy(sessionId = "legacy"))
        assertEquals(setOf(1L, 2L), evaluate(legacy, FieldTrialMode.NONE).selectedSequences)
        for (mode in FieldTrialMode.values()) {
            assertEquals(FieldTrialSelection(emptySet(), 0, 0, mode), evaluate(emptyList(), mode))
        }
    }

    @Test fun abstractJumpThenStableStartConfirmsOnlyThirdStablePoint() {
        val points = listOf(sample(1, accuracy = 13.4), sample(2, meters = 20.0, accuracy = 5.5),
            sample(3, meters = 21.0), sample(4, meters = 22.0), sample(5, meters = 23.0))
        assertEquals(FieldTrialSelection(setOf(4L, 5L), 0, 3, FieldTrialMode.THREE_POINT_START),
            evaluate(points, FieldTrialMode.THREE_POINT_START))
        assertEquals(3, evaluate(points.take(3), FieldTrialMode.THREE_POINT_START).pendingPointCount)
    }

    @Test fun immediateWalkingStartWaitsForThirdThenKeepsFollowingPoints() {
        val points = listOf(sample(1), sample(2, meters = 1.0), sample(3, meters = 2.0),
            sample(4, meters = 100.0))
        assertEquals(setOf(3L, 4L), evaluate(points, FieldTrialMode.THREE_POINT_START).selectedSequences)
        assertEquals(2, evaluate(points.take(2), FieldTrialMode.THREE_POINT_START).pendingPointCount)
    }

    @Test fun pairwiseCriterionDoesNotAcceptAChainBeyondFiveMeters() {
        val points = listOf(sample(1), sample(2, meters = 4.0), sample(3, meters = 8.0))
        assertEquals(FieldTrialSelection(emptySet(), 3, 0, FieldTrialMode.THREE_POINT_START),
            evaluate(points, FieldTrialMode.THREE_POINT_START))
    }

    @Test fun slowOrCurvingWalkingMayRemainPendingWithoutAnAccuracyClaim() {
        val points = (1L..6L).map { sample(it, seconds = (it - 1) * 20, meters = it * 3.0) }
        val result = evaluate(points, FieldTrialMode.THREE_POINT_START)
        assertEquals(6, result.pendingPointCount)
        assertTrue(result.selectedSequences.isEmpty())
        assertEquals(0, result.omittedPointCount)
    }

    @Test fun movingAroundACurveCanRemainPending() {
        val points = listOf(sample(1), sample(2, meters = 4.0).copy(
            longitudeDeg = Math.toDegrees(4.0 / 6_371_008.8)), sample(3, meters = 8.0),
            sample(4, meters = 12.0).copy(longitudeDeg = Math.toDegrees(-4.0 / 6_371_008.8)))
        assertEquals(FieldTrialSelection(emptySet(), 4, 0, FieldTrialMode.THREE_POINT_START),
            evaluate(points, FieldTrialMode.THREE_POINT_START))
    }
    @Test fun startupIntervalIncludesFifteenSecondsButRejectsLonger() {
        val exact = listOf(sample(1), sample(2, seconds = 15), sample(3, seconds = 30))
        assertEquals(setOf(3L), evaluate(exact, FieldTrialMode.THREE_POINT_START).selectedSequences)
        val tooLong = listOf(sample(1), sample(2, seconds = 16), sample(3, seconds = 17))
        assertEquals(3, evaluate(tooLong, FieldTrialMode.THREE_POINT_START).pendingPointCount)
    }

    @Test fun bestAccuracyUsesInclusiveDeadlineAndEarliestTie() {
        val points = listOf(sample(1, seconds = 100, accuracy = 13.4),
            sample(2, seconds = 110, accuracy = 5.5), sample(3, seconds = 115, accuracy = 5.5),
            sample(4, seconds = 116, accuracy = 0.1))
        assertEquals(FieldTrialSelection(setOf(2L, 4L), 0, 2, FieldTrialMode.BEST_ACCURACY_15S),
            evaluate(points, FieldTrialMode.BEST_ACCURACY_15S))
        val improvedAtDeadline = points.take(3).map { if (it.sequence == 3L) it.copy(horizontalAccuracyM = 4.0) else it }
        assertEquals(setOf(3L), evaluate(improvedAtDeadline, FieldTrialMode.BEST_ACCURACY_15S).selectedSequences)
    }

    @Test fun noLaterDurableObservationMeansWindowRemainsPending() {
        val points = listOf(sample(1, seconds = 100), sample(2, seconds = 114, accuracy = 1.0))
        assertEquals(FieldTrialSelection(emptySet(), 2, 0, FieldTrialMode.BEST_ACCURACY_15S),
            evaluate(points, FieldTrialMode.BEST_ACCURACY_15S))
    }

    @Test fun utcJumpsCannotCloseMonotonicWindow() {
        val points = listOf(sample(1), sample(2, seconds = 14).copy(capturedAtMsUtc = Long.MAX_VALUE))
        assertEquals(2, evaluate(points, FieldTrialMode.BEST_ACCURACY_15S).pendingPointCount)
    }

    @Test fun firstFutureObservationReleasesBestButCannotWinStartupWindow() {
        val points = listOf(sample(1, accuracy = 13.4), sample(2, seconds = 10, accuracy = 5.5),
            sample(3, seconds = 20, accuracy = 0.1))
        assertEquals(setOf(2L, 3L), evaluate(points, FieldTrialMode.BEST_ACCURACY_15S).selectedSequences)
    }

    @Test fun laterSegmentsCannotConfirmOrCloseTheInitialSegment() {
        val points = listOf(sample(1), sample(2), sample(3, seconds = 20, segment = 1),
            sample(4, seconds = 21, segment = 1))
        for (mode in listOf(FieldTrialMode.THREE_POINT_START, FieldTrialMode.BEST_ACCURACY_15S)) {
            assertEquals(FieldTrialSelection(setOf(3L, 4L), 2, 0, mode), evaluate(points, mode))
        }
    }

    @Test fun laterSegmentsAreRawAfterInitialConfirmation() {
        val points = listOf(sample(1), sample(2), sample(3),
            sample(4, seconds = 20, meters = 200.0, accuracy = null, segment = 1))
        assertEquals(setOf(3L, 4L), evaluate(points, FieldTrialMode.THREE_POINT_START).selectedSequences)
        val closed = listOf(sample(1), sample(2, seconds = 15, accuracy = 6.0), points.last())
        assertEquals(setOf(1L, 4L), evaluate(closed, FieldTrialMode.BEST_ACCURACY_15S).selectedSequences)
    }

    @Test fun missingAccuracyIsNeverInvented() {
        val points = listOf(sample(1, accuracy = null), sample(2, seconds = 15, accuracy = null),
            sample(3, seconds = 16, accuracy = null))
        assertEquals(FieldTrialSelection(setOf(3L), 0, 2, FieldTrialMode.BEST_ACCURACY_15S),
            evaluate(points, FieldTrialMode.BEST_ACCURACY_15S))
        assertEquals(setOf(3L), evaluate(points, FieldTrialMode.THREE_POINT_START).selectedSequences)
        assertTrue(evaluate(points, FieldTrialMode.ACCURACY_10M).selectedSequences.isEmpty())
    }

    @Test fun accuracyCutoffIsInclusiveAndAppliesThroughoutAllSegments() {
        val points = listOf(sample(1, accuracy = 10.0), sample(2, accuracy = 10.0001),
            sample(3, accuracy = null, segment = 1), sample(4, accuracy = 0.0, segment = 1))
        assertEquals(FieldTrialSelection(setOf(1L, 4L), 0, 2, FieldTrialMode.ACCURACY_10M),
            evaluate(points, FieldTrialMode.ACCURACY_10M))
    }

    @Test fun allModesKeepOriginalInputValuesAndOrdering() {
        val points = listOf(sample(1), sample(2), sample(3), sample(4, seconds = 15))
        val before = points.map { it.copy() }
        for (mode in FieldTrialMode.values()) evaluate(points, mode)
        assertEquals(before, points)
    }

    @Test fun experimentalModesFailClosedOnMalformedAndOutOfOrderSamples() {
        val first = sample(1)
        val malformed = listOf(
            listOf(first, sample(1)),
            listOf(first, sample(2, seconds = 0)),
            listOf(first, sample(2).copy(sessionId = "00000000-0000-0000-0000-000000000002")),
            listOf(first.copy(latitudeDeg = Double.NaN)),
            listOf(first.copy(longitudeDeg = Double.POSITIVE_INFINITY)),
            listOf(first.copy(horizontalAccuracyM = Double.NaN)),
            listOf(first.copy(horizontalAccuracyM = -0.1)),
            listOf(first.copy(horizontalAccuracyM = Double.POSITIVE_INFINITY)),
            listOf(sample(1, segment = 1), sample(2, segment = 0)),
        )
        for (mode in FieldTrialMode.values().filter { it != FieldTrialMode.NONE }) {
            for (points in malformed) {
                try {
                    evaluate(points, mode)
                    fail("Expected malformed samples to fail closed for $mode")
                } catch (_: IllegalArgumentException) {
                    // Expected: caller can retain raw legacy display without reporting a valid trial.
                }
            }
        }
    }
}

