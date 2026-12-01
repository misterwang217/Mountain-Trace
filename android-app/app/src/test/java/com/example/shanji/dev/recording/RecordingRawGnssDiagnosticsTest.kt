package com.example.shanji.dev.recording

import android.location.GnssClock
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class RecordingRawGnssDiagnosticsTest {
    private fun event(clock: GnssClock? = null): GnssMeasurementsEvent {
        val actualClock = clock ?: GnssClock::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val constructor = GnssMeasurementsEvent::class.java.declaredConstructors.first {
            it.parameterTypes.size == 2 && it.parameterTypes[0] == GnssClock::class.java
        }.apply { isAccessible = true }
        val second: Any = if (constructor.parameterTypes[1].isArray) emptyArray<GnssMeasurement>() else emptyList<GnssMeasurement>()
        return constructor.newInstance(actualClock, second) as GnssMeasurementsEvent
    }
    private fun summarize(fact: RawGnssEventFact, receipt: Long = 2_000_000_000L, prior: Int? = null) =
        RawGnssFacts.summarize(fact, receipt, 7, prior)

    @Test fun unknownFieldsRemainUnknownAndEmptyEventDoesNotCertifyHardware() {
        val value = summarize(RawGnssEventFact())
        assertEquals("available", value.state)
        assertEquals(0, value.measurementCount)
        assertNull(value.clockFieldAvailableCount)
        assertNull(value.clockElapsedRealtimeNanos)
        assertNull(value.clockObservationAgeMs)
        assertNull(value.adrValidRatio)
        assertNull(value.hardwareClockDiscontinuityChanged)
    }

    @Test fun runtimeClockOptionalFieldsAreValidatedWithoutUtcAssociation() {
        val value = summarize(RawGnssEventFact(RawGnssClockFact(timeNanos = 100, fullBiasNanos = -10,
            biasNanos = 0.5, biasUncertaintyNanos = 0.1, driftNanosPerSecond = -0.5,
            driftUncertaintyNanosPerSecond = 0.2, timeUncertaintyNanos = 1.0,
            elapsedRealtimeNanos = 1_500_000_000, elapsedRealtimeUncertaintyNanos = 100.0,
            hardwareClockDiscontinuityCount = 3)), prior = 2)
        assertEquals(7, value.clockFieldAvailableCount)
        assertEquals(500L, value.clockObservationAgeMs)
        assertEquals(100.0, value.clockElapsedRealtimeUncertaintyNanos!!, 0.0)
        assertEquals(true, value.hardwareClockDiscontinuityChanged)
        assertEquals(false, summarize(RawGnssEventFact(RawGnssClockFact(hardwareClockDiscontinuityCount = 3)),
            prior = 3).hardwareClockDiscontinuityChanged)
    }

    @Test fun futureNegativeAndNonfiniteClockFieldsNeverInventAgeOrAvailability() {
        val value = summarize(RawGnssEventFact(RawGnssClockFact(timeNanos = -1,
            fullBiasNanos = Long.MIN_VALUE, biasNanos = Double.NaN,
            biasUncertaintyNanos = -1.0, driftNanosPerSecond = Double.POSITIVE_INFINITY,
            driftUncertaintyNanosPerSecond = -1.0, timeUncertaintyNanos = Double.NaN,
            elapsedRealtimeNanos = 3_000_000_000, elapsedRealtimeUncertaintyNanos = 10.0,
            hardwareClockDiscontinuityCount = -1)))
        assertEquals(0, value.clockFieldAvailableCount)
        assertNull(value.clockElapsedRealtimeNanos)
        assertNull(value.clockObservationAgeMs)
        assertNull(value.clockElapsedRealtimeUncertaintyNanos)
        assertNull(value.hardwareClockDiscontinuityCount)
        assertEquals("invalid_event", summarize(RawGnssEventFact(), -1).state)
    }

    @Test fun multifrequencyRequiresSameSatelliteAndConstellationAndFiniteFrequency() {
        val facts = listOf(
            RawGnssMeasurementFact(1, 1, 1_575_420_000.0),
            RawGnssMeasurementFact(1, 1, 1_176_450_000.0),
            RawGnssMeasurementFact(1, 1, 1_575_420_000.0),
            RawGnssMeasurementFact(1, 2, 1_575_420_000.0),
            RawGnssMeasurementFact(6, 2, 1_176_450_000.0),
            RawGnssMeasurementFact(0, 1, 1_176_450_000.0),
            RawGnssMeasurementFact(1, 0, 1_176_450_000.0),
            RawGnssMeasurementFact(1, 1, Double.NaN),
            RawGnssMeasurementFact(1, 1, -1.0),
        )
        val value = summarize(RawGnssEventFact(measurements = facts))
        assertEquals(7, value.carrierFrequencyAvailableCount)
        assertEquals(1, value.sameSatelliteMultiFrequencyCount)
        assertEquals(0, summarize(RawGnssEventFact(measurements = facts.subList(3, 5))).sameSatelliteMultiFrequencyCount)
    }

    @Test fun frequencyJitterIsNotMultibandButSeparatedSameSatelliteFrequenciesAreEvidence() {
        val base = RawGnssMeasurementFact(1, 7, 1_575_420_000.0)
        val jitter = listOf(base, base.copy(carrierFrequencyHz = 1_575_420_128.0))
        assertEquals(0, summarize(RawGnssEventFact(measurements = jitter)).sameSatelliteMultiFrequencyCount)
        val boundary = listOf(base, base.copy(carrierFrequencyHz = 1_576_420_000.0))
        assertEquals(1, summarize(RawGnssEventFact(measurements = boundary)).sameSatelliteMultiFrequencyCount)
        val below = listOf(base, base.copy(carrierFrequencyHz = 1_576_419_999.0))
        assertEquals(0, summarize(RawGnssEventFact(measurements = below)).sameSatelliteMultiFrequencyCount)
    }

    @Test fun unresolvedReportedHalfCycleIsNotUsableSingleEpochAdr() {
        val base = RawGnssMeasurementFact(adrState = 1, adrMeters = 2.0, adrUncertaintyMeters = 0.1)
        val facts = listOf(base.copy(adrState = 17), base.copy(adrState = 25), base)
        val value = summarize(RawGnssEventFact(measurements = facts))
        assertEquals(1.0, value.adrValidRatio!!, 0.0)
        assertEquals(2.0 / 3, value.adrUsableRatio!!, 0.0)
    }
    @Test fun adrBitmasksDistinguishValidResetSlipAndUsableValues() {
        val facts = listOf(
            RawGnssMeasurementFact(adrState = 1, adrMeters = 2.0, adrUncertaintyMeters = 0.1),
            RawGnssMeasurementFact(adrState = 3, adrMeters = 2.0, adrUncertaintyMeters = 0.1),
            RawGnssMeasurementFact(adrState = 5, adrMeters = 2.0, adrUncertaintyMeters = 0.1),
            RawGnssMeasurementFact(adrState = 1, adrMeters = Double.NaN, adrUncertaintyMeters = 0.1),
            RawGnssMeasurementFact(adrState = 0), RawGnssMeasurementFact(adrState = 32),
        )
        val value = summarize(RawGnssEventFact(measurements = facts))
        assertEquals(4, value.adrStateAvailableCount)
        assertEquals(1.0, value.adrValidRatio!!, 0.0)
        assertEquals(0.25, value.adrResetRatio!!, 0.0)
        assertEquals(0.25, value.adrCycleSlipRatio!!, 0.0)
        assertEquals(0.25, value.adrUsableRatio!!, 0.0)
        assertNull(summarize(RawGnssEventFact(measurements = listOf(RawGnssMeasurementFact(adrState = 0)))).adrUsableRatio)
    }

    @Test fun rateAndSatelliteTimeNeedValidUncertainty() {
        val facts = listOf(
            RawGnssMeasurementFact(pseudorangeRateMetersPerSecond = -100.0,
                pseudorangeRateUncertaintyMetersPerSecond = 0.0,
                receivedSatelliteTimeNanos = 10, receivedSatelliteTimeUncertaintyNanos = 1),
            RawGnssMeasurementFact(pseudorangeRateMetersPerSecond = Double.NaN,
                pseudorangeRateUncertaintyMetersPerSecond = 1.0, receivedSatelliteTimeNanos = -1),
            RawGnssMeasurementFact(pseudorangeRateMetersPerSecond = 1.0,
                pseudorangeRateUncertaintyMetersPerSecond = -1.0, receivedSatelliteTimeNanos = 0,
                receivedSatelliteTimeUncertaintyNanos = -1),
        )
        val value = summarize(RawGnssEventFact(measurements = facts))
        assertEquals(1, value.pseudorangeRateAvailableCount)
        assertEquals(1, value.receivedSatelliteTimeAvailableCount)
    }

    @Test fun eventResourceLimitFailsClosedRatherThanTruncating() {
        assertEquals(256, summarize(RawGnssEventFact(measurements = List(256) { RawGnssMeasurementFact() })).measurementCount)
        val tooMany = summarize(RawGnssEventFact(measurements = List(257) { RawGnssMeasurementFact() }))
        assertEquals("measurement_limit", tooMany.state)
        assertNull(tooMany.measurementCount)
        assertNull(tooMany.carrierFrequencyAvailableCount)
    }

    @Test fun oldCallbacksNeverSurviveRestartStopOrFailedRegistration() {
        val callbacks = mutableListOf<GnssMeasurementsEvent.Callback>()
        val removed = mutableListOf<GnssMeasurementsEvent.Callback>()
        var receipt = 100L
        var fact = RawGnssEventFact(RawGnssClockFact(hardwareClockDiscontinuityCount = 1))
        val monitor = RecordingRawGnssDiagnostics({ callbacks += it; true }, { removed += it },
            { receipt }, { fact })
        monitor.start(7)
        callbacks[0].onGnssMeasurementsReceived(event())
        assertEquals("available", monitor.snapshot(receipt).state)
        fact = RawGnssEventFact(RawGnssClockFact(hardwareClockDiscontinuityCount = 2))
        receipt++
        callbacks[0].onGnssMeasurementsReceived(event())
        assertEquals(true, monitor.snapshot(receipt).hardwareClockDiscontinuityChanged)
        monitor.start(8)
        assertEquals(listOf(callbacks[0]), removed)
        callbacks[0].onGnssMeasurementsReceived(event())
        assertEquals("waiting", monitor.snapshot(receipt).state)
        callbacks[1].onGnssMeasurementsReceived(event())
        assertEquals(8L, monitor.snapshot(receipt).generation)
        assertNull(monitor.snapshot(receipt).hardwareClockDiscontinuityChanged)
        monitor.stop()
        callbacks[1].onGnssMeasurementsReceived(event())
        assertEquals("inactive", monitor.snapshot(receipt).state)
    }

    @Test fun receiptAgeBoundsClearStaleSummaryAndNeverUseFutureReceipt() {
        var callback: GnssMeasurementsEvent.Callback? = null
        val monitor = RecordingRawGnssDiagnostics({ callback = it; true }, {}, { 10L }, { RawGnssEventFact() })
        monitor.start()
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals(10_000L, monitor.snapshot(10_000_000_010L).deliveryAgeMs)
        assertEquals("stale", monitor.snapshot(10_000_000_011L).state)
        assertEquals("stale", monitor.snapshot(9).state)
        assertNull(monitor.snapshot(10_000_000_011L).measurementCount)
    }

    @Test fun failedRegistrationAndUnregisterAndSinkCannotAffectRecording() {
        var callback: GnssMeasurementsEvent.Callback? = null
        val monitor = RecordingRawGnssDiagnostics({ callback = it; throw SecurityException() },
            { throw IllegalStateException() }, { 0L }, { RawGnssEventFact() },
            { throw IllegalStateException("sink failure") })
        monitor.start(1)
        assertEquals("registration_failed", monitor.snapshot(0).state)
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals("registration_failed", monitor.snapshot(0).state)
        monitor.stop()
        val rejected = RecordingRawGnssDiagnostics({ false }, {}, { 0L })
        rejected.start()
        assertEquals("registration_failed", rejected.snapshot(0).state)
    }

    @Test fun synchronousRegistrationCallbackHasIdentityAndEventSinkWithoutLocation() {
        val delivered = mutableListOf<RawGnssDiagnosticSnapshot>()
        val monitor = RecordingRawGnssDiagnostics({ it.onGnssMeasurementsReceived(event()); true }, {},
            { 0L }, { RawGnssEventFact() }, { delivered += it })
        monitor.start(9)
        assertEquals(listOf("waiting", "available"), delivered.map { it.state })
        assertEquals("available", monitor.snapshot(0).state)
        assertEquals(9L, delivered.last().generation)
    }

    @Test fun converterFailureAndBrokenClockBecomeUnknownDiagnosticStates() {
        var callback: GnssMeasurementsEvent.Callback? = null
        val broken = RecordingRawGnssDiagnostics({ callback = it; true }, {}, { 0L },
            { throw IllegalArgumentException("private platform message") })
        broken.start()
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals("read_failed", broken.snapshot(0).state)
        assertNull(broken.snapshot(0).measurementCount)
        val brokenClock = RecordingRawGnssDiagnostics({ callback = it; true }, {}, { throw IllegalStateException() })
        brokenClock.start()
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals("read_failed", brokenClock.snapshot(0).state)
    }

    @Test fun rawEventHookIsBoundToSameEventReceiptAndRegistrationAndIgnoresOldCallbacks() {
        val callbacks = mutableListOf<GnssMeasurementsEvent.Callback>()
        val received = mutableListOf<Triple<GnssMeasurementsEvent, Long, Long>>()
        val monitor = RecordingRawGnssDiagnostics(register = { callbacks += it; true }, unregister = {},
            now = { 100L }, eventFacts = { RawGnssEventFact() },
            onRawEvent = { event, generation, receipt -> received += Triple(event, generation, receipt) })
        monitor.start(1)
        val raw = event()
        callbacks[0].onGnssMeasurementsReceived(raw)
        assertSame(raw, received[0].first)
        assertEquals(1L, received[0].second); assertEquals(100L, received[0].third)
        monitor.start(3)
        callbacks[0].onGnssMeasurementsReceived(raw)
        assertEquals(1, received.size)
        callbacks[1].onGnssMeasurementsReceived(raw)
        assertEquals(3L, received[1].second)
        monitor.stop()
        callbacks[1].onGnssMeasurementsReceived(raw)
        assertEquals(2, received.size)
    }
    @Test fun brokenRawHookCannotPreventExistingCapabilitySummary() {
        var callback: GnssMeasurementsEvent.Callback? = null
        val monitor = RecordingRawGnssDiagnostics(register = { callback = it; true }, unregister = {},
            now = { 100L }, eventFacts = { RawGnssEventFact() },
            onRawEvent = { _, _, _ -> throw IllegalStateException("archive failed") })
        monitor.start(1)
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals("available", monitor.snapshot(100).state)
    }
    @Test fun unknownOrNegativeReceiptNeverEntersRawArchiveHook() {
        var callback: GnssMeasurementsEvent.Callback? = null
        var attempts = 0
        var receipt = -1L
        val monitor = RecordingRawGnssDiagnostics(register = { callback = it; true }, unregister = {},
            now = { receipt }, eventFacts = { RawGnssEventFact() }, onRawEvent = { _, _, _ -> attempts++ })
        monitor.start(1)
        callback!!.onGnssMeasurementsReceived(event())
        receipt = 100L
        callback!!.onGnssMeasurementsReceived(event())
        assertEquals(1, attempts)
    }
    @Test fun api26AdapterNeverRequiresElapsedRealtimeClockFields() {
        val fact = RawGnssFacts.capture(event())
        assertNull(fact.clock!!.elapsedRealtimeNanos)
        assertNull(fact.clock.elapsedRealtimeUncertaintyNanos)
        assertTrue(fact.measurements.isEmpty())
    }

    @Test @Config(sdk = [29]) fun api29AdapterPreservesOptionalElapsedClockFields() {
        val clock = GnssClock::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        GnssClock::class.java.getDeclaredMethod("setElapsedRealtimeNanos", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(clock, 1_000_000_000L)
        GnssClock::class.java.getDeclaredMethod("setElapsedRealtimeUncertaintyNanos", Double::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(clock, 100.0)
        val fact = RawGnssFacts.capture(event(clock))
        assertEquals(1_000_000_000L, fact.clock!!.elapsedRealtimeNanos)
        assertEquals(100.0, fact.clock.elapsedRealtimeUncertaintyNanos!!, 0.0)
    }
}
