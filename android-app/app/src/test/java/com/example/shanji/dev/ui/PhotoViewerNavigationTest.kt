package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class PhotoViewerNavigationTest {
    @Test fun singlePhotoHasNoEnabledNeighbour() {
        assertEquals(PhotoViewerPosition(1, 1, null, null), photoViewerPosition(listOf("a"), "a"))
    }

    @Test fun openingAnyPhotoUsesItsSavedPositionWithoutSorting() {
        val order = listOf("z", "a", "m")
        assertEquals(PhotoViewerPosition(1, 3, null, "a"), photoViewerPosition(order, "z"))
        assertEquals(PhotoViewerPosition(2, 3, "z", "m"), photoViewerPosition(order, "a"))
        assertEquals(PhotoViewerPosition(3, 3, "a", null), photoViewerPosition(order, "m"))
    }

    @Test fun forwardAndBackwardTraversalVisitEveryPhotoWithoutWrapping() {
        val order = List(20) { "photo-$it" }
        fun walk(start: String, next: (PhotoViewerPosition) -> String?): List<String> {
            val visited = mutableListOf<String>()
            var current: String? = start
            while (current != null) {
                visited += current
                current = next(checkNotNull(photoViewerPosition(order, current)))
            }
            return visited
        }
        assertEquals(order, walk(order.first()) { it.nextId })
        assertEquals(order.reversed(), walk(order.last()) { it.previousId })
    }

    @Test fun missingOrDuplicateIdsCannotSelectAnAmbiguousPhoto() {
        assertNull(photoViewerPosition(emptyList(), "a"))
        assertNull(photoViewerPosition(listOf("a", "b"), "other-activity-photo"))
        assertNull(photoViewerPosition(listOf("a", "a"), "a"))
    }

    @Test fun refreshedOrderKeepsIdentityAndRecomputesNeighboursWithoutWriting() {
        val original = listOf("a", "b", "c")
        val refreshed = listOf("c", "b", "a", "d")
        assertEquals(PhotoViewerPosition(2, 4, "c", "a"), photoViewerPosition(refreshed, "b"))
        assertEquals(listOf("a", "b", "c"), original)
        assertNull(photoViewerPosition(listOf("a", "c"), "b"))
    }
}
