package com.example.shanji.dev.recording

import android.location.GnssMeasurementsEvent
import android.os.Build

/** Runtime facts only: no model/specification expectations or position coordinates. */
internal data class RawGnssClockFact(
    val timeNanos: Long? = null,
    val fullBiasNanos: Long? = null,
    val biasNanos: Double? = null,
    val biasUncertaintyNanos: Double? = null,
    val driftNanosPerSecond: Double? = null,
    val driftUncertaintyNanosPerSecond: Double? = null,
    val timeUncertaintyNanos: Double? = null,
    val elapsedRealtimeNanos: Long? = null,
    val elapsedRealtimeUncertaintyNanos: Double? = null,
    val hardwareClockDiscontinuityCount: Int? = null,
)

internal data class RawGnssMeasurementFact(
    val constellation: Int? = null,
    val svid: Int? = null,
    val carrierFrequencyHz: Double? = null,
    val adrState: Int? = null,
    val adrMeters: Double? = null,
    val adrUncertaintyMeters: Double? = null,
    val pseudorangeRateMetersPerSecond: Double? = null,
    val pseudorangeRateUncertaintyMetersPerSecond: Double? = null,
    val receivedSatelliteTimeNanos: Long? = null,
    val receivedSatelliteTimeUncertaintyNanos: Long? = null,
)

internal data class RawGnssEventFact(
    val clock: RawGnssClockFact? = null,
    val measurements: List<RawGnssMeasurementFact> = emptyList(),
)

internal data class RawGnssDiagnosticSnapshot(
    val state: String,
    val generation: Long? = null,
    val receivedAtElapsedNanos: Long? = null,
    val deliveryAgeMs: Long? = null,
    val measurementCount: Int? = null,
    val clockElapsedRealtimeNanos: Long? = null,
    val clockElapsedRealtimeUncertaintyNanos: Double? = null,
    val clockObservationAgeMs: Long? = null,
    val clockFieldAvailableCount: Int? = null,
    val hardwareClockDiscontinuityCount: Int? = null,
    val hardwareClockDiscontinuityChanged: Boolean? = null,
    val carrierFrequencyAvailableCount: Int? = null,
    val sameSatelliteMultiFrequencyCount: Int? = null,
    val adrStateAvailableCount: Int? = null,
    val adrValidRatio: Double? = null,
    val adrResetRatio: Double? = null,
    val adrCycleSlipRatio: Double? = null,
    val adrUsableRatio: Double? = null,
    val pseudorangeRateAvailableCount: Int? = null,
    val receivedSatelliteTimeAvailableCount: Int? = null,
)

/** Bounded capability evidence, not a raw measurement archive, WLS input or accuracy assessment. */
internal object RawGnssFacts {
    const val MAX_MEASUREMENTS = 256
    private fun finite(value: Double?) = value?.takeIf { it.isFinite() }
    private fun uncertainty(value: Double?) = finite(value)?.takeIf { it >= 0.0 }

