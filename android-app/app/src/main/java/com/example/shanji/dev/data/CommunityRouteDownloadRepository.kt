package com.example.shanji.dev.data

import com.example.shanji.dev.community.CommunityClient
import com.example.shanji.dev.community.CommunityPreview
import com.example.shanji.dev.community.VerifiedCommunityDownload
import java.time.Clock

/** Explicit download action only. Personal routes remain available after signing out. */
class CommunityRouteDownloadRepository(
    private val client: CommunityClient,
    private val routes: PersonalRouteRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Blocking IO: call from a worker, never from the UI thread. */
    fun download(preview: CommunityPreview): PersonalRouteRow {
        val result = client.download(preview)
        return save(result)
    }

    /** Lets a page reject stale UI operations between network completion and the local commit. */
    fun save(result: VerifiedCommunityDownload): PersonalRouteRow {
        // Serialize the commit with logout/account changes, not just an earlier auth check.
        return client.withCurrentDownload(result) {
            routes.importValidatedGpx(result.gpxBytes, result.title,
                CommunityRouteSource(result.routeId, result.versionId, result.sha256, clock.millis()))
        }
    }
}
