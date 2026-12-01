package com.example.shanji.dev.ui.map

import kotlin.math.*

/** Fit at the SDK's current pixel scale, then move target and zoom in one camera command. */
internal fun terrainAreaCamera(area: ElevationTerrainArea, zoom: Float,
    projected: List<Pair<Int, Int>>, width: Int, height: Int, padding: Double = 36.0): ElevationSdkCamera? {
    if (!zoom.isFinite() || projected.size != area.boundary.size || width <= 2 * padding || height <= 2 * padding) return null
    val spanX = (projected.maxOf { it.first.toDouble() } - projected.minOf { it.first.toDouble() }).coerceAtLeast(1.0)
    val spanY = (projected.maxOf { it.second.toDouble() } - projected.minOf { it.second.toDouble() }).coerceAtLeast(1.0)
    val scale = min((width - 2 * padding) / spanX, (height - 2 * padding) / spanY)
    val fittedZoom = area.zoom.clamp((zoom + ln(scale) / ln(2.0)).toFloat())
    val origin = area.boundary.first().longitude
    val longitudes = area.boundary.map {
        val difference = it.longitude - origin
        it.longitude + if (difference > 180) -360 else if (difference < -180) 360 else 0
    }
    val ys = area.boundary.map { (1 - ln(tan(PI / 4 + Math.toRadians(it.latitude) / 2)) / PI) / 2 }
    if (ys.any { !it.isFinite() }) return null
    val longitude = ((longitudes.min() + longitudes.max()) / 2 + 540) % 360 - 180
    val y = (ys.min() + ys.max()) / 2
    val latitude = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
    return ElevationSdkCamera(latitude, longitude, fittedZoom)
}
