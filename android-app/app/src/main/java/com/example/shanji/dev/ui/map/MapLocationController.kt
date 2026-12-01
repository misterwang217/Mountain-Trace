package com.example.shanji.dev.ui.map

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.example.shanji.dev.domain.track.Wgs84Coordinate

internal data class MapLocationAccess(val precise: Boolean, val approximate: Boolean, val enabled: Boolean) {
    val granted get() = precise || approximate
}

/** A transient WGS84 display fix; never supplied to the recording service or database. */
data class MapLocationFix(val coordinate: Wgs84Coordinate, val accuracyM: Float, val approximate: Boolean) {
    init { require(accuracyM.isFinite() && accuracyM >= 0) }
}

/** Source facts from one callback; reception time is not the sensor observation time. */
internal data class MapLocationObservation(
    val provider: String,
    val receivedAtElapsedRealtimeNanos: Long,
    val requestGeneration: Long,
    val speedMetersPerSecond: Double?,
    val bearingDegrees: Double?,
)

internal sealed class MapLocationResult {
    data class Found(
        val fix: MapLocationFix,
        val observedAtElapsedRealtimeNanos: Long,
        val observation: MapLocationObservation? = null,
    ) : MapLocationResult()
    data class Failed(val message: String) : MapLocationResult()
}

internal const val MAP_LOCATION_MAX_AGE_NANOS = 10_000_000_000L

internal interface MapLocationSource {
    val diagnostics: MapLocationDiagnostics? get() = null
    fun access(): MapLocationAccess
    fun request(callback: (MapLocationResult) -> Unit)
    fun cancel()
}

