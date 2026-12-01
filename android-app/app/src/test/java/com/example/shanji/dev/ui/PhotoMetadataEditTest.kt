package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class PhotoMetadataEditTest {
    @Test fun closingChangedCaptionRequiresConfirmationIncludingClearingSavedText() {
        assertEquals(PhotoCaptionCloseAction.CONFIRM_DISCARD, photoCaptionCloseAction(false, "新说明", "原说明"))
        assertEquals(PhotoCaptionCloseAction.CONFIRM_DISCARD, photoCaptionCloseAction(false, "", "原说明"))
        assertEquals(PhotoCaptionCloseAction.CONFIRM_DISCARD, photoCaptionCloseAction(false, " 原说明 ", "原说明"))
        assertEquals(PhotoCaptionCloseAction.CONFIRM_DISCARD, photoCaptionCloseAction(false, "新说明", null))
    }

    @Test fun unchangedOrBlankEquivalentCaptionCanCloseDirectly() {
        assertEquals(PhotoCaptionCloseAction.CLOSE, photoCaptionCloseAction(false, "原说明", "原说明"))
        assertEquals(PhotoCaptionCloseAction.CLOSE, photoCaptionCloseAction(false, " \n\t", null))
        assertEquals(PhotoCaptionCloseAction.CLOSE, photoCaptionCloseAction(false, "", null))
    }

    @Test fun inFlightSaveBlocksClosingForBothCleanAndDirtyCaption() {
        assertEquals(PhotoCaptionCloseAction.BLOCK, photoCaptionCloseAction(true, "原说明", "原说明"))
        assertEquals(PhotoCaptionCloseAction.BLOCK, photoCaptionCloseAction(true, "新说明", "原说明"))
        assertEquals(PhotoCaptionCloseAction.BLOCK, photoCaptionCloseAction(true, "", null))
    }

    @Test fun movingProducesFullOrderWithoutChangingInput() {
        val original = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), movedPhotoOrder(original, "b", -1))
        assertEquals(listOf("a", "c", "b"), movedPhotoOrder(original, "b", 1))
        assertEquals(listOf("a", "b", "c"), original)
    }

    @Test fun boundaryOrInvalidMovesDoNotWrite() {
        val original = listOf("a", "b", "c")
        assertNull(movedPhotoOrder(original, "a", -1))
        assertNull(movedPhotoOrder(original, "c", 1))
        assertNull(movedPhotoOrder(original, "missing", 1))
        assertNull(movedPhotoOrder(original, "b", 0))
        assertNull(movedPhotoOrder(original, "b", 2))
        assertNull(movedPhotoOrder(listOf("a", "a"), "a", 1))
    }

    @Test fun captionBlankClearsButNonblankWhitespaceIsPreserved() {
        assertNull(normalizedPhotoCaption(" \n\t"))
        assertNull(normalizedPhotoCaption(""))
        assertEquals(" 山顶留影 ", normalizedPhotoCaption(" 山顶留影 "))
        assertEquals(500, normalizedPhotoCaption("字".repeat(PHOTO_CAPTION_LIMIT))!!.length)
    }

    @Test fun editingRequiresSelectedActivityAndFullyLoadedPhotoList() {
        val ready = ImportScreenState(loading = false, selectedId = "activity")
        assertTrue(photoMetadataEditAllowed(ready, "activity"))
        assertFalse(photoMetadataEditAllowed(ready, "other"))
        assertFalse(photoMetadataEditAllowed(ready.copy(selectedId = null), "activity"))
        assertFalse(photoMetadataEditAllowed(ready.copy(busy = true), "activity"))
        assertFalse(photoMetadataEditAllowed(ready.copy(loading = true), "activity"))
        assertFalse(photoMetadataEditAllowed(ready.copy(loadingPhotos = true), "activity"))
        assertFalse(photoMetadataEditAllowed(ready.copy(photoLoadFailed = true), "activity"))
    }
}
