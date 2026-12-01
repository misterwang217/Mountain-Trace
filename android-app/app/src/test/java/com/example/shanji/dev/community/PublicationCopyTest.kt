package com.example.shanji.dev.community

import com.example.shanji.dev.domain.track.ElevationRange
import com.example.shanji.dev.domain.track.GpxErrorCode
import com.example.shanji.dev.domain.track.GpxException
import com.example.shanji.dev.domain.track.sha256
import org.junit.Assert.*
import org.junit.Test

class PublicationCopyTest {
    private val ns = "http://www.topografix.com/GPX/1/1"
    private fun point(lon: Int, elevation: String? = "100") = "<trkpt lat=\"30\" lon=\"$lon\">" +
        (elevation?.let { "<ele>$it</ele>" } ?: "") + "</trkpt>"
    private fun segment(vararg longs: Int) = "<trkseg>" + longs.joinToString("") { point(it) } + "</trkseg>"
    private fun xml(inside: String) = "<gpx xmlns=\"$ns\" version=\"1.1\">$inside</gpx>".toByteArray()
    private fun source() = xml("<trk>" + segment(0, 1, 2, 3) + "</trk>")
    private fun server(content: ByteArray): PublicationCopy = PublicationCopies.verifiedServerCopy(content, sha256(content))

    @Test fun localCopyRemovesPrivateFieldsAndKeepsBothSourceAndReturnedBytesIndependent() {
        val original = source().toString(Charsets.UTF_8)
            .replace("version=\"1.1\"", "version=\"1.1\" creator=\"PRIVATE-DEVICE\"")
            .replace("<trk>", "<metadata><name>PRIVATE-NAME</name><link href=\"PRIVATE-URL\"/></metadata><trk><name>PRIVATE-TRACK</name>")
            .replace("</trkpt>", "<time>2026-10-21T00:00:00Z</time><extensions><secret>PRIVATE</secret></extensions></trkpt>")
            .toByteArray()
        val before = original.copyOf()
        val result = PublicationCopies.clean(original)
        assertArrayEquals(before, original)
        val text = result.content.toString(Charsets.UTF_8)
        assertFalse(text.contains("PRIVATE"))
        assertFalse(text.contains("<time"))
        assertFalse(text.contains("<metadata"))
        assertFalse(text.contains("<name"))
        assertFalse(text.contains("<extensions"))
        assertFalse(text.contains("<link"))
        assertEquals(2, result.pointCount)
        assertEquals(listOf(1.0, 2.0), result.analysis.samples.map { it.coordinate.longitudeDeg })
        val returned = result.content
        returned[0] = 'X'.code.toByte()
        assertNotEquals(returned[0], result.content[0])
        original.fill(0)
        assertEquals(result.sha256, sha256(result.content))
    }

    @Test fun trimIsPerInputTrackAcrossItsOriginalSegmentsAndNeverJoinsSegments() {
        val raw = xml("<trk>" + segment(0, 1, 2) + segment(10, 11, 12) + "</trk><trk>" + segment(20, 21, 22, 23) + "</trk>")
        val result = PublicationCopies.clean(raw)
        assertEquals(6, result.pointCount)
        assertEquals(3, result.segmentCount)
        assertEquals(listOf(1.0, 2.0, 10.0, 11.0, 21.0, 22.0), result.analysis.samples.map { it.coordinate.longitudeDeg })
        assertEquals(3, result.analysis.geometryEdges.size)
        result.analysis.geometryEdges.forEach { assertEquals(it.from.segmentOrdinal, it.to.segmentOrdinal) }
    }

    @Test fun missingElevationRemainsUnknownAndDoesNotBecomeZero() {
        val result = PublicationCopies.clean(xml("<trk><trkseg>" + point(0, null) + point(1, null) + "</trkseg></trk>"), 0, 0)
        assertEquals(0, result.analysis.knownElevationCount)
        assertTrue(result.analysis.samples.all { it.rawElevationM == null && it.calculationElevationM == null })
        assertNull(result.analysis.metrics(result.analysis.window(0.0, ElevationRange.FULL)).ascentM)
        assertFalse(result.content.toString(Charsets.UTF_8).contains("<ele"))
    }

    @Test fun ambiguousAntimeridianEdgeSplitsWithoutInventingAPublicConnection() {
        val result = PublicationCopies.clean(xml("<trk>" + segment(178, 179, -179, -178) + "</trk>"), 0, 0)
        assertEquals(2, result.segmentCount)
        assertEquals(4, result.pointCount)
        assertEquals(2, result.analysis.geometryEdges.size)
        result.analysis.geometryEdges.forEach { assertEquals(it.from.segmentOrdinal, it.to.segmentOrdinal) }
    }

