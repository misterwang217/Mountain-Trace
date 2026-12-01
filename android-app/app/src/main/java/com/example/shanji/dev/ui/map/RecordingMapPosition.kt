package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate

/** Last committed position and independently observed phone heading. */
internal data class RecordingMapPosition(val coordinate: Wgs84Coordinate, val heading: Float?)

internal fun recordingMapCoordinate(track: MapDisplayTrack?): Wgs84Coordinate? =
    track?.segments?.lastOrNull { it.isNotEmpty() }?.last()
