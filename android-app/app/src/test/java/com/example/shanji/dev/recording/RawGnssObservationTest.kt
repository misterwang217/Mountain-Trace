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
class RawGnssObservationTest {
    private fun clock() = GnssClock::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    private fun measurement() = GnssMeasurement::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    private fun set(target: Any, name: String, type: Class<*>, value: Any) {
        target.javaClass.getDeclaredMethod(name, type).apply { isAccessible = true }.invoke(target, value)
    }
    private fun event(clock: GnssClock, measurements: List<GnssMeasurement> = emptyList()): GnssMeasurementsEvent {
        val constructor = GnssMeasurementsEvent::class.java.declaredConstructors.first {
            it.parameterTypes.size == 2 && it.parameterTypes[0] == GnssClock::class.java
        }.apply { isAccessible = true }
        val source: Any = if (constructor.parameterTypes[1].isArray) measurements.toTypedArray() else measurements
        return constructor.newInstance(clock, source) as GnssMeasurementsEvent
    }
    private fun fact() = RawGnssObservationMeasurement(
        constellation = 1, svid = 1, state = 8, receivedSvTimeNanos = 100,
        receivedSvTimeUncertaintyNanos = 10, adrState = 1, multipathIndicator = 0,
        timeOffsetNanos = -1.0, cn0DbHz = 30.0, pseudorangeRateMetersPerSecond = -2.0,
        pseudorangeRateUncertaintyMetersPerSecond = 0.1, adrMeters = -5.0,
        adrUncertaintyMeters = 0.1,
    )
    private fun epoch(receipt: Long = 2_000_000_000, registration: Long = 7,
        elapsed: Long? = 1_000_000_000, discontinuity: Int = 0) = RawGnssObservationEpoch(
        receipt, registration, RawGnssObservationClock(
            timeNanos = 123, hardwareClockDiscontinuityCount = discontinuity, fullBiasNanos = -1_000_000_000,
            biasNanos = -0.5, biasUncertaintyNanos = 1.0, timeUncertaintyNanos = 1.0,
            elapsedRealtimeNanos = elapsed, elapsedRealtimeUncertaintyNanos = 1.0,
        ), listOf(fact()),
    )

    @Test fun api26CaptureCopiesLongPrecisionAndSignedValuesWithoutPlatformRetention() {
        val platformClock = clock()
        val exactTime = 9_007_199_254_740_993L
        val exactBias = -9_007_199_254_740_995L
        set(platformClock, "setTimeNanos", Long::class.javaPrimitiveType!!, exactTime)
        set(platformClock, "setFullBiasNanos", Long::class.javaPrimitiveType!!, exactBias)
        val platformMeasurement = measurement()
        set(platformMeasurement, "setTimeOffsetNanos", Double::class.javaPrimitiveType!!, -12.5)
        set(platformMeasurement, "setPseudorangeRateMetersPerSecond", Double::class.javaPrimitiveType!!, -20.0)
        set(platformMeasurement, "setAccumulatedDeltaRangeMeters", Double::class.javaPrimitiveType!!, -30.0)
        val copied = RawGnssObservation.capture(event(platformClock, listOf(platformMeasurement)), 7, 100)
        assertEquals(exactTime, copied.clock.timeNanos)
        assertEquals(exactBias, copied.clock.fullBiasNanos)
        assertEquals(-12.5, copied.measurements[0].timeOffsetNanos!!, 0.0)
        assertEquals(-20.0, copied.measurements[0].pseudorangeRateMetersPerSecond!!, 0.0)
        assertEquals(-30.0, copied.measurements[0].adrMeters!!, 0.0)
        assertNull(copied.clock.elapsedRealtimeNanos)
        assertNull(copied.clock.elapsedRealtimeUncertaintyNanos)
        assertNull(copied.measurements[0].carrierFrequencyHz)
        assertNull(copied.measurements[0].automaticGainControlDb)
        set(platformClock, "setTimeNanos", Long::class.javaPrimitiveType!!, 999L)
        set(platformMeasurement, "setTimeOffsetNanos", Double::class.javaPrimitiveType!!, 999.0)
        assertEquals(exactTime, copied.clock.timeNanos)
        assertEquals(-12.5, copied.measurements[0].timeOffsetNanos!!, 0.0)
    }

