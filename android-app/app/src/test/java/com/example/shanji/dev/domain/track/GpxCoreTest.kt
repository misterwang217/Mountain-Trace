package com.example.shanji.dev.domain.track

import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class GpxCoreTest {
    private fun raw(name: String) = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
    private fun parse(name: String) = GpxImporter().parse(raw(name).inputStream(), CoordinateSystem.WGS84)
    private fun xml(body: String, version: String = "1.1") =
        "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"$version\">$body</gpx>".toByteArray()
    private fun point(lon: Double, time: String? = null, ele: String? = "0") =
        "<trkpt lat=\"0\" lon=\"$lon\">${time?.let { "<time>$it</time>" }.orEmpty()}${ele?.let { "<ele>$it</ele>" }.orEmpty()}</trkpt>"
    private fun analyze(bytes: ByteArray) = TrackAnalyzer().analyze(GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84).track)
    private fun assertRejected(code: GpxErrorCode, bytes: ByteArray, limits: ImportLimits = ImportLimits()) {
        val error = assertThrows(GpxException::class.java) { GpxImporter(limits).parse(bytes.inputStream(), CoordinateSystem.WGS84) }
        assertEquals(code, error.code)
    }

    @Test fun multipleTracksKeepSegmentsAndDoNotBridgeGaps() {
        val result = parse("normal_multitrack_multisegment.gpx")
        val summary = TrackAnalyzer().analyze(result.track)
        assertEquals(2, result.track.sourceTrackCount)
        assertEquals(3, result.track.segments.size)
        assertEquals(6, result.track.pointCount)
        assertTrue(result.receipt.warnings.contains("MULTIPLE_SOURCE_TRACKS"))
        assertEquals(333.585, summary.metrics.getValue("distance").value!!, 0.1)
        assertEquals(360.0, summary.metrics.getValue("total_time").value!!, 0.0)
        assertEquals(180.0, summary.metrics.getValue("moving_time").value!!, 0.0)
        assertEquals(13.0, summary.metrics.getValue("elevation_gain").value!!, 0.0)
    }

    @Test fun contentIdentityDoesNotDependOnDisplayName() {
        val bytes = raw("single_point.gpx")
        val one = GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84, "C:\\private\\one.gpx")
        val two = GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84, "two.gpx")
        assertEquals("one.gpx", one.track.originalName)
        assertEquals(one.receipt.idempotencyKey, two.receipt.idempotencyKey)
        assertEquals("personal_local:gpx:${one.receipt.sourceSha256}:${bytes.size}", one.receipt.idempotencyKey)
        assertEquals(64, one.receipt.sourceSha256.length)
        assertTrue(one.receipt.repositoryLookupRequired)
    }

    @Test fun missingTimeStaysUnknownAndDistanceSurvives() {
        val result = TrackAnalyzer().analyze(parse("missing_time.gpx").track)
        assertEquals(SummaryStatus.PARTIAL, result.status)
        assertTrue(result.metrics.getValue("distance").value!! > 0)
        for (key in listOf("total_time", "moving_time", "average_moving_speed", "average_elapsed_speed")) {
            assertNull(result.metrics.getValue(key).value)
            assertEquals("incomplete_source", result.metrics.getValue(key).missingReason)
        }
    }

    @Test fun partialElevationPreservesExtremesButNotGain() {
        val result = TrackAnalyzer().analyze(parse("missing_elevation.gpx").track)
        assertEquals(120.0, result.metrics.getValue("total_time").value!!, 0.0)
        assertNull(result.metrics.getValue("elevation_gain").value)
        assertEquals("partial", result.metrics.getValue("minimum_altitude").quality)
        assertTrue(result.elevationCoverage in 0.01..0.99)
    }

    @Test fun duplicateAndSinglePointHaveHonestZeroSemantics() {
        val duplicate = parse("duplicate_points.gpx")
        assertTrue("DUPLICATE_SAMPLE" in duplicate.track.qualityFlags)
        assertEquals(96.3, TrackAnalyzer().analyze(duplicate.track).metrics.getValue("distance").value!!, 1.0)
        val single = TrackAnalyzer().analyze(parse("single_point.gpx").track)
        for (key in listOf("distance", "total_time", "moving_time", "average_moving_speed", "elevation_gain")) {
            assertEquals(0.0, single.metrics.getValue(key).value!!, 0.0)
            assertEquals(MetricStatus.KNOWN, single.metrics.getValue(key).status)
        }
    }

    @Test fun timeReversalDisablesTimeEvenAcrossSegments() {
        val result = TrackAnalyzer().analyze(parse("out_of_order_time.gpx").track)
        assertEquals("non_monotonic_time", result.metrics.getValue("total_time").missingReason)
        val across = analyze(xml("<trk><trkseg>${point(0.0, "2026-01-01T00:01:00Z")}</trkseg>" +
            "<trkseg>${point(1.0, "2026-01-01T00:00:00Z")}</trkseg></trk>"))
        assertEquals("non_monotonic_time", across.metrics.getValue("moving_time").missingReason)
        assertEquals(0.0, across.metrics.getValue("distance").value!!, 0.0)
    }

    @Test fun zeroDurationDisplacementNeverCreatesSpeedZero() {
        val time = "2026-01-01T00:00:00Z"
        val result = analyze(xml("<trk><trkseg>${point(0.0, time)}${point(0.001, time)}</trkseg></trk>"))
        assertNull(result.metrics.getValue("moving_time").value)
        assertNull(result.metrics.getValue("average_moving_speed").value)
        assertNull(result.metrics.getValue("average_elapsed_speed").value)
        assertEquals(0.0, result.metrics.getValue("total_time").value!!, 0.0)
    }

    @Test fun invalidCoordinatesAndMalformedXmlAreRejected() {
        assertRejected(GpxErrorCode.INVALID_COORDINATE, raw("invalid_coordinate.gpx"))
        assertRejected(GpxErrorCode.MALFORMED_XML, raw("malformed_xml.gpx"))
        assertRejected(GpxErrorCode.INVALID_COORDINATE, xml("<trk><trkseg><trkpt lat=\"NaN\" lon=\"0\"/></trkseg></trk>"))
    }

    @Test fun dtdEntitiesAndNonUtf8AreRejectedBeforeParsing() {
        assertRejected(GpxErrorCode.UNSAFE_XML, raw("unsafe_entity.gpx"))
        assertRejected(GpxErrorCode.UNSUPPORTED_ENCODING, byteArrayOf(0xc3.toByte(), 0x28))
        assertRejected(GpxErrorCode.UNSUPPORTED_ENCODING, byteArrayOf(0))
        assertRejected(GpxErrorCode.UNSUPPORTED_ENCODING, "<?xml version=\"1.0\" encoding=\"UTF-16\"?>".toByteArray() + xml(""))
    }

    @Test fun acceptsUtf8BomAndRequiresGpx11Namespace() {
        val bytes = raw("single_point.gpx")
        assertEquals(1, GpxImporter().parse((byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + bytes).inputStream(), CoordinateSystem.WGS84).track.pointCount)
        assertRejected(GpxErrorCode.UNSUPPORTED_GPX_VERSION, xml("", "1.0"))
        assertRejected(GpxErrorCode.UNSUPPORTED_GPX_VERSION, "<gpx version=\"1.1\"/>".toByteArray())
        assertRejected(GpxErrorCode.NO_TRACK_POINTS, xml("<trk><trkseg/></trk>"))
        assertRejected(GpxErrorCode.EMPTY_FILE, byteArrayOf())
    }

    @Test fun rejectsUnknownAndDisplayCoordinates() {
        for (crs in listOf(CoordinateSystem.UNKNOWN, CoordinateSystem.GCJ02)) {
            val error = assertThrows(GpxException::class.java) { GpxImporter().parse(raw("single_point.gpx").inputStream(), crs) }
            assertEquals(GpxErrorCode.COORDINATE_UNRESOLVED, error.code)
        }
    }

    @Test fun everyResourceBudgetRejectsWithoutTruncating() {
        val bytes = raw("normal_multitrack_multisegment.gpx")
        assertRejected(GpxErrorCode.FILE_TOO_LARGE, bytes, ImportLimits(maxFileBytes = bytes.size - 1))
        assertRejected(GpxErrorCode.POINT_LIMIT_EXCEEDED, bytes, ImportLimits(maxPoints = 5))
        assertRejected(GpxErrorCode.TRACK_LIMIT_EXCEEDED, bytes, ImportLimits(maxTracks = 1))
        assertRejected(GpxErrorCode.SEGMENT_LIMIT_EXCEEDED, bytes, ImportLimits(maxSegments = 2))
        assertRejected(GpxErrorCode.XML_DEPTH_EXCEEDED, xml("<extensions><a><b/></a></extensions>"), ImportLimits(maxXmlDepth = 3))
    }

    @Test fun cancellationPropagatesDuringReadParseAndAnalysis() {
        for (phase in WorkPhase.entries) {
            var current = WorkPhase.READ
            var checks = 0
            val control = WorkControl(checkCancelled = {
                if (current == phase && ++checks > 1) throw CancellationException("cancelled")
            }, onProgress = { p, _ -> current = p })
            if (phase == WorkPhase.ANALYZE) {
                current = phase
                assertThrows(CancellationException::class.java) { TrackAnalyzer().analyze(parse("normal_multitrack_multisegment.gpx").track, control = control) }
            } else if (phase == WorkPhase.READ) {
                assertThrows(CancellationException::class.java) { GpxImporter().parse(raw("single_point.gpx").inputStream(), CoordinateSystem.WGS84, control = control) }
            } else {
                val parsingControl = WorkControl(checkCancelled = { if (++checks > 8) throw CancellationException() })
                assertThrows(CancellationException::class.java) { GpxImporter().parse(raw("normal_multitrack_multisegment.gpx").inputStream(), CoordinateSystem.WGS84, control = parsingControl) }
            }
        }
    }

    @Test fun sourceIsUnchangedAndParametersAreVersionedAndLocaleIndependent() {
        val result = parse("normal_multitrack_multisegment.gpx")
        val before = result.track.toString()
        val first = TrackAnalyzer().analyze(result.track)
        val locale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals(first.parametersHash, TrackAnalyzer().analyze(result.track).parametersHash)
        } finally { Locale.setDefault(locale) }
        val changed = TrackAnalyzer().analyze(result.track, AnalyzerParameters(movingSpeedThresholdMps = 2.0))
        assertNotEquals(first.parametersHash, changed.parametersHash)
        assertEquals(before, result.track.toString())
        assertEquals(TRACK_CONTRACT_VERSION, first.trackContractVersion)
        assertEquals(result.track.sourceSha256, first.inputSha256)
        assertEquals(64, first.parametersHash.length)
    }

    @Test fun invalidTimeAndAltitudeAreMissingWithoutInventedDefaults() {
        val result = analyze(xml("<trk><trkseg>${point(0.0, "2026-01-01T00:00:00", "NaN")}</trkseg></trk>"))
        assertEquals("source_invalid", result.metrics.getValue("total_time").missingReason)
        assertEquals("source_invalid", result.metrics.getValue("minimum_altitude").missingReason)
        assertNull(result.metrics.getValue("elevation_gain").value)
    }

    @Test fun offsetTimeNormalizesAndIgnoresForeignExtensionPoints() {
        val bytes = xml("<wpt lat=\"0\" lon=\"0\"/><rte/><trk><trkseg/>" +
            "<trkseg>${point(0.0, "2026-01-01T08:00:00+08:00")}${point(0.001, "2026-01-01T00:01:00Z")}" +
            "<extensions><trkpt lat=\"90\" lon=\"90\"/></extensions></trkseg></trk>")
        val parsed = GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84)
        assertEquals(2, parsed.track.pointCount)
        assertEquals(1, parsed.track.segments.first().segmentIndex)
        assertTrue(parsed.receipt.warnings.containsAll(listOf("WAYPOINTS_IGNORED", "ROUTES_IGNORED", "EMPTY_SEGMENT_IGNORED")))
        assertEquals(60.0, TrackAnalyzer().analyze(parsed.track).metrics.getValue("total_time").value!!, 0.0)
    }

    @Test fun inputRemainsCallerOwned() {
        var closed = false
        val stream = object : ByteArrayInputStream(raw("single_point.gpx")) {
            override fun close() { closed = true; super.close() }
        }
        GpxImporter().parse(stream, CoordinateSystem.WGS84)
        assertFalse(closed)
    }

    @Test fun subMillisecondTimeIsNormalizedWhileRawIsRetained() {
        val source = "2026-01-01T08:00:00.123456+08:00"
        val parsed = GpxImporter().parse(xml("<trk><trkseg>${point(0.0, source)}</trkseg></trk>").inputStream(), CoordinateSystem.WGS84)
        val sample = parsed.track.segments.single().points.single()
        assertEquals("2026-01-01T00:00:00.123Z", sample.recordedAt.toString())
        assertEquals(source, sample.timeRaw)
    }
}
