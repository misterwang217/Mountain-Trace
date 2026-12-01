package com.example.shanji.dev.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.style.TextOverflow
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun photoViewSampleSize(width: Int, height: Int, maxDimension: Int = 2048): Int {
    require(width > 0 && height > 0 && maxDimension >= 2)
    val longest = maxOf(width, height).toLong()
    var sample = 1
    while ((longest + sample - 1) / sample > maxDimension) sample *= 2
    return sample
}

/** Called on a background thread only, after repository integrity verification. */
internal fun decodePhotoForViewing(file: File, maxDimension: Int = 2048): ImageBitmap? {
    if (!file.isFile) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = photoViewSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
    }
    return try {
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        orientPhotoBitmap(decoded, readPhotoOrientation(file))
    } catch (_: OutOfMemoryError) {
        null
    }
}

internal fun orientPhotoBitmap(decoded: Bitmap, orientation: Int): ImageBitmap {
    var displayed: Bitmap? = null
    try {
        val matrix = photoOrientationMatrix(orientation)
        val oriented = if (matrix.isIdentity) decoded else Bitmap.createBitmap(decoded, 0, 0,
            decoded.width, decoded.height, matrix, true)
        displayed = oriented
        return oriented.asImageBitmap()
    } finally {
        if (displayed !== decoded) decoded.recycle()
    }
}

private sealed interface PhotoViewResult {
    data object Loading : PhotoViewResult
    data object Failed : PhotoViewResult
    data class Loaded(val image: ImageBitmap) : PhotoViewResult
}

@Composable
internal fun ActivityPhotoViewer(activityId: String, photoId: String, photos: List<ActivityPhotoPreview>,
    onSelectPhoto: (String) -> Unit, onClose: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val position = photoViewerPosition(photos.map { it.photoId }, photoId)
    val caption = photos.firstOrNull { it.photoId == photoId }?.caption
    var retry by remember(activityId, photoId) { mutableIntStateOf(0) }
    val result by produceState<PhotoViewResult>(PhotoViewResult.Loading, activityId, photoId, retry) {
        value = PhotoViewResult.Loading
        value = withContext(Dispatchers.IO) {
            try {
                val repository = LocalImports.photos(application)
                val belongsToActivity = repository.photosForActivity(activityId).any { it.id == photoId }
                val bitmap = if (belongsToActivity) repository.verifiedPhotoFile(photoId)?.let { decodePhotoForViewing(it) } else null
                bitmap?.let(PhotoViewResult::Loaded) ?: PhotoViewResult.Failed
            } catch (_: Exception) {
                PhotoViewResult.Failed
            }
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(position?.let { "活动照片 ${it.number}/${it.total}" } ?: "活动照片") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = position?.previousId != null,
                        onClick = { position?.previousId?.let(onSelectPhoto) }) { Text("上一张") }
                    TextButton(enabled = position?.nextId != null,
                        onClick = { position?.nextId?.let(onSelectPhoto) }) { Text("下一张") }
                }
                when (val current = result) {
                    PhotoViewResult.Loading -> CircularProgressIndicator()
                    PhotoViewResult.Failed -> Text("照片暂不可用或无法解码；活动与照片档案仍保留。")
                    is PhotoViewResult.Loaded -> PhotoZoomView(current.image,
                        position?.let { "活动照片，第${it.number}张，共${it.total}张" } ?: "活动照片",
                        activityId, photoId, retry)
                }
                Text(caption ?: "暂无照片说明", maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        dismissButton = {
            if (result == PhotoViewResult.Failed) TextButton(onClick = { retry++ }) { Text("重新读取") }
        },
    )
}

@Composable
private fun PhotoZoomView(image: ImageBitmap, description: String, activityId: String,
    photoId: String, retry: Int) {
    var transform by remember(activityId, photoId, retry, image) { mutableStateOf(PhotoViewTransform()) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    fun update(zoom: Float, panX: Float = 0f, panY: Float = 0f) {
        transform = transform.update(zoom, panX, panY, viewport.width.toFloat(),
            viewport.height.toFloat(), image.width.toFloat(), image.height.toFloat())
    }
    val gestures = rememberTransformableState { zoom, pan, _ -> update(zoom, pan.x, pan.y) }
    Box(Modifier.fillMaxWidth().height(320.dp).clipToBounds()
        .onSizeChanged {
            viewport = it
            update(1f)
        }.transformable(state = gestures, canPan = { transform.scale > 1f })) {
        Image(image, contentDescription = description, contentScale = ContentScale.Fit,
            modifier = Modifier.matchParentSize().graphicsLayer {
                scaleX = transform.scale
                scaleY = transform.scale
                translationX = transform.x
                translationY = transform.y
            })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(enabled = transform.scale > 1f, onClick = { update(1f / 1.5f) }) { Text("缩小") }
        TextButton(enabled = transform.scale < 4f, onClick = { update(1.5f) }) { Text("放大") }
        TextButton(onClick = { transform = PhotoViewTransform() }) { Text("复位") }
    }
    Text("双指缩放，放大后拖动查看；最高4倍。")
}
