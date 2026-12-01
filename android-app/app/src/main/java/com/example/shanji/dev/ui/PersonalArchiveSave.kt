package com.example.shanji.dev.ui

import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Copies a prepared archive; callers report success only after both streams have closed. */
internal fun saveVerifiedPersonalArchive(
    destination: Uri,
    applicationId: String,
    openSource: () -> InputStream?,
    openDestination: () -> OutputStream?,
    expectedSize: Long,
    expectedSha256: String,
): Long {
    if (!isSafeExportDestination(destination, applicationId)) throw IOException("ARCHIVE_UNSAFE_DESTINATION")
    return (openSource() ?: throw IOException("ARCHIVE_SOURCE_UNAVAILABLE")).use { source ->
        (openDestination() ?: throw IOException("ARCHIVE_TARGET_UNAVAILABLE")).use { target ->
            copyVerifiedArchive(source, target, expectedSize, expectedSha256)
        }
    }
}
