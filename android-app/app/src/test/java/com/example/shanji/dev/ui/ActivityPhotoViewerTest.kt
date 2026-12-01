package com.example.shanji.dev.ui

import android.graphics.Bitmap
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ActivityPhotoViewerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun smallAndBoundaryImagesAreNotNeedlesslyDownsampled() {
        assertEquals(1, photoViewSampleSize(144, 200))
        assertEquals(1, photoViewSampleSize(2048, 2048))
        assertEquals(2, photoViewSampleSize(2049, 144))
    }

    @Test fun hugeAndNarrowImagesRemainBoundedUsingCeilingDimensions() {
        listOf(40000 to 30000, 1 to 100000, Int.MAX_VALUE to 1).forEach { (width, height) ->
            val sample = photoViewSampleSize(width, height)
            assertTrue((maxOf(width, height).toLong() + sample - 1) / sample <= 2048)
            assertEquals(0, sample and (sample - 1))
        }
    }

    @Test fun invalidDimensionsCannotStartBitmapDecode() {
        assertThrows(IllegalArgumentException::class.java) { photoViewSampleSize(0, 1) }
        assertThrows(IllegalArgumentException::class.java) { photoViewSampleSize(1, -1) }
        assertThrows(IllegalArgumentException::class.java) { photoViewSampleSize(1, 1, 0) }
    }

    @Test fun generatedLocalPhotoCanBeDecodedWithoutReadingUserData() {
        val photo = temporary.newFile("fixture.png")
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        photo.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        assertNotNull(decodePhotoForViewing(photo))
    }

    @Test fun missingOrUndecodableFileReturnsUnavailable() {
        assertNull(decodePhotoForViewing(File(temporary.root, "absent.png")))
    }
}
