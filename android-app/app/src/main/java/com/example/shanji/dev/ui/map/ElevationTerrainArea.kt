package com.example.shanji.dev.ui.map

/** One loaded package, never a combined envelope spanning gaps between distant packages. */
internal data class ElevationTerrainArea(val name: String, val boundary: List<AMapDisplayCoordinate>,
    val zoom: ElevationTerrainZoom) {
    init { require(boundary.size >= 4) }
}

/** A queued intent may only use the exact area instance belonging to the still-loaded layer. */
internal fun currentTerrainArea(target: ElevationTerrainArea?, loaded: List<ElevationTerrainArea>): ElevationTerrainArea? =
    target?.takeIf { requested -> loaded.any { it === requested } }
