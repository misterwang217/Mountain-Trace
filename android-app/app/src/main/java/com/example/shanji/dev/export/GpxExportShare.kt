package com.example.shanji.dev.export

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.example.shanji.dev.data.PrivateTrackFiles
import com.example.shanji.dev.data.SavedActivity
import java.io.File

/** Builds a temporary read-granted share intent for an intact, saved GPX asset. */
object GpxExportShare {
    const val MIME_TYPE_GPX = "application/gpx+xml"
    private const val FILE_PROVIDER_SUFFIX = ".gpxshare"

    /** Returns null when the saved activity, asset row, private path, or file integrity is invalid. */
    fun createShareIntent(context: Context, savedActivity: SavedActivity): Intent? =
        createShareIntent(context, savedActivity) { appContext, file ->
            FileProvider.getUriForFile(
                appContext,
                appContext.packageName + FILE_PROVIDER_SUFFIX,
                file,
            )
        }

    internal fun createShareIntent(
        context: Context,
        savedActivity: SavedActivity,
        uriFactory: (Context, File) -> android.net.Uri,
    ): Intent? {
        val appContext = context.applicationContext
        return try {
            val asset = savedActivity.asset
            if (savedActivity.activity.state != "completed" ||
                savedActivity.activity.assetId != asset.id ||
                asset.state != "ready" ||
                asset.coordinateSystem != "WGS84" ||
                asset.mediaType != MIME_TYPE_GPX ||
                savedActivity.summary.inputSha256 != asset.sha256 ||
                savedActivity.summary.pointCount <= 0 ||
                asset.byteSize <= 0L ||
                !asset.sha256.matches(Regex("[0-9a-f]{64}"))
            ) return null

            val expectedRelativePath = when (asset.kind) {
                "imported_original_gpx" -> "tracks/imported/${asset.id}.gpx"
                "recorded_final_gpx" -> "tracks/recorded/${asset.id}.gpx"
                else -> return null
            }
            if (asset.relativePath != expectedRelativePath) return null

            val trackFiles = PrivateTrackFiles(appContext.filesDir)
            val file = trackFiles.storedFile(asset)?.canonicalFile ?: return null
            val allowedDirectory = File(appContext.filesDir, expectedRelativePath.substringBeforeLast('/'))
                .canonicalFile
            if (file.parentFile != allowedDirectory || file.name != "${asset.id}.gpx" ||
                !trackFiles.verify(file, asset.sha256, asset.byteSize)
            ) return null

            val uri = uriFactory(appContext, file)
            Intent(Intent.ACTION_SEND).apply {
                type = MIME_TYPE_GPX
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("GPX track", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            null
        }
    }
}
