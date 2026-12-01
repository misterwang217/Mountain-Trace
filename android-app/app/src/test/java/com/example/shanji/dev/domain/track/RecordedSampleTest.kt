package com.example.shanji.dev.domain.track

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class RecordedSampleTest {
    private val session = UUID.randomUUID().toString()
    private val validator = RecordedSampleValidator()
    private val unset = SampleQualityPolicy()
    private fun sample(sequence: Long = 1, segment: Int = 0, latitude: Double = 30.0,
        elapsedNanos: Long = 1_000_000_000, accuracy: Double? = null) = RecordedSample(
        session, sequence, segment, latitude, 120.0, 1_790_000_000_000, elapsedNanos,
        "gps", accuracy, null, null, 1_790_000_000_010)

    @Test fun invalidDeviceFieldsAreRejectedWithoutFabricatingValues() {
        for (candidate in listOf(sample(latitude = Double.NaN), sample().copy(longitudeDeg = 181.0),
            sample().copy(horizontalAccuracyM = -1.0), sample().copy(altitudeM = Double.POSITIVE_INFINITY),
            sample().copy(provider = ""), sample().copy(sequence = 0), sample().copy(sessionId = "not-a-uuid"))) {
            assertEquals(SampleDecisionStatus.REJECTED_INVALID, validator.decide(candidate, null, unset).status)
        }
        assertNull(sample().horizontalAccuracyM)
        assertNull(sample().altitudeM)
        assertEquals(SampleDecisionStatus.ACCEPTED, validator.decide(sample(), null, unset).status)
    }

    @Test fun sequenceAndMonotonicOrderAreEnforcedWithinSegment() {
        val first = sample()
        assertEquals(SampleDecisionStatus.REJECTED_ORDER,
            validator.decide(sample(sequence = 1, elapsedNanos = 2_000_000_000), first, unset).status)
        assertEquals(SampleDecisionStatus.REJECTED_ORDER,
            validator.decide(sample(sequence = 2, elapsedNanos = 900_000_000), first, unset).status)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            validator.decide(sample(sequence = 2, segment = 1, elapsedNanos = 100), first, unset).status)
        assertEquals(SampleDecisionStatus.REJECTED_INVALID,
            validator.decide(sample(sequence = 2).copy(sessionId = UUID.randomUUID().toString()), first, unset).status)
    }

    @Test fun optionalPolicyIsVersionedAndNeverGuessesMissingAccuracy() {
        val policy = SampleQualityPolicy("device-probe-1", maxHorizontalAccuracyM = 20.0,
            minimumIntervalMs = 1000, maximumSpeedMps = 10.0)
        val first = sample(accuracy = 5.0)
        assertEquals(SampleDecisionStatus.DEFERRED,
            validator.decide(sample(sequence = 2, elapsedNanos = 3_000_000_000), first, policy).status)
        assertEquals(SampleDecisionStatus.REJECTED_QUALITY_POLICY,
            validator.decide(sample(sequence = 2, elapsedNanos = 3_000_000_000, accuracy = 21.0), first, policy).status)
        assertEquals("sampling_interval", validator.decide(sample(sequence = 2, elapsedNanos = 1_500_000_000,
            accuracy = 5.0), first, policy).reason)
        assertEquals("speed_jump", validator.decide(sample(sequence = 2, latitude = 30.01,
            elapsedNanos = 3_000_000_000, accuracy = 5.0), first, policy).reason)
        assertEquals("device-probe-1", validator.decide(sample(sequence = 2, elapsedNanos = 3_000_000_000,
            accuracy = 5.0), first, policy).parameterVersion)
    }
}
