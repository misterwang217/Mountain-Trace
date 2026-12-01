package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.data.PERSONAL_ROUTE_GPX_MAX_BYTES
import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import org.junit.Assert.*
import org.junit.Test

class VerifiedRoutePreviewTest {
    private fun xml(segments: String) = ("<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>" +
        segments + "</trk></gpx>").toByteArray()
    private fun point(lon: Double, seconds: Int = 0, elevation: Boolean = true): String =
        "<trkpt lat=\"30\" lon=\"$lon\">" + (if (elevation) "<ele>123</ele>" else "") +
            "<time>2026-10-21T00:00:${seconds.toString().padStart(2, '0')}Z</time></trkpt>"
    private fun bytes(elevation: Boolean = true) = xml("<trkseg>" + point(118.0, elevation = elevation) +
        point(118.001, 1, elevation) + "</trkseg>")
    private fun route(content: ByteArray = bytes()) = PersonalRouteRow("route-id", "Synthetic", 2,
        content, sha256(content), 1, 2)
    private fun rejected(action: () -> Unit) {
        try { action(); fail("invalid preview accepted") } catch (_: Exception) { }
    }

    @Test fun verifiedIdentityKeepsSourceAndGeometry() {
        val source = bytes()
        val original = source.copyOf()
        val row = route(source)
        val result = VerifiedRoutePreviewLoader.personal(row)
        assertEquals("personal:route-id:2:${row.sha256}", result.identity)
        assertEquals(row.sha256, result.sha256)
        assertEquals(2, result.sourcePointCount)
        assertEquals(1, result.analysis.geometryEdges.size)
        assertEquals(1, result.outline.segments.size)
        assertArrayEquals(original, source)
    }

    @Test fun invalidHashXmlSizeAndReferenceTypeAreRejected() {
        val row = route()
        rejected { VerifiedRoutePreviewLoader.personal(row.copy(sha256 = "0".repeat(64))) }
        rejected { VerifiedRoutePreviewLoader.personal(route("<gpx>".toByteArray())) }
        rejected { VerifiedRoutePreviewLoader.personal(route(ByteArray(PERSONAL_ROUTE_GPX_MAX_BYTES + 1))) }
        rejected { VerifiedRoutePreviewLoader.reference(ActivityRouteSnapshotRow("session", "none", 1)) }
        rejected { VerifiedRoutePreviewLoader.reference(ActivityRouteSnapshotRow("session", "unknown", 1)) }
        rejected { VerifiedRoutePreviewLoader.reference(ActivityRouteSnapshotRow("session", "referenced", 1,
            routeId = "route", localRevision = 1, gpxBytes = row.gpxBytes, sha256 = row.sha256)) }
    }

    @Test fun missingElevationRemainsUnknown() {
        val row = route(bytes(false))
        val original = row.gpxBytes.copyOf()
        val preview = VerifiedRoutePreviewLoader.personal(row)
        assertEquals(0, preview.analysis.knownElevationCount)
        assertTrue(preview.analysis.samples.all { it.rawElevationM == null && it.calculationElevationM == null })
        assertTrue(preview.analysis.geometryEdges.isNotEmpty())
        assertArrayEquals(original, row.gpxBytes)
    }

    @Test fun sourceSegmentsAndTimeGapsNeverBridge() {
        val row = route(xml("<trkseg>" + point(118.0, 0) + point(118.001, 1) + point(119.0, 40) +
            point(119.001, 41) + "</trkseg><trkseg>" + point(120.0, 42) + point(120.001, 43) + "</trkseg>"))
        val preview = VerifiedRoutePreviewLoader.personal(row)
        assertEquals(6, preview.sourcePointCount)
        assertEquals(3, preview.analysis.geometryEdges.size)
        assertEquals(3, preview.outline.segments.size)
        assertEquals(2, preview.outline.sourceSegmentCount)
        assertEquals(1, preview.outline.discontinuityCount)
        assertTrue(preview.analysis.totalDistanceM < 500)
        preview.analysis.geometryEdges.forEach { edge -> assertEquals(edge.from.segmentOrdinal, edge.to.segmentOrdinal) }
    }

    @Test fun snapshotOwnsItsBytesAndHasSeparateIdentity() {
        val row = route()
        val snapshot = ActivityRouteSnapshotRow("session-id", "referenced", 1, row.id, row.title,
            row.revision, row.gpxBytes.copyOf(), row.sha256)
        row.gpxBytes.fill(0)
        val preview = VerifiedRoutePreviewLoader.reference(snapshot)
        assertEquals("reference:session-id:2:${snapshot.sha256}", preview.identity)
        assertFalse(preview.identity.startsWith("personal:"))
        assertEquals(2, preview.sourcePointCount)
    }
}
