package com.example.shanji.dev.ui

import com.example.shanji.dev.community.CommunityPreview
import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import com.example.shanji.dev.domain.track.SourceStatus
import com.example.shanji.dev.domain.track.Track
import com.example.shanji.dev.domain.track.TrackPoint
import com.example.shanji.dev.domain.track.TrackSegment
import com.example.shanji.dev.domain.track.Wgs84Coordinate

/** Public profile computation only. The advertised hash is not proof of downloaded GPX bytes. */
fun communityPreviewAnalysis(preview: CommunityPreview): RouteElevationAnalysis {
    require(preview.profile.size == preview.segmentCount && preview.profile.sumOf { it.size } == preview.pointCount)
    var sourceOrder = 0
    val segments = preview.profile.mapIndexed { segmentIndex, points ->
        TrackSegment(0, segmentIndex, segmentIndex, points.mapIndexed { pointIndex, point ->
            TrackPoint(sourceOrder++, 0, segmentIndex, pointIndex,
                Wgs84Coordinate(point.latitude, point.longitude), point.elevationM,
                if (point.elevationM == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                recordedAt = null, timeRaw = null, timeStatus = SourceStatus.SOURCE_MISSING)
        })
    }
    return RouteElevationAnalysis.build(Track(preview.sha256, preview.title, segments, 1,
        setOf("COMMUNITY_PREVIEW_NOT_GPX_VERIFIED"), parserVersion = "community-preview/profile-v1"))
}
