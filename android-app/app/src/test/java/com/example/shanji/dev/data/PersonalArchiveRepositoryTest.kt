package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PersonalArchiveRepositoryTest {
    @Test fun recordedEstimateSurvivesArchiveRestoreWithOriginalTrackBytes() {
        val sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        var row = sessions.start(UUID.randomUUID().toString())
        row = sessions.beginRecording(row.id, row.revision)
        for (i in 1L..2L) {
            val point = sample(row.id).copy(sequence = i, longitudeDeg = 120.0 + i * .0001,
                elapsedRealtimeNanos = i * 5_000_000_000L, capturedAtMsUtc = 1_790_000_000_000L + i * 5000,
                receivedAtMsUtc = 1_790_000_000_050L + i * 5000, altitudeM = 100.0 + i * 10,
                pressure = PressureObservation(1013.25, i * 5_000_000_000L - 100_000_000))
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(row.id, row.revision, point, SampleQualityPolicy()).status)
            row = db.sessions().session(row.id)!!
        }
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)
        val payload = db.imports().summary(row.id).payloadJson
        val original = File(root, db.imports().asset(row.id).relativePath).readBytes()
        val artifact = archives().createPersonalArchive()
        val targetDb = openDb()
        try {
            val targetRoot = temp.newFolder("restored")
            val targetTracks = PrivateTrackFiles(targetRoot, syncDirectory = {})
            val restore = PersonalArchiveRestoreRepository(targetDb, targetTracks,
                ActivityPhotoFiles(targetRoot, syncDirectory = {}), temp.newFolder("restore-cache"), clock)
            val preview = restore.prepareRestore { artifact.file.inputStream() }
            assertEquals(1, restore.commitRestore(preview).activitiesAdded)
            assertEquals(payload, targetDb.imports().summary(row.id).payloadJson)
            val summary = SummaryCodec.decode(targetDb.imports().summary(row.id).payloadJson)
            assertEquals(RECORDED_PRESSURE_ANALYZER_VERSION, summary.analyzerVersion)
            assertEquals("estimated", summary.metrics.getValue("elevation_gain").quality)
            assertEquals(0.0, summary.metrics.getValue("elevation_gain").value!!, 1e-8)
            assertTrue(summary.qualityFlags.contains(BAROMETRIC_ELEVATION_FLAG))
            assertArrayEquals(original, File(targetRoot, targetDb.imports().asset(row.id).relativePath).readBytes())
            assertEquals(payload, db.imports().summary(row.id).payloadJson)
            assertArrayEquals(original, File(root, db.imports().asset(row.id).relativePath).readBytes())
        } finally { targetDb.close() }
    }
    @Test fun unsafeExportKeepsOriginals() {
        val databaseFile = File(temp.root, "export.db")
        db.close()
        db = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        val id = import()
        val photo = ActivityPhotoRepository(db, photoFiles, clock).attachPhoto(id, "image/jpeg") {
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 8, 9).inputStream()
        }
        val saved = gpx().history().single()
        val trackFile = trackFiles.finalFile(saved.asset.id)
        val photoFile = checkNotNull(photoFiles.resolveVerified(photo))
        val trackBytes = trackFile.readBytes()
        val photoBytes = photoFile.readBytes()
        val repository = archives()
        val artifact = repository.createPersonalArchive()
        val zipBytes = artifact.file.readBytes()
        val applicationId = "com.example.shanji.dev"
        listOf(
            android.net.Uri.parse("content://$applicationId.gpxshare/imported_gpx/${saved.asset.id}.gpx") to trackFile,
            android.net.Uri.fromFile(trackFile) to trackFile,
            android.net.Uri.fromFile(photoFile) to photoFile,
        ).forEach { (uri, target) ->
            var opened = false
            assertThrows(java.io.IOException::class.java) {
                com.example.shanji.dev.ui.saveVerifiedPersonalArchive(uri, applicationId,
                    { artifact.file.inputStream() }, { opened = true; target.outputStream() },
                    artifact.byteSize, artifact.sha256)
            }
            assertFalse(opened)
            assertArrayEquals(trackBytes, trackFile.readBytes())
            assertArrayEquals(photoBytes, photoFile.readBytes())
            assertArrayEquals(zipBytes, artifact.file.readBytes())
            assertEquals(saved, gpx().history().single())
            assertEquals(photo, db.imports().activityPhotos(id).single())
        }
        val target = java.io.ByteArrayOutputStream()
        assertEquals(artifact.byteSize, com.example.shanji.dev.ui.saveVerifiedPersonalArchive(
            android.net.Uri.parse("content://documents/document/archive.zip"), applicationId,
            { artifact.file.inputStream() }, { target }, artifact.byteSize, artifact.sha256))
        assertArrayEquals(zipBytes, target.toByteArray())
        assertTrue(repository.deleteTemporaryArchive(artifact))
        db.close()
        db = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        assertEquals(saved, gpx().history().single())
        assertEquals(photo, db.imports().activityPhotos(id).single())
        assertArrayEquals(trackBytes, trackFile.readBytes())
        assertArrayEquals(photoBytes, photoFile.readBytes())
    }

    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var cache: File
    private lateinit var trackFiles: PrivateTrackFiles
    private lateinit var photoFiles: ActivityPhotoFiles
    private val clock = Clock.fixed(Instant.parse("2026-09-25T04:00:00Z"), ZoneOffset.UTC)
    private val context get() = RuntimeEnvironment.getApplication()

    private fun openDb() = Room.inMemoryDatabaseBuilder(context, ImportDatabase::class.java)
        .allowMainThreadQueries().build()
    private fun gpx() = GpxRepository(db, trackFiles, clock, ZoneOffset.UTC)
    private fun archives() = PersonalArchiveRepository(db, trackFiles, photoFiles, cache, clock)
    private fun fixture(name: String = "normal_multitrack_multisegment.gpx") =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
    private fun import(source: ByteArray = fixture()): String = gpx().importGpx(
        UUID.randomUUID().toString(), { source.inputStream() }, "山路.gpx", CoordinateSystem.WGS84,
    ).activityId
    private fun sample(id: String) = RecordedSample(id, 1, 0, 30.0, 120.0, 1_790_000_001_000,
        1_000_000_000, "gps", 5.0, 100.0, null, 1_790_000_001_050)

    @Before fun setup() {
        root = temp.newFolder("private")
        cache = temp.newFolder("cache")
        trackFiles = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        db = openDb()
        db.openHelper.writableDatabase // Open the isolated database before any repository fixture work.
    }

    @After fun teardown() {
        db.close()
    }

    @Test fun changedZipCanRetryCleanup() {
        val verifySources = sourcePreservationCheck()
        val repository = archives()
        val artifact = repository.createPersonalArchive()
        val original = artifact.file.readBytes()
        val changed = original.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        artifact.file.writeBytes(changed)

        assertEquals(artifact.byteSize, artifact.file.length())
        assertFalse(repository.deleteTemporaryArchive(artifact))
        assertArrayEquals(changed, artifact.file.readBytes())
        verifySources()
        artifact.file.writeBytes(original)
        assertTrue(repository.deleteTemporaryArchive(artifact))
        assertFalse(artifact.file.exists())
        assertTrue(repository.deleteTemporaryArchive(artifact))
        verifySources()
    }

    @Test fun unownedArchiveIsPreserved() {
        val verifySources = sourcePreservationCheck()
        val repository = archives()
        val otherRepository = archives()
        val artifact = repository.createPersonalArchive()
        val otherArtifact = otherRepository.createPersonalArchive()
        val original = artifact.file.readBytes()
        val otherBytes = otherArtifact.file.readBytes()
        val foreign = File(cache, "other.zip").also { it.writeBytes(original) }

        assertFalse(repository.deleteTemporaryArchive(otherArtifact))
        assertFalse(otherRepository.deleteTemporaryArchive(artifact))
        assertFalse(repository.deleteTemporaryArchive(artifact.copy(sha256 = "0".repeat(64))))
        assertFalse(repository.deleteTemporaryArchive(artifact.copy(byteSize = artifact.byteSize + 1)))
        assertFalse(repository.deleteTemporaryArchive(artifact.copy(file = foreign)))
        assertArrayEquals(original, artifact.file.readBytes())
        assertArrayEquals(otherBytes, otherArtifact.file.readBytes())
        assertArrayEquals(original, foreign.readBytes())
        verifySources()

        assertTrue(repository.deleteTemporaryArchive(artifact))
        assertTrue(otherRepository.deleteTemporaryArchive(otherArtifact))
        assertArrayEquals(original, foreign.readBytes())
        verifySources()
    }

    @Test fun replacedDirectoryIsPreserved() {
        val verifySources = sourcePreservationCheck()
        val repository = archives()
        val artifact = repository.createPersonalArchive()
        assertTrue(artifact.file.delete())
        assertTrue(artifact.file.mkdir())
        val foreign = File(artifact.file, "sentinel.txt").also { it.writeText("keep foreign content") }

        assertFalse(repository.deleteTemporaryArchive(artifact))
        assertTrue(artifact.file.isDirectory)
        assertEquals("keep foreign content", foreign.readText())
        verifySources()
        // The fixture removes its own replacement; repository cleanup must not remove it.
        assertTrue(foreign.delete())
        assertTrue(artifact.file.delete())
        assertTrue(repository.deleteTemporaryArchive(artifact))
        assertTrue(repository.deleteTemporaryArchive(artifact))
        verifySources()
    }

    private fun sourcePreservationCheck(): () -> Unit {
        val activityId = import()
        val photo = ActivityPhotoRepository(db, photoFiles, clock).attachPhoto(activityId, "image/jpeg") {
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 5, 6).inputStream()
        }
        val saved = gpx().history().single()
        val trackFile = trackFiles.finalFile(saved.asset.id)
        val photoFile = checkNotNull(photoFiles.resolveVerified(photo))
        val trackBytes = trackFile.readBytes()
        val photoBytes = photoFile.readBytes()
        return {
            assertEquals(listOf(saved), gpx().history())
            assertEquals(listOf(photo), db.imports().activityPhotos(activityId))
            assertArrayEquals(trackBytes, trackFile.readBytes())
            assertArrayEquals(photoBytes, photoFile.readBytes())
        }
    }

    @Test fun exportsVerifiedActivityTrackAndPhotoBytesWithManifestHashes() {
        val activityId = import()
        val activity = db.imports().activity(activityId)
        assertTrue(gpx().saveTitle(activityId, activity.revision, "雨后山径"))
        val titled = db.imports().activity(activityId)
        assertTrue(gpx().saveNotes(activityId, titled.revision, "鞋底有泥"))
        val photoBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
        val photo = ActivityPhotoRepository(db, photoFiles, clock)
            .attachPhoto(activityId, "image/jpeg") { photoBytes.inputStream() }
        assertEquals(1, db.imports().updatePhotoCaption(activityId, photo.id, null, "雨后的\"路口\""))
        val historyBefore = gpx().history().single()
        val gpxBytes = trackFiles.finalFile(historyBefore.asset.id).readBytes()
        val photoFile = checkNotNull(photoFiles.resolveVerified(photo))
        val archiveRepository = archives()
        val archive = archiveRepository.createPersonalArchive()

        assertTrue(archive.file.isFile)
        assertEquals(archive.file.length(), archive.byteSize)
        assertEquals(sha256(archive.file), archive.sha256)
        ZipFile(archive.file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            val gpxEntry = zip.getInputStream(zip.getEntry("activities/$activityId/track.gpx")).use { it.readBytes() }
            val photoEntry = zip.getInputStream(zip.getEntry("activities/$activityId/photos/${photo.id}.jpg")).use { it.readBytes() }
            assertArrayEquals(gpxBytes, gpxEntry)
            assertArrayEquals(photoBytes, photoEntry)
            assertEquals(historyBefore.asset.sha256, sha256(gpxEntry))
            assertEquals(photo.sha256, sha256(photoEntry))
            assertTrue(manifest.contains("\"title\":\"雨后山径\""))
            assertTrue(manifest.contains("\"notes\":\"鞋底有泥\""))
            assertTrue(manifest.contains(historyBefore.asset.sha256))
            assertTrue(manifest.contains(photo.sha256))
            assertTrue(manifest.contains("\"summaryPayloadJson\":"))
            assertTrue(manifest.contains("\"caption\":\"雨后的\\\"路口\\\"\""))
            assertTrue(manifest.contains("\"sortOrder\":1"))
        }
        assertEquals(historyBefore, gpx().history().single())
        assertArrayEquals(gpxBytes, trackFiles.finalFile(historyBefore.asset.id).readBytes())
        assertArrayEquals(photoBytes, photoFile.readBytes())
        assertTrue(archiveRepository.deleteTemporaryArchive(archive))
        assertFalse(archive.file.exists())
        assertTrue(archiveRepository.deleteTemporaryArchive(archive)) // Idempotent for this returned handle.
    }

    @Test fun missingTrackRejectsWholeArchiveAndPreservesHistoryAndPhotos() {
        val activityId = import()
        val photoBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 4, 5)
        val photo = ActivityPhotoRepository(db, photoFiles, clock)
            .attachPhoto(activityId, "image/jpeg") { photoBytes.inputStream() }
        val historyBefore = gpx().history().single()
        assertTrue(trackFiles.finalFile(historyBefore.asset.id).delete())

        val failure = assertThrows(PersonalArchiveExportException::class.java) { archives().createPersonalArchive() }

        assertEquals("TRACK_MISSING", failure.reasonCode)
        assertEquals(activityId, failure.activityId)
        assertEquals(historyBefore, gpx().history().single())
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(photo)).readBytes())
        assertFalse(File(cache, "personal-archives").exists()) // Preflight fails before creating a ZIP.
    }

    @Test fun exportsCompletedRecordedTrackButNeverItsSessionJournal() {
        val sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        val started = sessions.start(UUID.randomUUID().toString())
        val recording = sessions.beginRecording(started.id, started.revision)
        sessions.appendCheckpoint(started.id, recording.revision, sample(started.id), SampleQualityPolicy())
        val row = db.sessions().session(started.id)!!
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)
        val asset = db.imports().asset(row.id)
        val trackBytes = File(root, asset.relativePath).readBytes()

        val artifact = archives().createPersonalArchive()

        ZipFile(artifact.file).use { zip ->
            val entry = zip.getEntry("activities/${row.id}/track.gpx")
            assertNotNull(entry)
            assertArrayEquals(trackBytes, zip.getInputStream(entry).use { it.readBytes() })
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertTrue(names.none { it.startsWith("sessions/") || it.endsWith(".journal") })
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            assertTrue(manifest.contains("\"assetKind\":\"recorded_final_gpx\""))
        }
        assertEquals("completed", db.sessions().session(row.id)!!.state)
        assertEquals("ready", db.imports().asset(row.id).state)
    }

    @Test fun tamperedTrackRejectsWholeArchiveWithoutChangingHistoryOrSourceBytes() {
        val activityId = import()
        val historyBefore = gpx().history().single()
        val trackFile = trackFiles.finalFile(historyBefore.asset.id)
        val tampered = "tampered GPX bytes".toByteArray()
        trackFile.writeBytes(tampered)

        val failure = assertThrows(PersonalArchiveExportException::class.java) { archives().createPersonalArchive() }

        assertEquals("TRACK_CORRUPT", failure.reasonCode)
        assertEquals(activityId, failure.activityId)
        assertEquals(historyBefore, gpx().history().single())
        assertArrayEquals(tampered, trackFile.readBytes())
        assertFalse(File(cache, "personal-archives").exists())
    }

    @Test fun tamperedPhotoRejectsWholeArchiveWithoutChangingHistoryOrSourceBytes() {
        val activityId = import()
        val photoBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 6, 7)
        val photo = ActivityPhotoRepository(db, photoFiles, clock)
            .attachPhoto(activityId, "image/jpeg") { photoBytes.inputStream() }
        val historyBefore = gpx().history().single()
        val trackBytes = trackFiles.finalFile(historyBefore.asset.id).readBytes()
        val tampered = byteArrayOf(9, 8, 7)
        val photoFile = checkNotNull(photoFiles.expectedPrivateFile(photo))
        photoFile.writeBytes(tampered)

        val failure = assertThrows(PersonalArchiveExportException::class.java) { archives().createPersonalArchive() }

        assertEquals("PHOTO_CORRUPT", failure.reasonCode)
        assertEquals(activityId, failure.activityId)
        assertEquals(photo.id, failure.photoId)
        assertEquals(historyBefore, gpx().history().single())
        assertArrayEquals(trackBytes, trackFiles.finalFile(historyBefore.asset.id).readBytes())
        assertArrayEquals(tampered, photoFile.readBytes())
        assertFalse(File(cache, "personal-archives").exists())
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
