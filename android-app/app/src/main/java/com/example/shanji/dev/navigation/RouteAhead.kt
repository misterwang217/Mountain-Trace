package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import kotlin.math.*

/** Display-only window of the original matched segment; never joins gaps or searches another branch. */
data class RouteAhead(val track: MapDisplayTrack, val distanceMeters: Double, val bearing: Float)

fun RouteFollowingIndex.ahead(result: RouteFollowingResult?, direction: RouteDirection, now: Long): RouteAhead? {
    if (unsupportedReason != null || result?.status != RouteFollowingStatus.MATCHED || result.ambiguity ||
        direction == RouteDirection.UNKNOWN) return null
    val fix = result.fix ?: return null
    val accuracy = fix.reportedAccuracyMeters ?: return null
    if (accuracy <= 0f || accuracy > 25f || now < fix.receivedElapsedRealtimeNanos ||
        now - fix.observedElapsedRealtimeNanos > 10_000_000_000L) return null
    val cross = result.crossTrackMeters ?: return null
    if (!cross.isFinite() || cross < 0 || cross > max(12.0, accuracy * 1.5)) return null
    val segment = segments.firstOrNull { it.ordinal == result.matchedSegmentIndex } ?: return null
    val start = result.progressMeters?.takeIf { it.isFinite() && it in 0.0..segment.lengthMeters } ?: return null
    val end = if (direction == RouteDirection.FORWARD) min(start + 120.0, segment.lengthMeters) else max(start - 120.0, 0.0)
    val length = abs(end - start)
    if (length < 2.0) return null
    fun point(edge: RouteEdge, progress: Double): Wgs84Coordinate {
        val t = ((progress - edge.startMeters) / edge.lengthMeters).coerceIn(0.0, 1.0)
        val x = edge.ax + t * (edge.bx - edge.ax); val y = edge.ay + t * (edge.by - edge.ay)
        return Wgs84Coordinate(segment.origin.latitudeDeg + Math.toDegrees(y / 6_371_008.8),
            segment.origin.longitudeDeg + Math.toDegrees(x / (6_371_008.8 * cos(Math.toRadians(segment.origin.latitudeDeg)))))
    }
    val points = mutableListOf<Wgs84Coordinate>()
    for (edge in segment.edges) {
        val from = max(min(start, end), edge.startMeters)
        val to = min(max(start, end), edge.startMeters + edge.lengthMeters)
        if (to <= from) continue
        if (points.isEmpty()) points += point(edge, from)
        points += point(edge, to)
    }
    if (direction == RouteDirection.REVERSE) points.reverse()
    if (points.size < 2) return null
    // Bound SDK work without changing the underlying route or matching result.
    val display = if (points.size <= 256) points else (0..255).map { points[it * (points.size - 1) / 255] }
    val a = display[display.lastIndex - 1]; val b = display.last()
    val lat1 = Math.toRadians(a.latitudeDeg); val lat2 = Math.toRadians(b.latitudeDeg)
    val delta = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
    val bearing = ((Math.toDegrees(atan2(sin(delta) * cos(lat2),
        cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(delta))) + 360) % 360).toFloat()
    return RouteAhead(MapDisplayTrack(listOf(display), points.size, display.size), length, bearing)
}