    fun summarize(
        event: RawGnssEventFact,
        receivedAtNanos: Long,
        generation: Long,
        previousDiscontinuityCount: Int? = null,
    ): RawGnssDiagnosticSnapshot {
        if (receivedAtNanos < 0 || generation < 0) return RawGnssDiagnosticSnapshot("invalid_event")
        if (event.measurements.size > MAX_MEASUREMENTS) {
            return RawGnssDiagnosticSnapshot("measurement_limit", generation, receivedAtNanos)
        }
        val clock = event.clock
        val elapsed = clock?.elapsedRealtimeNanos?.takeIf { it in 0..receivedAtNanos }
        val discontinuity = clock?.hardwareClockDiscontinuityCount?.takeIf { it >= 0 }
        val frequencies = event.measurements.mapNotNull { measurement ->
            finite(measurement.carrierFrequencyHz)?.takeIf { it > 0.0 }?.let { measurement to it }
        }
        // Identity is used transiently for grouping, never included in the snapshot or retained.
        val identities = frequencies.filter { (measurement, _) ->
            measurement.constellation?.let { it in 1..7 } == true && measurement.svid?.let { it in 1..4095 } == true
        }.groupBy { (measurement, _) -> measurement.constellation to measurement.svid }
        // At least 1 MHz separation suppresses same-band float jitter. This is not signal/band certification.
        val multiFrequency = identities.count { (_, values) ->
            values.maxOf { it.second } - values.minOf { it.second } >= 1_000_000.0
        }
        // State 0 means unknown; unknown or future unrecognized bitmasks do not become valid ADR.
        val adrStates = event.measurements.mapNotNull { it.adrState?.takeIf { state -> state in 1..31 } }
        val valid = adrStates.count { it and 1 != 0 }
        val reset = adrStates.count { it and 2 != 0 }
        val slip = adrStates.count { it and 4 != 0 }
        // Single-epoch candidate only: no claim of phase continuity or resolved clock ambiguity.
        val usable = event.measurements.count { measurement ->
            val state = measurement.adrState
            state != null && state in 1..31 && state and 1 != 0 && state and 6 == 0 &&
                (state and 16 == 0 || state and 8 != 0) &&
                finite(measurement.adrMeters) != null && uncertainty(measurement.adrUncertaintyMeters) != null
        }
        fun ratio(count: Int) = if (adrStates.isEmpty()) null else count.toDouble() / adrStates.size
        val fieldCount = clock?.let {
            listOf(
                it.timeNanos?.takeIf { value -> value >= 0 },
                it.fullBiasNanos?.takeIf { value -> value != Long.MIN_VALUE },
                finite(it.biasNanos), uncertainty(it.biasUncertaintyNanos),
                finite(it.driftNanosPerSecond), uncertainty(it.driftUncertaintyNanosPerSecond),
                uncertainty(it.timeUncertaintyNanos),
            ).count { value -> value != null }
        }
        return RawGnssDiagnosticSnapshot(
            state = "available", generation = generation, receivedAtElapsedNanos = receivedAtNanos,
            deliveryAgeMs = 0, measurementCount = event.measurements.size,
            clockElapsedRealtimeNanos = elapsed,
            clockElapsedRealtimeUncertaintyNanos = if (elapsed == null) null else uncertainty(clock?.elapsedRealtimeUncertaintyNanos),
            clockObservationAgeMs = elapsed?.let { (receivedAtNanos - it) / 1_000_000L },
            clockFieldAvailableCount = fieldCount,
            hardwareClockDiscontinuityCount = discontinuity,
            hardwareClockDiscontinuityChanged = if (discontinuity == null || previousDiscontinuityCount == null) null
                else discontinuity != previousDiscontinuityCount,
            carrierFrequencyAvailableCount = frequencies.size,
            sameSatelliteMultiFrequencyCount = multiFrequency,
            adrStateAvailableCount = adrStates.size, adrValidRatio = ratio(valid),
            adrResetRatio = ratio(reset), adrCycleSlipRatio = ratio(slip), adrUsableRatio = ratio(usable),
            pseudorangeRateAvailableCount = event.measurements.count {
                finite(it.pseudorangeRateMetersPerSecond) != null &&
                    uncertainty(it.pseudorangeRateUncertaintyMetersPerSecond) != null
            },
            receivedSatelliteTimeAvailableCount = event.measurements.count {
                it.receivedSatelliteTimeNanos?.let { time -> time >= 0 } == true &&
                    it.receivedSatelliteTimeUncertaintyNanos?.let { time -> time >= 0 } == true
            },
        )
    }

    fun capture(event: GnssMeasurementsEvent): RawGnssEventFact {
        val measurements = event.measurements
        require(measurements.size <= MAX_MEASUREMENTS) { "measurement_limit" }
        val clock = event.clock
        // Both getters and presence checks are guarded; API 26 must never resolve API 29 getters.
        val elapsed = if (Build.VERSION.SDK_INT >= 29 && clock.hasElapsedRealtimeNanos()) clock.elapsedRealtimeNanos else null
        val elapsedUncertainty = if (Build.VERSION.SDK_INT >= 29 && clock.hasElapsedRealtimeUncertaintyNanos())
            clock.elapsedRealtimeUncertaintyNanos else null
        return RawGnssEventFact(
            RawGnssClockFact(
                timeNanos = clock.timeNanos,
                fullBiasNanos = if (clock.hasFullBiasNanos()) clock.fullBiasNanos else null,
                biasNanos = if (clock.hasBiasNanos()) clock.biasNanos else null,
                biasUncertaintyNanos = if (clock.hasBiasUncertaintyNanos()) clock.biasUncertaintyNanos else null,
                driftNanosPerSecond = if (clock.hasDriftNanosPerSecond()) clock.driftNanosPerSecond else null,
                driftUncertaintyNanosPerSecond = if (clock.hasDriftUncertaintyNanosPerSecond()) clock.driftUncertaintyNanosPerSecond else null,
                timeUncertaintyNanos = if (clock.hasTimeUncertaintyNanos()) clock.timeUncertaintyNanos else null,
                elapsedRealtimeNanos = elapsed, elapsedRealtimeUncertaintyNanos = elapsedUncertainty,
                hardwareClockDiscontinuityCount = clock.hardwareClockDiscontinuityCount,
            ),
            measurements.map {
                RawGnssMeasurementFact(
                    constellation = it.constellationType, svid = it.svid,
                    carrierFrequencyHz = if (it.hasCarrierFrequencyHz()) it.carrierFrequencyHz.toDouble() else null,
                    adrState = it.accumulatedDeltaRangeState, adrMeters = it.accumulatedDeltaRangeMeters,
                    adrUncertaintyMeters = it.accumulatedDeltaRangeUncertaintyMeters,
                    pseudorangeRateMetersPerSecond = it.pseudorangeRateMetersPerSecond,
                    pseudorangeRateUncertaintyMetersPerSecond = it.pseudorangeRateUncertaintyMetersPerSecond,
                    receivedSatelliteTimeNanos = it.receivedSvTimeNanos,
                    receivedSatelliteTimeUncertaintyNanos = it.receivedSvTimeUncertaintyNanos,
                )
            },
        )
    }
}

