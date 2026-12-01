package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecordingMediaTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun pinsSurviveReopenAndDeletionIsLimitedToTheirOwnRecording() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val point = Wgs84Coordinate(23.16, 113.29)
        RecordingMedia(files.root, first).add("Pin", point)
        RecordingMedia(files.root, second).add("Other pin", point)

        val reopened = RecordingMedia(files.root, first)
        val item = reopened.read().single()
        assertEquals("Pin", item.title)
        assertEquals(point, item.coordinate)
        assertNull(item.photo)
        assertTrue(reopened.deleteSavedItems())
        assertTrue(reopened.read().isEmpty())
        assertEquals("Other pin", RecordingMedia(files.root, second).read().single().title)
    }
}
