package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class PhotoViewTransformTest {
    private fun PhotoViewTransform.move(zoom: Float, x: Float = 0f, y: Float = 0f,
        width: Float = 400f, height: Float = 200f) =
        update(zoom, x, y, 200f, 200f, width, height)

    @Test fun fitCannotBeDraggedAndZoomStaysBetweenOneAndFour() {
        assertEquals(PhotoViewTransform(), PhotoViewTransform().move(1f, 1000f, -1000f))
        assertEquals(4f, PhotoViewTransform().move(Float.MAX_VALUE).scale, 0f)
        assertEquals(PhotoViewTransform(), PhotoViewTransform(4f, 200f, 100f).move(0.01f))
    }

    @Test fun landscapeLetterboxCannotPanVerticallyUntilItOverflows() {
        assertEquals(PhotoViewTransform(2f, 100f, 0f), PhotoViewTransform().move(2f, 1000f, 1000f))
        assertEquals(PhotoViewTransform(4f, -300f, -100f), PhotoViewTransform().move(4f, -1000f, -1000f))
    }

    @Test fun portraitBoundsFollowOrientedImageDimensions() {
        assertEquals(PhotoViewTransform(2f, 0f, -100f),
            PhotoViewTransform().move(2f, 1000f, -1000f, 200f, 400f))
    }

    @Test fun zoomOutReclampsBothAxesAndPreservesCentreRelativePosition() {
        assertEquals(PhotoViewTransform(2f, 80f, 0f), PhotoViewTransform(4f, 160f, 80f).move(0.5f))
        assertEquals(PhotoViewTransform(2f, 100f, 0f), PhotoViewTransform(4f, 300f, 100f).move(0.5f))
    }

    @Test fun resizeClampsExistingPanAndResetReturnsToFit() {
        val moved = PhotoViewTransform(4f, 300f, 100f)
        assertEquals(PhotoViewTransform(4f, 100f, 100f), moved.move(1f, width = 100f, height = 200f))
        assertEquals(PhotoViewTransform(), moved.update(1f, 0f, 0f, 0f, 200f, 400f, 200f))
        assertEquals(PhotoViewTransform(), PhotoViewTransform().move(1f))
    }

    @Test fun invalidGestureCannotPoisonDisplayState() {
        val original = PhotoViewTransform(2f, 40f, 0f)
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -1f)
            .forEach { assertEquals(original, original.move(it)) }
        assertEquals(original, original.move(1f, Float.NaN))
        assertEquals(original, original.move(1f, y = Float.POSITIVE_INFINITY))
    }
}
