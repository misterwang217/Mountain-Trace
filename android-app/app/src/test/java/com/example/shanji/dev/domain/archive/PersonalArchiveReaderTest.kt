package com.example.shanji.dev.domain.archive

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalArchiveReaderTest {
    private val activityId = "00000000-0000-0000-0000-000000000101"
    private val assetId = "00000000-0000-0000-0000-000000000102"
    private val photoId = "00000000-0000-0000-0000-000000000103"
    private val trackPath = "activities/$activityId/track.gpx"
    private val photoPath = "activities/$activityId/photos/$photoId.jpg"
    private val trackBytes = "<gpx>山迹</gpx>".toByteArray(UTF_8)
    private val photoBytes = byteArrayOf(9, 8, 7, 6)

    @Test fun failedCloseCanRetry() {
        val staging = MemoryPayloadStore(discardFailures = 1)
        val archive = PersonalArchiveReader.read(ByteArrayInputStream(validArchive()), staging)

        assertThrows(IOException::class.java) { archive.close() }
        assertEquals(1, staging.discardCount)
        assertFalse(staging.entries.isEmpty())
        archive.close()
        archive.close()
        assertEquals(2, staging.discardCount)
        assertTrue(staging.entries.isEmpty())
        assertThrows(PersonalArchiveException::class.java) { archive.openStream(trackPath) }
    }

    @Test fun invalidArchiveKeepsPrimaryFailure() {
        val staging = MemoryPayloadStore(discardFailures = 1)
        val entries = unzip(validArchive()).map { (path, bytes) ->
            path to if (path == trackPath) bytes.copyOf().also { it[0] = 'X'.code.toByte() } else bytes
        }
        val failure = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(ByteArrayInputStream(zipOf(entries)), staging)
        }

        assertEquals("ENTRY_SHA256_MISMATCH", failure.reasonCode)
        assertEquals(1, staging.discardCount)
        assertEquals(1, failure.suppressed.size)
        assertTrue(failure.suppressed.single() is IOException)
        assertFalse(staging.entries.isEmpty())
        staging.discard()
        assertTrue(staging.entries.isEmpty())
    }

    @Test
    fun readsWriterV1AndReturnsVerifiedOpaquePayloads() {
        val staging = MemoryPayloadStore()
        val input = TrackedInputStream(validArchive())

        val archive = PersonalArchiveReader.read(input, staging)

        assertEquals(1_800_000_000_000, archive.manifest.exportedAtEpochMillis)
        assertEquals("读取测试", archive.manifest.activities.single().title)
        assertEquals(listOf(photoPath, trackPath), archive.files.map { it.entryPath })
        assertEquals(trackBytes.toList(), archive.openStream(trackPath).use { it.readBytes() }.toList())
        assertEquals(photoBytes.toList(), archive.openStream(photoPath).use { it.readBytes() }.toList())
        assertFalse(input.closed)
        archive.close()
        assertEquals(1, staging.discardCount)
        assertThrows(PersonalArchiveException::class.java) { archive.openStream(trackPath) }
    }

    @Test
    fun optionalPhotoMetadataRoundTripsAndLegacyV1DefaultsRemainReadable() {
        PersonalArchiveReader.read(ByteArrayInputStream(validArchive()), MemoryPayloadStore()).use { archive ->
            val photo = archive.files.single { it.kind == "photo" }
            assertEquals(null, photo.caption)
            assertEquals(0L, photo.sortOrder)
            assertFalse(unzip(validArchive()).first().second.toString(UTF_8).contains("\"sortOrder\""))
        }
        val caption = "山顶\"合影\"\n风很大"
        PersonalArchiveReader.read(ByteArrayInputStream(validArchive(caption, 17)), MemoryPayloadStore()).use { archive ->
            val photo = archive.files.single { it.kind == "photo" }
            assertEquals(caption, photo.caption)
            assertEquals(17L, photo.sortOrder)
            assertEquals(sha256(photoBytes), photo.sha256)
            assertEquals(photoBytes.toList(), archive.openStream(photoPath).use { it.readBytes() }.toList())
        }
    }

    @Test
    fun rejectsInvalidPhotoMetadataAndTrackMetadataBeforeStaging() {
        val valid = unzip(validArchive("ok", 17))
        val manifest = valid.first().second.toString(UTF_8)
        fun altered(text: String) = zipOf(listOf("manifest.json" to text.toByteArray(UTF_8)) + valid.drop(1))
        listOf("-1", "1.5", "9223372036854775808", "null", "\"2\"").forEach { invalid ->
            val expected = if (invalid == "-1") "INVALID_PHOTO_METADATA" else "MANIFEST_FIELD_INVALID"
            assertArchiveError(expected, altered(manifest.replace("\"sortOrder\":17", "\"sortOrder\":$invalid")))
        }
        assertArchiveError("INVALID_PHOTO_METADATA", altered(manifest.replace("\"caption\":\"ok\"", "\"caption\":\"${"x".repeat(501)}\"")))
        assertArchiveError("MANIFEST_FIELD_INVALID", altered(manifest.replace("\"caption\":\"ok\"", "\"caption\":4")))
        assertArchiveError("INVALID_TRACK_METADATA", altered(manifest.replace("\"createdAtMs\":null", "\"createdAtMs\":null,\"caption\":null")))
    }

    @Test
    fun requiresManifestFirstAndRejectsUnlistedEntries() {
        val valid = unzip(validArchive())
        val manifest = valid.first { it.first == "manifest.json" }.second
        val payloads = valid.drop(1)

        assertArchiveError("MANIFEST_NOT_FIRST", zipOf(listOf("unexpected.txt" to byteArrayOf(1), "manifest.json" to manifest)))
        assertArchiveError(
            "UNLISTED_ENTRY",
            zipOf(listOf("manifest.json" to manifest) + payloads + ("activities/$activityId/extra.txt" to byteArrayOf(2))),
        )
    }

    @Test
    fun rejectsUnsupportedVersionUnknownDuplicateKeysAndTraversalPaths() {
        val valid = unzip(validArchive())
        val manifest = valid.first { it.first == "manifest.json" }.second.toString(UTF_8)
        val track = valid.first { it.first == trackPath }

        assertArchiveError(
            "VERSION_UNSUPPORTED",
            zipOf(listOf("manifest.json" to manifest.replace("\"version\":1", "\"version\":3").toByteArray(UTF_8), track)),
        )
        assertArchiveError(
            "MANIFEST_FIELDS_INVALID",
            zipOf(listOf(
                "manifest.json" to manifest.replace("\"version\":1", "\"version\":1,\"unexpected\":true").toByteArray(UTF_8),
                track,
            )),
        )
        assertArchiveError(
            "MANIFEST_JSON_DUPLICATE_KEY",
            zipOf(listOf(
                "manifest.json" to manifest.replace("\"schema\":", "\"schema\":\"shanji.personal-archive\",\"schema\":").toByteArray(UTF_8),
                track,
            )),
        )
        val traversing = manifest.replace(trackPath, "../outside.gpx").toByteArray(UTF_8)
        assertArchiveError("INVALID_ENTRY_PATH", zipOf(listOf("manifest.json" to traversing, "../outside.gpx" to track.second)))
    }

    @Test
    fun rejectsNonCanonicalManifestFileOrderAndDuplicateDeclaredPaths() {
        val valid = unzip(validArchive())
        val manifest = valid.first { it.first == "manifest.json" }.second.toString(UTF_8)
        val payloads = valid.drop(1)

        assertArchiveError(
            "NON_CANONICAL_ENTRY_ORDER",
            zipOf(listOf("manifest.json" to reverseManifestFiles(manifest).toByteArray(UTF_8)) + payloads),
        )
        assertArchiveError(
            "DUPLICATE_ENTRY",
            zipOf(listOf("manifest.json" to duplicateFirstManifestFile(manifest).toByteArray(UTF_8)) + payloads),
        )
    }

    @Test
    fun rejectsFileLengthAndHashMismatchAndDiscardsStaging() {
        val valid = unzip(validArchive())
        val track = valid.first { it.first == trackPath }
        val altered = track.second.copyOf().also { it[0] = 'X'.code.toByte() }
        val sizeMismatch = valid.map { (path, bytes) ->
            path to if (path == trackPath) bytes.copyOf(bytes.size - 1) else bytes
        }
        val hashMismatch = valid.map { (path, bytes) -> path to if (path == trackPath) altered else bytes }

        assertRejectsAndDiscards("ENTRY_SIZE_MISMATCH", sizeMismatch)
        assertRejectsAndDiscards("ENTRY_SHA256_MISMATCH", hashMismatch)
    }

    @Test
    fun enforcesPerEntryManifestAndArchiveSizeLimits() {
        val archiveBytes = validArchive()
        val staging = MemoryPayloadStore()
        val entryLimited = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(
                ByteArrayInputStream(archiveBytes), staging,
                ArchiveReadLimits(maxEntryBytes = 2),
            )
        }
        assertEquals("ENTRY_SIZE_LIMIT", entryLimited.reasonCode)
        assertEquals(1, staging.discardCount)

        val manifestLimited = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(
                ByteArrayInputStream(archiveBytes), MemoryPayloadStore(),
                ArchiveReadLimits(maxManifestBytes = 8),
            )
        }
        assertEquals("MANIFEST_SIZE_LIMIT", manifestLimited.reasonCode)

        val archiveLimited = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(
                ByteArrayInputStream(archiveBytes), MemoryPayloadStore(),
                ArchiveReadLimits(maxArchiveBytes = 16),
            )
        }
        assertEquals("ARCHIVE_SIZE_LIMIT", archiveLimited.reasonCode)

        val totalUncompressedLimited = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(
                ByteArrayInputStream(archiveBytes), MemoryPayloadStore(),
                ArchiveReadLimits(maxTotalUncompressedBytes = 8),
            )
        }
        assertEquals("TOTAL_UNCOMPRESSED_SIZE_LIMIT", totalUncompressedLimited.reasonCode)
    }

    @Test
    fun validatesStagedBytesAgainBeforeReturningValidatedArchive() {
        val staging = MemoryPayloadStore(corruptAfterWrite = true)
        val error = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(ByteArrayInputStream(validArchive()), staging)
        }
        assertEquals("STAGING_SHA256_MISMATCH", error.reasonCode)
        assertEquals(1, staging.discardCount)
    }

    private fun assertArchiveError(reasonCode: String, bytes: ByteArray) {
        val staging = MemoryPayloadStore()
        val error = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(ByteArrayInputStream(bytes), staging)
        }
        assertEquals(reasonCode, error.reasonCode)
        assertEquals(1, staging.discardCount)
    }

    private fun assertRejectsAndDiscards(reasonCode: String, entries: List<Pair<String, ByteArray>>) {
        val staging = MemoryPayloadStore()
        val error = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(ByteArrayInputStream(zipOf(entries)), staging)
        }
        assertEquals(reasonCode, error.reasonCode)
        assertEquals(1, staging.discardCount)
        assertTrue(staging.entries.isEmpty())
    }

    private fun reverseManifestFiles(manifest: String): String = mapManifestFiles(manifest) { it.reversed() }

    private fun duplicateFirstManifestFile(manifest: String): String = mapManifestFiles(manifest) { it + it.first() }

    private fun mapManifestFiles(manifest: String, transform: (List<String>) -> List<String>): String {
        val arrayStart = manifest.indexOf("\"files\":[")
        check(arrayStart >= 0)
        val contentStart = arrayStart + "\"files\":".length + 1
        val contentEnd = manifest.lastIndexOf("]}")
        check(contentEnd >= contentStart)
        val records = manifest.substring(contentStart, contentEnd).split("},{")
        val normalized = records.mapIndexed { index, record ->
            when {
                records.size == 1 -> record
                index == 0 -> "$record}"
                index == records.lastIndex -> "{$record"
                else -> "{$record}"
            }
        }
        return manifest.substring(0, contentStart) + transform(normalized).joinToString(",") + manifest.substring(contentEnd)
    }

    private fun validArchive(caption: String? = null, sortOrder: Long = 0): ByteArray {
        val manifest = PersonalArchiveManifest(
            exportedAtEpochMillis = 1_800_000_000_000,
            activities = listOf(
                ArchiveActivitySnapshot(
                    activityId = activityId,
                    activityRevision = 2,
                    title = "读取测试",
                    notes = null,
                    dateLocal = "2026-09-25",
                    dateSource = "imported_on",
                    timePrecision = "unknown",
                    timezoneId = null,
                    startedAtMs = null,
                    endedAtMs = null,
                    createdAtMs = 1_800_000_000_000,
                    updatedAtMs = 1_800_000_000_000,
                    archivedAtMs = null,
                    origin = "gpx_import",
                    assetId = assetId,
                    assetKind = "imported_original_gpx",
                    assetSourceKind = "user_import",
                    coordinateSystem = "WGS84",
                    mediaType = "application/gpx+xml",
                    originalName = "route.gpx",
                    assetByteSize = trackBytes.size.toLong(),
                    assetSha256 = sha256(trackBytes),
                    summaryId = "00000000-0000-0000-0000-000000000104",
                    summaryComputedAtMs = 1_800_000_000_000,
                    summaryPayloadJson = "{\"distance\":10}",
                ),
            ),
        )
        val output = ByteArrayOutputStream()
        PersonalArchiveWriter.write(
            output,
            manifest,
            listOf(
                ArchiveFileSnapshot(photoPath, "image/jpeg", photoBytes.size.toLong(), sha256(photoBytes),
                    { ByteArrayInputStream(photoBytes) }, 123, caption, sortOrder),
                ArchiveFileSnapshot(trackPath, "application/gpx+xml", trackBytes.size.toLong(), sha256(trackBytes),
                    { ByteArrayInputStream(trackBytes) }),
            ),
        )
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

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output, UTF_8).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class TrackedInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() { closed = true }
    }

    private class MemoryPayloadStore(
        private val corruptAfterWrite: Boolean = false,
        private var discardFailures: Int = 0,
    ) : ArchivePayloadStore {
        val entries = linkedMapOf<String, ByteArrayOutputStream>()
        var discardCount = 0

        override fun createEntry(entryPath: String): ByteArrayOutputStream {
            check(entryPath !in entries) { "staging entry replacement denied" }
            return ByteArrayOutputStream().also { entries[entryPath] = it }
        }

        override fun openEntry(entryPath: String): InputStream {
            val bytes = entries[entryPath]?.toByteArray() ?: error("missing staged entry")
            if (corruptAfterWrite && bytes.isNotEmpty()) bytes[0] = (bytes[0].toInt() xor 1).toByte()
            return ByteArrayInputStream(bytes)
        }

        override fun discard() {
            discardCount++
            if (discardFailures > 0) {
                discardFailures--
                throw IOException("injected discard failure")
            }
            entries.clear()
        }
    }
}
