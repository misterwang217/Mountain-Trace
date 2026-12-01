package com.example.shanji.dev.domain.track

import kotlin.math.pow

const val PRESSURE_GPX_NAMESPACE = "urn:shanji:recording:1"
const val BAROMETRIC_ELEVATION_FLAG = "BAROMETRIC_ELEVATION_ESTIMATE"
const val PRESSURE_FALLBACK_FLAG = "PRESSURE_INCOMPLETE_GPS_FALLBACK"

data class PressureObservation(val hpa: Double, val elapsedRealtimeNanos: Long) {
    init {
        require(hpa.isFinite() && hpa in 300.0..1100.0)
        require(elapsedRealtimeNanos >= 0)
    }
}

/** Pressure relative to the start of a segment; not altitude above sea level. */
fun pressureRelativeHeightM(referenceHpa: Double, pressureHpa: Double): Double =
    44330.0 * (1.0 - (pressureHpa / referenceHpa).pow(1.0 / 5.255))

/** Main-thread capture buffer: old/future/out-of-order sensor frames never attach to a GPS fix. */
class PressureObservationBuffer(private val registeredAtNanos: Long) {
    private val frames = ArrayDeque<PressureObservation>()
    fun observe(hpa: Double, observedAtNanos: Long, receivedAtNanos: Long) {
        if (!hpa.isFinite() || hpa !in 300.0..1100.0 || observedAtNanos < registeredAtNanos ||
            observedAtNanos > receivedAtNanos || frames.lastOrNull()?.let { observedAtNanos <= it.elapsedRealtimeNanos } == true) return
        frames.addLast(PressureObservation(hpa, observedAtNanos))
        while (frames.size > 32) frames.removeFirst()
    }
    fun at(fixAtNanos: Long, receivedAtNanos: Long): PressureObservation? {
        if (fixAtNanos < registeredAtNanos || fixAtNanos > receivedAtNanos) return null
        return frames.lastOrNull { it.elapsedRealtimeNanos <= fixAtNanos &&
            receivedAtNanos - it.elapsedRealtimeNanos <= MAX_AGE_NANOS }
    }
    companion object { const val MAX_AGE_NANOS = 10_000_000_000L }
}
