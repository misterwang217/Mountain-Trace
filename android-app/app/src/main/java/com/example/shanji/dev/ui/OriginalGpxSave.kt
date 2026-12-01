package com.example.shanji.dev.ui

import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal const val ORIGINAL_GPX_SAVE_FAILURE =
    "原 GPX 保存失败，目标文件可能不完整，请勿将其作为备份；本机原件与活动未更改。请重新检查活动后重试。"

internal fun isSafeOriginalGpxDestination(uri: Uri, applicationId: String): Boolean =
    isSafeExportDestination(uri, applicationId)

/** Opens the destination only after the source is available; both streams close on any failure. */
internal fun saveVerifiedOriginalGpx(
    openSource: () -> InputStream?,
    openDestination: () -> OutputStream?,
    expectedSize: Long,
    expectedSha256: String,
): Long = (openSource() ?: throw IOException("GPX_SOURCE_UNAVAILABLE")).use { source ->
    (openDestination() ?: throw IOException("GPX_DESTINATION_UNAVAILABLE")).use { destination ->
        copyVerifiedArchive(source, destination, expectedSize, expectedSha256)
    }
}
