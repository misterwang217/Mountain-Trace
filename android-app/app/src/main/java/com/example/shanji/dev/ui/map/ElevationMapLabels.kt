package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.ElevationPosition
import java.util.Locale

internal fun elevationEndpointLabel(name: String, rawElevationM: Double?): String =
    "$name\n" + (rawElevationM?.let { String.format(Locale.ROOT, "海拔 %.1f m", it) } ?: "海拔缺失")

internal fun elevationSelectionLabel(position: ElevationPosition): String =
    elevationEndpointLabel(String.format(Locale.ROOT, "选中 %.2f km", position.distanceM / 1000), position.rawElevationM)
