package com.example.shanji.dev.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.example.shanji.dev.data.SavedActivity

internal data class ActivityDeletionTarget(val activityId: String, val revision: Long, val title: String)

internal fun deletionTarget(item: SavedActivity) = ActivityDeletionTarget(item.activity.id, item.activity.revision,
    activityDisplayName(item.activity.title, item.activity.origin, item.asset.originalName))

internal fun deletionTargetMatches(target: ActivityDeletionTarget, selectedId: String?, activities: List<SavedActivity>) =
    selectedId == target.activityId && activities.any { it.activity.id == target.activityId && it.activity.revision == target.revision }

@Composable
internal fun ActivityDeletionDialog(target: ActivityDeletionTarget, busy: Boolean, targetCurrent: Boolean,
    onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!busy) onCancel() }, title = { Text("删除这项活动？") },
        text = { Text("“${target.title}”及关联照片将从本机活动档案删除，无法撤销。地图路线与跟随也会移除。外部原始 GPX、手机相册原图和其他活动不会删除。" +
            if (!targetCurrent) "\n所选活动已变化，请取消后重新选择。" else "") },
        confirmButton = { TextButton(enabled = !busy && targetCurrent, onClick = onConfirm) { Text("确认删除") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("取消") } })
}

internal fun activityDeletedState(current: ImportScreenState, id: String, history: List<SavedActivity>?,
    cleanupPending: Boolean): ImportScreenState {
    val cleared = current.selectedId == id
    return current.copy(busy = false, cancellable = false, progress = "",
        activities = (history ?: current.activities).filterNot { it.activity.id == id },
        selectedId = if (cleared) null else current.selectedId,
        photoPreviews = if (cleared) emptyList() else current.photoPreviews,
        loadingPhotos = if (cleared) false else current.loadingPhotos,
        photoLoadFailed = if (cleared) false else current.photoLoadFailed,
        photoCaptionSavedId = if (cleared) null else current.photoCaptionSavedId,
        checkingGpxShare = if (cleared) false else current.checkingGpxShare,
        gpxShareIntent = if (cleared) null else current.gpxShareIntent,
        trackPreviewLoading = if (cleared) false else current.trackPreviewLoading,
        trackPreviewLoaded = if (cleared) false else current.trackPreviewLoaded,
        trackOutline = if (cleared) null else current.trackOutline,
        trackPreviewMessage = if (cleared) null else current.trackPreviewMessage,
        duplicateCandidate = current.duplicateCandidate?.takeUnless { it.activity.id == id },
        duplicateSaveConfirmed = if (current.duplicateCandidate?.activity?.id == id) false else current.duplicateSaveConfirmed,
        message = "活动已从本机档案删除。" + if (cleanupPending) "部分本机文件仍保留，不影响其他活动。" else "",
        error = if (history == null) "删除已完成，但活动列表刷新失败；请重新检查本地档案。" else null)
}

internal fun activityAbsentState(current: ImportScreenState, id: String, history: List<SavedActivity>?) =
    activityDeletedState(current, id, history, false).copy(
        message = "活动已不存在，已更新列表。",
        error = if (history == null) "活动列表刷新失败；已移除不存在的活动，请重新检查本地档案。" else null)
