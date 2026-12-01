package com.example.shanji.dev.navigation

import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.data.SavedTrackLoadResult
import com.example.shanji.dev.domain.track.Track

/** The caller must first use the repository's verified, revision-bound read. */
internal fun savedRouteReference(activity: SavedActivity, loaded: SavedTrackLoadResult.Loaded): Track? {
    if (activity.activity.state != "completed" || activity.activity.archivedAtMs != null ||
        activity.asset.state != "ready" || activity.asset.mediaType != "application/gpx+xml" ||
        activity.asset.coordinateSystem != "WGS84" || loaded.recoveryDisplayUnavailable) return null
    return when {
        activity.activity.origin == "gpx_import" && activity.asset.kind == "imported_original_gpx" &&
            loaded.recordedProjection == null -> loaded.track
        activity.activity.origin == "gps_recording" && activity.asset.kind == "recorded_final_gpx" &&
            activity.asset.sourceKind == "device_gps" -> loaded.recordedProjection?.followingTrack
        else -> null
    }
}
