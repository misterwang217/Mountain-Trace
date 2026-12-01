package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test

class ElevationProfileTest {
    @Test fun sparseKnownRunCannotDisappearBecauseMostSourceAltitudesAreMissing() {
        val values = MutableList<Double?>(1_100) { null }
        values[0] = 0.0
        values[8] = 10.0
        values[1_099] = 20.0
        val profile = ElevationProfileBuilder.build(track(values))
        assertEquals(3, profile.knownPointCount)
        assertEquals(listOf(1, 1, 1), profile.segments.map { it.size })
        assertEquals(8f / 1_099, profile.segments[1].single().x, 0f)
        assertEquals(0.5f, profile.segments[1].single().y, 0f)
    }
    private fun track(vararg segments: List<Double?>): Track = Track("synthetic", null,
        segments.mapIndexed { segmentIndex, values -> TrackSegment(0, segmentIndex, segmentIndex,
            values.mapIndexed { i, altitude -> TrackPoint(i, 0, segmentIndex, i, Wgs84Coordinate(0.0, 0.0),
                altitude, if (altitude == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                null, null, SourceStatus.SOURCE_MISSING) }) }, 1, emptySet())

    @Test fun missingAndEmptyRemainUnknown() {
        listOf(track(), track(listOf(null, null))).forEach {
            val profile = ElevationProfileBuilder.build(it)
            assertEquals(0, profile.knownPointCount)
            assertNull(profile.minimumM)
            assertTrue(profile.segments.isEmpty())
        }
    }

    @Test fun gapsAndSourceSegmentsNeverConnect() {
        val profile = ElevationProfileBuilder.build(track(listOf(10.0, 20.0, null, 30.0), listOf(40.0)))
        assertEquals(listOf(2, 1, 1), profile.segments.map { it.size })
        assertEquals(4, profile.knownPointCount)
        assertEquals(5, profile.sourcePointCount)
        assertEquals(1f, profile.segments.first().first().y, 0f)
        assertEquals(0f, profile.segments.last().last().y, 0f)
    }

    @Test fun flatAndSingletonAreCenteredVertically() {
        val profile = ElevationProfileBuilder.build(track(listOf(-5.0)))
        assertEquals(NormalizedTrackPoint(0.5f, 0.5f), profile.segments.single().single())
        assertTrue(ElevationProfileBuilder.build(track(listOf(0.0, 0.0))).segments.single().all { it.y == 0.5f })
    }

    @Test fun sampledPreviewKeepsGlobalExtremaAndHardCap() {
        val values = MutableList<Double?>(100_000) { 10.0 }
        values[123] = -100.0
        values[456] = 500.0
        val profile = ElevationProfileBuilder.build(track(values))
        assertTrue(profile.displayPointCount <= 512)
        assertTrue(profile.segments.flatten().any { it.y == 0f })
        assertTrue(profile.segments.flatten().any { it.y == 1f })
        assertEquals(-100.0, profile.minimumM!!, 0.0)
        assertEquals(500.0, profile.maximumM!!, 0.0)
    }

    @Test fun extremeFiniteValuesNormalizeAndOutlineOptInIsExplicit() {
        val source = track(listOf(-Double.MAX_VALUE, 0.0, Double.MAX_VALUE))
        assertTrue(ElevationProfileBuilder.build(source).segments.flatten().all { it.y.isFinite() && it.y in 0f..1f })
        assertNull(TrackOutlineBuilder.build(source).elevationProfile)
        assertEquals(3, TrackOutlineBuilder.build(source, includeElevation = true).elevationProfile!!.knownPointCount)
    }

    @Test fun everyKnownPointWithinCapSurvivesEvenWhenMostSourcePointsAreUnknown() {
        val values = MutableList<Double?>(10_000) { null }
        repeat(512) { values[it * 17] = (it % 31).toDouble() }
        val profile = ElevationProfileBuilder.build(track(values))
        assertEquals(512, profile.displayPointCount)
        assertEquals(512, profile.segments.size)
        assertEquals((0 until 512).map { it * 17f / 9_999 }, profile.segments.flatten().map { it.x })
    }

    @Test fun longKnownRunsPreserveBothBoundariesAndInteriorGlobalExtrema() {
        val first = MutableList<Double?>(400) { 10.0 }.apply { this[13] = -100.0 }
        val second = MutableList<Double?>(400) { 20.0 }.apply { this[19] = 500.0 }
        val third = MutableList<Double?>(400) { 30.0 }
        val source = track(first + listOf(null) + second, third)
        val snapshot = source.segments.map { it.points.toList() }
        val profile = ElevationProfileBuilder.build(source)
        assertEquals(512, profile.displayPointCount)
        assertEquals(3, profile.segments.size)
        val endpoints = profile.segments.flatMap { listOf(it.first().x, it.last().x) }
        assertEquals(listOf(0, 399, 401, 800, 801, 1_200).map { it.toFloat() / 1_200 }, endpoints)
        assertTrue(profile.segments.flatten().any { it.y == 0f })
        assertTrue(profile.segments.flatten().any { it.y == 1f })
        assertEquals(snapshot, source.segments.map { it.points })
    }

    @Test fun requiredEndpointsExactlyAtCapLeaveNoInteriorBudget() {
        val profile = ElevationProfileBuilder.build(track(*Array(256) { segment ->
            listOf(segment * 3.0, segment * 3.0 + 1, segment * 3.0 + 2)
        }))
        assertEquals(512, profile.displayPointCount)
        assertEquals(List(256) { 2 }, profile.segments.map { it.size })
        assertEquals(0f, profile.segments.first().first().x, 0f)
        assertEquals(1f, profile.segments.last().last().x, 0f)
    }

    @Test fun excessiveFragmentationKeepsHardCapAndExtremaWithoutConnectingGaps() {
        val values = (0 until 1_024).flatMap { listOf(it.toDouble(), null) }
        val profile = ElevationProfileBuilder.build(track(values))
        assertEquals(512, profile.displayPointCount)
        assertTrue(profile.segments.all { it.size == 1 })
        assertEquals(1_024, profile.knownPointCount)
        assertEquals(2_048, profile.sourcePointCount)
        assertEquals(0.0, profile.minimumM!!, 0.0)
        assertEquals(1_023.0, profile.maximumM!!, 0.0)
        assertTrue(profile.segments.flatten().any { it.y == 0f })
        assertTrue(profile.segments.flatten().any { it.y == 1f })
        assertTrue(profile.segments.flatten().zipWithNext().all { (a, b) -> a.x < b.x })
    }

    @Test fun fragmentedFlatAltitudeDeduplicatesExtremaAndFillsRemainingBudget() {
        val profile = ElevationProfileBuilder.build(track(List(1_024) { listOf(10.0, null) }.flatten()))
        assertEquals(512, profile.displayPointCount)
        assertEquals(1_024, profile.knownPointCount)
        assertTrue(profile.segments.all { it.size == 1 && it.single().y == 0.5f })
        assertTrue(profile.segments.flatten().zipWithNext().all { (a, b) -> a.x < b.x })
        assertEquals(10.0, profile.minimumM!!, 0.0)
        assertEquals(profile.minimumM, profile.maximumM)
    }
}
