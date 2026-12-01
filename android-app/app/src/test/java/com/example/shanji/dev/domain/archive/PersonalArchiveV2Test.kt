package com.example.shanji.dev.domain.archive

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class PersonalArchiveV2Test {
    private val routeId = "11111111-1111-4111-8111-111111111111"
    private val sessionId = "22222222-2222-4222-8222-222222222222"
    private val assetId = "33333333-3333-4333-8333-333333333333"
    private val summaryId = "44444444-4444-4444-8444-444444444444"
    private val content = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118.01"/></trkseg></trk></gpx>""".toByteArray()
    private val hash get() = sha(content)
    private fun route() = ArchivePersonalRoute(routeId, "Edited plan", 2, hash, content.size.toLong(),
        1, 2, "remote-route", "version-1", "a".repeat(64), 1)
    private fun reference() = ArchiveRouteReference(sessionId, "referenced", 3, routeId, "At start", 1,
        hash, content.size.toLong(), "remote-route", "version-1", hash)
    private fun activity() = ArchiveActivitySnapshot(sessionId, 1, "Activity", null, "2026-10-21", "recorded",
        "exact", "UTC", 1, 2, 1, 2, null, "gps_recording", assetId, "recorded_final_gpx", "gps_recording",
        "WGS84", "application/gpx+xml", null, content.size.toLong(), hash, summaryId, 2, "{}")
    private fun file(path: String) = ArchiveFileSnapshot(path, "application/gpx+xml", content.size.toLong(), hash,
        { content.inputStream() })
    private fun write(manifest: PersonalArchiveManifest, files: List<ArchiveFileSnapshot>): ByteArray =
        ByteArrayOutputStream().also { PersonalArchiveWriter.write(it, manifest, files) }.toByteArray()
    private fun routeArchive() = write(PersonalArchiveManifest(10, emptyList(), listOf(route())),
        listOf(file("routes/$routeId/track.gpx")))

    @Test fun routeOnlyUsesV2AndPreservesSourceAndLocalRevision() {
        val bytes = routeArchive()
        assertTrue(unzip(bytes).first().second.toString(Charsets.UTF_8).contains("\"version\":2"))
        PersonalArchiveReader.read(bytes.inputStream(), MemoryStore()).use { archive ->
            assertTrue(archive.manifest.activities.isEmpty())
            assertEquals(route(), archive.manifest.routes.single())
            assertTrue(archive.manifest.references.isEmpty())
            assertEquals("route", archive.files.single().kind)
            assertArrayEquals(content, archive.openStream("routes/$routeId/track.gpx").use { it.readBytes() })
            assertNotEquals(archive.manifest.routes.single().sourceSha256, archive.manifest.routes.single().sha256)
        }
    }

    @Test fun referenceWithoutSurvivingRouteRetainsIndependentPayload() {
        val manifest = PersonalArchiveManifest(10, listOf(activity()), references = listOf(reference()))
        val bytes = write(manifest, listOf(file("activities/$sessionId/track.gpx"), file("references/$sessionId/track.gpx")))
        PersonalArchiveReader.read(bytes.inputStream(), MemoryStore()).use { archive ->
            assertTrue(archive.manifest.routes.isEmpty())
            assertEquals(reference(), archive.manifest.references.single())
            assertEquals(setOf("track", "reference"), archive.files.map { it.kind }.toSet())
            assertArrayEquals(content, archive.openStream("references/$sessionId/track.gpx").use { it.readBytes() })
        }
    }

    @Test fun legacyV1StillReadsAndDoesNotInventReferenceState() {
        val bytes = write(PersonalArchiveManifest(10, listOf(activity())), listOf(file("activities/$sessionId/track.gpx")))
        val text = unzip(bytes).first().second.toString(Charsets.UTF_8)
        assertTrue(text.contains("\"version\":1"))
        assertFalse(text.contains("\"routes\""))
        assertFalse(text.contains("\"references\""))
        PersonalArchiveReader.read(bytes.inputStream(), MemoryStore()).use { archive ->
            assertEquals(activity(), archive.manifest.activities.single())
            assertTrue(archive.manifest.routes.isEmpty())
            assertTrue(archive.manifest.references.isEmpty())
        }
        val invalid = unzip(bytes).map { (path, payload) -> path to if (path == "manifest.json")
            payload.toString(Charsets.UTF_8).replace("\"files\":", "\"routes\":[],\"references\":[],\"files\":").toByteArray() else payload }
        assertThrows(PersonalArchiveException::class.java) { PersonalArchiveReader.read(zip(invalid).inputStream(), MemoryStore()) }
    }

    @Test fun payloadHashAndTraversalPathsAreRejectedBeforeReturningValidatedArchive() {
        val valid = unzip(routeArchive())
        val corrupted = valid.map { (path, payload) -> path to if (path.startsWith("routes/")) payload.copyOf().also {
            it[0] = (it[0].toInt() xor 1).toByte()
        } else payload }
        assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(zip(corrupted).inputStream(), MemoryStore())
        }
        val unsafePath = "routes/$routeId/../track.gpx"
        val traversing = valid.map { (path, payload) ->
            if (path == "manifest.json") path to payload.toString(Charsets.UTF_8)
                .replace("routes/$routeId/track.gpx", unsafePath).toByteArray()
            else unsafePath to payload
        }
        assertThrows(PersonalArchiveException::class.java) {
            PersonalArchiveReader.read(zip(traversing).inputStream(), MemoryStore())
        }
    }

    @Test fun incompleteSourcesReferenceStatesAndMissingReferenceFilesAreRejected() {
        assertThrows(PersonalArchiveException::class.java) {
            write(PersonalArchiveManifest(10, emptyList(), listOf(route().copy(sourceVersionId = null))),
                listOf(file("routes/$routeId/track.gpx")))
        }
        assertThrows(PersonalArchiveException::class.java) {
            write(PersonalArchiveManifest(10, listOf(activity()), references = listOf(reference())),
                listOf(file("activities/$sessionId/track.gpx")))
        }
        assertThrows(PersonalArchiveException::class.java) {
            write(PersonalArchiveManifest(10, listOf(activity()), references = listOf(reference().copy(referenceState = "none"))),
                listOf(file("activities/$sessionId/track.gpx")))
        }
        assertThrows(PersonalArchiveException::class.java) {
            write(PersonalArchiveManifest(10, emptyList(), references = listOf(reference())), emptyList())
        }
    }

    @Test fun explicitNoneHasMetadataWithoutReferenceFile() {
        val none = ArchiveRouteReference(sessionId, "none", 3)
        val bytes = write(PersonalArchiveManifest(10, listOf(activity()), references = listOf(none)),
            listOf(file("activities/$sessionId/track.gpx")))
        PersonalArchiveReader.read(bytes.inputStream(), MemoryStore()).use { archive ->
            assertEquals(none, archive.manifest.references.single())
            assertEquals(1, archive.files.size)
            assertEquals("track", archive.files.single().kind)
        }
    }

    private fun unzip(bytes: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(bytes.inputStream()).use { input ->
        val entries = mutableListOf<Pair<String, ByteArray>>()
        while (true) {
            val entry = input.nextEntry ?: break
            entries += entry.name to input.readBytes()
        }
        entries
    }
    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip -> entries.forEach { (path, payload) ->
            zip.putNextEntry(ZipEntry(path)); zip.write(payload); zip.closeEntry()
        } }
    }.toByteArray()
    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private class MemoryStore : ArchivePayloadStore {
        private val entries = mutableMapOf<String, ByteArrayOutputStream>()
        override fun createEntry(entryPath: String): OutputStream = ByteArrayOutputStream().also { stream ->
            check(entries.putIfAbsent(entryPath, stream) == null)
        }
        override fun openEntry(entryPath: String): InputStream = entries.getValue(entryPath).toByteArray().inputStream()
        override fun discard() { entries.clear() }
    }
}
