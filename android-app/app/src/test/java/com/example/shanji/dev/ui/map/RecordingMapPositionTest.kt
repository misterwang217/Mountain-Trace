package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingMapPositionTest {
    private fun track(vararg segments: List<Wgs84Coordinate>) = MapDisplayTrack(segments.toList(),
        segments.sumOf { it.size }, segments.sumOf { it.size })

    @Test fun latestSavedPointRemainsVisibleAfterStartingNewSegment() {
        val a = Wgs84Coordinate(27.0, 114.0)
        val b = Wgs84Coordinate(28.0, 115.0)
        assertEquals(b, recordingMapCoordinate(track(listOf(a), listOf(b), emptyList())))
    }

    @Test fun noMarkerBeforeFirstSavedPoint() {
        assertNull(recordingMapCoordinate(track(emptyList())))
        assertNull(recordingMapCoordinate(null))
    }
}
