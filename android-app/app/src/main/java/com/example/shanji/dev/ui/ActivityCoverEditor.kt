package com.example.shanji.dev.ui

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val ACTIVITY_COVER_ASPECT = 16f / 9f

@Composable
internal fun ActivityCoverImage(image: ImageBitmap?, modifier: Modifier) {
    if (image != null) Image(image, null, modifier, contentScale = ContentScale.Crop)
    else Image(painterResource(R.drawable.home_mountain_header), null, modifier, contentScale = ContentScale.Crop)
}

@Composable
internal fun ActivityCoverEditor(activityId: String, model: ImportViewModel, onClose: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val state = model.state
    val revision = state.coverRevisions.getOrDefault(activityId, 0L)
    var pickedUri by rememberSaveable(activityId) { mutableStateOf<String?>(null) }
    var saveRevision by rememberSaveable(activityId) { mutableStateOf<Long?>(null) }
    var pickerFailed by rememberSaveable(activityId) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            pickedUri = uri.toString()
            saveRevision = null
            pickerFailed = false
        }
    }
    val currentCover by produceState<ImageBitmap?>(null, activityId, revision) {
        value = model.recentActivityThumbnail(activityId)
    }
    val selection = pickedUri
    val loaded by produceState<CoverPreview?>(null, selection) {
        value = selection?.let { CoverPreview(it, readCoverPreview(resolver, Uri.parse(it))) }
    }
    val preview = loaded?.takeIf { it.uri == selection }
    val candidate = preview?.image
    val saving = saveRevision != null && state.busy
    LaunchedEffect(revision, saveRevision) {
        if (saveRevision?.let { revision > it } == true) onClose()
    }
    val canEdit = !state.busy && !state.loading
    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text("编辑活动封面") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActivityCoverImage(candidate ?: currentCover,
                    Modifier.fillMaxWidth().aspectRatio(ACTIVITY_COVER_ASPECT).clip(MaterialTheme.shapes.small))
                Text("封面按 16∶9 居中裁切，原图完整保存在本机。", style = MaterialTheme.typography.bodySmall)
                if (pickerFailed) Text("无法打开相册，请重试。", color = MaterialTheme.colorScheme.error)
                if (selection != null && preview == null) Text("正在读取照片…", style = MaterialTheme.typography.bodySmall)
                if (preview != null && candidate == null) Text("无法读取所选图片，请重新选择。", color = MaterialTheme.colorScheme.error)
                if (saveRevision != null) state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (saving) CircularProgressIndicator()
                TextButton(enabled = canEdit, onClick = {
                    try { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                    catch (_: Exception) { pickerFailed = true }
                }) { Text("选择照片") }
            }
        },
        confirmButton = {
            TextButton(enabled = canEdit && candidate != null && selection != null, onClick = {
                if (selection != null && model.saveActivityCover(activityId, Uri.parse(selection))) saveRevision = revision
            }) { Text("保存封面") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text("取消") } },
    )
}

private data class CoverPreview(val uri: String, val image: ImageBitmap?)

private suspend fun readCoverPreview(resolver: ContentResolver, uri: Uri): ImageBitmap? = withContext(Dispatchers.IO) {
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        val orientation = resolver.openInputStream(uri)?.use(::readPhotoOrientation)
            ?: ExifInterface.ORIENTATION_NORMAL
        val options = BitmapFactory.Options().apply {
            inSampleSize = photoViewSampleSize(bounds.outWidth, bounds.outHeight, maxDimension = 768)
        }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?.let { orientPhotoBitmap(it, orientation) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}
