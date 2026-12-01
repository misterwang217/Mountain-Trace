package com.example.shanji.dev.recording

import android.location.GnssStatus
import android.location.Location
import java.io.File
import java.security.MessageDigest

/** Latest delivered GNSS status, not a certified status of a particular Location observation. */
internal data class GnssQualitySnapshot(
    val state: String, val ageMs: Long? = null, val entries: Int? = null,
    val usedEntries: Int? = null, val usedCn0MeanDbHz: Double? = null,
)

/** Owned by the recording listener on the main thread; diagnostics never gate sampling. */
internal class RecordingGnssDiagnostics(
    private val register: (GnssStatus.Callback) -> Boolean,
    private val unregister: (GnssStatus.Callback) -> Unit,
    private val now: () -> Long,
) {
    private var callback: GnssStatus.Callback? = null
    private var latest: Pair<Long, GnssQualitySnapshot>? = null
    private var state = "inactive"

    fun start() {
        stop()
        state = "waiting"
        val candidate = object : GnssStatus.Callback() {
            override fun onStarted() { if (callback === this) { latest = null; state = "waiting" } }
            override fun onStopped() { if (callback === this) { latest = null; state = "waiting" } }
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                if (callback !== this) return
                runCatching {
                    var used = 0; var sum = 0.0; var valid = 0
                    for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) {
                        used++
                        val cn0 = status.getCn0DbHz(i).toDouble()
                        if (cn0.isFinite() && cn0 in 0.0..100.0) { sum += cn0; valid++ }
                    }
                    latest = now() to GnssQualitySnapshot("available", entries = status.satelliteCount,
                        usedEntries = used, usedCn0MeanDbHz = if (valid == 0) null else sum / valid)
                    state = "available"
                }.onFailure { latest = null; state = "read_failed" }
            }
        }
        callback = candidate
        if (!runCatching { register(candidate) }.getOrDefault(false)) {
            callback = null; latest = null; state = "registration_failed"
            runCatching { unregister(candidate) }
        }
    }

    fun stop() {
        val old = callback
        callback = null; latest = null; state = "inactive"
        if (old != null) runCatching { unregister(old) }
    }

    fun snapshot(receivedAtNanos: Long): GnssQualitySnapshot {
        val value = latest ?: return GnssQualitySnapshot(state)
        val delta = receivedAtNanos - value.first
        // A callback from the future or older than 10 seconds cannot supply current signal metrics.
        if (delta < 0 || delta > 10_000_000_000L) return GnssQualitySnapshot("stale")
        return value.second.copy(ageMs = delta / 1_000_000L)
    }
}

internal data class LocationQualitySnapshot @JvmOverloads constructor(
    val observationAgeMs: Long?, val metrics: Map<String, Double?>, val gnss: GnssQualitySnapshot,
    val observationElapsedNanos: Long? = null,
    val motion: MotionDiagnosticSnapshot? = null, // Separate debug file only; not serialized in quality v2.
) {
    companion object {
        fun capture(location: Location, receivedAtNanos: Long, gnss: GnssQualitySnapshot): LocationQualitySnapshot {
            fun number(has: Boolean, value: Float, max: Double = Double.MAX_VALUE): Double? =
                value.toDouble().takeIf { has && it.isFinite() && it >= 0 && it < max }
            val observed = location.elapsedRealtimeNanos
            return LocationQualitySnapshot(
                if (observed >= 0 && receivedAtNanos >= observed) (receivedAtNanos - observed) / 1_000_000L else null,
                mapOf("horizontalAccuracyM" to number(location.hasAccuracy(), location.accuracy),
                    "speedMps" to number(location.hasSpeed(), location.speed),
                    "speedAccuracyMps" to number(location.hasSpeedAccuracy(), location.speedAccuracyMetersPerSecond),
                    "bearingDeg" to number(location.hasBearing(), location.bearing, 360.0),
                    "bearingAccuracyDeg" to number(location.hasBearingAccuracy(), location.bearingAccuracyDegrees)), gnss,
                observed.takeIf { it >= 0 })
        }
    }
}

/** Separate versioned debug file: existing strict v1/v2 sampling-log readers remain compatible.
 * No coordinates, UTC, raw identities, satellite IDs or arbitrary strings. Bounded, best effort.
 */
internal class LocationQualityDiagnosticLog(
    private val file: File, private val originNanos: Long, private val instanceToken: String,
    private val maxBytes: Int = 64 * 1024,
) {
    init { require(maxBytes >= 1024); require(instanceToken.matches(Regex("[0-9a-f]{32}"))) }
    fun append(sessionId: String, registration: Long, receivedAtNanos: Long, value: LocationQualitySnapshot): Boolean = runCatching {
        require(sessionId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        val token = MessageDigest.getInstance("SHA-256").digest(("shanji-diagnostic-session/v2:" + sessionId).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun numeric(v: Double?) = v?.takeIf { it.isFinite() && it >= 0 }?.toString() ?: "null"
        val metricKeys = listOf("horizontalAccuracyM", "speedMps", "speedAccuracyMps", "bearingDeg", "bearingAccuracyDeg")
        val metrics = metricKeys.joinToString(",") { "\"$it\":${numeric(value.metrics[it])}" }
        val g = value.gnss
        val state = g.state.takeIf { it in setOf("inactive", "waiting", "available", "stale", "read_failed", "registration_failed") } ?: "read_failed"
        val relative = if (receivedAtNanos >= originNanos && originNanos >= 0) (receivedAtNanos - originNanos) / 1_000_000L else 0
        val line = "{\"version\":2,\"instanceToken\":\"$instanceToken\",\"sessionToken\":\"$token\"," +
            "\"registration\":${registration.coerceAtLeast(0)},\"callbackRelativeMs\":$relative," +
            "\"observationElapsedNanos\":${value.observationElapsedNanos?.takeIf { it >= 0 } ?: "null"}," +
            "\"observationAgeMs\":${value.observationAgeMs?.takeIf { it >= 0 } ?: "null"},$metrics," +
            "\"gnssState\":\"$state\",\"gnssDeliveryAgeMs\":${g.ageMs?.takeIf { it >= 0 } ?: "null"}," +
            "\"gnssStatusEntries\":${g.entries?.takeIf { it >= 0 } ?: "null"}," +
            "\"gnssUsedInFixEntries\":${g.usedEntries?.takeIf { it >= 0 } ?: "null"}," +
            "\"gnssUsedCn0MeanDbHz\":${numeric(g.usedCn0MeanDbHz)}}\n"
        val bytes = line.toByteArray(Charsets.UTF_8); check(bytes.size <= maxBytes)
        val parent = checkNotNull(file.parentFile); check(parent.isDirectory || parent.mkdirs())
        val previous = File(parent, "${file.name}.previous")
        if (file.length() > maxBytes) check(file.delete())
        if (previous.length() > maxBytes) check(previous.delete())
        if (file.length() > maxBytes - bytes.size) { check(!previous.exists() || previous.delete()); check(file.renameTo(previous)) }
        file.appendBytes(bytes); true
    }.getOrDefault(false)
}
