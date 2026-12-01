package com.example.shanji.dev.ui

import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.InputStream

/** Linear EXIF transform; Bitmap.createBitmap translates the transformed bounds to the origin. */
internal fun photoOrientationMatrix(orientation: Int): Matrix = Matrix().apply {
    val axes = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> floatArrayOf(-1f, 0f, 0f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> floatArrayOf(-1f, 0f, 0f, -1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> floatArrayOf(1f, 0f, 0f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> floatArrayOf(0f, 1f, 1f, 0f)
        ExifInterface.ORIENTATION_ROTATE_90 -> floatArrayOf(0f, -1f, 1f, 0f)
        ExifInterface.ORIENTATION_TRANSVERSE -> floatArrayOf(0f, -1f, -1f, 0f)
        ExifInterface.ORIENTATION_ROTATE_270 -> floatArrayOf(0f, 1f, -1f, 0f)
        else -> floatArrayOf(1f, 0f, 0f, 1f)
    }
    setValues(floatArrayOf(axes[0], axes[1], 0f, axes[2], axes[3], 0f, 0f, 0f, 1f))
}

internal fun readPhotoOrientation(file: File): Int = try {
    ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
} catch (_: Exception) {
    // A decodable image without supported EXIF can still be displayed unchanged.
    ExifInterface.ORIENTATION_NORMAL
}

internal fun readPhotoOrientation(input: InputStream): Int = try {
    ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
} catch (_: Exception) {
    ExifInterface.ORIENTATION_NORMAL
}
