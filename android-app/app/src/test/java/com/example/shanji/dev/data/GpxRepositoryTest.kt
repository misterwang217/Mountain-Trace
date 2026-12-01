package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.ui.saveVerifiedOriginalGpx
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GpxRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var files: PrivateTrackFiles
    private lateinit var photoFiles: ActivityPhotoFiles
    private lateinit var root: File
    private val databaseName = "import-test-${UUID.randomUUID()}.db"
    private val clock = Clock.fixed(Instant.parse("2026-09-23T04:00:00Z"), ZoneOffset.UTC)
    private fun openDb() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java, databaseName)
        .allowMainThreadQueries().build()
    private fun repo(boundary: (CommitBoundary) -> Unit = {}) = GpxRepository(db, files, clock, ZoneId.of("Asia/Shanghai"), boundary)
    private fun photos() = ActivityPhotoRepository(db, photoFiles, clock)
    private fun bytes(name: String = "normal_multitrack_multisegment.gpx") =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
    private fun import(repository: GpxRepository = repo(), operation: String = UUID.randomUUID().toString(),
        source: ByteArray = bytes(), name: String = "walk.gpx", control: WorkControl = WorkControl()) =
        repository.importGpx(operation, { source.inputStream() }, name, CoordinateSystem.WGS84, control)

    @Before fun setup() {
        root = temp.newFolder("private")
        // Desktop does not provide Android directory fsync; production uses Os.fsync.
        files = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        db = openDb()
    }
    @After fun teardown() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(databaseName)
    }

    @Test fun successfulImportKeepsOriginalAndAllSummaryFieldsAcrossReopen() {
        val outcome = import(name = "C:\\private\\walk.gpx")
        assertFalse(outcome.duplicate)
        val first = repo().history().single()
        assertEquals("walk.gpx", first.asset.originalName)
        assertArrayEquals(bytes(), files.finalFile(first.asset.id).readBytes())
        assertEquals("ready", first.asset.state)
        val expected = TrackAnalyzer().analyze(GpxImporter().parse(bytes().inputStream(), CoordinateSystem.WGS84).track)
        assertEquals(expected, first.summary)
        db.close()
        db = openDb()
        assertEquals(first, repo().history().single())
        assertEquals(0, repo().recover().pending)
    }

    @Test fun repeatedOperationAndNewDuplicateNeverCreateSecondActivity() {
        val operation = UUID.randomUUID().toString()
        val first = import(operation = operation)
        assertEquals(first.activityId, import(operation = operation).activityId)
        val duplicate = import(name = "renamed.gpx")
        assertTrue(duplicate.duplicate)
        assertEquals(first.activityId, duplicate.activityId)
        assertEquals(1, repo().history().size)
        assertEquals(1, db.imports().assets().size)
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun midnightGpxRoundTripKeepsMetrics() {
        // Equatorial 0.001-degree legs each measure 111.195080 m at the contract radius.
        // The 10-degree gap separates tracks and must not contribute distance or climbing.
        val xml = """
            <gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1">
              <trk><trkseg>
                <trkpt lat="0" lon="0"><ele>100</ele><time>2026-10-01T23:59:00+08:00</time></trkpt>
                <trkpt lat="0" lon="0.001"><ele>103</ele><time>2026-10-02T00:00:00+08:00</time></trkpt>
              </trkseg></trk>
              <trk><trkseg>
                <trkpt lat="0" lon="10"><ele>200</ele><time>2026-10-01T16:01:00Z</time></trkpt>
                <trkpt lat="0" lon="10.001"><ele>204</ele><time>2026-10-01T16:02:00Z</time></trkpt>
              </trkseg></trk>
            </gpx>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val source = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + xml
        val outcome = import(source = source, name = "跨午夜徒步.gpx")
        val saved = repo().history().single()
        assertEquals("2026-10-01", saved.activity.dateLocal)
        assertEquals("source_time", saved.activity.dateSource)
        assertEquals("Asia/Shanghai", saved.activity.timezoneId)
        assertEquals("跨午夜徒步.gpx", saved.asset.originalName)
        assertEquals(222.390160, saved.summary.metrics.getValue("distance").value!!, 0.001)
        assertEquals(180.0, saved.summary.metrics.getValue("total_time").value!!, 0.001)
        assertEquals(120.0, saved.summary.metrics.getValue("moving_time").value!!, 0.001)
        assertEquals(7.0, saved.summary.metrics.getValue("elevation_gain").value!!, 0.001)

        val exported = ByteArrayOutputStream()
        assertEquals(source.size.toLong(), saveVerifiedOriginalGpx(
            { files.finalFile(saved.asset.id).inputStream() }, { exported },
            saved.asset.byteSize, saved.asset.sha256,
        ))
        assertArrayEquals(source, exported.toByteArray())
        db.close()
        db = openDb()
        assertEquals(0, repo().recover().pending)
        val reopened = repo().history().single()
        assertEquals(saved.activity, reopened.activity)
        assertEquals(saved.summary, reopened.summary)
        val loaded = repo().loadTrack(reopened) as SavedTrackLoadResult.Loaded
        assertEquals(2, loaded.track.sourceTrackCount)
        assertEquals(listOf(2, 2), loaded.track.segments.map { it.points.size })
        assertEquals(listOf(0.0, 0.001, 10.0, 10.001),
            loaded.track.segments.flatMap { it.points }.map { it.coordinate.longitudeDeg })
        val duplicate = import(source = exported.toByteArray(), name = "副本.gpx")
        assertTrue(duplicate.duplicate)
        assertEquals(outcome.activityId, duplicate.activityId)
        assertEquals(1, repo().history().size)
        assertArrayEquals(source, files.finalFile(saved.asset.id).readBytes())
    }

    @Test fun notesPersistAndRejectStaleRevision() {
        val id = import().activityId
        val before = repo().history().single().activity
        assertTrue(repo().saveNotes(id, before.revision, "山顶风大"))
        val saved = repo().history().single().activity
        assertEquals("山顶风大", saved.notes)
        assertEquals(before.revision + 1, saved.revision)
        assertFalse(repo().saveNotes(id, before.revision, "旧页面覆盖"))
        db.close()
        db = openDb()
        assertEquals("山顶风大", repo().history().single().activity.notes)
        assertTrue(import().duplicate)
        assertEquals("山顶风大", repo().history().single().activity.notes)
    }

    @Test fun savedNoteSearchSurvivesDatabaseReopenAndTracksEditsWithoutChangingAsset() {
        val id = import().activityId
        val before = repo().history().single()
        val original = files.finalFile(before.asset.id).readBytes()
        assertTrue(repo().saveNotes(id, before.activity.revision, "向西内环\n途中补水"))
        db.close(); db = openDb()
        val history = repo().history()
        val matched = com.example.shanji.dev.ui.filterActivities(history, "补水",
            com.example.shanji.dev.ui.ActivitySourceFilter.ALL)
        assertEquals(listOf(id), matched.map { it.activity.id })
        assertTrue(checkNotNull(com.example.shanji.dev.ui.historyNotesExcerpt(matched.single().activity.notes,
            "补水")).contains("补水"))
        assertEquals(before.asset, matched.single().asset)
        assertEquals(before.summary, matched.single().summary)
        assertArrayEquals(original, files.finalFile(before.asset.id).readBytes())
        assertTrue(repo().saveNotes(id, matched.single().activity.revision, "登顶后休息"))
        val updated = repo().history()
        assertTrue(com.example.shanji.dev.ui.filterActivities(updated, "补水",
            com.example.shanji.dev.ui.ActivitySourceFilter.ALL).isEmpty())
        assertEquals(listOf(id), com.example.shanji.dev.ui.filterActivities(updated, "休息",
            com.example.shanji.dev.ui.ActivitySourceFilter.ALL).map { it.activity.id })
        assertArrayEquals(original, files.finalFile(before.asset.id).readBytes())
    }

    @Test fun editReceiptsPersist() {
        import()
        val before = repo().history().single()
        val originalBytes = files.finalFile(before.asset.id).readBytes()
        val editAt = clock.millis() + 60_000
        val editor = GpxRepository(db, files, Clock.fixed(Instant.ofEpochMilli(editAt), ZoneOffset.UTC))
        val titled = checkNotNull(editor.saveTitleWithReceipt(before.activity.id, before.activity.revision, "  云岭复盘  "))
        assertEquals(before.activity.copy(title = "云岭复盘", revision = before.activity.revision + 1,
            updatedAtMs = editAt), titled)
        assertEquals(titled, db.imports().activity(before.activity.id))
        val noted = checkNotNull(editor.saveNotesWithReceipt(titled.id, titled.revision, "  山顶风大\n补水  "))
        assertEquals(titled.copy(notes = "  山顶风大\n补水  ", revision = titled.revision + 1), noted)
        assertEquals(noted, db.imports().activity(noted.id))
        db.close()
        db = openDb()
        assertEquals(noted, repo().history().single().activity)
        val clearedTitle = checkNotNull(repo().saveTitleWithReceipt(noted.id, noted.revision, " \t\n "))
        assertNull(clearedTitle.title)
        val cleared = checkNotNull(repo().saveNotesWithReceipt(noted.id, clearedTitle.revision, " \t\n "))
        assertNull(cleared.notes)
        assertEquals(clearedTitle.revision + 1, cleared.revision)
        assertEquals(clock.millis(), cleared.updatedAtMs)
        db.close()
        db = openDb()
        val reopened = repo().history().single()
        assertEquals(cleared, reopened.activity)
        assertEquals(before.asset, reopened.asset)
        assertEquals(before.summary, reopened.summary)
        assertArrayEquals(originalBytes, files.finalFile(before.asset.id).readBytes())
    }

    @Test fun staleEditReceipts() {
        val id = import().activityId
        val before = db.imports().activity(id)
        val titled = checkNotNull(repo().saveTitleWithReceipt(id, before.revision, "已保存标题"))
        assertNull(repo().saveTitleWithReceipt(id, before.revision, "过期标题"))
        assertNull(repo().saveNotesWithReceipt(id, before.revision, "过期备注"))
        assertNull(repo().saveTitleWithReceipt(UUID.randomUUID().toString(), 1, "不存在"))
        assertNull(repo().saveNotesWithReceipt(UUID.randomUUID().toString(), 1, "不存在"))
        db.close()
        db = openDb()
        assertEquals(titled, db.imports().activity(id))
        assertEquals(1, repo().history().size)
    }

    @Test fun titleUpdateFailure() = editFailureRollsBack(title = true, readFailure = false)
    @Test fun notesUpdateFailure() = editFailureRollsBack(title = false, readFailure = false)
    @Test fun titleReadFailure() = editFailureRollsBack(title = true, readFailure = true)
    @Test fun notesReadFailure() = editFailureRollsBack(title = false, readFailure = true)

    private fun editFailureRollsBack(title: Boolean, readFailure: Boolean) {
        val id = import().activityId
        val before = repo().history().single()
        val originalBytes = files.finalFile(before.asset.id).readBytes()
        val importReceipt = checkNotNull(db.imports().receipt(id))
        val field = if (title) "title" else "notes"
        // A deleted read-back row forces the edit's post-write check to fail inside the same transaction.
        val timing = if (readFailure) "AFTER" else "BEFORE"
        val body = if (readFailure) """
            DELETE FROM import_receipts WHERE activityId=NEW.id;
            DELETE FROM activities WHERE id=NEW.id;
        """ else "SELECT RAISE(ABORT, 'EDIT_WRITE_FAILED');"
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER edit_failure $timing UPDATE OF $field ON activities
            BEGIN $body END
        """)
        try {
            if (title) repo().saveTitleWithReceipt(id, before.activity.revision, "不能提交")
            else repo().saveNotesWithReceipt(id, before.activity.revision, "不能提交")
            fail("Edit failure must not return a receipt")
        } catch (expected: Exception) {
            if (readFailure) assertTrue(expected is IllegalStateException)
            else assertTrue(expected.message.orEmpty().contains("EDIT_WRITE_FAILED"))
        }
        assertEquals(before, repo().history().single())
        assertEquals(importReceipt, db.imports().receipt(id))
        assertArrayEquals(originalBytes, files.finalFile(before.asset.id).readBytes())
        db.close()
        db = openDb()
        assertEquals(before, repo().history().single())
        assertEquals(importReceipt, db.imports().receipt(id))
        assertArrayEquals(originalBytes, files.finalFile(before.asset.id).readBytes())
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER edit_failure")
        val receipt = checkNotNull(if (title) repo().saveTitleWithReceipt(id, before.activity.revision, "重试成功")
            else repo().saveNotesWithReceipt(id, before.activity.revision, "重试成功"))
        assertEquals(before.activity.revision + 1, receipt.revision)
        assertEquals(receipt, db.imports().activity(id))
    }

    @Test fun titlePersistsAndRejectsStaleRevisionWithoutChangingTrackOrSummary() {
        val id = import().activityId
        val before = repo().history().single()
        val originalTrack = files.finalFile(before.asset.id).readBytes()
        assertTrue(repo().saveTitle(id, before.activity.revision, "云岭徒步"))
        val saved = repo().history().single()
        assertEquals("云岭徒步", saved.activity.title)
        assertEquals(before.activity.revision + 1, saved.activity.revision)
        assertEquals(before.summary, saved.summary)
        assertArrayEquals(originalTrack, files.finalFile(before.asset.id).readBytes())
        assertFalse(repo().saveTitle(id, before.activity.revision, "旧页面覆盖"))
        assertEquals("云岭徒步", repo().history().single().activity.title)
        db.close()
        db = openDb()
        val reopened = repo().history().single()
        assertEquals("云岭徒步", reopened.activity.title)
        assertEquals(before.summary, reopened.summary)
        assertArrayEquals(originalTrack, files.finalFile(reopened.asset.id).readBytes())
    }

    @Test fun photosAssociateWithActivityAndRemainVerifiedAfterDatabaseReopen() {
        val activityId = import().activityId
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0x01, 0x02)
        val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() + byteArrayOf(1, 2, 3)
        val first = photos().attachPhoto(activityId, "image/jpeg") { jpeg.inputStream() }
        val second = photos().attachPhoto(activityId, "image/webp") { webp.inputStream() }
        assertEquals(setOf(first.id, second.id), photos().photosForActivity(activityId).map { it.id }.toSet())
        assertArrayEquals(jpeg, checkNotNull(photos().verifiedPhotoFile(first.id)).readBytes())
        assertArrayEquals(webp, checkNotNull(photos().verifiedPhotoFile(second.id)).readBytes())
        assertTrue(checkNotNull(photos().verifiedPhotoFile(first.id)).canonicalPath.startsWith(root.canonicalPath))

        db.close()
        db = openDb()
        val reopenedPhotos = photos().photosForActivity(activityId)
        assertEquals(setOf(first.id, second.id), reopenedPhotos.map { it.id }.toSet())
        assertArrayEquals(jpeg, checkNotNull(photos().verifiedPhotoFile(first.id)).readBytes())
        assertArrayEquals(webp, checkNotNull(photos().verifiedPhotoFile(second.id)).readBytes())
    }

    @Test fun personalArchiveRoundTripPreservesEdits() {
        val id = import().activityId
        val original = repo().history().single()
        val trackBytes = files.finalFile(original.asset.id).readBytes()
        val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1)
        val first = photos().attachPhoto(id, "image/png") { png.inputStream() }
        val second = photos().attachPhoto(id, "image/png") { (png + byteArrayOf(2)).inputStream() }
        assertTrue(repo().saveTitle(id, original.activity.revision, "  云岭复盘  "))
        val titled = repo().history().single().activity
        assertFalse(repo().saveNotes(id, original.activity.revision, "过期备注"))
        assertTrue(repo().saveNotes(id, titled.revision, "登顶后风大\n暂停处补水"))
        val edited = repo().history().single()
        assertTrue(photos().savePhotoCaption(id, first.id, null, "登顶留影"))
        assertTrue(photos().savePhotoCaption(id, second.id, null, "下山休息"))
        assertTrue(photos().reorderPhotos(id, listOf(first.id, second.id), listOf(second.id, first.id)))
        assertFalse(photos().savePhotoCaption(id, first.id, null, "过期说明"))
        val expectedPhotos = photos().photosForActivity(id)
        assertEquals(edited.activity, repo().history().single().activity)
        db.close()
        db = openDb()
        val reopened = repo().history().single()
        assertEquals("云岭复盘", reopened.activity.title)
        assertEquals("登顶后风大\n暂停处补水", reopened.activity.notes)
        assertEquals(edited.activity, reopened.activity)
        assertEquals(original.summary, reopened.summary)
        assertEquals(expectedPhotos, photos().photosForActivity(id))
        assertEquals(listOf(second.id, first.id), expectedPhotos.map { it.id })
        assertArrayEquals(png, checkNotNull(photos().verifiedPhotoFile(first.id)).readBytes())
        assertArrayEquals(png + byteArrayOf(2), checkNotNull(photos().verifiedPhotoFile(second.id)).readBytes())
        assertArrayEquals(trackBytes, files.finalFile(reopened.asset.id).readBytes())
        assertTrue(repo().loadTrack(reopened) is SavedTrackLoadResult.Loaded)
        assertTrue(import().duplicate)
        assertEquals(reopened, repo().history().single())
        assertEquals(expectedPhotos, photos().photosForActivity(id))

        val archiveRepo = PersonalArchiveRepository(db, files, photoFiles, temp.newFolder("source-cache"), clock)
        val artifact = archiveRepo.createPersonalArchive()
        val targetName = "$databaseName-restored"
        fun openTarget() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java, targetName)
            .allowMainThreadQueries().build()
        var targetDb = openTarget()
        val targetRoot = temp.newFolder("restore-private")
        val targetTracks = PrivateTrackFiles(targetRoot, syncDirectory = {})
        val targetPhotos = ActivityPhotoFiles(targetRoot, syncDirectory = {})
        val targetCache = temp.newFolder("restore-cache")
        fun targetGpx() = GpxRepository(targetDb, targetTracks, clock, ZoneId.of("Asia/Shanghai"))
        try {
            targetGpx().importGpx(UUID.randomUUID().toString(), { bytes("single_point.gpx").inputStream() },
                "已有活动.gpx", CoordinateSystem.WGS84)
            val existing = targetGpx().history().single()
            val existingBytes = targetTracks.finalFile(existing.asset.id).readBytes()
            val restore = PersonalArchiveRestoreRepository(targetDb, targetTracks, targetPhotos, targetCache, clock)
            val preview = restore.prepareRestore { artifact.file.inputStream() }
            assertEquals(1, preview.activitiesToAdd)
            assertEquals(2, preview.photosToAdd)
            val result = restore.commitRestore(preview)
            assertEquals(1, result.activitiesAdded)
            assertEquals(2, result.photosAdded)
            targetDb.close()
            targetDb = openTarget()
            val restored = targetGpx().history().single { it.activity.id == id }
            assertEquals(reopened.activity, restored.activity)
            assertEquals(original.summary, restored.summary)
            val restoredPhotos = ActivityPhotoRepository(targetDb, targetPhotos, clock)
            assertEquals(expectedPhotos, restoredPhotos.photosForActivity(id))
            assertArrayEquals(png, checkNotNull(restoredPhotos.verifiedPhotoFile(first.id)).readBytes())
            assertArrayEquals(png + byteArrayOf(2), checkNotNull(restoredPhotos.verifiedPhotoFile(second.id)).readBytes())
            assertArrayEquals(trackBytes, checkNotNull(targetTracks.storedFile(restored.asset)).readBytes())
            assertTrue(targetGpx().loadTrack(restored) is SavedTrackLoadResult.Loaded)
            assertEquals(existing, targetGpx().history().single { it.activity.id == existing.activity.id })
            assertArrayEquals(existingBytes, targetTracks.finalFile(existing.asset.id).readBytes())
            val repeat = PersonalArchiveRestoreRepository(targetDb, targetTracks, targetPhotos, targetCache, clock)
            val repeated = repeat.commitRestore(repeat.prepareRestore { artifact.file.inputStream() })
            assertEquals(0, repeated.activitiesAdded)
            assertEquals(0, repeated.photosAdded)
            assertEquals(1, repeated.existingActivitiesSkipped)
            assertEquals(2, targetGpx().history().size)
            assertEquals(expectedPhotos, restoredPhotos.photosForActivity(id))
            assertEquals(reopened, repo().history().single())
            assertArrayEquals(trackBytes, files.finalFile(reopened.asset.id).readBytes())
        } finally {
            targetDb.close()
            RuntimeEnvironment.getApplication().deleteDatabase(targetName)
            assertTrue(archiveRepo.deleteTemporaryArchive(artifact))
        }
    }

    @Test fun failedPhotoCopyCreatesNoIndexAndKeepsPreviouslyAttachedPhoto() {
        val activityId = import().activityId
        val existingBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0x01)
        val existing = photos().attachPhoto(activityId, "image/jpeg") { existingBytes.inputStream() }
        assertThrows(PhotoAttachmentException::class.java) {
            photos().attachPhoto(activityId, "image/jpeg") { byteArrayOf(1, 2, 3).inputStream() }
        }
        val beforeOversize = photos().photosForActivity(activityId)
        val oversize = object : InputStream() {
            private var remaining = ActivityPhotoFiles.MAX_FILE_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(length, remaining)
                buffer.fill(0, offset, offset + count)
                remaining -= count
                return count
            }
        }
        assertThrows(PhotoAttachmentException::class.java) {
            photos().attachPhoto(activityId, "image/jpeg") { oversize }
        }
        assertEquals(beforeOversize, photos().photosForActivity(activityId))
        assertEquals(existing, photos().photosForActivity(activityId).single())
        assertArrayEquals(existingBytes, checkNotNull(photos().verifiedPhotoFile(existing.id)).readBytes())
        assertEquals(1, File(root, "activity-photos").listFiles()?.count { it.isFile && !it.name.endsWith(".part") } ?: -1)
        assertEquals(0, File(root, "activity-photos").listFiles()?.count { it.name.endsWith(".part") } ?: -1)
    }

    @Test fun operationIdWithDifferentBytesIsAConflict() {
        val operation = UUID.randomUUID().toString()
        import(operation = operation)
        assertThrows(OperationConflictException::class.java) { import(operation = operation, source = bytes("single_point.gpx")) }
        assertEquals(1, repo().history().size)
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun invalidInputLeavesNoActivityOrPendingIntent() {
        assertThrows(GpxException::class.java) { import(source = bytes("invalid_coordinate.gpx")) }
        assertTrue(repo().history().isEmpty())
        assertTrue(db.imports().pendingImports().isEmpty())
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun missingTimeUsesExplicitImportedOnDateAndPreservesNullMetrics() {
        import(source = bytes("missing_time.gpx"))
        val saved = repo().history().single()
        assertEquals("2026-09-23", saved.activity.dateLocal)
        assertEquals("imported_on", saved.activity.dateSource)
        assertEquals("unknown", saved.activity.timePrecision)
        assertNull(saved.activity.startedAtMs)
        assertNull(saved.activity.endedAtMs)
        assertNull(saved.activity.timezoneId)
        assertNull(saved.summary.metrics.getValue("total_time").value)
        assertEquals(MetricStatus.MISSING, saved.summary.metrics.getValue("total_time").status)
    }

    @Test fun everyCommitInterruptionRollsBackRowsAndRecoversSameIdentity() {
        for (point in CommitBoundary.entries) {
            val operation = UUID.randomUUID().toString()
            // Distinct raw bytes, still valid XML, avoid duplicate shortcut between iterations.
            val raw = bytes() + "\n<!--$operation-->".toByteArray()
            val before = repo().history().size
            assertThrows(IllegalStateException::class.java) {
                import(repo { if (it == point) error("INJECTED_INTERRUPTION") }, operation, raw)
            }
            assertEquals(before, repo().history().size)
            assertNotNull(db.imports().pending(operation))
            db.close()
            db = openDb()
            assertEquals(1, repo().recover().recovered)
            assertEquals(before + 1, repo().history().size)
            assertEquals(operation, checkNotNull(db.imports().receipt(operation)).activityId)
            assertEquals(0, repo().recover().recovered)
        }
    }

    @Test fun pendingRetryWithSameBytesCompletesButDifferentBytesConflicts() {
        val operation = UUID.randomUUID().toString()
        assertThrows(IllegalStateException::class.java) { import(repo { error("STOP") }, operation) }
        assertThrows(OperationConflictException::class.java) { import(operation = operation, source = bytes("single_point.gpx")) }
        val result = import(operation = operation)
        assertEquals(operation, result.activityId)
        assertEquals(1, repo().history().size)
        assertTrue(db.imports().pendingImports().isEmpty())
    }

    @Test fun cancellationBeforeIntentDoesNotSaveAndClosesProviderInput() {
        var closed = false
        val stream = object : ByteArrayInputStream(bytes()) { override fun close() { closed = true; super.close() } }
        assertThrows(CancellationException::class.java) {
            repo().importGpx(UUID.randomUUID().toString(), { stream }, "walk.gpx", CoordinateSystem.WGS84,
                WorkControl(checkCancelled = { throw CancellationException() }))
        }
        assertTrue(closed)
        assertTrue(repo().history().isEmpty())
        assertTrue(db.imports().pendingImports().isEmpty())
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun missingAndCorruptAssetsKeepActivityAndHistoricalSummary() {
        import()
        val first = repo().history().single()
        assertTrue(files.finalFile(first.asset.id).delete())
        repo().recover()
        assertEquals("missing", repo().history().single().asset.state)
        assertEquals(first.summary, repo().history().single().summary)
        files.finalFile(first.asset.id).writeText("corrupt synthetic test data")
        repo().recover()
        assertEquals("corrupt", repo().history().single().asset.state)
        assertTrue(import().duplicate)
        assertEquals("corrupt synthetic test data", files.finalFile(first.asset.id).readText())
    }

    @Test fun loadTrackReturnsParsedTrackOnlyFromVerifiedSavedGpx() {
        import()
        val saved = repo().history().single()
        val originalBytes = files.finalFile(saved.asset.id).readBytes()
        val result = repo().loadTrack(saved)

        assertTrue(result is SavedTrackLoadResult.Loaded)
        val loaded = (result as SavedTrackLoadResult.Loaded).track
        val expected = GpxImporter().parse(originalBytes.inputStream(), CoordinateSystem.WGS84, saved.asset.originalName).track
        assertEquals(expected, loaded)
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertEquals(saved.asset, db.imports().asset(saved.asset.id))
        assertArrayEquals(originalBytes, files.finalFile(saved.asset.id).readBytes())
    }

    @Test fun loadTrackDistinguishesMissingAndTamperedFilesWithoutChangingHistory() {
        import()
        val saved = repo().history().single()
        val originalTrackFile = files.finalFile(saved.asset.id)
        assertTrue(originalTrackFile.delete())

        assertSame(SavedTrackLoadResult.TrackFileMissing, repo().loadTrack(saved))
        assertEquals(saved, repo().history().single())
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertEquals(saved.asset, db.imports().asset(saved.asset.id))

        val tampered = "tampered local fixture".toByteArray()
        originalTrackFile.writeBytes(tampered)
        assertSame(SavedTrackLoadResult.TrackFileCorrupt, repo().loadTrack(saved))
        assertEquals(saved, repo().history().single())
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertEquals(saved.asset, db.imports().asset(saved.asset.id))
        assertArrayEquals(tampered, originalTrackFile.readBytes())
    }

    @Test fun loadTrackDistinguishesNotReadyAndStaleActivitySnapshot() {
        import()
        val saved = repo().history().single()
        db.imports().markAsset(saved.asset.id, "verifying", clock.millis())
        assertSame(SavedTrackLoadResult.AssetNotReady, repo().loadTrack(saved))
        assertEquals("verifying", db.imports().asset(saved.asset.id).state)

        db.imports().markAsset(saved.asset.id, "ready", clock.millis())
        assertTrue(repo().saveTitle(saved.activity.id, saved.activity.revision, "标题已更新"))
        assertSame(SavedTrackLoadResult.ActivityChanged, repo().loadTrack(saved))
    }

    @Test fun brokenPendingOriginalIsRetainedAndNotCommitted() {
        assertThrows(IllegalStateException::class.java) { import(repo { error("STOP") }) }
        val pending = db.imports().pendingImports().single()
        files.partFile(pending.assetId).writeText("corrupt synthetic test data")
        val report = repo().recover()
        assertEquals(1, report.pending)
        assertEquals(0, report.recovered)
        assertTrue(repo().history().isEmpty())
        assertTrue(files.partFile(pending.assetId).exists())
    }

    @Test fun unknownOrphanIsReportedAndNeverDeleted() {
        import()
        val orphan = files.partFile(UUID.randomUUID().toString())
        orphan.writeText("synthetic orphan")
        assertEquals(1, repo().recover().unindexedFiles)
        assertTrue(orphan.exists())
    }

    @Test fun databaseEnforcesAssetAndMatchingSummaryForeignKeys() {
        import()
        import(source = bytes("single_point.gpx"))
        val rows = repo().history()
        val bad = rows[0].activity.copy(id = UUID.randomUUID().toString(), summaryId = rows[1].activity.summaryId)
        assertThrows(Exception::class.java) { db.imports().insertActivity(bad) }
        assertEquals(2, repo().history().size)
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
    }

    @Test fun fileStoreRejectsPathTraversalAndBoundedCopyCleansScratch() {
        assertThrows(IllegalArgumentException::class.java) { files.finalFile("../escape") }
        val id = UUID.randomUUID().toString()
        assertThrows(GpxException::class.java) { files.copy(id, bytes().inputStream(), WorkControl(), maxBytes = 2) }
        assertFalse(files.partFile(id).exists())
    }

    @Test fun coordinateConfirmationIsRequiredBeforeReading() {
        var opened = false
        assertThrows(GpxException::class.java) {
            repo().importGpx(UUID.randomUUID().toString(), { opened = true; bytes().inputStream() }, "walk.gpx", CoordinateSystem.UNKNOWN)
        }
        assertFalse(opened)
    }

    @Test fun concurrentDuplicateRequestsAreSerializedWithoutDuplicatingAssets() {
        val repository = repo()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val requests = (1..2).map { pool.submit<ImportOutcome> { import(repository) } }
            val results = requests.map { it.get(15, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, results.map { it.activityId }.distinct().size)
            assertEquals(1, results.count { !it.duplicate })
            assertEquals(1, repo().history().size)
        } finally { pool.shutdownNow() }
    }

    @Test fun mismatchedPendingSummaryHashCannotBecomeReady() {
        assertThrows(IllegalStateException::class.java) { import(repo { error("STOP") }) }
        val pending = db.imports().pendingImports().single()
        val altered = pending.copy(summaryJson = pending.summaryJson.replace(pending.sha256, "0".repeat(64)))
        db.runInTransaction { db.imports().removePending(pending.operationId); db.imports().insertPending(altered) }
        assertEquals(1, repo().recover().pending)
        assertTrue(repo().history().isEmpty())
    }

    @Test fun mismatchedParameterSnapshotCannotBecomeReady() {
        assertThrows(IllegalStateException::class.java) { import(repo { error("STOP") }) }
        val pending = db.imports().pendingImports().single()
        val hash = SummaryCodec.decode(pending.summaryJson).parametersHash
        val altered = pending.copy(summaryJson = pending.summaryJson.replace(hash, "0".repeat(64)))
        db.runInTransaction { db.imports().removePending(pending.operationId); db.imports().insertPending(altered) }
        assertEquals(1, repo().recover().pending)
        assertTrue(repo().history().isEmpty())
    }
}
