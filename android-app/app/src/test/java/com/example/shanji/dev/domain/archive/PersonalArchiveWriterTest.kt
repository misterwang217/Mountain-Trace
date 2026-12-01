package com.example.shanji.dev.domain.archive

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalArchiveWriterTest {
    private val activityId = "00000000-0000-0000-0000-000000000001"
    private val assetId = "00000000-0000-0000-0000-000000000002"
    private val photoId = "00000000-0000-0000-0000-000000000003"
    private val gpxBytes = "<gpx>徒步</gpx>".toByteArray(UTF_8)
    private val photoBytes = byteArrayOf(1, 2, 3, 4, 5)

    @Test
    fun writesUtf8VersionedManifestFirstAndEntriesInStablePathOrder() {
        val manifest = manifest()
        val files = listOf(
            file("activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes),
            file("activities/$activityId/photos/$photoId.jpg", "image/jpeg", photoBytes, createdAtMs = 1234),
        )

        val first = write(manifest, files)
        val second = write(manifest, files.reversed())
        assertTrue(first.contentEquals(second))

        val entries = unzip(first)
        assertEquals(
            listOf(
                "manifest.json",
                "activities/$activityId/photos/$photoId.jpg",
                "activities/$activityId/track.gpx",
            ),
            entries.map { it.first },
        )
        assertEquals(gpxBytes.toList(), entries.last().second.toList())
        assertEquals(photoBytes.toList(), entries[1].second.toList())

        val json = entries.first().second.toString(UTF_8)
        assertTrue(json.contains("\"schema\":\"${PersonalArchiveWriter.SCHEMA}\""))
        assertTrue(json.contains("\"version\":1"))
        assertTrue(json.contains("徒步 \\\"山迹\\\"\\n路线"))
        assertTrue(json.contains("\"summaryPayloadJson\":\"{\\\"distance\\\":12}\""))
        assertTrue(json.contains("\"createdAtMs\":1234"))
    }

    @Test
    fun validatesPhotoMetadataAndNeverAllowsItOnTrack() {
        val track = file("activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes)
        val photo = file("activities/$activityId/photos/$photoId.jpg", "image/jpeg", photoBytes, createdAtMs = 1234)
        assertArchiveError("INVALID_PHOTO_METADATA", listOf(track, photo.copy(caption = "x".repeat(501))))
        assertArchiveError("INVALID_PHOTO_METADATA", listOf(track, photo.copy(sortOrder = -1)))
        assertArchiveError("INVALID_TRACK_METADATA", listOf(track.copy(caption = "fake"), photo))
        assertArchiveError("INVALID_TRACK_METADATA", listOf(track.copy(sortOrder = 1), photo))
        val json = unzip(write(manifest(), listOf(track, photo.copy(caption = "x".repeat(500), sortOrder = Long.MAX_VALUE))))
            .first().second.toString(UTF_8)
        assertTrue(json.contains("\"sortOrder\":${Long.MAX_VALUE}"))
        assertTrue(json.contains("\"caption\":\"${"x".repeat(500)}\""))
    }

    @Test
    fun rejectsDuplicateAndTraversingEntryNamesBeforeWriting() {
        val validTrack = file("activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes)

        assertArchiveError("DUPLICATE_ENTRY", listOf(validTrack, validTrack))
        assertArchiveError(
            "INVALID_ENTRY_PATH",
            listOf(validTrack, file("activities/$activityId/photos/../$photoId.jpg", "image/jpeg", photoBytes)),
        )
        assertArchiveError("INVALID_ENTRY_PATH", listOf(file("../track.gpx", "application/gpx+xml", gpxBytes)))
    }

    @Test
    fun requiresOneTrackPerActivityAndRejectsUnknownActivities() {
        assertArchiveError("ACTIVITY_TRACK_COUNT", emptyList())
        assertArchiveError(
            "UNKNOWN_ACTIVITY",
            listOf(file("activities/00000000-0000-0000-0000-000000000009/track.gpx", "application/gpx+xml", gpxBytes)),
        )
    }

    @Test
    fun requiresFileMetadataToMatchActivityAndPhotoMimeToMatchPath() {
        assertArchiveError(
            "TRACK_ASSET_MISMATCH",
            listOf(file("activities/$activityId/track.gpx", "application/gpx+xml", "changed".toByteArray(UTF_8))),
        )
        val track = file("activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes)
        assertArchiveError(
            "PHOTO_EXTENSION_MISMATCH",
            listOf(track, file("activities/$activityId/photos/$photoId.png", "image/jpeg", photoBytes, createdAtMs = 1234)),
        )
    }

    @Test
    fun detectsTruncatedOrChangedSourceWhileStreaming() {
        val trackPath = "activities/$activityId/track.gpx"
        val truncated = ArchiveFileSnapshot(
            trackPath, "application/gpx+xml", gpxBytes.size + 1L, sha256(gpxBytes),
            openStream = { ByteArrayInputStream(gpxBytes) },
        )
        assertArchiveError(
            "FILE_SIZE_MISMATCH",
            listOf(truncated),
            manifest(activities = listOf(activity().copy(assetByteSize = gpxBytes.size + 1L))),
        )

        val changed = ArchiveFileSnapshot(
            trackPath, "application/gpx+xml", gpxBytes.size.toLong(), "0".repeat(64),
            openStream = { ByteArrayInputStream(gpxBytes) },
        )
        assertArchiveError(
            "FILE_SHA256_MISMATCH",
            listOf(changed),
            manifest(activities = listOf(activity().copy(assetSha256 = "0".repeat(64)))),
        )
    }

    @Test
    fun manifestEscapesControlCharactersAndRejectsDuplicateActivityIds() {
        val withControls = manifest(title = "quote \" slash \\ tab\t newline\n control\u0001")
        val entries = unzip(write(withControls, listOf(file(
            "activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes,
        ))))
        val json = entries.first().second.toString(UTF_8)
        assertTrue(json.contains("quote \\\" slash \\\\ tab\\t newline\\n control\\u0001"))
        assertFalse(json.contains('\u0001'))

        assertArchiveError("DUPLICATE_ACTIVITY", listOf(
            file("activities/$activityId/track.gpx", "application/gpx+xml", gpxBytes),
        ), manifest(activities = listOf(activity(), activity())))
    }

    private fun assertArchiveError(
        reasonCode: String,
        files: List<ArchiveFileSnapshot>,
        manifest: PersonalArchiveManifest = manifest(),
    ) {
        val error = assertThrows(PersonalArchiveException::class.java) { write(manifest, files) }
        assertEquals(reasonCode, error.reasonCode)
    }

    private fun write(manifest: PersonalArchiveManifest, files: List<ArchiveFileSnapshot>): ByteArray {
        val output = ByteArrayOutputStream()
        PersonalArchiveWriter.write(output, manifest, files)
        return output.toByteArray()
    }

    private fun unzip(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(bytes), UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += entry.name to zip.readBytes()
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun manifest(
        title: String? = "徒步 \"山迹\"\n路线",
        activities: List<ArchiveActivitySnapshot> = listOf(activity(title)),
    ) = PersonalArchiveManifest(exportedAtEpochMillis = 1_800_000_000_000, activities = activities)

    private fun activity(title: String? = "徒步 \"山迹\"\n路线") = ArchiveActivitySnapshot(
        activityId = activityId,
        activityRevision = 3,
        title = title,
        notes = null,
        dateLocal = "2026-09-25",
        dateSource = "recorded_at",
        timePrecision = "second",
        timezoneId = "Asia/Shanghai",
        startedAtMs = 1_800_000_000_000,
        endedAtMs = 1_800_003_600_000,
        createdAtMs = 1_800_000_000_000,
        updatedAtMs = 1_800_003_600_000,
        archivedAtMs = null,
        origin = "gpx_import",
        assetId = assetId,
        assetKind = "imported_original_gpx",
        assetSourceKind = "user_import",
        coordinateSystem = "WGS84",
        mediaType = "application/gpx+xml",
        originalName = "trail.gpx",
        assetByteSize = gpxBytes.size.toLong(),
        assetSha256 = sha256(gpxBytes),
        summaryId = "00000000-0000-0000-0000-000000000004",
        summaryComputedAtMs = 1_800_003_600_000,
        summaryPayloadJson = "{\"distance\":12}",
    )

    private fun file(
        path: String,
        mimeType: String,
        bytes: ByteArray,
        createdAtMs: Long? = null,
    ) = ArchiveFileSnapshot(path, mimeType, bytes.size.toLong(), sha256(bytes), { ByteArrayInputStream(bytes) }, createdAtMs)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
