package com.example.shanji.dev.recording

import android.location.GnssMeasurementsEvent
import android.os.Build

/** One transient runtime epoch; no receiver position, derived pseudorange or solve-readiness claim. */
internal data class RawGnssObservationEpoch(
    val receivedAtElapsedNanos: Long,
    val registration: Long,
    val clock: RawGnssObservationClock,
    val measurements: List<RawGnssObservationMeasurement>,
)

internal data class RawGnssObservationClock(
    val timeNanos: Long,
    val hardwareClockDiscontinuityCount: Int,
    val fullBiasNanos: Long? = null,
    val biasNanos: Double? = null,
    val biasUncertaintyNanos: Double? = null,
    val driftNanosPerSecond: Double? = null,
    val driftUncertaintyNanosPerSecond: Double? = null,
    val timeUncertaintyNanos: Double? = null,
    val elapsedRealtimeNanos: Long? = null,
    val elapsedRealtimeUncertaintyNanos: Double? = null,
)

internal data class RawGnssObservationMeasurement(
    val constellation: Int,
    val svid: Int,
    val state: Int,
    val receivedSvTimeNanos: Long,
    val receivedSvTimeUncertaintyNanos: Long,
    val adrState: Int,
    val multipathIndicator: Int,
    val timeOffsetNanos: Double? = null,
    val cn0DbHz: Double? = null,
    val pseudorangeRateMetersPerSecond: Double? = null,
    val pseudorangeRateUncertaintyMetersPerSecond: Double? = null,
    val adrMeters: Double? = null,
    val adrUncertaintyMeters: Double? = null,
    val carrierFrequencyHz: Double? = null,
    val automaticGainControlDb: Double? = null,
    val codeType: String? = null,
)

internal enum class RawGnssTimeFlag {
    INVALID_REGISTRATION, NEGATIVE_NOW, NEGATIVE_RECEIPT, FUTURE_RECEIPT, CALLBACK_STALE,
    MEASUREMENT_TIME_UNAVAILABLE, NEGATIVE_MEASUREMENT_TIME, FUTURE_MEASUREMENT_TIME,
    MEASUREMENT_STALE, MEASUREMENT_TIME_UNCERTAINTY_UNAVAILABLE,
    MEASUREMENT_TIME_UNCERTAINTY_INVALID, MEASUREMENT_TIME_UNCERTAINTY_EXCEEDS_AGE_BUDGET,
    FULL_BIAS_MISSING, GNSS_CLOCK_TIME_INVALID, CLOCK_FIELDS_INVALID,
    CLOCK_UNCERTAINTY_UNAVAILABLE, CLOCK_DISCONTINUITY_COUNT_INVALID, CLOCK_DISCONTINUITY_CHANGED,
    REGISTRATION_CHANGED, CALLBACK_ORDER_INVALID, MEASUREMENT_ORDER_INVALID,
    MEASUREMENT_LIMIT, MEASUREMENTS_EMPTY, MEASUREMENT_FIELDS_MISSING_OR_INVALID,
    SATELLITE_TIME_OR_STATE_INVALID,
}

internal data class RawGnssObservationTimeQuality(
    val flags: Set<RawGnssTimeFlag>,
    val callbackAgeNanos: Long?,
    val measurementAgeNanos: Long?,
    val clockDiscontinuityChanged: Boolean?,
    val previousEpochComparable: Boolean,
)

/** Input-contract checks only. Independent ephemeris/corrections and a solver remain absent. */
internal object RawGnssObservation {
    const val MAX_MEASUREMENTS = 256
    const val MAX_AGE_NANOS = 10_000_000_000L
    // Preserve reported text verbatim; never infer a signal from frequency or unknown text.
    fun boundedCodeType(value: String?): String? = value?.takeIf {
        it.length in 1..64 && it.all { character -> character.code in 0x20..0x7e }
    }

    internal fun captureCodeType(sdk: Int, hasCodeType: () -> Boolean, getCodeType: () -> String): String? {
        if (sdk < 29) return null
        return runCatching { if (hasCodeType()) boundedCodeType(getCodeType()) else null }.getOrNull()
    }

    private fun finite(value: Double?) = value?.takeIf { it.isFinite() }
    private fun validUncertainty(value: Double?) = value != null && value.isFinite() && value >= 0.0