    @Test @Config(sdk = [29]) fun api29CapturePreservesElapsedTimestampAndItsUncertainty() {
        val platformClock = clock()
        set(platformClock, "setElapsedRealtimeNanos", Long::class.javaPrimitiveType!!, 9_007_199_254_740_993L)
        set(platformClock, "setElapsedRealtimeUncertaintyNanos", Double::class.javaPrimitiveType!!, 0.5)
        val copied = RawGnssObservation.capture(event(platformClock), 9, Long.MAX_VALUE)
        assertEquals(9_007_199_254_740_993L, copied.clock.elapsedRealtimeNanos)
        assertEquals(0.5, copied.clock.elapsedRealtimeUncertaintyNanos!!, 0.0)
    }

    @Test @Config(sdk = [28]) fun api28CodeTypeGuardNeverInvokesPlatformMethodsOrInfersFromL1() {
        assertNull(RawGnssObservation.captureCodeType(28,
            { error("must not call hasCodeType") }, { error("must not call getCodeType") }))
        val value = measurement()
        set(value, "setCarrierFrequencyHz", Float::class.javaPrimitiveType!!, 1_575_420_000f)
        assertNull(RawGnssObservation.capture(event(clock(), listOf(value)), 7, 100).measurements.single().codeType)
    }

    @Test @Config(sdk = [29]) fun api29CodeTypeCopiesReportedUnknownAndMissingWithoutNormalization() {
        for (code in listOf("C", "Unknown", "future-code", " C ")) {
            val value = measurement()
            set(value, "setCodeType", String::class.java, code)
            val copied = RawGnssObservation.capture(event(clock(), listOf(value)), 7, 100)
            assertEquals(code, copied.measurements.single().codeType)
            set(value, "setCodeType", String::class.java, "X")
            assertEquals(code, copied.measurements.single().codeType)
        }
        assertNull(RawGnssObservation.capture(event(clock(), listOf(measurement())), 7, 100).measurements.single().codeType)
    }

    @Test fun optionalCodeTypeFailuresAndUnsafeTextBecomeNullOnly() {
        assertNull(RawGnssObservation.captureCodeType(29, { false }, { error("unavailable") }))
        assertNull(RawGnssObservation.captureCodeType(29, { error("has failure") }, { "C" }))
        assertNull(RawGnssObservation.captureCodeType(29, { true }, { error("getter failure") }))
        for (code in listOf("", "C".repeat(65), "C\n", "é"))
            assertNull(RawGnssObservation.captureCodeType(29, { true }, { code }))
        assertEquals("X".repeat(64), RawGnssObservation.captureCodeType(29, { true }, { "X".repeat(64) }))
        val original = epoch()
        for (code in listOf(null, "C", "Unknown", "future-code")) {
            val altered = original.copy(measurements = listOf(fact().copy(codeType = code)))
            assertEquals(original, altered.copy(measurements = altered.measurements.map { it.copy(codeType = null) }))
            assertEquals(RawGnssObservation.timeQuality(original, 2_000_000_000),
                RawGnssObservation.timeQuality(altered, 2_000_000_000))
        }
    }

    @Test fun nonfinitePlatformValuesBecomeMissingAndCannotPassRequiredFieldChecks() {
        val platformClock = clock()
        set(platformClock, "setBiasNanos", Double::class.javaPrimitiveType!!, Double.NaN)
        val platformMeasurement = measurement()
        set(platformMeasurement, "setCn0DbHz", Double::class.javaPrimitiveType!!, Double.POSITIVE_INFINITY)
        set(platformMeasurement, "setPseudorangeRateMetersPerSecond", Double::class.javaPrimitiveType!!, Double.NaN)
        val copied = RawGnssObservation.capture(event(platformClock, listOf(platformMeasurement)), 7, 100)
        assertNull(copied.clock.biasNanos)
        assertNull(copied.measurements[0].cn0DbHz)
        assertNull(copied.measurements[0].pseudorangeRateMetersPerSecond)
        assertTrue(RawGnssTimeFlag.MEASUREMENT_FIELDS_MISSING_OR_INVALID in RawGnssObservation.timeQuality(copied, 100).flags)
    }

