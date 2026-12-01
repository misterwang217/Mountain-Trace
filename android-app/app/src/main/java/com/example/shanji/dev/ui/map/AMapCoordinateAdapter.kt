package com.example.shanji.dev.ui.map

import android.content.Context
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.CoordinateConverter.CoordType
import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate

/** AMap-only display coordinate. It must never flow back into persisted track data. */
internal data class AMapDisplayCoordinate(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0 &&
            longitude.isFinite() && longitude in -180.0..180.0) { "invalid_map_display_coordinate" }
    }
}

/** The sole WGS84-to-GCJ-02 boundary for personal GPX display. */
internal object AMapCoordinateAdapter {
    fun convert(context: Context, source: Wgs84Coordinate): AMapDisplayCoordinate = convert(source) {
        val converter = CoordinateConverter(context.applicationContext)
        converter.from(CoordType.GPS)
        converter.coord(LatLng(it.latitudeDeg, it.longitudeDeg))
        val converted = converter.convert()
        AMapDisplayCoordinate(converted.latitude, converted.longitude)
    }
    internal fun convert(source: Wgs84Coordinate, convertOne: (Wgs84Coordinate) -> AMapDisplayCoordinate): AMapDisplayCoordinate =
        convertOne(source)
    fun convert(context: Context, track: MapDisplayTrack): List<List<AMapDisplayCoordinate>> = convert(track.segments) { source ->
        convert(context, source)
    }

    /** Pure seam used by contract tests; invokes the converter exactly once for each display point. */
    internal fun convert(
        segments: List<List<Wgs84Coordinate>>,
        convertOne: (Wgs84Coordinate) -> AMapDisplayCoordinate,
    ): List<List<AMapDisplayCoordinate>> = segments.map { segment -> segment.map(convertOne) }
}
