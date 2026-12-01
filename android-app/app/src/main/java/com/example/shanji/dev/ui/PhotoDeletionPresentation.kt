package com.example.shanji.dev.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.example.shanji.dev.data.ActivityPhotoRow

internal data class PhotoDeletionTarget(val activityId: String, val activityName: String, val expected: ActivityPhotoRow)

internal fun photoDeletionTargetMatches(target: PhotoDeletionTarget, selectedId: String?, photos: List<ActivityPhotoPreview>): Boolean =
    selectedId == target.activityId && target.expected.activityId == target.activityId &&
        photos.any { it.photoId == target.expected.id && it.deletionIdentity == target.expected }

@Composable
internal fun PhotoDeletionDialog(target: PhotoDeletionTarget, busy: Boolean, targetCurrent: Boolean,
    onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!busy) onCancel() }, title = { Text("删除这张照片？") },
        text = { Text("将删除“${target.activityName}”中这张照片的本机副本及说明，无法撤销。活动、路线、其他照片和手机相册原图不会删除。" +
            if (!targetCurrent) "\n照片已变化，请取消后重新检查。" else "") },
        confirmButton = { TextButton(enabled = !busy && targetCurrent, onClick = onConfirm) { Text("确认删除照片") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("取消") } })
}

/** Authoritative absence always wins over a stale or failed photo refresh. */
internal fun photoRemovedState(current: ImportScreenState, target: PhotoDeletionTarget,
    refreshed: List<ActivityPhotoPreview>?, cleanupPending: Boolean, alreadyAbsent: Boolean,
    refreshFailed: Boolean, detailCurrent: Boolean = true): ImportScreenState {
    val sameActivity = current.selectedId == target.activityId
    return current.copy(busy = false, cancellable = false, progress = "",
        photoPreviews = if (sameActivity) (refreshed ?: current.photoPreviews).filterNot { it.photoId == target.expected.id }
            else current.photoPreviews,
        loadingPhotos = if (sameActivity && detailCurrent) false else current.loadingPhotos,
        photoLoadFailed = if (sameActivity && detailCurrent) refreshFailed else current.photoLoadFailed,
        photoCaptionSavedId = if (sameActivity && current.photoCaptionSavedId == target.expected.id) null else current.photoCaptionSavedId,
        message = (if (alreadyAbsent) "照片已不存在，已移除失效预览。" else "照片已从活动档案删除。") +
            if (cleanupPending) "本机照片文件仍保留，清理尚未完成。" else "",
        error = if (refreshFailed) "照片列表刷新失败；已移除目标照片，请重新检查照片。" else null)
}
