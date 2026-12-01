package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test

class ActivityDeletionPresentationTest {
    private fun saved(id: String, revision: Long = 0): SavedActivity {
        val activity = ActivityRow(id, "asset", "summary", "2026-10-10", "source_time", "date", null,
            null, null, 0, 0, origin = "gpx_import").copy(revision = revision)
        val asset = AssetRow("asset", "content", "tracks/a.gpx", "0".repeat(64), 1, "route.gpx", 0, 0)
        val summary = TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", SummaryStatus.PARTIAL,
            emptyMap(), 1, 1, 1, 0.0, 0.0, emptySet())
        return SavedActivity(activity, asset, summary)
    }

    @Test fun confirmationCapturesIdentityRevisionAndDisplayedTitle() {
        val item = saved("a", 7).let { it.copy(activity = it.activity.copy(title = "待删除路线")) }
        assertEquals(ActivityDeletionTarget("a", 7, "待删除路线"), deletionTarget(item))
    }

    @Test fun confirmationRejectsSelectionChangeRevisionChangeAndMissingActivity() {
        val target = deletionTarget(saved("a", 7))
        assertTrue(deletionTargetMatches(target, "a", listOf(saved("a", 7))))
        assertFalse(deletionTargetMatches(target, "b", listOf(saved("a", 7), saved("b"))))
        assertFalse(deletionTargetMatches(target, "a", listOf(saved("a", 8))))
        assertFalse(deletionTargetMatches(target, "a", emptyList()))
        assertFalse(deletionTargetMatches(target, null, listOf(saved("a", 7))))
    }

    @Test fun failedHistoryRefreshRemovesDeletedItemAndPreservesOtherActivities() {
        val state = ImportScreenState(loading = false, busy = true, activities = listOf(saved("a"), saved("b")))
        val deleted = activityDeletedState(state, "a", null, false)
        assertEquals(listOf("b"), deleted.activities.map { it.activity.id })
        assertFalse(deleted.busy)
        assertTrue(deleted.message!!.contains("已从本机档案删除"))
        assertTrue(deleted.error!!.contains("删除已完成"))
    }

    @Test fun successClearsOnlyDeletedSelectionPreviewsAndShareStatus() {
        val state = ImportScreenState(selectedId = "a", activities = listOf(saved("a"), saved("b")),
            photoPreviews = listOf(ActivityPhotoPreview("photo", null)), loadingPhotos = true,
            checkingGpxShare = true, trackPreviewLoading = true, trackPreviewLoaded = true,
            photoCaptionSavedId = "photo", trackPreviewMessage = "old")
        val deleted = activityDeletedState(state, "a", listOf(saved("b")), false)
        assertNull(deleted.selectedId)
        assertTrue(deleted.photoPreviews.isEmpty())
        assertFalse(deleted.loadingPhotos)
        assertFalse(deleted.checkingGpxShare)
        assertFalse(deleted.trackPreviewLoading)
        assertFalse(deleted.trackPreviewLoaded)
        assertNull(deleted.photoCaptionSavedId)
        assertNull(deleted.trackPreviewMessage)
        assertNull(deleted.error)
    }

    @Test fun deletingDifferentActivityPreservesCurrentDetail() {
        val state = ImportScreenState(selectedId = "b", activities = listOf(saved("a"), saved("b")),
            photoPreviews = listOf(ActivityPhotoPreview("photo-b", null)), trackPreviewLoaded = true)
        val deleted = activityDeletedState(state, "a", listOf(saved("b")), false)
        assertEquals("b", deleted.selectedId)
        assertEquals(state.photoPreviews, deleted.photoPreviews)
        assertTrue(deleted.trackPreviewLoaded)
    }

    @Test fun partialCleanupStillCountsAsDeletionAndCannotResurrectFromStaleHistory() {
        val state = ImportScreenState(activities = listOf(saved("a"), saved("b")),
            duplicateCandidate = saved("a"), duplicateSaveConfirmed = true)
        val deleted = activityDeletedState(state, "a", state.activities, true)
        assertEquals(listOf("b"), deleted.activities.map { it.activity.id })
        assertTrue(deleted.message!!.contains("仍保留"))
        assertNull(deleted.error)
        assertNull(deleted.duplicateCandidate)
        assertFalse(deleted.duplicateSaveConfirmed)
    }
    @Test fun confirmedAbsenceClearsGhostSelectionEvenWhenRefreshFailsWithoutClaimingDeletion() {
        val current = ImportScreenState(selectedId = "a", activities = listOf(saved("a"), saved("b")),
            photoPreviews = listOf(ActivityPhotoPreview("a-photo", null)), trackPreviewLoaded = true)
        val absent = activityAbsentState(current, "a", null)
        assertEquals(listOf("b"), absent.activities.map { it.activity.id })
        assertNull(absent.selectedId)
        assertTrue(absent.photoPreviews.isEmpty())
        assertFalse(absent.trackPreviewLoaded)
        assertEquals("活动已不存在，已更新列表。", absent.message)
        assertFalse(absent.error!!.contains("删除已完成"))
    }

}