    @Test fun api26AutomaticGainControlAndCarrierFrequencyAreOptionalCopiedFields() {
        val value = measurement()
        set(value, "setCarrierFrequencyHz", Float::class.javaPrimitiveType!!, 1_575_420_000f)
        set(value, "setAutomaticGainControlLevelInDb", Double::class.javaPrimitiveType!!, -3.0)
        val copied = RawGnssObservation.capture(event(clock(), listOf(value)), 7, 100)
        assertEquals(1_575_420_000f.toDouble(), copied.measurements[0].carrierFrequencyHz!!, 0.0)
        assertEquals(-3.0, copied.measurements[0].automaticGainControlDb!!, 0.0)
    }

    @Test fun overLimitPlatformEventIsRejectedWholeAndExternalDtoIsFlaggedBoundedly() {
        val items = List(256) { measurement() }
        assertEquals(256, RawGnssObservation.capture(event(clock(), items), 7, 100).measurements.size)
        try {
            RawGnssObservation.capture(event(clock(), items + measurement()), 7, 100)
            fail("Expected entire event rejection")
        } catch (_: IllegalArgumentException) { }
        val tooMany = epoch().copy(measurements = List(257) { fact() })
        assertTrue(RawGnssTimeFlag.MEASUREMENT_LIMIT in RawGnssObservation.timeQuality(tooMany, 2_000_000_000).flags)
    }

    @Test fun receiptAgeAndMeasurementAgeAreIndependentLongValues() {
        val value = RawGnssObservation.timeQuality(epoch(receipt = 20_000_000_000, elapsed = 1_000_000_000), 20_000_000_000)
        assertEquals(0L, value.callbackAgeNanos)
        assertEquals(19_000_000_000L, value.measurementAgeNanos)
        assertTrue(RawGnssTimeFlag.MEASUREMENT_STALE in value.flags)
        assertFalse(RawGnssTimeFlag.CALLBACK_STALE in value.flags)
        val stale = RawGnssObservation.timeQuality(epoch(), 20_000_000_000)
        assertTrue(RawGnssTimeFlag.CALLBACK_STALE in stale.flags)
    }

    @Test fun negativeAndFutureMonotonicTimesAreExplicitAndNeverClampedToZero() {
        assertTrue(RawGnssTimeFlag.NEGATIVE_NOW in RawGnssObservation.timeQuality(epoch(), -1).flags)
        assertTrue(RawGnssTimeFlag.NEGATIVE_RECEIPT in RawGnssObservation.timeQuality(epoch(receipt = -1), 1).flags)
        val futureReceipt = RawGnssObservation.timeQuality(epoch(receipt = 3_000_000_000), 2_000_000_000)
        assertTrue(RawGnssTimeFlag.FUTURE_RECEIPT in futureReceipt.flags)
        assertNull(futureReceipt.callbackAgeNanos)
        val futureObservation = RawGnssObservation.timeQuality(epoch(elapsed = 3_000_000_000), 4_000_000_000)
        assertTrue(RawGnssTimeFlag.FUTURE_MEASUREMENT_TIME in futureObservation.flags)
        assertNull(futureObservation.measurementAgeNanos)
        val negativeObservation = RawGnssObservation.timeQuality(epoch(elapsed = -1), 2_000_000_000)
        assertTrue(RawGnssTimeFlag.NEGATIVE_MEASUREMENT_TIME in negativeObservation.flags)
        assertNull(negativeObservation.measurementAgeNanos)
    }

    @Test fun missingMeasurementClockNeverUsesReceiptAsObservationTime() {
        val source = epoch(elapsed = null)
        val value = RawGnssObservation.timeQuality(source, 2_000_000_000)
        assertNull(value.measurementAgeNanos)
        assertTrue(RawGnssTimeFlag.MEASUREMENT_TIME_UNAVAILABLE in value.flags)
        val missing = source.copy(clock = source.clock.copy(fullBiasNanos = null, elapsedRealtimeUncertaintyNanos = null))
        val flags = RawGnssObservation.timeQuality(missing, 2_000_000_000).flags
        assertTrue(RawGnssTimeFlag.FULL_BIAS_MISSING in flags)
        assertTrue(RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_UNAVAILABLE in flags)
    }

