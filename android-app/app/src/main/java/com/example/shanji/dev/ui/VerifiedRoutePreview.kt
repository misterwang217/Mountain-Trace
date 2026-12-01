package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.data.PERSONAL_ROUTE_GPX_MAX_BYTES
import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.domain.track.MapDisplayTrackBuilder
import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.domain.track.TrackOutlineBuilder
import com.example.shanji.dev.domain.track.sha256

data class VerifiedRoutePreview(
    val identity: String,
    val analysis: RouteElevationAnalysis,
    val outline: TrackOutline,
    val sourcePointCount: Int,
    val sha256: String,
)

/** Read-only computation. Call off the UI thread; never reads a database or starts location. */
object VerifiedRoutePreviewLoader {
    /** Unsaved file preview: no personal-route identity or community provenance. */
    fun importCandidate(bytes: ByteArray): VerifiedRoutePreview {
        val hash = sha256(bytes)
        return build("import:$hash", bytes, hash)
    }

    fun personal(route: PersonalRouteRow): VerifiedRoutePreview {
        require(route.id.isNotBlank() && route.revision > 0 && route.title.isNotBlank())
        return build("personal:${route.id}:${route.revision}:${route.sha256}", route.gpxBytes, route.sha256)
    }

    fun reference(snapshot: ActivityRouteSnapshotRow): VerifiedRoutePreview {
        require(snapshot.referenceState == "referenced") { "No confirmed reference snapshot" }
        require(snapshot.sessionId.isNotBlank() && !snapshot.routeId.isNullOrBlank() && !snapshot.title.isNullOrBlank())
        val revision = requireNotNull(snapshot.localRevision)
        require(revision > 0)
        val hash = requireNotNull(snapshot.sha256)
        return build("reference:${snapshot.sessionId}:$revision:$hash", requireNotNull(snapshot.gpxBytes), hash)
    }

    private fun build(identity: String, original: ByteArray, hash: String): VerifiedRoutePreview {
        require(original.isNotEmpty() && original.size <= PERSONAL_ROUTE_GPX_MAX_BYTES)
        val bytes = original.copyOf()
        require(hash.matches(Regex("[0-9a-f]{64}")) && sha256(bytes) == hash) { "Route preview integrity failure" }
        val track = GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84).track
        // Use the existing presentation split for BOTH geometry consumers. Outline's own split
        // sees the already separated fragments and introduces no additional wall-clock breaks.
        val (displayTrack, breaks) = MapDisplayTrackBuilder.splitForDisplay(track, MapDisplayTrackBuilder::wallClockBreak)
        return VerifiedRoutePreview(identity, RouteElevationAnalysis.build(displayTrack),
            TrackOutlineBuilder.build(displayTrack, includeElevation = true).copy(discontinuityCount = breaks,
                sourceSegmentCount = track.segments.count { it.points.isNotEmpty() }),
            track.pointCount, hash)
    }
}