    @Test fun exactByteBudgetAcceptedAndOneByteOverRejected() {
        val raw = xml("<trk>" + segment(0, 1) + "</trk>")
        val padded = raw + ByteArray(PublicationCopies.MAX_BYTES - raw.size) { ' '.code.toByte() }
        assertEquals(2, PublicationCopies.clean(padded, 0, 0).pointCount)
        assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(padded + byteArrayOf(32), 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { server(padded + byteArrayOf(32)) }
    }

    @Test fun pointDepthAndElementBudgetsRejectBeforeAcceptingTheCopy() {
        val tooManyPoints = xml("<trk><trkseg>" + "<trkpt lat=\"0\" lon=\"1\"/>".repeat(PublicationCopies.MAX_POINTS + 1) + "</trkseg></trk>")
        val pointsFailure = assertThrows(GpxException::class.java) { PublicationCopies.clean(tooManyPoints, 0, 0) }
        assertEquals(GpxErrorCode.POINT_LIMIT_EXCEEDED, pointsFailure.code)
        val deep = xml("<x>".repeat(33) + "</x>".repeat(33) + "<trk>" + segment(0, 1) + "</trk>")
        assertEquals(GpxErrorCode.XML_DEPTH_EXCEEDED,
            assertThrows(GpxException::class.java) { PublicationCopies.clean(deep, 0, 0) }.code)
        val manyElements = xml("<x/>".repeat(100_000) + "<trk>" + segment(0, 1) + "</trk>")
        assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(manyElements, 0, 0) }
    }

    @Test fun routeGeometryIncludingMixedTrackAndRouteIsExplicitlyRejected() {
        val route = "<rte><rtept lat=\"30\" lon=\"1\"/><rtept lat=\"30\" lon=\"2\"/></rte>"
        val mixed = xml("<trk>" + segment(0, 1) + "</trk>" + route)
        assertEquals("publication_tracks_only",
            assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(mixed, 0, 0) }.message)
        assertThrows(GpxException::class.java) { PublicationCopies.clean(xml(route), 0, 0) }
    }

    @Test fun invalidTrimAndUnusableFragmentsAreRejectedRatherThanPublishingEmptyTracks() {
        for ((start, end) in listOf(-1 to 0, 0 to 20_001, 2 to 2)) {
            assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(source(), start, end) }
        }
        for (segments in listOf(segment(1), segment(1, 1), segment(1) + segment(2))) {
            assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(xml("<trk>$segments</trk>"), 0, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) { PublicationCopies.clean(byteArrayOf(), 0, 0) }
    }

    @Test fun serverCopyKeepsExactBytesAndRebuildsAnalysisWithoutApplyingTrimAgain() {
        val local = PublicationCopies.clean(source())
        val bytes = local.content
        val result = PublicationCopies.verifiedServerCopy(bytes, local.sha256)
        assertArrayEquals(bytes, result.content)
        assertEquals(local.sha256, result.sha256)
        assertEquals(2, result.pointCount)
        assertEquals(local.analysis.samples, result.analysis.samples)
        assertThrows(IllegalArgumentException::class.java) { PublicationCopies.verifiedServerCopy(bytes, "0".repeat(64)) }
        val python = checkNotNull(javaClass.classLoader?.getResourceAsStream("community/synthetic-community-published.gpx")).use { it.readBytes() }
        assertArrayEquals(python, server(python).content)
    }

    @Test fun serverCopyRejectsPrivateFieldsAttributesTextCommentsAndInstructionsEvenWithMatchingHash() {
        val base = PublicationCopies.clean(source()).content.toString(Charsets.UTF_8)
        val dangerous = listOf(
            base.replace("<trk>", "<metadata><name>private</name></metadata><trk>"),
            base.replace("</trkpt>", "<time>2026-10-21T00:00:00Z</time></trkpt>"),
            base.replace("</trkpt>", "<extensions><device>private</device></extensions></trkpt>"),
            base.replace("<trk>", "<trk private=\"secret\">"),
            base.replace("<trkpt lat", "<trkpt private=\"secret\" lat"),
            base.replace("Shanji publication copy", "private-device"),
            base.replace("<trk>", "<trk>private-text"),
            base.replace("<trk>", "<!--private-comment--><trk>"),
            base.replace("<trk>", "<?private secret?><trk>"),
            base.replace("<trk>", "<trk xmlns:private=\"private-url\">"),
            base.replace("<ele>", "<ele unit=\"private\">"),
        )
        for (text in dangerous) assertThrows(Exception::class.java) { server(text.toByteArray()) }
    }

    @Test fun nonfiniteOrAmbiguousElevationAndMaliciousEncodingAreRejected() {
        val invalid = listOf(
            xml("<trk><trkseg>" + point(0, "NaN") + point(1) + "</trkseg></trk>"),
            source().toString(Charsets.UTF_8).replace("</ele>", "</ele><ele>200</ele>").toByteArray(),
            "<!DOCTYPE gpx SYSTEM \"https://example.invalid/private\"><gpx/>".toByteArray(),
            source().toString(Charsets.UTF_8).toByteArray(Charsets.UTF_16),
        )
        for (raw in invalid) {
            assertThrows(Exception::class.java) { PublicationCopies.clean(raw, 0, 0) }
            assertThrows(Exception::class.java) { server(raw) }
        }
    }
}