    fun capture(event: GnssMeasurementsEvent, registration: Long, receivedAtElapsedNanos: Long): RawGnssObservationEpoch {
        val source = event.measurements
        require(source.size <= MAX_MEASUREMENTS) { "raw_gnss_measurement_limit" }
        val clock = event.clock
        return RawGnssObservationEpoch(
            receivedAtElapsedNanos, registration,
            RawGnssObservationClock(
                timeNanos = clock.timeNanos,
                hardwareClockDiscontinuityCount = clock.hardwareClockDiscontinuityCount,
                fullBiasNanos = if (clock.hasFullBiasNanos()) clock.fullBiasNanos else null,
                biasNanos = if (clock.hasBiasNanos()) finite(clock.biasNanos) else null,
                biasUncertaintyNanos = if (clock.hasBiasUncertaintyNanos()) finite(clock.biasUncertaintyNanos) else null,
                driftNanosPerSecond = if (clock.hasDriftNanosPerSecond()) finite(clock.driftNanosPerSecond) else null,
                driftUncertaintyNanosPerSecond = if (clock.hasDriftUncertaintyNanosPerSecond()) finite(clock.driftUncertaintyNanosPerSecond) else null,
                timeUncertaintyNanos = if (clock.hasTimeUncertaintyNanos()) finite(clock.timeUncertaintyNanos) else null,
                elapsedRealtimeNanos = if (Build.VERSION.SDK_INT >= 29 && clock.hasElapsedRealtimeNanos()) clock.elapsedRealtimeNanos else null,
                elapsedRealtimeUncertaintyNanos = if (Build.VERSION.SDK_INT >= 29 && clock.hasElapsedRealtimeUncertaintyNanos())
                    finite(clock.elapsedRealtimeUncertaintyNanos) else null,
            ),
            source.map {
                RawGnssObservationMeasurement(
                    constellation = it.constellationType, svid = it.svid, state = it.state,
                    receivedSvTimeNanos = it.receivedSvTimeNanos,
                    receivedSvTimeUncertaintyNanos = it.receivedSvTimeUncertaintyNanos,
                    adrState = it.accumulatedDeltaRangeState, multipathIndicator = it.multipathIndicator,
                    timeOffsetNanos = finite(it.timeOffsetNanos), cn0DbHz = finite(it.cn0DbHz),
                    pseudorangeRateMetersPerSecond = finite(it.pseudorangeRateMetersPerSecond),
                    pseudorangeRateUncertaintyMetersPerSecond = finite(it.pseudorangeRateUncertaintyMetersPerSecond),
                    adrMeters = finite(it.accumulatedDeltaRangeMeters),
                    adrUncertaintyMeters = finite(it.accumulatedDeltaRangeUncertaintyMeters),
                    carrierFrequencyHz = if (it.hasCarrierFrequencyHz()) finite(it.carrierFrequencyHz.toDouble()) else null,
                    automaticGainControlDb = if (it.hasAutomaticGainControlLevelDb()) finite(it.automaticGainControlLevelDb) else null,
                    codeType = if (Build.VERSION.SDK_INT >= 29)
                        captureCodeType(Build.VERSION.SDK_INT, { it.hasCodeType() }, { it.codeType }) else null,
                )
            },
        )
    }