/** Owns only its own listener. No foreground service, last-known cache or SDK location layer. */
internal class MapLocationController(context: Context) : MapLocationSource {
    private val context = context.applicationContext
    private val manager = context.getSystemService(LocationManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var listener: LocationListener? = null
    private var timeout: Runnable? = null
    private var accessCheck: Runnable? = null
    private var generation = 0L
    private var diagnosticSnapshot: MapLocationDiagnostics? = null
    private var diagnosticStartedAt: Long? = null
    private var diagnosticLastCandidateAt: Long? = null
    private var diagnosticFrozenAt: Long? = null
    override val diagnostics: MapLocationDiagnostics? get() {
        val snapshot = diagnosticSnapshot ?: return null
        val anchor = diagnosticLastCandidateAt ?: diagnosticStartedAt
        val end = diagnosticFrozenAt ?: SystemClock.elapsedRealtimeNanos()
        val tail = anchor?.let { if (end >= it) end - it else null }
        return snapshot.copy(longestGapNanos = tail?.let { maxOf(snapshot.longestGapNanos ?: 0L, it) }
            ?: snapshot.longestGapNanos,
            gpsProviderEnabled = runCatching { manager?.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrNull())
    }

    override fun access(): MapLocationAccess {
        fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        return MapLocationAccess(granted(Manifest.permission.ACCESS_FINE_LOCATION),
            granted(Manifest.permission.ACCESS_COARSE_LOCATION), manager != null && LocationManagerCompat.isLocationEnabled(manager))
    }

    @SuppressLint("MissingPermission")
    override fun request(callback: (MapLocationResult) -> Unit) {
        cancel()
        val token = generation
        diagnosticSnapshot = MapLocationDiagnostics(token)
        diagnosticStartedAt = SystemClock.elapsedRealtimeNanos()
        diagnosticLastCandidateAt = null
        diagnosticFrozenAt = null
        fun decision(kind: String, reason: String? = null) {
            val previous = diagnosticSnapshot ?: return
            diagnosticSnapshot = previous.copy(
                observedCallbacks = previous.observedCallbacks + 1L,
                accepted = previous.accepted + if (kind == "accepted") 1L else 0L,
                rejected = previous.rejected + if (kind == "rejected") 1L else 0L,
                unknown = previous.unknown + if (kind == "unknown") 1L else 0L,
                lastRejectionReason = reason ?: previous.lastRejectionReason)
        }
        var latestGpsObservedAt = -1L
        fun validGpsCandidate(observedAt: Long) {
            (diagnosticLastCandidateAt ?: diagnosticStartedAt)?.let { previous ->
                val gap = observedAt - previous
                val current = diagnosticSnapshot ?: return@let
                diagnosticSnapshot = current.copy(longestGapNanos = maxOf(current.longestGapNanos ?: 0L, gap))
            }
            diagnosticLastCandidateAt = observedAt
        }
        val initial = access()
        if (!initial.granted || !initial.enabled || manager == null) {
            cancel()
            callback(MapLocationResult.Failed(if (!initial.granted) "需要位置权限；可允许大致位置。" else "请先打开系统定位，再重试。"))
            return
        }
        val started = SystemClock.elapsedRealtimeNanos()
        // Reported uncertainty is not true position error. Wait for a better live fix
        // while GPS is available instead of letting the first coarse network fix win.
        val candidates = mutableListOf<MapLocationResult.Found>()
        var waitForQuality = false // Only wait for GPS if this request actually subscribed to it.
        var networkSubscribed = false
        var networkObservationFloorNanos = started
        val confirmation = MapFixConfirmation()
        var gpsObservationFloorNanos = started
        fun resetGpsConfirmation() {
            gpsObservationFloorNanos = SystemClock.elapsedRealtimeNanos()
            confirmation.reset()
            latestGpsObservedAt = -1L
        }
        fun resetNetworkCandidates() {
            networkObservationFloorNanos = SystemClock.elapsedRealtimeNanos()
            candidates.clear()
        }
        fun pruneCandidates(now: Long) {
            // Check current provider state even when its change callback is still queued.
            if (!networkSubscribed || !manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                candidates.clear()
                return
            }
            candidates.removeAll { candidate ->
                val observedAt = candidate.observedAtElapsedRealtimeNanos
                observedAt < networkObservationFloorNanos ||
                    now < observedAt || now - observedAt > MAP_LOCATION_MAX_AGE_NANOS
            }
        }
        fun finish(result: MapLocationResult) {
            if (token != generation) return
            cancel()
            callback(result)
        }
        fun finishTimedOut(current: MapLocationAccess) {
            if (waitForQuality && current.precise && manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                finish(MapLocationResult.Failed("30秒内未确认连续的新鲜位置，请移到开阔处后重试。"))
                return
            }
            pruneCandidates(SystemClock.elapsedRealtimeNanos())
            val best = candidates.minWithOrNull(compareBy<MapLocationResult.Found> { it.fix.accuracyM }
                .thenByDescending { it.observedAtElapsedRealtimeNanos })
            finish(best ?: MapLocationResult.Failed("30秒内未取得新鲜有效位置，请移到开阔处后重试。"))
        }
        val active = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val receivedAt = SystemClock.elapsedRealtimeNanos()
                if (token != generation) return
                val provider = location.provider
                if (provider != LocationManager.GPS_PROVIDER && provider != LocationManager.NETWORK_PROVIDER) { decision("unknown"); return }
                val current = access()
                if (!current.granted || initial.precise && !current.precise || !current.enabled) {
                    decision("rejected", "LOCATION_ACCESS_CHANGED")
                    finish(MapLocationResult.Failed("位置权限或系统定位已改变，请重新定位。"))
                    return
                }
                // A queued location callback can run before the delayed timeout after
                // a busy main thread resumes. Fresh sensor age cannot extend this request.
                if (receivedAt - started >= 30_000_000_000L) {
                    decision("rejected", "REQUEST_TIMEOUT")
                    finishTimedOut(current)
                    return
                }
                if (location.provider == LocationManager.GPS_PROVIDER &&
                    (!waitForQuality || !manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                        location.elapsedRealtimeNanos < gpsObservationFloorNanos)) { decision("rejected", "GPS_INELIGIBLE"); return }
                if (location.provider == LocationManager.NETWORK_PROVIDER &&
                    (!networkSubscribed || !manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ||
                        location.elapsedRealtimeNanos < networkObservationFloorNanos)) { decision("rejected", "NETWORK_INELIGIBLE"); return }
                // Ignore cached, invalid and mock fixes; keep waiting for a usable live fix.
                val age = receivedAt - location.elapsedRealtimeNanos
                if (location.isFromMockProvider || location.elapsedRealtimeNanos < started || age < 0 || age > MAP_LOCATION_MAX_AGE_NANOS ||
                    !location.hasAccuracy() || !location.accuracy.isFinite() || location.accuracy < 0) { decision("rejected", "INVALID_OR_STALE_OBSERVATION"); return }
                val coordinate = runCatching { Wgs84Coordinate(location.latitude, location.longitude) }.getOrNull()
                    ?: run { decision("rejected", "INVALID_COORDINATE"); return }
                if (provider == LocationManager.GPS_PROVIDER) {
                    if (location.elapsedRealtimeNanos <= latestGpsObservedAt) {
                        decision("rejected", "GPS_OUT_OF_ORDER"); return
                    }
                    latestGpsObservedAt = location.elapsedRealtimeNanos
                }
                val fix = MapLocationFix(coordinate, location.accuracy, !current.precise)
                val observation = MapLocationObservation(
                    provider = provider,
                    receivedAtElapsedRealtimeNanos = receivedAt,
                    requestGeneration = token,
                    speedMetersPerSecond = if (location.hasSpeed()) location.speed.toDouble()
                        .takeIf { it.isFinite() && it >= 0.0 } else null,
                    bearingDegrees = if (location.hasBearing()) location.bearing.toDouble()
                        .takeIf { it.isFinite() && it >= 0.0 && it < 360.0 } else null,
                )
                val found = MapLocationResult.Found(fix, location.elapsedRealtimeNanos, observation)
                pruneCandidates(receivedAt)
                // Only network observations may be a fallback after GPS becomes unavailable.
                // An unconfirmed GPS observation never becomes valid merely by disabling GPS.
                if (location.provider == LocationManager.NETWORK_PROVIDER) {
                    candidates.add(found)
                }
                candidates.sortBy { it.observedAtElapsedRealtimeNanos }
                // A hard bound even if a provider delivers an unusually large burst.
                if (candidates.size > 64) candidates.removeAt(0)
                if (provider == LocationManager.GPS_PROVIDER) {
                    if (fix.accuracyM > 20f) {
                        confirmation.observe(fix, location.elapsedRealtimeNanos, receivedAt)
                        decision("rejected", "GPS_REPORTED_ACCURACY_TOO_WIDE")
                        return
                    }
                    validGpsCandidate(location.elapsedRealtimeNanos)
                    if (confirmation.observe(fix, location.elapsedRealtimeNanos, receivedAt)) {
                        decision("accepted")
                        finish(found)
                    } else decision("unknown")
                } else {
                    decision("unknown") // Network callbacks are display-only, never GPS confirmation.
                    if (!waitForQuality || !current.precise || !manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) finish(found)
                }
            }
            override fun onProviderDisabled(provider: String) {
                if (token != generation) return
                if (provider == LocationManager.GPS_PROVIDER && waitForQuality) resetGpsConfirmation()
                if (provider == LocationManager.NETWORK_PROVIDER && networkSubscribed) resetNetworkCandidates()
                if (!access().enabled) finish(MapLocationResult.Failed("系统定位已关闭，请打开后重试。"))
            }
            override fun onProviderEnabled(provider: String) {
                if (token != generation) return
                if (provider == LocationManager.GPS_PROVIDER && waitForQuality) resetGpsConfirmation()
                if (provider == LocationManager.NETWORK_PROVIDER && networkSubscribed) resetNetworkCandidates()
            }
            @Deprecated("Legacy location callback")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        listener = active
        try {
            val providers = listOfNotNull(
                LocationManager.GPS_PROVIDER.takeIf { initial.precise && manager.isProviderEnabled(it) },
                LocationManager.NETWORK_PROVIDER.takeIf { manager.isProviderEnabled(it) },
            )
            if (providers.isEmpty()) {
                finish(MapLocationResult.Failed(if (!initial.precise) "当前大致位置提供者不可用，请稍后重试或允许精确位置。" else "当前定位提供者不可用，请稍后重试。"))
                return
            }
            waitForQuality = LocationManager.GPS_PROVIDER in providers
            networkSubscribed = LocationManager.NETWORK_PROVIDER in providers
            providers.forEach { manager.requestLocationUpdates(it, 0L, 0f, active, Looper.getMainLooper()) }
            timeout = Runnable {
                if (token != generation) return@Runnable
                val current = access()
                if (!current.granted || initial.precise && !current.precise || !current.enabled) {
                    finish(MapLocationResult.Failed("位置权限或系统定位已改变，请重新定位。"))
                } else {
                    finishTimedOut(current)
                }
            }.also { main.postDelayed(it, 30_000) }
            accessCheck = object : Runnable {
                override fun run() {
                    if (token != generation) return
                    val current = access()
                    if (!current.granted || initial.precise && !current.precise || !current.enabled) {
                        finish(MapLocationResult.Failed("位置权限或系统定位已改变，请重新定位。"))
                    } else main.postDelayed(this, 500)
                }
            }.also { main.postDelayed(it, 500) }
        } catch (_: SecurityException) {
            finish(MapLocationResult.Failed("位置权限已改变，请重新定位。"))
        } catch (_: Exception) {
            finish(MapLocationResult.Failed("暂时无法获取位置，请稍后重试。"))
        }
    }

    override fun cancel() {
        if (diagnosticSnapshot != null && diagnosticFrozenAt == null) diagnosticFrozenAt = SystemClock.elapsedRealtimeNanos()
        generation++
        listener?.let { runCatching { manager?.removeUpdates(it) } }
        listener = null
        timeout?.let(main::removeCallbacks)
        accessCheck?.let(main::removeCallbacks)
        timeout = null
        accessCheck = null
    }
}
