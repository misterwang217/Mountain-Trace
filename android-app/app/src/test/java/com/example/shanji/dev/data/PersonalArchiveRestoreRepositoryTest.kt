package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.archive.ArchiveActivitySnapshot
import com.example.shanji.dev.domain.archive.ArchiveFileSnapshot
import com.example.shanji.dev.domain.archive.PersonalArchiveManifest
import com.example.shanji.dev.domain.archive.PersonalArchiveWriter
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.domain.track.TrackAnalyzer
import com.example.shanji.dev.ui.ImportScreenState
import com.example.shanji.dev.ui.canConfirmPersonalArchiveRestore
import com.example.shanji.dev.ui.restoreCancellationState
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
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
class PersonalArchiveRestoreRepositoryTest {
    @Test fun reusedAssetChangesDuringPublish() = restoreCommitRace(assetChanged = true)
    @Test fun sessionAppearsDuringPublish() = restoreCommitRace(assetChanged = false)
    @Test fun indexedPublishedTrackSurvives() = publishedFileRace(adopt = true)
    @Test fun changedPublishedTrackIsRejected() = publishedFileRace(adopt = false)

    private fun publishedFileRace(adopt: Boolean) {
        val databaseFile = File(temp.root, "publish.db")
        db.close()
        fun reopen() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        db = reopen()
        val published = File(root, "tracks/imported/$assetId.gpx")
        val indexed = AssetRow(assetId, "personal_local:gpx:$trackHash:${trackBytes.size}",
            "tracks/imported/$assetId.gpx", trackHash, trackBytes.size.toLong(), "adopted.gpx",
            clock.millis(), clock.millis())
        val changedBytes = "changed by another operation".toByteArray()
        var injected = false
        val racedPhotoFiles = ActivityPhotoFiles(root, syncDirectory = {
            if (!injected && File(root, "activity-photos/$photoId.jpg").isFile) {
                injected = true
                if (adopt) db.imports().insertAsset(indexed) else published.writeBytes(changedBytes)
            }
        })
        val repository = PersonalArchiveRestoreRepository(db, trackFiles, racedPhotoFiles, cache, clock)
        val bytes = archive(withPhoto = true)
        val preview = repository.prepareRestore { bytes.inputStream() }
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) { repository.commitRestore(preview) }
        assertTrue(injected)
        assertTrue(published.isFile)
        assertArrayEquals(if (adopt) trackBytes else changedBytes, published.readBytes())
        assertEquals(if (adopt) indexed else null, db.imports().assetOrNull(assetId))
        assertNull(db.imports().activityOrNull(activityId))
        assertNull(db.imports().summaryOrNull(summaryId))
        assertNull(db.imports().activityPhoto(photoId))
        assertFalse(File(root, "activity-photos/$photoId.jpg").exists())
        assertEquals("PREVIEW_STALE", failure.reasonCode)
        assertTrue(repository.cancelRestore(preview))
        db.close()
        db = reopen()
        assertEquals(if (adopt) indexed else null, db.imports().assetOrNull(assetId))
        assertArrayEquals(if (adopt) trackBytes else changedBytes, published.readBytes())
        val retryRepository = PersonalArchiveRestoreRepository(db, trackFiles, photoFiles, cache, clock)
        val retry = retryRepository.prepareRestore { bytes.inputStream() }
        assertEquals(1, retry.activitiesToAdd)
        assertEquals(if (adopt) 1 else 0, retry.reusedTracks)
        assertEquals(1, retryRepository.commitRestore(retry).activitiesAdded)
        val activity = db.imports().activity(activityId)
        if (adopt) assertEquals(assetId, activity.assetId) else assertNotEquals(assetId, activity.assetId)
        assertArrayEquals(trackBytes, checkNotNull(trackFiles.storedFile(db.imports().asset(activity.assetId))).readBytes())
        assertArrayEquals(if (adopt) trackBytes else changedBytes, published.readBytes())
        db.close()
        db = reopen()
        assertEquals(activity, db.imports().activity(activityId))
        assertArrayEquals(if (adopt) trackBytes else changedBytes, published.readBytes())
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(db.imports().activityPhoto(photoId)!!)).readBytes())
    }

    private fun restoreCommitRace(assetChanged: Boolean) {
        val databaseFile = File(temp.root, "race.db")
        db.close()
        fun reopen() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        db = reopen()
        val oldBytes = if (assetChanged) trackBytes else trackBytes + byteArrayOf(10)
        val oldId = GpxRepository(db, trackFiles, clock, ZoneOffset.UTC).importGpx(UUID.randomUUID().toString(),
            { oldBytes.inputStream() }, "existing.gpx", CoordinateSystem.WGS84).activityId
        val oldActivity = db.imports().activity(oldId)
        val oldAsset = db.imports().asset(oldActivity.assetId)
        val oldSummary = db.imports().summary(oldActivity.summaryId)
        val oldFile = checkNotNull(trackFiles.storedFile(oldAsset))
        var injected = false
        val racedPhotoFiles = ActivityPhotoFiles(root, syncDirectory = {
            if (!injected && File(root, "activity-photos/$photoId.jpg").isFile) {
                injected = true
                if (assetChanged) db.imports().markAsset(oldAsset.id, "corrupt", clock.millis() + 1)
                else ActiveSessionRepository(db, root, clock, syncDirectory = {}).start(activityId)
            }
        })
        val repository = PersonalArchiveRestoreRepository(db, trackFiles, racedPhotoFiles, cache, clock)
        val bytes = archive(withPhoto = true)
        val preview = repository.prepareRestore { bytes.inputStream() }
        assertEquals(1, preview.activitiesToAdd)
        assertEquals(if (assetChanged) 1 else 0, preview.reusedTracks)
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) { repository.commitRestore(preview) }
        assertEquals("PREVIEW_STALE", failure.reasonCode)
        assertTrue(injected)
        assertNull(db.imports().activityOrNull(activityId))
        assertNull(db.imports().summaryOrNull(summaryId))
        assertNull(db.imports().activityPhoto(photoId))
        assertFalse(File(root, "activity-photos/$photoId.jpg").exists())
        assertFalse(File(root, "tracks/imported/$assetId.gpx").exists())
        assertEquals(oldActivity, db.imports().activity(oldId))
        assertEquals(oldSummary, db.imports().summary(oldActivity.summaryId))
        assertArrayEquals(oldBytes, oldFile.readBytes())
        val expectedAsset = if (assetChanged) oldAsset.copy(state = "corrupt", verifiedAtMs = clock.millis() + 1) else oldAsset
        assertEquals(expectedAsset, db.imports().asset(oldAsset.id))
        val racedSession = db.sessions().active()
        val journal = racedSession?.let { File(root, it.journalRelativePath) }
        val journalBytes = journal?.readBytes()
        if (!assetChanged) assertEquals(activityId, racedSession?.id)
        assertTrue(repository.cancelRestore(preview))
        db.close()
        db = reopen()
        assertEquals(expectedAsset, db.imports().asset(oldAsset.id))
        assertEquals(oldActivity, db.imports().activity(oldId))
        assertArrayEquals(oldBytes, oldFile.readBytes())
        if (journal != null) {
            assertEquals(racedSession, db.sessions().active())
            assertArrayEquals(journalBytes, journal.readBytes())
        }
        if (assetChanged) db.imports().markAsset(oldAsset.id, oldAsset.state, oldAsset.verifiedAtMs)
        val retryRepository = PersonalArchiveRestoreRepository(db, trackFiles, photoFiles, cache, clock)
        val retry = retryRepository.prepareRestore { bytes.inputStream() }
        assertEquals(if (assetChanged) 1 else 0, retry.activitiesToAdd)
        assertEquals(if (assetChanged) 0 else 1, retry.conflictingActivities)
        val result = retryRepository.commitRestore(retry)
        assertEquals(if (assetChanged) 1 else 0, result.activitiesAdded)
        if (assetChanged) {
            assertEquals(oldAsset.id, db.imports().activity(activityId).assetId)
            assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(db.imports().activityPhoto(photoId)!!)).readBytes())
        } else {
            assertNull(db.imports().activityOrNull(activityId))
            assertEquals(racedSession, db.sessions().active())
            assertArrayEquals(journalBytes, journal!!.readBytes())
        }
        assertEquals(oldAsset, db.imports().asset(oldAsset.id))
        assertEquals(oldActivity, db.imports().activity(oldId))
        assertArrayEquals(oldBytes, oldFile.readBytes())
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

    @Before fun setup() {
        root = temp.newFolder("private")
        cache = temp.newFolder("cache")
        trackFiles = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        db = openDb()
        db.openHelper.writableDatabase
    }

    @After fun teardown() {
        db.close()
    }

    @Test fun restoresVerifiedActivityTrackAndPhotoAndRepeatIsIdempotent() {
        val archive = archive(withPhoto = true)
        val repository = repository()
        val preview = repository.prepareRestore { archive.inputStream() }
        assertEquals(1, preview.activitiesToAdd)
        assertEquals(1, preview.photosToAdd)
        assertEquals(0, preview.existingActivities)
        val first = repository.commitRestore(preview)
        assertEquals(1, first.activitiesAdded)
        assertEquals(1, first.photosAdded)

        val activity = db.imports().activity(activityId)
        val asset = db.imports().asset(activity.assetId)
        val summary = db.imports().summary(activity.summaryId)
        val photo = db.imports().activityPhotos(activityId).single()
        assertEquals("徒步归档", activity.title)
        assertEquals("归档备注", activity.notes)
        assertArrayEquals(trackBytes, checkNotNull(trackFiles.storedFile(asset)).readBytes())
        assertEquals(asset.sha256, sha256(checkNotNull(trackFiles.storedFile(asset))))
        assertEquals(summaryJson, summary.payloadJson)
        assertEquals(null, photo.caption)
        assertEquals(0L, photo.sortOrder)
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(photo)).readBytes())

        val trackBefore = checkNotNull(trackFiles.storedFile(asset)).readBytes()
        val photoBefore = checkNotNull(photoFiles.resolveVerified(photo)).readBytes()
        val repeatPreview = repository.prepareRestore { archive.inputStream() }
        assertEquals(0, repeatPreview.activitiesToAdd)
        assertEquals(1, repeatPreview.existingActivities)
        val repeat = repository.commitRestore(repeatPreview)
        assertEquals(0, repeat.activitiesAdded)
        assertEquals(1, repeat.existingActivitiesSkipped)
        assertEquals(1, db.imports().activities().size)
        assertEquals(1, db.imports().activityPhotos(activityId).size)
        assertArrayEquals(trackBefore, checkNotNull(trackFiles.storedFile(db.imports().asset(activity.assetId))).readBytes())
        assertArrayEquals(photoBefore, checkNotNull(photoFiles.resolveVerified(photo)).readBytes())
    }

    @Test fun restoresCaptionAndExplicitOrderAndDoesNotOverwriteExistingPhotoMetadata() {
        val secondId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        val second = ArchiveFileSnapshot("activities/$activityId/photos/$secondId.jpg", "image/jpeg",
            photoBytes.size.toLong(), photoHash, { photoBytes.inputStream() }, 1_790_000_002_001,
            caption = "第二张先显示", sortOrder = 1)
        val bytes = archive(withPhoto = true, caption = "山顶\"合影\"", sortOrder = 2, extraPhoto = second)
        val repository = repository()
        val preview = repository.prepareRestore { bytes.inputStream() }
        assertEquals(2, preview.photosToAdd)
        repository.commitRestore(preview)
        val photos = db.imports().activityPhotos(activityId)
        assertEquals(listOf(secondId, photoId), photos.map { it.id })
        assertEquals(listOf(1L, 2L), photos.map { it.sortOrder })
        assertEquals(listOf("第二张先显示", "山顶\"合影\""), photos.map { it.caption })
        val changed = archive(withPhoto = true, caption = "不可覆盖", sortOrder = 99)
        val repeat = repository.prepareRestore { changed.inputStream() }
        assertEquals(1, repeat.existingActivities)
        assertEquals(0, repeat.photosToAdd)
        repository.commitRestore(repeat)
        assertEquals(photos, db.imports().activityPhotos(activityId))
    }

    @Test fun reusesOnlyVerifiedExistingTrackContent() {
        val imported = com.example.shanji.dev.data.GpxRepository(db, trackFiles, clock, ZoneOffset.UTC)
            .importGpx(UUID.randomUUID().toString(), { trackBytes.inputStream() }, "same.gpx", CoordinateSystem.WGS84)
        val existingActivity = db.imports().activity(imported.activityId)
        val existingAsset = db.imports().asset(existingActivity.assetId)
        val archive = archive(withPhoto = false)

        val repository = repository()
        val preview = repository.prepareRestore { archive.inputStream() }
        assertEquals(1, preview.reusedTracks)
        val report = repository.commitRestore(preview)

        assertEquals(1, report.activitiesAdded)
        assertEquals(1, report.tracksReused)
        val restored = db.imports().activity(activityId)
        assertEquals(existingAsset.id, restored.assetId)
        assertEquals(2, db.imports().activities().size)
    }

    @Test fun sameBatchSummaryIdConflictPreservesBothCalculationTimes() {
        val repository = repository()
        val bytes = pairedArchive(secondComputedAt = 1_790_000_005_000)
        val preview = repository.prepareRestore { bytes.inputStream() }
        assertEquals(2, preview.activitiesToAdd)
        assertEquals(2, repository.commitRestore(preview).activitiesAdded)

        val first = db.imports().activity(activityId)
        val second = db.imports().activity(secondActivityId)
        assertNotEquals(first.summaryId, second.summaryId)
        assertEquals(1_790_000_004_000, db.imports().summary(first.summaryId).computedAtMs)
        assertEquals(1_790_000_005_000, db.imports().summary(second.summaryId).computedAtMs)
        assertEquals(summaryJson, db.imports().summary(second.summaryId).payloadJson)
        assertEquals(first.assetId, second.assetId)
    }

    @Test fun sameBatchIdenticalSummaryIsReused() {
        val repository = repository()
        val bytes = pairedArchive()
        repository.commitRestore(repository.prepareRestore { bytes.inputStream() })
        assertEquals(summaryId, db.imports().activity(activityId).summaryId)
        assertEquals(summaryId, db.imports().activity(secondActivityId).summaryId)
    }

    @Test fun sameBatchAssetIdConflictPreservesBothOriginalTrackFiles() {
        // Both GPX files are valid; a trailing newline makes their original bytes and hashes distinct.
        val secondTrack = trackBytes + byteArrayOf(10)
        val bytes = pairedArchive(secondTrack = secondTrack)
        val repository = repository()
        val preview = repository.prepareRestore { bytes.inputStream() }
        assertEquals(2, preview.activitiesToAdd)
        assertEquals(2, repository.commitRestore(preview).activitiesAdded)
        val first = db.imports().activity(activityId)
        val second = db.imports().activity(secondActivityId)
        assertEquals(assetId, first.assetId)
        assertNotEquals(first.assetId, second.assetId)
        val firstAsset = db.imports().asset(first.assetId)
        val secondAsset = db.imports().asset(second.assetId)
        assertEquals(trackHash, firstAsset.sha256)
        assertEquals(sha256(secondTrack), secondAsset.sha256)
        assertArrayEquals(trackBytes, checkNotNull(trackFiles.storedFile(firstAsset)).readBytes())
        assertArrayEquals(secondTrack, checkNotNull(trackFiles.storedFile(secondAsset)).readBytes())
        assertEquals(first.assetId, db.imports().summary(first.summaryId).assetId)
        assertEquals(second.assetId, db.imports().summary(second.summaryId).assetId)
        assertEquals(2, repository.prepareRestore { bytes.inputStream() }.existingActivities)
    }

    @Test fun sameBatchPhotoIdConflictPreservesBothAttachmentsAndRepeatSkipsThem() {
        val repository = repository()
        val bytes = pairedArchive(withPhotos = true)
        val preview = repository.prepareRestore { bytes.inputStream() }
        assertEquals(2, preview.photosToAdd)
        assertEquals(2, repository.commitRestore(preview).photosAdded)
        val first = db.imports().activityPhotos(activityId).single()
        val second = db.imports().activityPhotos(secondActivityId).single()
        assertEquals(photoId, first.id)
        assertNotEquals(first.id, second.id)
        assertEquals("第一活动照片", first.caption)
        assertEquals("第二活动照片", second.caption)
        assertEquals(1L, first.sortOrder)
        assertEquals(2L, second.sortOrder)
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(first)).readBytes())
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(second)).readBytes())
        val repeat = repository.prepareRestore { bytes.inputStream() }
        assertEquals(2, repeat.existingActivities)
        assertEquals(0, repeat.photosToAdd)
        repository.commitRestore(repeat)
        assertEquals(listOf(first), db.imports().activityPhotos(activityId))
        assertEquals(listOf(second), db.imports().activityPhotos(secondActivityId))
    }

    @Test fun invalidArchiveDoesNotCreateRoomRowsOrFinalFiles() {
        val repository = repository()
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.prepareRestore { "not a zip".byteInputStream() }
        }

        assertEquals("MANIFEST_MISSING", failure.reasonCode)
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertFalse(File(root, "tracks/imported").exists())
        assertFalse(File(root, "activity-photos").exists())
        val staging = File(cache, "personal-archive-restore")
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancelRemovesOnlyItsPrivateStagingAndAddsNoRowsOrFinalFiles() {
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = true).inputStream() }
        val staging = File(cache, "personal-archive-restore")
        assertEquals(1, staging.listFiles().orEmpty().size)

        assertTrue(repository.cancelRestore(preview))
        assertFalse(repository.cancelRestore(preview))

        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertTrue(staging.listFiles().orEmpty().isEmpty())
        assertFalse(File(root, "tracks/imported").exists())
        assertFalse(File(root, "activity-photos").exists())
    }

    @Test fun committedCleanupCanRetry() {
        db.close()
        val databaseFile = File(temp.root, "clean.db")
        fun reopen() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        db = reopen()
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = true).inputStream() }
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep unknown") }
        val report = repository.commitRestore(preview)
        assertEquals(1, report.activitiesAdded)
        assertFalse(report.temporaryFilesCleaned)
        val activity = db.imports().activity(activityId)
        val track = checkNotNull(trackFiles.storedFile(db.imports().asset(activity.assetId)))
        val photo = checkNotNull(photoFiles.resolveVerified(db.imports().activityPhoto(photoId)!!))
        assertArrayEquals(trackBytes, track.readBytes())
        assertArrayEquals(photoBytes, photo.readBytes())
        assertFalse(repository.cancelRestore(preview.copy(activitiesToAdd = 2)))
        assertEquals("PREVIEW_NOT_FOUND", assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.commitRestore(preview)
        }.reasonCode)
        db.close()
        db = reopen()
        assertEquals(activity, db.imports().activity(activityId))
        assertFalse(repository.cancelRestore(preview))
        assertEquals("keep unknown", sentinel.readText())
        assertTrue(sentinel.delete())
        assertTrue(repository.cancelRestore(preview))
        assertFalse(staging.exists())
        assertFalse(repository.cancelRestore(preview))
        db.close()
        db = reopen()
        assertEquals(activity, db.imports().activity(activityId))
        assertArrayEquals(trackBytes, track.readBytes())
        assertArrayEquals(photoBytes, photo.readBytes())
    }

    @Test fun cancelledCleanupCannotCommit() {
        db.close()
        val databaseFile = File(temp.root, "stop.db")
        fun reopen() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        db = reopen()
        val oldId = GpxRepository(db, trackFiles, clock, ZoneOffset.UTC).importGpx(UUID.randomUUID().toString(),
            { trackBytes.inputStream() }, "old.gpx", CoordinateSystem.WGS84).activityId
        val oldActivity = db.imports().activity(oldId)
        val oldAsset = db.imports().asset(oldActivity.assetId)
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = false).inputStream() }
        assertEquals(1, preview.activitiesToAdd)
        assertEquals(1, preview.reusedTracks)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep") }
        assertFalse(repository.cancelRestore(preview))
        assertEquals("PREVIEW_NOT_FOUND", assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.commitRestore(preview)
        }.reasonCode)
        assertEquals(listOf(oldActivity), db.imports().activities())
        assertEquals("keep", sentinel.readText())
        assertTrue(sentinel.delete())
        assertTrue(repository.cancelRestore(preview))
        assertFalse(staging.exists())
        db.close()
        db = reopen()
        assertEquals(listOf(oldActivity), db.imports().activities())
        assertEquals(oldAsset, db.imports().asset(oldAsset.id))
        assertArrayEquals(trackBytes, checkNotNull(trackFiles.storedFile(oldAsset)).readBytes())
    }

    @Test fun failedCancelPreservesFilesAndCanRetry() {
        db.close()
        val databaseFile = File(temp.root, "cancel.db")
        fun reopen() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        db = reopen()
        val oldId = GpxRepository(db, trackFiles, clock, ZoneOffset.UTC).importGpx(UUID.randomUUID().toString(),
            { trackBytes.inputStream() }, "old.gpx", CoordinateSystem.WGS84).activityId
        val oldActivity = db.imports().activity(oldId)
        val oldAsset = db.imports().asset(oldActivity.assetId)
        val oldSummary = db.imports().summary(oldActivity.summaryId)
        val oldFile = checkNotNull(trackFiles.storedFile(oldAsset))
        val oldBytes = oldFile.readBytes()
        val unrelated = File(cache, "other-cache.bin").apply { writeText("keep other cache") }
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = true).inputStream() }
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val unknown = File(staging, "unknown.bin").apply { writeText("keep unknown file") }
        assertFalse(repository.cancelRestore(preview))
        assertEquals("keep unknown file", unknown.readText())
        assertEquals("keep other cache", unrelated.readText())
        assertEquals(listOf(oldActivity), db.imports().activities())
        assertEquals(oldAsset, db.imports().asset(oldAsset.id))
        assertEquals(oldSummary, db.imports().summary(oldSummary.id))
        assertArrayEquals(oldBytes, oldFile.readBytes())
        assertNull(db.imports().activityOrNull(activityId))
        assertNull(db.imports().activityPhoto(photoId))
        assertFalse(File(root, "activity-photos/$photoId.jpg").exists())
        val failed = restoreCancellationState(ImportScreenState(loading = false, busy = true,
            archiveRestorePreview = preview), false)
        assertTrue(failed.archiveRestoreCleanupPending)
        assertFalse(canConfirmPersonalArchiveRestore(failed, preview))
        // Remove only this test's sentinel; the app must not remove an unowned file.
        assertTrue(unknown.delete())
        assertTrue(repository.cancelRestore(preview))
        assertFalse(staging.exists())
        assertFalse(repository.cancelRestore(preview))
        assertFalse(restoreCancellationState(failed, true).archiveRestoreCleanupPending)
        db.close()
        db = reopen()
        assertEquals(listOf(oldActivity), db.imports().activities())
        assertEquals(oldAsset, db.imports().asset(oldAsset.id))
        assertEquals(oldSummary, db.imports().summary(oldSummary.id))
        assertArrayEquals(oldBytes, oldFile.readBytes())
        assertEquals("keep other cache", unrelated.readText())
    }

    @Test fun skipsUnsafeExistingAssetContentWithoutChangingIt() {
        val imported = com.example.shanji.dev.data.GpxRepository(db, trackFiles, clock, ZoneOffset.UTC)
            .importGpx(UUID.randomUUID().toString(), { trackBytes.inputStream() }, "same.gpx", CoordinateSystem.WGS84)
        val existingActivity = db.imports().activity(imported.activityId)
        val existingAsset = db.imports().asset(existingActivity.assetId)
        db.imports().markAsset(existingAsset.id, "corrupt", clock.millis())

        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = false).inputStream() }
        assertEquals(0, preview.activitiesToAdd)
        assertEquals(1, preview.conflictingActivities)
        val report = repository.commitRestore(preview)

        assertEquals(0, report.activitiesAdded)
        assertEquals(1, report.conflictingActivitiesSkipped)
        assertNull(db.imports().activityOrNull(activityId))
        assertEquals("corrupt", db.imports().asset(existingAsset.id).state)
    }

    @Test fun readerIoFailureLeavesNoIndexedOrFinalData() {
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) {
            repository().prepareRestore { throw IOException("test input failure") }
        }

        assertEquals("ARCHIVE_READ_FAILED", failure.reasonCode)
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertFalse(File(root, "tracks/imported").exists())
        assertTrue(File(cache, "personal-archive-restore").listFiles().orEmpty().isEmpty())
    }

    @Test fun tamperedValidatedStagingIsRejectedBeforeRowsBecomeVisible() {
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = false).inputStream() }
        val stagedTrack = File(cache, "personal-archive-restore")
            .listFiles()!!.single().resolve("activities/$activityId/track.gpx")
        stagedTrack.writeBytes("tampered staged payload".toByteArray())

        val failure = assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.commitRestore(preview)
        }

        assertEquals("RESTORE_COMMIT_FAILED", failure.reasonCode)
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertFalse(File(root, "tracks/imported/$assetId.gpx").exists())
        repository.cancelRestore(preview)
    }

    @Test fun photoIntegrityFailureAfterTrackPublishRemovesThisRestoreTrack() {
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = true).inputStream() }
        val stageDirectory = File(cache, "personal-archive-restore").listFiles()!!.single()
        stageDirectory.resolve("activities/$activityId/photos/$photoId.jpg").writeBytes("tampered".toByteArray())

        val failure = assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.commitRestore(preview)
        }

        assertEquals("RESTORE_COMMIT_FAILED", failure.reasonCode)
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertFalse(File(root, "tracks/imported/$assetId.gpx").exists())
        assertFalse(File(root, "activity-photos/$photoId.jpg").exists())
        repository.cancelRestore(preview)
    }

    @Test fun databaseFailureRollsBackRowsAndRemovesOnlyThisRestoreFiles() {
        val repository = repository()
        val preview = repository.prepareRestore { archive(withPhoto = true).inputStream() }
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_restore_activity BEFORE INSERT ON activities
            WHEN NEW.id = '$activityId'
            BEGIN SELECT RAISE(ABORT, 'injected restore transaction failure'); END
        """.trimIndent())

        val failure = assertThrows(PersonalArchiveRestoreException::class.java) {
            repository.commitRestore(preview)
        }

        assertEquals("RESTORE_COMMIT_FAILED", failure.reasonCode)
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertTrue(db.imports().activityPhotos(activityId).isEmpty())
        assertFalse(File(root, "tracks/imported/$assetId.gpx").exists())
        assertFalse(File(root, "activity-photos/$photoId.jpg").exists())
        repository.cancelRestore(preview)
    }

    private fun repository() = PersonalArchiveRestoreRepository(db, trackFiles, photoFiles, cache, clock)

    private val activityId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    private val secondActivityId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
    private val assetId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb").toString()
    private val summaryId = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc").toString()
    private val photoId = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd").toString()
    private val trackBytes: ByteArray by lazy {
        checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx"))
            .use { it.readBytes() }
    }
    private val photoBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
    private val trackHash by lazy { sha256(trackBytes) }
    private val photoHash by lazy { sha256(photoBytes) }
    private val summaryJson by lazy {
        val track = GpxImporter().parse(trackBytes.inputStream(), CoordinateSystem.WGS84).track
        SummaryCodec.encode(TrackAnalyzer().analyze(track))
    }

    private fun archive(withPhoto: Boolean, caption: String? = null, sortOrder: Long = 0,
        extraPhoto: ArchiveFileSnapshot? = null): ByteArray {
        val manifest = PersonalArchiveManifest(1_790_000_000_000, listOf(ArchiveActivitySnapshot(
            activityId, 3, "徒步归档", "归档备注", "2026-09-25", "source_time", "exact", "Asia/Shanghai",
            1_790_000_000_000, 1_790_000_003_000, 1_790_000_000_000, 1_790_000_004_000, null,
            "gpx_import", assetId, "imported_original_gpx", "user_import", "WGS84", "application/gpx+xml",
            "walk.gpx", trackBytes.size.toLong(), trackHash, summaryId, 1_790_000_004_000, summaryJson,
        )))
        val files = buildList {
            add(ArchiveFileSnapshot("activities/$activityId/track.gpx", "application/gpx+xml",
                trackBytes.size.toLong(), trackHash, { trackBytes.inputStream() }))
            if (withPhoto) add(ArchiveFileSnapshot("activities/$activityId/photos/$photoId.jpg", "image/jpeg",
                photoBytes.size.toLong(), photoHash, { photoBytes.inputStream() }, 1_790_000_002_000, caption, sortOrder))
            if (extraPhoto != null) add(extraPhoto)
        }
        return ByteArrayOutputStream().also { PersonalArchiveWriter.write(it, manifest, files) }.toByteArray()
    }

    private fun pairedArchive(secondComputedAt: Long = 1_790_000_004_000, withPhotos: Boolean = false,
        secondTrack: ByteArray = trackBytes): ByteArray {
        val first = ArchiveActivitySnapshot(
            activityId, 3, "第一活动", "第一备注", "2026-09-25", "source_time", "exact", "Asia/Shanghai",
            1_790_000_000_000, 1_790_000_003_000, 1_790_000_000_000, 1_790_000_004_000, null,
            "gpx_import", assetId, "imported_original_gpx", "user_import", "WGS84", "application/gpx+xml",
            "walk.gpx", trackBytes.size.toLong(), trackHash, summaryId, 1_790_000_004_000, summaryJson,
        )
        val second = first.copy(activityId = secondActivityId, title = "第二活动", notes = "第二备注",
            summaryComputedAtMs = secondComputedAt, assetByteSize = secondTrack.size.toLong(),
            assetSha256 = sha256(secondTrack), summaryPayloadJson = SummaryCodec.encode(TrackAnalyzer().analyze(
                GpxImporter().parse(secondTrack.inputStream(), CoordinateSystem.WGS84).track)))
        val files = listOf(first, second).flatMapIndexed { index, activity ->
            val source = if (index == 0) trackBytes else secondTrack
            buildList {
                add(ArchiveFileSnapshot("activities/${activity.activityId}/track.gpx", "application/gpx+xml",
                    source.size.toLong(), sha256(source), { source.inputStream() }))
                if (withPhotos) add(ArchiveFileSnapshot("activities/${activity.activityId}/photos/$photoId.jpg",
                    "image/jpeg", photoBytes.size.toLong(), photoHash, { photoBytes.inputStream() },
                    1_790_000_002_000, if (index == 0) "第一活动照片" else "第二活动照片", index + 1L))
            }
        }
        val manifest = PersonalArchiveManifest(1_790_000_000_000, listOf(first, second))
        return ByteArrayOutputStream().also { PersonalArchiveWriter.write(it, manifest, files) }.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