/** Main-thread owner. Absent callbacks/fields are unknown, not evidence of hardware non-support. */
internal class RecordingRawGnssDiagnostics(
    private val register: (GnssMeasurementsEvent.Callback) -> Boolean,
    private val unregister: (GnssMeasurementsEvent.Callback) -> Unit,
    private val now: () -> Long,
    private val eventFacts: (GnssMeasurementsEvent) -> RawGnssEventFact = RawGnssFacts::capture,
    private val onSnapshot: (RawGnssDiagnosticSnapshot) -> Unit = {},
    private val onRawEvent: (GnssMeasurementsEvent, Long, Long) -> Unit = { _, _, _ -> },
) {
    private var callback: GnssMeasurementsEvent.Callback? = null
    private var latest = RawGnssDiagnosticSnapshot("inactive")
    private var previousDiscontinuityCount: Int? = null

    private fun emit() { runCatching { onSnapshot(latest.copy()) } }

    fun start(generation: Long = 0L) {
        stop()
        if (generation < 0) {
            latest = RawGnssDiagnosticSnapshot("registration_failed")
            emit()
            return
        }
        latest = RawGnssDiagnosticSnapshot("waiting", generation)
        val candidate = object : GnssMeasurementsEvent.Callback() {
            override fun onGnssMeasurementsReceived(eventArgs: GnssMeasurementsEvent) {
                if (callback !== this) return
                val receipt = runCatching(now).getOrNull()
                if (receipt != null && receipt >= 0) runCatching { onRawEvent(eventArgs, generation, receipt) }
                latest = if (receipt == null) RawGnssDiagnosticSnapshot("read_failed", generation) else
                    runCatching {
                        RawGnssFacts.summarize(eventFacts(eventArgs), receipt, generation, previousDiscontinuityCount)
                    }.getOrElse {
                        RawGnssDiagnosticSnapshot(if (it.message == "measurement_limit") "measurement_limit" else "read_failed", generation, receipt.takeIf { value -> value >= 0 })
                    }
                latest.hardwareClockDiscontinuityCount?.let { previousDiscontinuityCount = it }
                emit()
            }
        }
        // Set identity before registration: platform/injected register may deliver synchronously.
        callback = candidate
        emit()
        if (!runCatching { register(candidate) }.getOrDefault(false)) {
            callback = null
            previousDiscontinuityCount = null
            latest = RawGnssDiagnosticSnapshot("registration_failed", generation)
            runCatching { unregister(candidate) }
            emit()
        }
    }

    fun stop() {
        val old = callback
        callback = null
        previousDiscontinuityCount = null
        latest = RawGnssDiagnosticSnapshot("inactive")
        if (old != null) runCatching { unregister(old) }
    }

    fun snapshot(receivedAtNanos: Long): RawGnssDiagnosticSnapshot {
        val receipt = latest.receivedAtElapsedNanos ?: return latest.copy()
        if (receivedAtNanos < receipt || receivedAtNanos - receipt > 10_000_000_000L) {
            return RawGnssDiagnosticSnapshot("stale", latest.generation)
        }
        return latest.copy(deliveryAgeMs = (receivedAtNanos - receipt) / 1_000_000L)
    }
}