    fun timeQuality(
        epoch: RawGnssObservationEpoch,
        nowElapsedNanos: Long,
        previousEpoch: RawGnssObservationEpoch? = null,
    ): RawGnssObservationTimeQuality {
        val flags = linkedSetOf<RawGnssTimeFlag>()
        val clock = epoch.clock
        if (epoch.registration < 0) flags += RawGnssTimeFlag.INVALID_REGISTRATION
        if (nowElapsedNanos < 0) flags += RawGnssTimeFlag.NEGATIVE_NOW
        if (epoch.receivedAtElapsedNanos < 0) flags += RawGnssTimeFlag.NEGATIVE_RECEIPT
        val callbackAge = if (nowElapsedNanos >= 0 && epoch.receivedAtElapsedNanos >= 0) {
            if (epoch.receivedAtElapsedNanos > nowElapsedNanos) {
                flags += RawGnssTimeFlag.FUTURE_RECEIPT
                null
            } else (nowElapsedNanos - epoch.receivedAtElapsedNanos).also {
                if (it > MAX_AGE_NANOS) flags += RawGnssTimeFlag.CALLBACK_STALE
            }
        } else null
        val observed = clock.elapsedRealtimeNanos
        val measurementAge = when {
            observed == null -> { flags += RawGnssTimeFlag.MEASUREMENT_TIME_UNAVAILABLE; null }
            observed < 0 -> { flags += RawGnssTimeFlag.NEGATIVE_MEASUREMENT_TIME; null }
            nowElapsedNanos < 0 -> null
            observed > nowElapsedNanos || epoch.receivedAtElapsedNanos >= 0 && observed > epoch.receivedAtElapsedNanos -> {
                flags += RawGnssTimeFlag.FUTURE_MEASUREMENT_TIME; null
            }
            else -> (nowElapsedNanos - observed).also {
                if (it > MAX_AGE_NANOS) flags += RawGnssTimeFlag.MEASUREMENT_STALE
            }
        }
        val elapsedUncertainty = clock.elapsedRealtimeUncertaintyNanos
        when {
            elapsedUncertainty == null -> flags += RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_UNAVAILABLE
            !validUncertainty(elapsedUncertainty) -> flags += RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_INVALID
            measurementAge != null && measurementAge.toDouble() + elapsedUncertainty > MAX_AGE_NANOS.toDouble() ->
                flags += RawGnssTimeFlag.MEASUREMENT_TIME_UNCERTAINTY_EXCEEDS_AGE_BUDGET
        }
        if (clock.fullBiasNanos == null) flags += RawGnssTimeFlag.FULL_BIAS_MISSING
        if (clock.timeNanos < 0) flags += RawGnssTimeFlag.GNSS_CLOCK_TIME_INVALID
        if (listOf(clock.biasNanos, clock.driftNanosPerSecond).any { it != null && !it.isFinite() } ||
            listOf(clock.biasUncertaintyNanos, clock.driftUncertaintyNanosPerSecond, clock.timeUncertaintyNanos)
                .any { it != null && !validUncertainty(it) }) flags += RawGnssTimeFlag.CLOCK_FIELDS_INVALID
        if (clock.biasUncertaintyNanos == null || clock.timeUncertaintyNanos == null)
            flags += RawGnssTimeFlag.CLOCK_UNCERTAINTY_UNAVAILABLE
        if (clock.hardwareClockDiscontinuityCount < 0) flags += RawGnssTimeFlag.CLOCK_DISCONTINUITY_COUNT_INVALID

        val sameRegistration = previousEpoch != null && epoch.registration >= 0 && previousEpoch.registration == epoch.registration
        if (previousEpoch != null && !sameRegistration) flags += RawGnssTimeFlag.REGISTRATION_CHANGED
        var changed: Boolean? = null
        if (sameRegistration) {
            val previous = checkNotNull(previousEpoch)
            if (epoch.receivedAtElapsedNanos <= previous.receivedAtElapsedNanos)
                flags += RawGnssTimeFlag.CALLBACK_ORDER_INVALID
            if (clock.hardwareClockDiscontinuityCount >= 0 && previous.clock.hardwareClockDiscontinuityCount >= 0) {
                changed = clock.hardwareClockDiscontinuityCount != previous.clock.hardwareClockDiscontinuityCount
                if (changed) flags += RawGnssTimeFlag.CLOCK_DISCONTINUITY_CHANGED
            }
            // A discontinuity starts a new clock chain; neither this method nor capture compares ADR.
            if (changed == false && observed != null && observed >= 0 &&
                previous.clock.elapsedRealtimeNanos?.let { it >= 0 && observed <= it } == true)
                flags += RawGnssTimeFlag.MEASUREMENT_ORDER_INVALID
        }
        if (epoch.measurements.size > MAX_MEASUREMENTS) flags += RawGnssTimeFlag.MEASUREMENT_LIMIT
        else {
            if (epoch.measurements.isEmpty()) flags += RawGnssTimeFlag.MEASUREMENTS_EMPTY
            for (measurement in epoch.measurements) {
                if (finite(measurement.timeOffsetNanos) == null || finite(measurement.cn0DbHz)?.let { it >= 0 } != true ||
                    finite(measurement.pseudorangeRateMetersPerSecond) == null ||
                    !validUncertainty(measurement.pseudorangeRateUncertaintyMetersPerSecond) ||
                    finite(measurement.adrMeters) == null || !validUncertainty(measurement.adrUncertaintyMeters) ||
                    measurement.carrierFrequencyHz?.let { !it.isFinite() || it <= 0 } == true ||
                    measurement.automaticGainControlDb?.isFinite() == false)
                    flags += RawGnssTimeFlag.MEASUREMENT_FIELDS_MISSING_OR_INVALID
                if (measurement.state == 0 || measurement.receivedSvTimeNanos < 0 ||
                    measurement.receivedSvTimeUncertaintyNanos < 0)
                    flags += RawGnssTimeFlag.SATELLITE_TIME_OR_STATE_INVALID
            }
        }
        return RawGnssObservationTimeQuality(flags.toSet(), callbackAge, measurementAge, changed, sameRegistration)
    }
}
