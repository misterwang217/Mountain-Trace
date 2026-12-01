package com.example.shanji.dev.ui

import android.media.ExifInterface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PhotoOrientationTest {
    @Test fun allEightDirectionsMapAsSpecifiedIncludingMirrors() {
        val expected = listOf(2f to 3f, -2f to 3f, -2f to -3f, 2f to -3f,
            3f to 2f, -3f to 2f, -3f to -2f, 3f to -2f)
        expected.forEachIndexed { index, (x, y) ->
            val points = floatArrayOf(2f, 3f)
            photoOrientationMatrix(index + 1).mapPoints(points)
            assertEquals(x, points[0], 0.0001f)
            assertEquals(y, points[1], 0.0001f)
        }
    }

    @Test fun unknownOrientationFallsBackToUnchangedImage() {
        listOf(-1, 0, 9, 999).forEach { assertTrue(photoOrientationMatrix(it).isIdentity) }
    }

    @Test fun unreadableMetadataDefaultsToNormalWithoutWritingAnything() {
        val absent = File("missing-synthetic-photo-orientation.jpg")
        assertFalse(absent.exists())
        assertEquals(ExifInterface.ORIENTATION_NORMAL, readPhotoOrientation(absent))
        assertFalse(absent.exists())
    }
}
