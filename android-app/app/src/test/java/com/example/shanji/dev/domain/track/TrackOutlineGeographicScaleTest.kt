package com.example.shanji.dev.domain.track

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos

class TrackOutlineGeographicScaleTest {
    private fun track(coordinates: List<Wgs84Coordinate>): Track = Track(
        "0".repeat(64),null,listOf(TrackSegment(0,0,0,coordinates.mapIndexed { index, coordinate ->
            TrackPoint(index,0,0,index,coordinate,null,SourceStatus.SOURCE_MISSING,null,null,SourceStatus.SOURCE_MISSING)
        })),1,emptySet(),
    )
    private fun equalMetreRectangle(latitude: Double): Track {
        val latitudeDelta = Math.toDegrees(100.0 / 6_371_008.8)
        val longitudeDelta = latitudeDelta / cos(Math.toRadians(latitude))
        return track(listOf(
            Wgs84Coordinate(latitude-latitudeDelta/2,120.0-longitudeDelta/2),
            Wgs84Coordinate(latitude-latitudeDelta/2,120.0+longitudeDelta/2),
            Wgs84Coordinate(latitude+latitudeDelta/2,120.0+longitudeDelta/2),
            Wgs84Coordinate(latitude+latitudeDelta/2,120.0-longitudeDelta/2),
        ))
    }
    @Test fun equalMetreSidesAtSixtyDegreesMustNotLookTwiceAsWide() {
        val source = equalMetreRectangle(60.0)
        val raw = source.segments.single().points
        val physicalRatio = TrackAnalyzer.distanceM(raw[0].coordinate,raw[1].coordinate) /
            TrackAnalyzer.distanceM(raw[1].coordinate,raw[2].coordinate)
        assertEquals(1.0,physicalRatio,0.0001)
        val outline = TrackOutlineBuilder.build(source).segments.single().points
        val drawnRatio = (outline[1].x-outline[0].x)/(outline[1].y-outline[2].y)
        assertEquals(physicalRatio,drawnRatio.toDouble(),0.0001)
    }
    @Test fun metreAspectIsConsistentAcrossEquatorGuangzhouAndBothHemispheres() {
        for (latitude in listOf(0.0,23.0,45.0,-23.0,-60.0)) {
            val source=equalMetreRectangle(latitude)
            val snapshot=source.copy()
            val outline=TrackOutlineBuilder.build(source).segments.single().points
            val width=outline[1].x-outline[0].x
            val height=outline[1].y-outline[2].y
            assertEquals(1.0,(width/height).toDouble(),0.0001)
            assertEquals(snapshot,source)
        }
    }
    @Test fun equalAngularSidesAtSixtyDegreesCorrectlyHaveHalfThePhysicalWidth() {
        val source=track(listOf(Wgs84Coordinate(59.9995,119.9995),Wgs84Coordinate(59.9995,120.0005),
            Wgs84Coordinate(60.0005,120.0005),Wgs84Coordinate(60.0005,119.9995)))
        val outline=TrackOutlineBuilder.build(source).segments.single().points
        assertEquals(0.5,((outline[1].x-outline[0].x)/(outline[1].y-outline[2].y)).toDouble(),0.0001)
    }
    @Test fun exactPoleCoordinatesRemainCoincidentAndNearPoleValuesStayFinite() {
        for (latitude in listOf(-90.0,90.0)) {
            val outline=TrackOutlineBuilder.build(track(listOf(Wgs84Coordinate(latitude,-120.0),Wgs84Coordinate(latitude,120.0))))
            assertTrue(outline.segments.single().points.all { it==NormalizedTrackPoint(0.5f,0.5f) })
        }
        val near=TrackOutlineBuilder.build(track(listOf(Wgs84Coordinate(89.9999,120.0),Wgs84Coordinate(89.99999,120.01))))
        assertTrue(near.segments.single().points.all { it.x.isFinite() && it.y.isFinite() && it.x in 0f..1f && it.y in 0f..1f })
    }
    @Test fun displayThinningCannotChangeReferenceLatitudeOrSourceAnalysis() {
        val source=equalMetreRectangle(23.0)
        val before=TrackAnalyzer().analyze(source)
        val full=TrackOutlineBuilder.build(source)
        val reduced=TrackOutlineBuilder.build(source,maxDisplayPoints=2)
        assertEquals(full.segments.single().points.first(),reduced.segments.single().points.first())
        assertEquals(full.segments.single().points.last(),reduced.segments.single().points.last())
        assertEquals(before,TrackAnalyzer().analyze(source))
        assertEquals(4,reduced.sourcePointCount)
        assertEquals(2,reduced.displayPointCount)
    }
}
