package com.example.shanji.dev.domain.track

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max

data class LocalProjectedPoint(val x: Double, val y: Double)

/** Route-owned WGS84 viewport. Neither GPS nor coverage can move or resize it. */
class LocalNavigationProjection private constructor(
    private val centerLatitude: Double,
    private val centerLongitude: Double,
    private val longitudeScale: Double,
    private val span: Double,
    val navigationSafe: Boolean,
) {
    fun project(coordinate: Wgs84Coordinate): LocalProjectedPoint? {
        val longitudeDelta = coordinate.longitudeDeg - centerLongitude
        if (!longitudeDelta.isFinite() || abs(longitudeDelta) > 180.0) return null
        val x = 0.5 + longitudeDelta * longitudeScale / span
        val y = 0.5 - (coordinate.latitudeDeg - centerLatitude) / span
        return if (x.isFinite() && y.isFinite() && x in 0.0..1.0 && y in 0.0..1.0)
            LocalProjectedPoint(x, y) else null
    }

    /** Each source segment is projected independently; absent points split again. */
    fun segments(track: MapDisplayTrack): List<List<LocalProjectedPoint>> = buildList {
        track.segments.forEach { segment ->
            var part = mutableListOf<LocalProjectedPoint>()
            segment.forEach { coordinate ->
                val point = project(coordinate)
                if (point == null) {
                    if (part.isNotEmpty()) add(part.toList())
                    part = mutableListOf()
                } else part.add(point)
            }
            if (part.isNotEmpty()) add(part.toList())
        }
    }

    companion object {
        fun from(track: MapDisplayTrack): LocalNavigationProjection? {
            val points = track.segments.flatten()
            if (points.isEmpty()) return null
            if (points.any { !it.latitudeDeg.isFinite() || !it.longitudeDeg.isFinite() }) return null
            val minLatitude = points.minOf { it.latitudeDeg }
            val maxLatitude = points.maxOf { it.latitudeDeg }
            val minLongitude = points.minOf { it.longitudeDeg }
            val maxLongitude = points.maxOf { it.longitudeDeg }
            // Date-line and polar routes need a different projection, never a misleading shortcut.
            if (maxLongitude - minLongitude > 180.0 || max(abs(minLatitude), abs(maxLatitude)) >= 85.0) return null
            val latitude = (minLatitude + maxLatitude) / 2.0
            val longitudeScale = cos(Math.toRadians(latitude))
            val extent = max(maxLatitude - minLatitude, (maxLongitude - minLongitude) * longitudeScale)
            if (!extent.isFinite()) return null
            return LocalNavigationProjection(latitude, (minLongitude + maxLongitude) / 2.0,
                longitudeScale, max(extent * 1.25, 0.001),
                extent > 1e-9 && track.segments.any { it.size >= 2 } &&
                    !track.recoveryDisplayUnavailable && track.recoveryUnconfirmedPointCount == 0)
        }
    }
}

/** Holds a viewport for one growing recording; a new session owns a new instance. */
class LocalRecordingViewport {
    private var projection: LocalNavigationProjection? = null
    fun update(track: MapDisplayTrack): LocalNavigationProjection? {
        if (projection == null) projection = LocalNavigationProjection.from(track)
        return projection
    }
    fun fit(track: MapDisplayTrack): LocalNavigationProjection? {
        projection = LocalNavigationProjection.from(track)
        return projection
    }
}
