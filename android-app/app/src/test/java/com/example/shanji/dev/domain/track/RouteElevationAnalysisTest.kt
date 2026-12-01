package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class RouteElevationAnalysisTest {
    private fun track(vararg heights: List<Double?>): Track {
        var order = 0
        return Track("terrain-test", null, heights.mapIndexed { segment, values ->
            TrackSegment(0, segment, segment, values.mapIndexed { i, z ->
                TrackPoint(order++, 0, segment, i, Wgs84Coordinate(segment.toDouble(), i * .001),
                    z, if (z == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                    null, null, SourceStatus.SOURCE_MISSING)
            })
        }, 1, emptySet())
    }
    private fun all(a: RouteElevationAnalysis) = a.window(0.0, ElevationRange.FULL)

    @Test fun flatWindowsBeforeAndAfterClimbDoNotReceiveDistributedGain() {
        val heights = listOf(0.0, 0.0, 0.0, 0.0, 10.0, 10.0, 10.0)
        for (values in listOf(heights, heights.map { 10.0 - it })) {
            val a = RouteElevationAnalysis.build(track(values))
            val flatBefore = a.metrics(ElevationWindow(a.samples[0].distanceM, a.samples[3].distanceM))
            val flatAfter = a.metrics(ElevationWindow(a.samples[4].distanceM, a.totalDistanceM))
            for (m in listOf(flatBefore, flatAfter)) {
                assertEquals(0.0, m.ascentM!!, 0.0)
                assertEquals(0.0, m.descentM!!, 0.0)
            }
            val slope = a.metrics(ElevationWindow(a.samples[3].distanceM, a.samples[4].distanceM))
            assertEquals(10.0, slope.ascentM!! + slope.descentM!!, 1e-8)
            val midpoint = (a.samples[3].distanceM + a.samples[4].distanceM) / 2
            val half = a.metrics(ElevationWindow(a.samples[3].distanceM, midpoint))
            assertEquals(5.0, half.ascentM!! + half.descentM!!, 1e-8)
        }
    }

    @Test fun subThresholdReversalDoesNotAddClimbToTheDownhillWindow() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 0.0, 5.0, 5.0, 4.0, 4.0, 10.0, 10.0)))
        val dip = a.metrics(ElevationWindow(a.samples[3].distanceM, a.samples[5].distanceM))
        assertEquals(0.0, dip.ascentM!!, 0.0)
        assertEquals(0.0, dip.descentM!!, 0.0)
        val full = a.metrics(all(a))
        assertEquals(10.0, full.ascentM!!, 1e-8)
        assertEquals(0.0, full.descentM!!, 0.0)
    }

    private fun withStationaryMiddle(heights: List<Double?>): Track {
        val original = track(heights)
        val segment = original.segments.single()
        return original.copy(segments = listOf(segment.copy(points = segment.points.mapIndexed { i, point ->
            point.copy(coordinate = Wgs84Coordinate(0.0, when (i) {
                0 -> 0.0
                heights.lastIndex -> .002
                else -> .001
            }))
        })))
    }

    @Test fun unchangedStationarySamplesDoNotSplitGentleClimbOrWindowTotals() {
        val source = withStationaryMiddle(listOf(0.0, 2.0, 2.0, 2.0, 4.0))
        val a = RouteElevationAnalysis.build(source)
        assertEquals(2, a.edges.size)
        assertEquals(4.0, a.metrics(all(a)).ascentM!!, 1e-8)
        assertEquals(4.0, analyzeRecordedTrack(source).metrics.getValue("elevation_gain").value!!, 1e-8)
        val split = a.totalDistanceM / 2
        val left = a.metrics(ElevationWindow(0.0, split))
        val right = a.metrics(ElevationWindow(split, a.totalDistanceM))
        assertEquals(2.0, left.ascentM!!, 1e-8)
        assertEquals(2.0, right.ascentM!!, 1e-8)
        assertEquals(listOf(0.0, 2.0, 2.0, 2.0, 4.0), source.segments.single().points.map { it.elevationM })
        val descent = RouteElevationAnalysis.build(withStationaryMiddle(listOf(4.0, 2.0, 2.0, 0.0)))
        assertEquals(4.0, descent.metrics(all(descent)).descentM!!, 1e-8)
    }

    @Test fun stationaryExcursionsMissingHeightsAndSegmentsStillSplitAccumulation() {
        for (heights in listOf(listOf(0.0, 2.0, 5.0, 2.0, 2.0, 4.0), listOf(0.0, 2.0, null, 2.0, 4.0))) {
            val a = RouteElevationAnalysis.build(withStationaryMiddle(heights))
            assertEquals(0.0, a.metrics(all(a)).ascentM!!, 0.0)
        }
        val segments = RouteElevationAnalysis.build(track(listOf(0.0, 2.0), listOf(2.0, 4.0)))
        assertEquals(0.0, segments.metrics(all(segments)).ascentM!!, 0.0)
    }

    @Test fun recordingCannotLabelOutOfRangeAltitudeAsCompleteGain() {
        val source = track(listOf(0.0, 10.0, 20_000.0, 20.0, 30.0))
        val before = source.toString()
        val summary = analyzeRecordedTrack(source)
        val gain = summary.metrics.getValue("elevation_gain")
        assertNull(gain.value)
        assertEquals("source_invalid", gain.missingReason)
        assertEquals("out_of_range_elevation_samples", gain.missingDetail)
        assertEquals(.8, gain.coverageRatio!!, 1e-8)
        assertEquals(SummaryStatus.PARTIAL, summary.status)
        assertEquals(before, source.toString())
        assertEquals(20_000.0, summary.metrics.getValue("maximum_altitude").value!!, 0.0)
        val unusable = analyzeRecordedTrack(track(listOf(20_000.0, 20_001.0))).metrics.getValue("elevation_gain")
        assertNull(unusable.value)
        assertEquals("source_invalid", unusable.missingReason)
        assertEquals(0.0, unusable.coverageRatio!!, 0.0)
    }

    @Test fun emptyRecordingAnalysisRetainsUnavailableStatusAndMissingReasons() {
        val source = track()
        val original = TrackAnalyzer().analyze(source)
        val summary = analyzeRecordedTrack(source)
        assertEquals(SummaryStatus.UNAVAILABLE, summary.status)
        assertEquals(original.metrics, summary.metrics)
        assertEquals(original.elevationCoverage, summary.elevationCoverage, 0.0)
    }

    @Test fun newRecordingSummaryUsesVersionedEstimateAndRetainsOtherMetrics() {
        val source = track(listOf(0.0, 0.0, 5.0, 5.0, 4.0, 4.0, 10.0, 10.0))
        val before = source.toString()
        val legacy = TrackAnalyzer().analyze(source)
        val updated = analyzeRecordedTrack(source)
        assertEquals(10.0, updated.metrics.getValue("elevation_gain").value!!, 1e-8)
        assertEquals("estimated", updated.metrics.getValue("elevation_gain").quality)
        assertEquals(RECORDED_ELEVATION_ANALYZER_VERSION, updated.analyzerVersion)
        assertNotEquals(legacy.analyzerVersion, updated.analyzerVersion)
        assertEquals(legacy.metrics - "elevation_gain", updated.metrics - "elevation_gain")
        assertEquals(legacy.inputSha256, updated.inputSha256)
        assertEquals(before, source.toString())
        assertEquals(legacy, TrackAnalyzer().analyze(source))
    }

    @Test fun recordingEstimateRetainsMissingAltitudeAndUnknownStationaryClimb() {
        val source = track(listOf(0.0, null, 10.0))
        assertEquals(TrackAnalyzer().analyze(source).metrics.getValue("elevation_gain"),
            analyzeRecordedTrack(source).metrics.getValue("elevation_gain"))
        val single = analyzeRecordedTrack(track(listOf(10.0)))
        assertNull(single.metrics.getValue("elevation_gain").value)
        assertEquals("insufficient_points", single.metrics.getValue("elevation_gain").missingReason)
        assertEquals(SummaryStatus.PARTIAL, single.status)
    }

    @Test fun repeatedSmallUndulationsDoNotAccumulateAsClimbing() {
        val heights = List(40) { if (it % 4 < 2) 100.0 else 102.0 }
        val source = track(heights)
        val a = RouteElevationAnalysis.build(source)
        val m = a.metrics(all(a))
        assertEquals(0.0, m.ascentM!!, 0.0)
        assertEquals(0.0, m.descentM!!, 0.0)
        assertTrue(m.meanAbsoluteGradePercent!! > 0.0)
        assertEquals(heights, source.segments.single().points.map { it.elevationM })
    }

    @Test fun sustainedGentleClimbAccumulatesAcrossSubThresholdSteps() {
        val a = RouteElevationAnalysis.build(track(List(21) { it * .5 }))
        assertEquals(10.0, a.metrics(all(a)).ascentM!!, 1e-8)
        assertEquals(0.0, a.metrics(all(a)).descentM!!, 0.0)
    }

    @Test fun fullExcursionsAreRetainedWhileSmallReversalsAreSuppressed() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 0.0, 5.0, 5.0, 4.0, 4.0,
            10.0, 10.0, 0.0, 0.0)))
        val m = a.metrics(all(a))
        assertEquals(10.0, m.ascentM!!, 1e-8)
        assertEquals(10.0, m.descentM!!, 1e-8)
    }

    @Test fun thresholdIsInclusiveAndSmallFinalReversalIsNotCounted() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 0.0, 3.0, 3.0, 2.0, 2.0)))
        assertEquals(3.0, a.metrics(all(a)).ascentM!!, 1e-8)
        assertEquals(0.0, a.metrics(all(a)).descentM!!, 0.0)
        val small = RouteElevationAnalysis.build(track(listOf(0.0, 2.99)))
        assertEquals(0.0, small.metrics(all(small)).ascentM!!, 0.0)
    }

    @Test fun smallChangesDoNotAccumulateAcrossMissingHeightsOrSourceSegments() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 2.0, null, 4.0, 6.0), listOf(100.0, 102.0)))
        assertEquals(0.0, a.metrics(all(a)).ascentM!!, 0.0)
        assertEquals(.6, a.metrics(all(a)).coverageRatio!!, 1e-4)
    }

    @Test fun estimatedWindowsAreAdditiveAroundConfirmedReversals() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 0.0, 10.0, 10.0, 0.0, 0.0)))
        val split = a.totalDistanceM * .47
        val left = a.metrics(ElevationWindow(0.0, split))
        val right = a.metrics(ElevationWindow(split, a.totalDistanceM))
        val full = a.metrics(all(a))
        assertEquals(full.ascentM!!, left.ascentM!! + right.ascentM!!, 1e-8)
        assertEquals(full.descentM!!, left.descentM!! + right.descentM!!, 1e-8)
    }

    @Test fun segmentDistanceNeverIncludesGeographicalGap() {
        val source = track(listOf(10.0, 20.0), listOf(100.0, 110.0))
        val a = RouteElevationAnalysis.build(source)
        val expected = source.segments.sumOf { TrackAnalyzer.distanceM(it.points[0].coordinate, it.points[1].coordinate) }
        assertEquals(expected, a.totalDistanceM, 1e-8)
        assertEquals(a.samples[1].distanceM, a.samples[2].distanceM, 0.0)
        assertEquals(1, a.geometryBreakCount)
        assertEquals(20.0, a.metrics(all(a)).ascentM!!, 1e-8)
        assertEquals(2, a.profile(all(a)).size)
    }

    @Test fun sourcePointIndexGapCreatesNoGeometryDistanceOrHeightBridge() {
        val original = track(listOf(0.0, 100.0, 200.0, 210.0))
        val segment = original.segments.single()
        val source = original.copy(segments = listOf(segment.copy(points = listOf(segment.points[0], segment.points[2], segment.points[3]))))
        val a = RouteElevationAnalysis.build(source)
        assertEquals(1, a.geometryBreakCount)
        assertEquals(1, a.geometryEdges.size)
        assertEquals(0.0, a.samples[1].distanceM, 0.0)
        assertNull(a.positionOnSegment(0, 0, .5))
        assertEquals(a.positionOnSegment(0, 1, 0.0), a.positionOnSegment(0, 0, 1.0))
        assertEquals(10.0, a.metrics(all(a)).ascentM!!, 1e-8)
        assertEquals(2, a.profile(all(a)).size)
    }

    @Test fun missingHeightProducesPartialCoverageAndSeparateRawPaths() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 10.0, null, 30.0, 40.0)))
        val m = a.metrics(all(a))
        assertEquals(.5, m.coverageRatio!!, 1e-8)
        assertEquals(20.0, m.ascentM!!, 1e-8)
        assertEquals(2, a.profile(all(a)).size)
        assertNull(a.positionOnSegment(0, 1, .5)!!.rawElevationM)
        assertEquals(10.0, a.positionOnSegment(0, 1, 0.0)!!.rawElevationM!!, 0.0)
    }

    @Test fun noDataSinglePointAndZeroDistanceDoNotInventZeroClimb() {
        listOf(track(), track(listOf(null, null)), track(listOf(20.0))).forEach { source ->
            val a = RouteElevationAnalysis.build(source)
            assertNull(a.metrics(all(a)).ascentM)
            assertNull(a.metrics(all(a)).descentM)
            assertNull(a.metrics(all(a)).meanAbsoluteGradePercent)
        }
        val original = track(listOf(0.0, 10.0))
        val points = original.segments.single().points
        val zero = original.copy(segments = listOf(original.segments.single().copy(points = listOf(points[0], points[1].copy(coordinate = points[0].coordinate)))))
        val a = RouteElevationAnalysis.build(zero)
        assertEquals(0.0, a.totalDistanceM, 0.0)
        assertNull(a.metrics(all(a)).ascentM)
    }

    @Test fun windowsTranslateAtBothEndsAndShortRoutesRemainWhole() {
        val a = RouteElevationAnalysis.build(track(List(80) { it.toDouble() }))
        ElevationRange.entries.filter { it.metres != null }.forEach { range ->
            val start = a.window(0.0, range)
            val end = a.window(a.totalDistanceM, range)
            assertEquals(0.0, start.startM, 0.0)
            assertEquals(range.metres!!, start.lengthM, 1e-8)
            assertEquals(a.totalDistanceM, end.endM, 1e-8)
            assertEquals(range.metres!!, end.lengthM, 1e-8)
        }
        val short = RouteElevationAnalysis.build(track(listOf(1.0, 2.0)))
        assertEquals(all(short), short.window(0.0, ElevationRange.HALF_KM))
    }

    @Test fun shortWindowsIsolateFlatAndSlopeOnDailyRoute() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 0.0, 0.0, 0.0, 10.0, 10.0, 10.0)))
        val flat = a.window(a.samples[1].distanceM, ElevationRange.HUNDRED_METRES)
        assertEquals(100.0, flat.lengthM, 1e-8)
        assertEquals(0.0, a.metrics(flat).ascentM!!, 0.0)
        val slope = a.window((a.samples[3].distanceM + a.samples[4].distanceM) / 2,
            ElevationRange.TWO_HUNDRED_METRES)
        assertEquals(200.0, slope.lengthM, 1e-8)
        assertEquals(10.0, a.metrics(slope).ascentM!!, 1e-8)
        val short = RouteElevationAnalysis.build(track(listOf(0.0, 0.0)))
        assertEquals(all(short), short.window(0.0, ElevationRange.TWO_HUNDRED_METRES))
    }

    @Test fun interpolationReturnsExactDistanceCoordinateAndRawHeight() {
        val a = RouteElevationAnalysis.build(track(listOf(10.0, 30.0)))
        val p = a.positionOnSegment(0, 0, .25)!!
        assertEquals(a.totalDistanceM / 4, p.distanceM, 1e-8)
        assertEquals(.00025, p.coordinate.longitudeDeg, 1e-10)
        assertEquals(15.0, p.rawElevationM!!, 1e-8)
        assertEquals(15.0, a.positionAtDistance(p.distanceM)!!.rawElevationM!!, 1e-8)
        assertEquals(a.totalDistanceM, a.positionAtDistance(Double.MAX_VALUE)!!.distanceM, 0.0)
        assertNull(a.positionAtDistance(Double.NaN))
    }

    @Test fun repeatedCoordinatesKeepSpecificEdgeAndAlongRouteIdentity() {
        val source = track(listOf(0.0, 20.0, 40.0))
        val segment = source.segments.single()
        val loop = source.copy(segments = listOf(segment.copy(points = segment.points.mapIndexed { i, p ->
            if (i == 2) p.copy(coordinate = segment.points[0].coordinate) else p
        })))
        val a = RouteElevationAnalysis.build(loop)
        val outward = a.positionOnSegment(0, 0, .5)!!
        val returning = a.positionOnSegment(0, 1, .5)!!
        assertEquals(outward.coordinate.latitudeDeg, returning.coordinate.latitudeDeg, 1e-9)
        assertEquals(outward.coordinate.longitudeDeg, returning.coordinate.longitudeDeg, 1e-9)
        assertTrue(returning.distanceM > outward.distanceM)
        assertEquals(10.0, outward.rawElevationM!!, 1e-8)
        assertEquals(30.0, returning.rawElevationM!!, 1e-8)
    }

    @Test fun rawDisplayAndMedianCalculationRemainDistinctWithoutMutatingTrack() {
        val source = track(listOf(0.0, 1_000.0, 0.0))
        val a = RouteElevationAnalysis.build(source)
        assertEquals(1_000.0, a.samples[1].rawElevationM!!, 0.0)
        assertEquals(0.0, a.samples[1].calculationElevationM!!, 0.0)
        assertEquals(0.0, a.metrics(all(a)).ascentM!!, 0.0)
        assertEquals(1_000.0, a.metrics(all(a)).maximumRawElevationM!!, 0.0)
        assertEquals(1_000.0, source.segments.single().points[1].elevationM!!, 0.0)
    }

    @Test fun isolatedEndpointSpikesDoNotInflateEstimatesOrChangeRawHeights() {
        val source = track(listOf(14.0, -11.4, -11.6, -11.5, -11.5, 14.0))
        val a = RouteElevationAnalysis.build(source)
        assertEquals(14.0, a.samples.first().rawElevationM!!, 0.0)
        assertEquals(-11.4, a.samples.first().calculationElevationM!!, 1e-8)
        assertEquals(-11.5, a.samples.last().calculationElevationM!!, 1e-8)
        assertTrue(a.metrics(all(a)).ascentM!! < 1.0)
        assertTrue(a.metrics(all(a)).descentM!! < 1.0)
        assertEquals(14.0, source.segments.single().points.first().elevationM!!, 0.0)
        val noisyStart = RouteElevationAnalysis.build(track(listOf(15.0, -10.0, -14.0, -13.5, -12.5)))
        assertEquals(-10.0, noisyStart.samples.first().calculationElevationM!!, 0.0)
        assertTrue(noisyStart.metrics(all(noisyStart)).descentM!! < 10.0)
    }

    @Test fun endpointCorrectionDoesNotCrossGapsOrSuppressSustainedClimb() {
        val uphill = RouteElevationAnalysis.build(track(listOf(0.0, 5.0, 10.0, 15.0, 20.0)))
        assertEquals(20.0, uphill.metrics(all(uphill)).ascentM!!, 1e-8)
        val gaps = RouteElevationAnalysis.build(track(listOf(20.0, 0.0, null, 0.0, 0.0)))
        assertEquals(20.0, gaps.samples.first().calculationElevationM!!, 0.0)
        val segments = RouteElevationAnalysis.build(track(listOf(20.0, 0.0), listOf(0.0, 0.0, 0.0)))
        assertEquals(20.0, segments.samples.first().calculationElevationM!!, 0.0)
    }

    @Test fun startupWarningNeedsTimedConsecutiveJumpThenCluster() {
        val source = track(listOf(10.0, 10.0, 10.0))
        val segment = source.segments.single()
        val origin = java.time.Instant.parse("2026-01-01T00:00:00Z")
        fun withPoints(offsets: List<Double>, seconds: List<Long>) = source.copy(segments = listOf(segment.copy(
            points = segment.points.mapIndexed { i, p -> p.copy(
                coordinate = Wgs84Coordinate(0.0, offsets[i]), recordedAt = origin.plusSeconds(seconds[i]),
                timeStatus = SourceStatus.KNOWN) }
        )))
        val jumping = withPoints(listOf(0.0, 0.00015, 0.00016), listOf(0, 5, 10))
        assertEquals(1, RouteElevationAnalysis.build(jumping).suspectStartCount)
        assertEquals(0, RouteElevationAnalysis.build(withPoints(listOf(0.0, 0.00015, 0.00030), listOf(0, 5, 10))).suspectStartCount)
        assertEquals(0, RouteElevationAnalysis.build(withPoints(listOf(0.0, 0.00015, 0.00016), listOf(0, 5, 25))).suspectStartCount)
        assertEquals(0, RouteElevationAnalysis.build(source).suspectStartCount)
    }

    @Test fun implausibleSourceAltitudeIsMissingRatherThanZero() {
        val a = RouteElevationAnalysis.build(track(listOf(10.0, Double.MAX_VALUE, 20.0)))
        assertNull(a.samples[1].rawElevationM)
        assertNull(a.metrics(all(a)).ascentM)
        assertEquals(2, a.profile(all(a)).size)
    }

    @Test fun clippedWindowStatisticsUseOnlyItsFractionOfValidEdges() {
        val a = RouteElevationAnalysis.build(track(listOf(0.0, 10.0, 20.0, 30.0)))
        val length = a.totalDistanceM / 3
        val w = ElevationWindow(length * .5, length * 1.5)
        val m = a.metrics(w)
        assertEquals(10.0, m.ascentM!!, 1e-8)
        assertEquals(0.0, m.descentM!!, 0.0)
        assertEquals(10.0 / length * 100, m.meanAbsoluteGradePercent!!, 1e-8)
        assertEquals(5.0, m.minimumRawElevationM!!, 1e-8)
        assertEquals(15.0, m.maximumRawElevationM!!, 1e-8)
        assertEquals(1.0, m.coverageRatio!!, 1e-8)
    }

    @Test fun boundedDisplayKeepsExtremaAndNeverUsesSamplingForStatistics() {
        val heights = MutableList<Double?>(10_000) { 10.0 }
        heights[123] = 200.0
        heights[8_765] = -100.0
        val a = RouteElevationAnalysis.build(track(heights))
        val m = a.metrics(all(a))
        val paths = a.profile(all(a), 64)
        assertTrue(paths.sumOf { it.size } <= 64)
        assertTrue(paths.flatten().any { it.rawElevationM == 200.0 })
        assertTrue(paths.flatten().any { it.rawElevationM == -100.0 })
        assertEquals(m, a.metrics(all(a)))
        assertEquals(0.0, m.ascentM!!, 0.0)
    }

    @Test fun datelineInterpolationStaysOnShortestEdge() {
        val source = track(listOf(10.0, 20.0))
        val segment = source.segments.single()
        val a = RouteElevationAnalysis.build(source.copy(segments = listOf(segment.copy(points = listOf(
            segment.points[0].copy(coordinate = Wgs84Coordinate(0.0, 179.9)),
            segment.points[1].copy(coordinate = Wgs84Coordinate(0.0, -179.9)),
        )))))
        assertEquals(-180.0, a.positionOnSegment(0, 0, .5)!!.coordinate.longitudeDeg, 1e-8)
        assertTrue(a.totalDistanceM < 23_000)
    }

    @Test fun boundedDisplayRetainsSeparateInteriorPeaksAndValleys() {
        val heights = MutableList<Double?>(2_000) { 100.0 }
        heights[70] = 180.0
        heights[350] = 20.0
        heights[650] = 170.0
        heights[950] = 30.0
        heights[1_700] = 300.0
        heights[1_850] = -100.0
        val source = track(heights)
        val a = RouteElevationAnalysis.build(source)
        val metrics = a.metrics(all(a))
        val points = a.profile(all(a), 32).flatten()
        assertTrue(points.size <= 32)
        for (index in listOf(70, 350, 650, 950, 1_700, 1_850)) {
            assertTrue("Missing local extremum at $index", points.any { it.startPointIndex == index })
        }
        assertEquals(0.0, points.first().distanceM, 0.0)
        assertEquals(a.totalDistanceM, points.last().distanceM, 0.0)
        assertEquals(metrics, a.metrics(all(a)))
        assertEquals(heights, source.segments.single().points.map { it.elevationM })
    }

    @Test fun peakPreservingDisplayDoesNotJoinAcrossSkippedMissingHeights() {
        val heights = MutableList<Double?>(2_000) { 100.0 }
        heights[70] = 180.0
        heights[1_000] = null
        heights[1_350] = 20.0
        val a = RouteElevationAnalysis.build(track(heights))
        val paths = a.profile(all(a), 32)
        assertTrue(paths.sumOf { it.size } <= 32)
        assertTrue(paths.flatten().any { it.startPointIndex == 70 })
        assertTrue(paths.flatten().any { it.startPointIndex == 1_350 })
        assertTrue(paths.size >= 2)
        assertTrue(paths.all { path -> path.all { it.startPointIndex < 1_000 } || path.all { it.startPointIndex > 1_000 } })
        assertNull(a.positionOnSegment(0, 999, .5)!!.rawElevationM)
    }

    @Test fun displayBudgetIncludesInterpolatedWindowEndpoints() {
        val a = RouteElevationAnalysis.build(track(List(200) { ((it * 17) % 31).toDouble() }))
        val step = a.totalDistanceM / 199
        val w = ElevationWindow(step * .25, a.totalDistanceM - step * .25)
        listOf(4, 5, 8, 64).forEach { budget ->
            val points = a.profile(w, budget).flatten()
            assertTrue("budget=$budget actual=${points.size}", points.size <= budget)
            assertEquals(w.startM, points.first().distanceM, 1e-8)
            assertEquals(w.endM, points.last().distanceM, 1e-8)
        }
    }
}
