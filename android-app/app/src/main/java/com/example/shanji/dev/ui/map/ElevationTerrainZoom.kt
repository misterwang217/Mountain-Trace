package com.example.shanji.dev.ui.map

/** Supported zoom intersection of the currently loaded terrain sources. */
internal data class ElevationTerrainZoom(val minimum: Int, val maximum: Int) {
    init { require(minimum <= maximum) }
    fun clamp(zoom: Float): Float =
        if (zoom.isFinite()) zoom.coerceIn(minimum.toFloat(), maximum.toFloat())
        else (minimum + maximum) / 2f
}
