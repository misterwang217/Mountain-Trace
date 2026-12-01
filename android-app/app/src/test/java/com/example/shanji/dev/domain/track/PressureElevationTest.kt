package com.example.shanji.dev.domain.track

import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class PressureElevationTest {
    @Test fun gpsDriftDuringStationaryPressureDoesNotSplitPressureClimb() {
        val base = track(listOf(100.0, 105.0, 110.0, 115.0, 120.0), listOf(0.0, 2.0, 2.0, 2.0, 4.0))
        val segment = base.segments.single()
        val source = base.copy(segments = listOf(segment.copy(points = segment.points.mapIndexed { i, p ->
            p.copy(coordinate = Wgs84Coordinate(0.0, when (i) { 0 -> 0.0; 4 -> .002; else -> .001 }))
        })))
        assertEquals(4.0, analyzeRecordedTrack(source).metrics.getValue("elevation_gain").value!!, 1e-5)
    }
    private fun track(gps: List<Double?>, barometric: List<Double?>): Track = Track("pressure-test", null,
        listOf(TrackSegment(0, 0, 0, gps.mapIndexed { i, z ->
            TrackPoint(i, 0, 0, i, Wgs84Coordinate(0.0, i * .0001), z,
                if (z == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                null, null, SourceStatus.SOURCE_MISSING,
                pressureHpa = barometric[i]?.let { 1013.25 * (1.0 - it / 44330.0).pow(5.255) })
        })), 1, emptySet())

    @Test fun flatPressureIgnoresGpsDriftAndPreservesOriginalCurve() {
        val gps = List(41) { 100.0 + it * .25 }
        val source = track(gps, List(41) { 0.0 })
        val analysis = RouteElevationAnalysis.build(source)
        assertTrue(analysis.usesBarometricElevation)
        assertEquals(0.0, analysis.metrics(analysis.window(0.0, ElevationRange.FULL)).ascentM!!, 1e-8)
        assertEquals(gps, analysis.samples.map { it.rawElevationM })
        val summary = analyzeRecordedTrack(source)
        assertEquals(RECORDED_PRESSURE_ANALYZER_VERSION, summary.analyzerVersion)
        assertTrue(summary.qualityFlags.contains(BAROMETRIC_ELEVATION_FLAG))
        assertEquals(0.0, summary.metrics.getValue("elevation_gain").value!!, 1e-8)
        assertEquals(110.0, summary.metrics.getValue("maximum_altitude").value!!, 1e-8)
    }

    @Test fun pressureClimbAndDescentRemainWhenGpsHeightsAreMissing() {
        val heights = List(21) { it.toDouble() } + listOf(20.0, 20.0) + List(21) { 20.0 - it }
        val source = track(List(heights.size) { null }, heights)
        val a = RouteElevationAnalysis.build(source)
        val m = a.metrics(a.window(0.0, ElevationRange.FULL))
        assertTrue(a.usesBarometricElevation)
        assertEquals(20.0, m.ascentM!!, 1e-5)
        assertEquals(20.0, m.descentM!!, 1e-5)
        assertNull(m.maximumRawElevationM)
        assertEquals(20.0, analyzeRecordedTrack(source).metrics.getValue("elevation_gain").value!!, 1e-5)
    }

    @Test fun selectableProfileUsesPressureWithoutGpsAndKeepsSegmentBaselinesSeparate() {
        val source = track(List(30) { null }, List(30) { if (it == 14) 12.0 else 0.0 })
        val a = RouteElevationAnalysis.build(source)
        val w = a.window(0.0, ElevationRange.FULL)
        assertTrue(a.profile(w).isEmpty())
        assertTrue(a.profile(w, calculation = true).flatten().isNotEmpty())
        assertTrue(a.profile(w, calculation = true).flatten().all { it.rawElevationM == null })
        val segment = source.segments.single()
        val split = source.copy(segments = listOf(segment.copy(points = segment.points.take(15)),
            segment.copy(points = segment.points.drop(15))))
        val b = RouteElevationAnalysis.build(split)
        val paths = b.profile(b.window(0.0, ElevationRange.FULL), calculation = true)
        assertEquals(2, paths.size)
        assertTrue(paths.all { path -> path.map { it.segmentOrdinal }.distinct().size == 1 })
    }

    @Test fun pressureSamplingRetainsItsOwnExtremaInsteadOfGpsExtrema() {
        val heights = List(2000) { if (it in 955..957) 40.0 else 0.0 }
        val a = RouteElevationAnalysis.build(track(List(2000) { 200.0 }, heights))
        val w = a.window(0.0, ElevationRange.FULL)
        val sampled = a.profile(w, maxPoints = 32, calculation = true).flatten()
        assertTrue(sampled.size <= 32)
        assertEquals(40.0, sampled.maxOf { it.calculationElevationM!! }, 1e-5)
        assertTrue(a.profile(w).flatten().all { it.rawElevationM == 200.0 })
        assertEquals(200.0, a.metrics(w).maximumRawElevationM!!, 0.0)
    }

    @Test fun incompleteOrInvalidPressureFallsBackForWholeTrackWithoutMixing() {
        val gps = List(21) { it.toDouble() }
        val base = track(gps, List(21) { 0.0 })
        val segment = base.segments.single()
        for (bad in listOf<Double?>(null, Double.NaN, 0.0, 2000.0)) {
            val source = base.copy(segments = listOf(segment.copy(points = segment.points.mapIndexed { i, p ->
                if (i == 5) p.copy(pressureHpa = bad) else p
            })))
            val a = RouteElevationAnalysis.build(source)
            assertFalse(a.usesBarometricElevation)
            assertEquals(20.0, a.metrics(a.window(0.0, ElevationRange.FULL)).ascentM!!, 1e-8)
            assertTrue(analyzeRecordedTrack(source).qualityFlags.contains(PRESSURE_FALLBACK_FLAG))
        }
    }

    @Test fun captureRejectsStaleFutureAndOldRegistrationFrames() {
        val buffer = PressureObservationBuffer(100)
        buffer.observe(1013.25, 99, 200)
        assertNull(buffer.at(200, 200))
        buffer.observe(Double.NaN, 101, 200)
        buffer.observe(1013.25, 300, 200)
        assertNull(buffer.at(200, 200))
        buffer.observe(1013.25, 150, 200)
        buffer.observe(1012.0, 190, 200)
        assertEquals(150L, buffer.at(180, 200)!!.elapsedRealtimeNanos)
        assertEquals(190L, buffer.at(200, 200)!!.elapsedRealtimeNanos)
        assertNull(buffer.at(200, 200 + PressureObservationBuffer.MAX_AGE_NANOS))
        assertNull(buffer.at(300, 200))
        assertNull(PressureObservationBuffer(201).at(200, 200))
    }

    @Test fun exactExtensionNamespaceRoundTripsPressureButNeverChangesGpsElevation() {
        val xml = """<gpx version="1.1" xmlns="http://www.topografix.com/GPX/1/1" xmlns:sj="urn:shanji:recording:1"><trk><trkseg>
            <trkpt lat="0" lon="0"><ele>100</ele><extensions><sj:pressure_hpa>1013.25</sj:pressure_hpa></extensions></trkpt>
            <trkpt lat="0" lon="0.001"><ele>110</ele><extensions><sj:pressure_hpa>1013.25</sj:pressure_hpa></extensions></trkpt>
            </trkseg></trk></gpx>""".trimIndent()
        val parsed = GpxImporter().parse(xml.byteInputStream(), CoordinateSystem.WGS84).track
        assertTrue(RouteElevationAnalysis.build(parsed).usesBarometricElevation)
        assertEquals(listOf(100.0, 110.0), parsed.segments.single().points.map { it.elevationM })
        assertEquals(10.0, TrackAnalyzer().analyze(parsed).metrics.getValue("elevation_gain").value!!, 1e-8)
        assertEquals(0.0, analyzeRecordedTrack(parsed).metrics.getValue("elevation_gain").value!!, 1e-8)
        val foreign = GpxImporter().parse(xml.replace("urn:shanji:recording:1", "urn:foreign").byteInputStream(), CoordinateSystem.WGS84).track
        assertFalse(RouteElevationAnalysis.build(foreign).usesBarometricElevation)
    }
}
