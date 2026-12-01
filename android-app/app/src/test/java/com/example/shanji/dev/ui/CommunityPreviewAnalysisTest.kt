package com.example.shanji.dev.ui

import com.example.shanji.dev.community.CommunityPoint
import com.example.shanji.dev.community.CommunityPreview
import com.example.shanji.dev.domain.track.ElevationRange
import org.junit.Assert.*
import org.junit.Test

class CommunityPreviewAnalysisTest {
    private fun preview(missingElevation: Boolean = false): CommunityPreview {
        fun point(lon: Double, elevation: Double) = CommunityPoint(30.0, lon,
            if (missingElevation) null else elevation)
        return CommunityPreview("a".repeat(32), "b".repeat(32), "Synthetic public preview", "c".repeat(64),
            "gpx-whitelist-v2", "published", 4, 2, listOf(30.0, 118.0, 30.0, 120.001),
            listOf(listOf(point(118.0, 100.0), point(118.001, 110.0)),
                listOf(point(120.0, 120.0), point(120.001, 130.0))))
    }

    @Test fun twoSourceSegmentsRemainDisconnected() {
        val analysis = communityPreviewAnalysis(preview())
        assertEquals(2, analysis.geometryEdges.size)
        assertEquals(setOf(0, 1), analysis.samples.map { it.segmentOrdinal }.toSet())
        assertTrue(analysis.totalDistanceM < 500)
        analysis.geometryEdges.forEach { edge -> assertEquals(edge.from.segmentOrdinal, edge.to.segmentOrdinal) }
    }

    @Test fun missingElevationIsUnknownRatherThanZero() {
        val analysis = communityPreviewAnalysis(preview(missingElevation = true))
        assertEquals(0, analysis.knownElevationCount)
        assertTrue(analysis.samples.all { it.rawElevationM == null && it.calculationElevationM == null })
        val metrics = analysis.metrics(analysis.window(0.0, ElevationRange.FULL))
        assertNull(metrics.ascentM)
        assertNull(metrics.descentM)
        assertNull(metrics.minimumRawElevationM)
    }

    @Test fun sourceProfileAndOriginalPointCountRemainUnchanged() {
        val source = preview()
        val before = source.copy(profile = source.profile.map { it.toList() }, bounds = source.bounds.toList())
        val analysis = communityPreviewAnalysis(source)
        assertEquals(before, source)
        assertEquals(source.pointCount, analysis.samples.size)
        val points = source.profile.flatten()
        analysis.samples.zip(points).forEach { (sample, point) ->
            assertEquals(point.latitude, sample.coordinate.latitudeDeg, 0.0)
            assertEquals(point.longitude, sample.coordinate.longitudeDeg, 0.0)
            assertEquals(point.elevationM, sample.rawElevationM)
        }
    }
}