    @Test fun invalidExternalDtoUncertaintyAndNonfiniteValuesDoNotBecomeSolveReadiness() {
        val source = epoch()
        for (uncertainty in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val altered = source.copy(clock = source.clock.copy(elapsedRealtimeUncertaintyNanos = uncertainty))
            assertTrue(RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_INVALID in RawGnssObservation.timeQuality(altered, 2_000_000_000).flags)
        }
        val bad = source.copy(measurements = listOf(fact().copy(adrMeters = Double.NaN, automaticGainControlDb = Double.POSITIVE_INFINITY)))
        assertTrue(RawGnssTimeFlag.MEASUREMENT_FIELDS_MISSING_OR_INVALID in RawGnssObservation.timeQuality(bad, 2_000_000_000).flags)
    }

    @Test fun ageLimitIsInclusiveAndUncertaintyMayExceedTheBudget() {
        val source = epoch(receipt = 10_000_000_000, elapsed = 0).let {
            it.copy(clock = it.clock.copy(elapsedRealtimeUncertaintyNanos = 0.0))
        }
        val exact = RawGnssObservation.timeQuality(source, 10_000_000_000)
        assertFalse(RawGnssTimeFlag.MEASUREMENT_STALE in exact.flags)
        assertFalse(RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_EXCEEDS_AGE_BUDGET in exact.flags)
        val uncertain = source.copy(clock = source.clock.copy(elapsedRealtimeUncertaintyNanos = 1.0))
        assertTrue(RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_EXCEEDS_AGE_BUDGET in RawGnssObservation.timeQuality(uncertain, 10_000_000_000).flags)
    }

    @Test fun hardwareClockDiscontinuityStartsANewClockChain() {
        val previous = epoch(elapsed = 2_000_000_000)
        val changed = epoch(receipt = 4_000_000_000, elapsed = 1_000_000_000, discontinuity = 1)
        val quality = RawGnssObservation.timeQuality(changed, 4_000_000_000, previous)
        assertEquals(true, quality.clockDiscontinuityChanged)
        assertTrue(RawGnssTimeFlag.CLOCK_DISCONTINUITY_CHANGED in quality.flags)
        assertFalse(RawGnssTimeFlag.MEASUREMENT_ORDER_INVALID in quality.flags)
        val unchanged = changed.copy(clock = changed.clock.copy(hardwareClockDiscontinuityCount = 0))
        assertTrue(RawGnssTimeFlag.MEASUREMENT_ORDER_INVALID in RawGnssObservation.timeQuality(unchanged, 4_000_000_000, previous).flags)
    }

    @Test fun differentGenerationNeverComparesClockOrAdrAgainstOldEpoch() {
        val previous = epoch(receipt = 9_000_000_000, elapsed = 8_000_000_000)
        val current = epoch(registration = 8, discontinuity = 9).copy(
            measurements = listOf(fact().copy(adrMeters = -1_000_000.0)))
        val quality = RawGnssObservation.timeQuality(current, 2_000_000_000, previous)
        assertFalse(quality.previousEpochComparable)
        assertNull(quality.clockDiscontinuityChanged)
        assertTrue(RawGnssTimeFlag.REGISTRATION_CHANGED in quality.flags)
        assertFalse(RawGnssTimeFlag.CALLBACK_ORDER_INVALID in quality.flags)
        assertFalse(RawGnssTimeFlag.MEASUREMENT_ORDER_INVALID in quality.flags)
    }

    @Test fun absentPreviousClockUnknownSatelliteStateAndEmptyMeasurementsStayExplicit() {
        val source = epoch()
        assertNull(RawGnssObservation.timeQuality(source, 2_000_000_000).clockDiscontinuityChanged)
        val unknown = source.copy(measurements = listOf(fact().copy(state = 0, receivedSvTimeNanos = -1)))
        assertTrue(RawGnssTimeFlag.SATELLITE_TIME_OR_STATE_INVALID in RawGnssObservation.timeQuality(unknown, 2_000_000_000).flags)
        assertTrue(RawGnssTimeFlag.MEASUREMENTS_EMPTY in RawGnssObservation.timeQuality(source.copy(measurements = emptyList()), 2_000_000_000).flags)
    }
}
