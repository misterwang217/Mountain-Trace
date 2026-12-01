package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityPhotoRow
import org.junit.Assert.*
import org.junit.Test

class PhotoDeletionPresentationTest {
    private val row = ActivityPhotoRow("p", "a", "photos/p.jpg", "image/jpeg", 8, "0".repeat(64), 1, "说明", 7)
    private val target = PhotoDeletionTarget("a", "活动", row)
    private fun preview(value: ActivityPhotoRow = row) = ActivityPhotoPreview(value.id, null, value.caption, value)

    @Test fun confirmationUsesCompleteRowAndCurrentActivityRatherThanIndex() {
        assertTrue(photoDeletionTargetMatches(target, "a", listOf(preview(row.copy(id = "other")), preview())))
        assertFalse(photoDeletionTargetMatches(target, "b", listOf(preview())))
        assertFalse(photoDeletionTargetMatches(target, "a", listOf(preview(row.copy(caption = "已修改")))))
        assertFalse(photoDeletionTargetMatches(target, "a", listOf(preview(row.copy(sortOrder = 8)))))
        assertFalse(photoDeletionTargetMatches(target, "a", listOf(preview(row.copy(relativePath = "photos/replaced.jpg")))))
        assertFalse(photoDeletionTargetMatches(target, "a", listOf(preview().copy(deletionIdentity = null))))
        assertFalse(photoDeletionTargetMatches(target, "a", emptyList()))
    }

    @Test fun failedRefreshCannotResurrectDeletedPhotoAndPreservesOtherPhotosAndTrack() {
        val other = preview(row.copy(id = "other"))
        val before = ImportScreenState(selectedId = "a", busy = true, photoPreviews = listOf(preview(), other),
            trackPreviewLoaded = true, trackPreviewMessage = "轨迹", photoCaptionSavedId = "p")
        val after = photoRemovedState(before, target, null, false, false, true)
        assertEquals(listOf(other), after.photoPreviews)
        assertEquals("a", after.selectedId)
        assertEquals(before.activities, after.activities)
        assertTrue(after.trackPreviewLoaded)
        assertEquals("轨迹", after.trackPreviewMessage)
        assertNull(after.photoCaptionSavedId)
        assertTrue(after.photoLoadFailed)
        assertFalse(after.busy)
        assertTrue(after.error!!.contains("刷新失败"))
    }

    @Test fun staleRefreshFilteredAndPendingFileRetentionExplicit() {
        val before = ImportScreenState(selectedId = "a", photoPreviews = listOf(preview()))
        val after = photoRemovedState(before, target, listOf(preview()), true, false, false)
        assertTrue(after.photoPreviews.isEmpty())
        assertTrue(after.message!!.contains("文件仍保留"))
        assertNull(after.error)
    }

    @Test fun unrelatedActivityAndPhotoEditStatusStayIntact() {
        val before = ImportScreenState(selectedId = "b", photoPreviews = listOf(preview(row.copy(activityId = "b"))),
            loadingPhotos = true, photoLoadFailed = true, photoCaptionSavedId = "p", trackPreviewLoading = true)
        val after = photoRemovedState(before, target, emptyList(), false, false, false)
        assertEquals(before.photoPreviews, after.photoPreviews)
        assertEquals(before.selectedId, after.selectedId)
        assertEquals(before.loadingPhotos, after.loadingPhotos)
        assertEquals(before.photoLoadFailed, after.photoLoadFailed)
        assertEquals(before.photoCaptionSavedId, after.photoCaptionSavedId)
        assertTrue(after.trackPreviewLoading)
    }

    @Test fun confirmedAbsenceRemovesGhostWithoutClaimingDeletion() {
        val after = photoRemovedState(ImportScreenState(selectedId = "a", photoPreviews = listOf(preview())),
            target, null, false, true, false)
        assertTrue(after.photoPreviews.isEmpty())
        assertEquals("照片已不存在，已移除失效预览。", after.message)
        assertFalse(after.message!!.contains("已从活动档案删除"))
    }
    @Test fun newerDetailLoadRemainsActiveWhileAuthoritativeDeletionFiltersTarget() {
        val before = ImportScreenState(selectedId = "a", loadingPhotos = true, photoLoadFailed = true,
            photoPreviews = listOf(preview()))
        val after = photoRemovedState(before, target, null, false, false, false, detailCurrent = false)
        assertTrue(after.loadingPhotos)
        assertTrue(after.photoLoadFailed)
        assertTrue(after.photoPreviews.isEmpty())
    }

}
