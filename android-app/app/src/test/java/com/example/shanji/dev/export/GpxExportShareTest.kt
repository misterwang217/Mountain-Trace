package com.example.shanji.dev.export

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.example.shanji.dev.data.AssetRow
import com.example.shanji.dev.data.ActivityRow
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.domain.track.SummaryStatus
import com.example.shanji.dev.domain.track.TrackSummary
import com.example.shanji.dev.R
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GpxExportShareTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val appContext get() = context.applicationContext
    private val filesToRemove = mutableListOf<File>()

    @After
    fun removeTestFiles() {
        filesToRemove.forEach { it.delete() }
    }

    @Test
    fun validSavedImportedGpxCreatesTemporaryReadOnlyContentShareIntent() {
        val bytes = validGpx().toByteArray()
        val saved = savedActivity(bytes, kind = "imported_original_gpx")

        val intent = createIntentWithTestUriFactory(saved, "imported_gpx")
        val uri = intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)

        assertNotNull(intent)
        assertEquals(Intent.ACTION_SEND, intent?.action)
        assertEquals(GpxExportShare.MIME_TYPE_GPX, intent?.type)
        assertNotNull(uri)
        assertEquals("content", uri?.scheme)
        assertEquals("${appContext.packageName}.gpxshare", uri?.authority)
        assertTrue(intent!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertFalse(uri.toString().startsWith("file:"))
        assertFalse(uri.toString().contains(appContext.filesDir.absolutePath))
        assertEquals("/imported_gpx/${saved.asset.id}.gpx", uri?.path)
    }

    @Test
    fun validSavedRecordedGpxUsesOnlyRecordedPrivateProviderPath() {
        val saved = savedActivity(validGpx().toByteArray(), kind = "recorded_final_gpx")

        val intent = createIntentWithTestUriFactory(saved, "recorded_gpx")
        val uri = intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)

        assertNotNull(intent)
        assertEquals("content", uri?.scheme)
        assertTrue(uri?.path?.contains("recorded_gpx") == true)
    }

    @Test
    fun fileProviderIsPrivateAndMappedOnlyToTrackDirectories() {
        val authority = "${appContext.packageName}.gpxshare"
        val provider = appContext.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)

        assertNotNull(provider)
        assertFalse(provider!!.exported)
        assertTrue(provider.grantUriPermissions)
        assertEquals(R.xml.gpx_share_paths, provider.metaData.getInt("android.support.FILE_PROVIDER_PATHS"))

        val parser = appContext.resources.getXml(R.xml.gpx_share_paths)
        val configuredRoots = mutableSetOf<Pair<String, String>>()
        try {
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "files-path") {
                    configuredRoots += parser.getAttributeValue(
                        null, "name",
                    ) to parser.getAttributeValue(null, "path")
                }
                parser.next()
            }
        } finally {
            parser.close()
        }
        assertEquals(setOf("imported_gpx" to "tracks/imported/", "recorded_gpx" to "tracks/recorded/"), configuredRoots)
    }

    @Test
    fun unreadyUnlinkedUnsupportedOrTamperedAssetsCannotBeShared() {
        val saved = savedActivity(validGpx().toByteArray())

        assertNull(GpxExportShare.createShareIntent(
            context, saved.copy(asset = saved.asset.copy(state = "corrupt")).saved,
        ))
        assertNull(GpxExportShare.createShareIntent(
            context, saved.copy(activity = saved.activity.copy(state = "draft")).saved,
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.copy(activity = saved.activity.copy(assetId = UUID.randomUUID().toString())).saved,
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.copy(asset = saved.asset.copy(kind = "private_document")).saved,
        ))

        saved.assetFile.writeText("tampered")
        assertNull(GpxExportShare.createShareIntent(context, saved.saved))
    }

    @Test
    fun summaryMustMatchAssetAndContainPointsAndMetadataMustBeAllowed() {
        val saved = savedActivity(validGpx().toByteArray())

        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.saved.copy(summary = saved.summary.copy(inputSha256 = "0".repeat(64))),
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.saved.copy(summary = saved.summary.copy(pointCount = 0)),
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.saved.copy(asset = saved.asset.copy(coordinateSystem = "GCJ-02")),
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.saved.copy(asset = saved.asset.copy(mediaType = "application/octet-stream")),
        ))
        assertNull(GpxExportShare.createShareIntent(
            context,
            saved.saved.copy(asset = saved.asset.copy(relativePath = "tracks/imported/../private.gpx")),
        ))
    }

    private fun savedActivity(bytes: ByteArray, kind: String = "imported_original_gpx"): TestSavedActivity {
        val id = UUID.randomUUID().toString()
        val relativePath = when (kind) {
            "imported_original_gpx" -> "tracks/imported/$id.gpx"
            else -> "tracks/recorded/$id.gpx"
        }
        val file = File(appContext.filesDir, relativePath)
        file.parentFile!!.mkdirs()
        file.writeBytes(bytes)
        filesToRemove += file
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val asset = AssetRow(
            id = id,
            contentKey = "test:$id",
            relativePath = relativePath,
            sha256 = digest,
            byteSize = bytes.size.toLong(),
            originalName = "walk.gpx",
            createdAtMs = 1,
            verifiedAtMs = 1,
            kind = kind,
        )
        val activity = ActivityRow(
            id = "activity-$id",
            assetId = id,
            summaryId = "summary-$id",
            dateLocal = "2026-09-25",
            dateSource = "imported_on",
            timePrecision = "unknown",
            timezoneId = null,
            startedAtMs = null,
            endedAtMs = null,
            createdAtMs = 1,
            updatedAtMs = 1,
        )
        val summary = TrackSummary(
            inputSha256 = digest,
            parserVersion = "test",
            trackContractVersion = "test",
            parametersJson = "{}",
            parametersHash = "0".repeat(64),
            status = SummaryStatus.UNAVAILABLE,
            metrics = emptyMap(),
            pointCount = 1,
            segmentCount = 1,
            sourceTrackCount = 1,
            timeCoverage = 0.0,
            elevationCoverage = 0.0,
            qualityFlags = emptySet(),
        )
        return TestSavedActivity(SavedActivity(activity, asset, summary), file)
    }

    private fun createIntentWithTestUriFactory(saved: TestSavedActivity, providerRootName: String): Intent? =
        GpxExportShare.createShareIntent(context, saved.saved) { uriContext, file ->
            assertEquals(saved.assetFile.canonicalFile, file)
            Uri.parse("content://${uriContext.packageName}.gpxshare/$providerRootName/${file.name}")
        }

    private fun validGpx() = """
        <?xml version="1.0" encoding="UTF-8"?>
        <gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1" creator="test">
          <trk><trkseg><trkpt lat="31.2" lon="121.5" /></trkseg></trk>
        </gpx>
    """.trimIndent()

    private data class TestSavedActivity(val saved: SavedActivity, val assetFile: File) {
        val activity get() = saved.activity
        val asset get() = saved.asset
        val summary get() = saved.summary
        fun copy(
            activity: ActivityRow = this.activity,
            asset: AssetRow = this.asset,
        ) = TestSavedActivity(saved.copy(activity = activity, asset = asset), assetFile)
    }
}
