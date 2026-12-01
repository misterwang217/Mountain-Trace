package com.example.shanji.dev.ui.map

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ElevationLabelLayoutTest {
    @Test fun allCornersKeepCompleteLabelInsideViewport() {
        for (x in listOf(0f, 150f, 300f)) for (y in listOf(0f, 150f, 300f)) {
            val box = placeElevationLabel(x, y, 140f, 50f, 300f, 300f, 8f, emptyList())!!
            assertTrue(box.left >= 0 && box.top >= 0)
            assertTrue(box.left + box.width <= 300 && box.top + box.height <= 300)
        }
    }
    @Test fun coincidentEndpointYieldsToSelectedReadout() {
        val selected = placeElevationLabel(150f, 150f, 140f, 50f, 300f, 300f, 8f, emptyList())!!
        val endpoint = placeElevationLabel(150f, 150f, 140f, 50f, 300f, 300f, 8f, listOf(selected))!!
        assertFalse(endpoint.overlaps(selected, 8f))
        assertNull(placeElevationLabel(30f, 30f, 60f, 60f, 60f, 60f, 8f,
            listOf(ElevationLabelBox(0f, 0f, 60f, 60f))))
    }
    @Test fun offscreenOrUnavailableViewportDoesNotPinFalseLocation() {
        assertNull(placeElevationLabel(-1f, 30f, 60f, 30f, 300f, 300f, 8f, emptyList()))
        assertNull(placeElevationLabel(30f, 301f, 60f, 30f, 300f, 300f, 8f, emptyList()))
        assertNull(placeElevationLabel(0f, 0f, 60f, 30f, 0f, 0f, 8f, emptyList()))
        assertNull(placeElevationLabel(30f, 30f, 301f, 30f, 300f, 300f, 8f, emptyList()))
    }
    @Test fun bitmapPreservesTwoRowsAndFitsLargeFonts() {
        val one = elevationLabelBitmap("选中 0.39 km", 3f, 3f, 800)
        val two = elevationLabelBitmap("选中 0.39 km\n海拔 -3.2 m", 3f, 3f, 800)
        assertTrue(two.height > one.height)
        assertEquals(one.width, two.width)
        val narrow = elevationLabelBitmap("选中 12345.67 km\n海拔缺失", 8f, 3f, 180)
        assertTrue(narrow.width <= 180)
        assertTrue(narrow.height > 0)
        val topInk = (0 until two.height / 2).sumOf { y -> (0 until two.width).count { x ->
            val color = two.getPixel(x, y); android.graphics.Color.alpha(color) > 0 && android.graphics.Color.red(color) < 100
        } }
        val bottomInk = (two.height / 2 until two.height).sumOf { y -> (0 until two.width).count { x ->
            val color = two.getPixel(x, y); android.graphics.Color.alpha(color) > 0 && android.graphics.Color.red(color) < 100
        } }
        assertTrue(topInk > 0 && bottomInk > 0)
    }
}
