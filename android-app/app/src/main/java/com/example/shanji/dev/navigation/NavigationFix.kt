package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.Wgs84Coordinate

/** Runtime origin, independent of recording sessions or handset specifications. */
enum class NavigationFixSource { SYSTEM_GPS }

/** Immutable navigation observation; reported accuracy is uncalibrated, not truth error. */
data class NavigationFix(
    val coordinateWgs84: Wgs84Coordinate,
    val observedElapsedRealtimeNanos: Long,
    val receivedElapsedRealtimeNanos: Long,
    val source: NavigationFixSource,
    val generation: Long,
    val sessionId: String? = null,
    val reportedAccuracyMeters: Float? = null,
    val speedMetersPerSecond: Float? = null,
    val bearingDegrees: Float? = null,
    val algorithmVersion: String,
    val observationId: String? = null,
) {
    init {
        require(observedElapsedRealtimeNanos >= 0)
        require(receivedElapsedRealtimeNanos >= observedElapsedRealtimeNanos)
        require(generation >= 0)
        require(sessionId == null || sessionId.isNotBlank())
        require(observationId == null || observationId.isNotBlank())
        require(algorithmVersion.isNotBlank())
        require(reportedAccuracyMeters == null ||
            (reportedAccuracyMeters.isFinite() && reportedAccuracyMeters >= 0f))
        require(speedMetersPerSecond == null ||
            (speedMetersPerSecond.isFinite() && speedMetersPerSecond >= 0f))
        require(bearingDegrees == null ||
            (bearingDegrees.isFinite() && bearingDegrees >= 0f && bearingDegrees < 360f))
    }
}

/** Even confirmed SYSTEM_GPS observations remain UNCERTAIN: no physical calibration. */
enum class NavigationStatus { WAITING, UNCERTAIN, STALE, UNAVAILABLE }

data class NavigationSnapshot(
    val fix: NavigationFix?,
    val status: NavigationStatus,
    val reason: String,
) {
    init {
        require(reason.isNotBlank())
        require(fix != null || (status != NavigationStatus.UNCERTAIN && status != NavigationStatus.STALE))
    }

    /** Pure age check. Invalid/future time is rejected; no observation timestamp is refreshed. */
    fun expireAt(now: Long, maxAgeNanos: Long): NavigationSnapshot {
        require(now >= 0 && maxAgeNanos >= 0)
        val observation = fix ?: return this
        require(now >= observation.receivedElapsedRealtimeNanos)
        // Ordered nonnegative Long timestamps make this subtraction overflow-safe.
        return if (now - observation.observedElapsedRealtimeNanos > maxAgeNanos) {
            if (status == NavigationStatus.STALE) this
            else copy(status = NavigationStatus.STALE, reason = "OBSERVATION_EXPIRED")
        } else this
    }
}

/** Read-only view of the same navigation state; implementations own observation registration. */
interface NavigationPositionSource {
    val navigationSnapshot: NavigationSnapshot
}
