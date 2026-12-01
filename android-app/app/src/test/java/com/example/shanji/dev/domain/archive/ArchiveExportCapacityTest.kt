package com.example.shanji.dev.domain.archive

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Test

class ArchiveExportCapacityTest {
    private val content = "synthetic GPX payload".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it.toInt() and 255) }
    private var payloadOpens = 0
    private fun manifest(count: Int = 2) = PersonalArchiveManifest(1, emptyList(), (1..count).map {
        ArchivePersonalRoute(UUID(0, it.toLong()).toString(), "Route $it", 1, hash, content.size.toLong(), 1, 1,
            null, null, null, null)
    })
    private fun files(manifest: PersonalArchiveManifest) = manifest.routes.map { route ->
        ArchiveFileSnapshot("routes/${route.id}/track.gpx", "application/gpx+xml", content.size.toLong(), hash,
            { payloadOpens++; content.inputStream() })
    }
    private class CallerOutput : ByteArrayOutputStream() {
        var closed = false
        override fun close() { closed = true; super.close() }
    }
    private fun write(manifest: PersonalArchiveManifest, limits: ArchiveReadLimits = ArchiveReadLimits.DEFAULT): ByteArray =
        CallerOutput().also { PersonalArchiveWriter.write(it, manifest, files(manifest), limits); assertFalse(it.closed) }.toByteArray()
    private fun manifestSize(bytes: ByteArray): Int = ZipInputStream(bytes.inputStream()).use {
        assertEquals("manifest.json", it.nextEntry.name)
        it.readBytes().size
    }
    private fun rejectedBeforePayload(manifest: PersonalArchiveManifest, limits: ArchiveReadLimits, reason: String) {
        payloadOpens = 0
        val output = CallerOutput()
        val failure = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveWriter.write(output, manifest, files(manifest), limits)
        }
        assertEquals(reason, failure.reasonCode)
        assertEquals(0, payloadOpens)
        assertEquals(0, output.size())
        assertFalse(output.closed)
    }

    @Test fun manifestAndEntryCountLimitsRejectBeforeOpeningPayloadOrWritingZip() {
        val m = manifest()
        rejectedBeforePayload(m, ArchiveReadLimits(maxManifestBytes = 1), "MANIFEST_SIZE_LIMIT")
        rejectedBeforePayload(m, ArchiveReadLimits(maxEntries = 2), "ENTRY_COUNT_LIMIT")
        rejectedBeforePayload(m, ArchiveReadLimits(maxActivities = 1), "ROUTE_COUNT_LIMIT")
    }

    @Test fun entryAndTotalLimitsIncludeTheManifestAndRejectBeforeWriting() {
        val m = manifest()
        val size = manifestSize(write(m)).toLong()
        rejectedBeforePayload(m, ArchiveReadLimits(maxEntryBytes = content.size.toLong() - 1), "ENTRY_SIZE_LIMIT")
        rejectedBeforePayload(m, ArchiveReadLimits(maxTotalUncompressedBytes = size - 1), "TOTAL_UNCOMPRESSED_SIZE_LIMIT")
        rejectedBeforePayload(m, ArchiveReadLimits(maxTotalUncompressedBytes = size + content.size * 2L - 1),
            "TOTAL_UNCOMPRESSED_SIZE_LIMIT")
    }

    @Test fun exactBudgetsExportAndRestoreTheSameArchiveWithoutClosingCallerOutput() {
        val m = manifest()
        val baseline = write(m)
        val size = manifestSize(baseline).toLong()
        val limits = ArchiveReadLimits(maxArchiveBytes = baseline.size.toLong(), maxManifestBytes = size,
            maxEntryBytes = content.size.toLong(), maxTotalUncompressedBytes = size + content.size * 2L,
            maxActivities = 2, maxEntries = 3)
        val bytes = write(m, limits)
        assertArrayEquals(baseline, bytes)
        val store = MemoryStore()
        PersonalArchiveReader.read(bytes.inputStream(), store, limits).use { archive ->
            assertEquals(m, archive.manifest)
            archive.files.forEach { file ->
                assertArrayEquals(content, archive.openStream(file.entryPath).use { it.readBytes() })
            }
        }
        assertTrue(store.discarded)
    }

    @Test fun compressedBudgetIncludesZipDirectoryAndNeverClosesCallerOnFailure() {
        val m = manifest()
        val baseline = write(m)
        val output = CallerOutput()
        val maximum = baseline.size.toLong() - 1
        payloadOpens = 0
        val failure = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveWriter.write(output, m, files(m), ArchiveReadLimits(maxArchiveBytes = maximum))
        }
        assertEquals("ARCHIVE_SIZE_LIMIT", failure.reasonCode)
        assertTrue(output.size().toLong() <= maximum)
        assertTrue(output.size() > 0)
        assertFalse(output.closed)
        assertEquals(2, payloadOpens)
    }

    @Test fun sharedManifestParserRejectsItsComplexityBudgetBeforeAnyPayload() {
        val bytes = ("{\"items\":[" + List(200_001) { "0" }.joinToString(",") + "]}").toByteArray()
        val failure = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.validateExportManifest(bytes, ArchiveReadLimits.DEFAULT)
        }
        assertEquals("MANIFEST_JSON_COMPLEXITY_LIMIT", failure.reasonCode)
    }

    @Test fun defaultExportRejectsMoreRoutesThanTheDefaultRestorerCanRead() {
        val m = manifest(ArchiveReadLimits.DEFAULT.maxActivities + 1)
        payloadOpens = 0
        val output = CallerOutput()
        val failure = assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveWriter.write(output, m, files(m))
        }
        assertTrue(failure.reasonCode in setOf("ROUTE_COUNT_LIMIT", "MANIFEST_SIZE_LIMIT", "MANIFEST_JSON_COMPLEXITY_LIMIT"))
        assertEquals(0, payloadOpens)
        assertEquals(0, output.size())
        assertFalse(output.closed)
    }

    private class MemoryStore : ArchivePayloadStore {
        private val entries = mutableMapOf<String, ByteArrayOutputStream>()
        var discarded = false
        override fun createEntry(entryPath: String): OutputStream = ByteArrayOutputStream().also {
            check(entries.put(entryPath, it) == null)
        }
        override fun openEntry(entryPath: String): InputStream = checkNotNull(entries[entryPath]).toByteArray().inputStream()
        override fun discard() { discarded = true; entries.clear() }
    }
}
