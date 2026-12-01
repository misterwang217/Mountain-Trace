package com.example.shanji.dev.ui

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ImportLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var files: PrivateTrackFiles
    private lateinit var cache: File
    private lateinit var photoFiles: ActivityPhotoFiles
    private lateinit var photos: ActivityPhotoRepository
    private lateinit var databaseFile: File
    private lateinit var model: ImportViewModel
    private lateinit var executor: ExecutorService
    private lateinit var original: SavedActivity
    private lateinit var baseline: List<SavedActivity>
    private lateinit var originalBytes: Map<String, ByteArray>
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-02T00:00:00Z"), ZoneOffset.UTC)
    private var importBoundary: (CommitBoundary) -> Unit = {}

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        databaseFile = File(temp.root, "life.db")
        db = openDb()
        val root = temp.newFolder("private")
        cache = temp.newFolder("cache")
        files = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        photos = ActivityPhotoRepository(db, photoFiles, clock)
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC, boundary = { importBoundary(it) })
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx"))
            .use { it.readBytes() }
        repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, "original.gpx", CoordinateSystem.WGS84)
        original = repository.history().single()
        val oldBytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx"))
            .use { it.readBytes() }
        repository.importGpx(UUID.randomUUID().toString(), { oldBytes.inputStream() }, "older.gpx", CoordinateSystem.WGS84)
        baseline = repository.history()
        originalBytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        val replacements = mapOf(
            "database" to db,
            "repository" to repository,
            "photoRepository" to photos,
            "archiveRepository" to PersonalArchiveRepository(db, files, photoFiles, cache, clock),
            "archiveRestoreRepository" to PersonalArchiveRestoreRepository(db, files, photoFiles, cache, clock),
        )
        synchronized(LocalImports) {
            replacements.forEach { (name, replacement) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                previousLocals[name] = field.get(null)
                field.set(null, replacement)
            }
        }
        model = ImportViewModel(app)
        store.put("import", model)
        executor = ImportViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(model) as ExecutorService
        drain()
        assertFalse(model.state.loading)
    }

    @After fun teardown() {
        try {
            store.clear()
            if (::executor.isInitialized) {
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            synchronized(LocalImports) {
                previousLocals.forEach { (name, previous) ->
                    LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, previous)
                }
            }
            if (::db.isInitialized) db.close()
        }
    }

    private fun drain() {
        executor.submit {}.get(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun photoBytes(): ByteArray = ByteArrayOutputStream().also { output ->
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        try { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)) }
        finally { bitmap.recycle() }
    }.toByteArray()

    private fun selectedPhotos(): List<ActivityPhotoRow> {
        val bytes = photoBytes()
        repeat(2) { photos.attachPhoto(original.activity.id, "image/png") { bytes.inputStream() } }
        model.select(original.activity.id)
        drain()
        assertEquals(2, model.state.photoPreviews.size)
        return photos.photosForActivity(original.activity.id)
    }

    private fun photoUri(bytes: ByteArray): Uri {
        val authority = "photo-lifecycle-test"
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority,
            object : android.content.ContentProvider() {
                override fun onCreate() = true
                override fun getType(uri: Uri) = "image/png"
                override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                    selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor? = null
                override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
                override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?,
                    selectionArgs: Array<out String>?) = 0
            })
        return Uri.parse("content://$authority/${UUID.randomUUID()}").also {
            shadowOf(app.contentResolver).registerInputStreamSupplier(it) { bytes.inputStream() }
        }
    }

    @Test fun elevationDetailKeepsOriginals() {
        model.select(original.activity.id)
        drain()
        assertTrue(model.state.trackPreviewLoaded)
        assertNotNull(model.state.routeElevationAnalysis)
        assertNull(model.state.elevationAnalysisMessage)
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        baseline.forEach { saved ->
            assertArrayEquals(originalBytes.getValue(saved.asset.id), checkNotNull(files.storedFile(saved.asset)).readBytes())
        }
        model.select(null)
        assertNull(model.state.routeElevationAnalysis)
        assertNull(model.state.elevationAnalysisMessage)
    }

    @Test fun elevationSelectionRejectsLateResult() {
        val other = baseline.single { it.activity.id != original.activity.id }
        model.select(original.activity.id)
        model.select(other.activity.id)
        drain()
        assertEquals(other.activity.id, model.state.selectedId)
        assertTrue(model.state.trackPreviewLoaded)
        assertEquals(1, model.state.trackOutline!!.sourcePointCount)
        assertNotNull(model.state.routeElevationAnalysis)
        model.select(null)
        assertNull(model.state.routeElevationAnalysis)
    }

    @Test fun latePhotoCaption() = latePhotoAction("caption")
    @Test fun latePhotoMove() = latePhotoAction("move")
    @Test fun latePhotoAttach() = latePhotoAction("attach")
    @Test fun latePhotoEditor() = latePhotoAction("editor")

    private fun latePhotoAction(action: String) {
        val rows = selectedPhotos()
        if (action == "editor") {
            model.savePhotoCaption(original.activity.id, rows[0].id, null, "已保存说明")
            drain()
            assertEquals(rows[0].id, model.state.photoCaptionSavedId)
        }
        val expectedRows = photos.photosForActivity(original.activity.id)
        val beforeBytes = expectedRows.associate { it.id to checkNotNull(photoFiles.resolveVerified(it)).readBytes() }
        val uri = photoUri(photoBytes())
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        val dead = model.state
        when (action) {
            "caption" -> model.savePhotoCaption(original.activity.id, rows[0].id, null, "迟到说明")
            "move" -> model.movePhoto(original.activity.id, rows[0].id, 1)
            "attach" -> model.attachPhoto(original.activity.id, uri)
            "editor" -> model.beginPhotoCaptionEdit()
        }
        assertEquals(dead, model.state)
        db.close()
        db = openDb()
        assertEquals(expectedRows, db.imports().activityPhotos(original.activity.id))
        assertImportUnchanged()
        expectedRows.forEach { assertArrayEquals(beforeBytes.getValue(it.id), checkNotNull(photoFiles.resolveVerified(it)).readBytes()) }
        baseline.forEach { assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes()) }
    }

    @Test fun queuedPhotoCaptionClear() = queuedPhotoAction("caption")
    @Test fun queuedPhotoMoveClear() = queuedPhotoAction("move")
    @Test fun queuedPhotoAttachClear() = queuedPhotoAction("attach")

    private fun queuedPhotoAction(action: String) {
        val rows = selectedPhotos()
        val beforeBytes = rows.associate { it.id to checkNotNull(photoFiles.resolveVerified(it)).readBytes() }
        val bytes = photoBytes()
        val uri = photoUri(bytes)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            when (action) {
                "caption" -> model.savePhotoCaption(original.activity.id, rows[0].id, null, "退出前确认说明")
                "move" -> model.movePhoto(original.activity.id, rows[0].id, 1)
                "attach" -> model.attachPhoto(original.activity.id, uri)
            }
            assertTrue(model.state.busy)
            val dead = model.state
            store.clear()
            release.countDown()
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(dead, model.state)
            db.close()
            db = openDb()
            val actual = db.imports().activityPhotos(original.activity.id)
            when (action) {
                "caption" -> assertEquals(rows.mapIndexed { index, row ->
                    if (index == 0) row.copy(caption = "退出前确认说明") else row }, actual)
                "move" -> assertEquals(rows.reversed().mapIndexed { index, row -> row.copy(sortOrder = index.toLong()) }, actual)
                "attach" -> {
                    assertEquals(rows, actual.take(2))
                    assertEquals(3, actual.size)
                    assertArrayEquals(bytes, checkNotNull(photoFiles.resolveVerified(actual.last())).readBytes())
                }
            }
            assertImportUnchanged()
            rows.forEach { assertArrayEquals(beforeBytes.getValue(it.id), checkNotNull(photoFiles.resolveVerified(it)).readBytes()) }
            baseline.forEach { assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes()) }
        } finally { release.countDown() }
    }

    private fun archiveFiles() = cache.walkTopDown().filter { it.isFile && it.extension == "zip" }.toList()

    private fun importUri(input: () -> InputStream): Uri =
        Uri.parse("content://lifecycle-test/import/${UUID.randomUUID()}").also {
            shadowOf(app.contentResolver).registerInputStreamSupplier(it, input)
        }

    private fun newGpxBytes() = checkNotNull(javaClass.classLoader?.getResourceAsStream("missing_time.gpx"))
        .use { it.readBytes() }

    private fun assertImportUnchanged() {
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        assertTrue(db.imports().pendingImports().isEmpty())
        val directory = files.finalFile(original.asset.id).parentFile!!
        assertEquals(baseline.map { files.finalFile(it.asset.id).name }.toSet(),
            directory.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test fun queuedImportCancel() = queuedImportStop(close = false, duplicate = false)
    @Test fun queuedImportClear() = queuedImportStop(close = true, duplicate = false)
    @Test fun duplicateImportCancel() = queuedImportStop(close = false, duplicate = true)

    private fun queuedImportStop(close: Boolean, duplicate: Boolean) {
        val bytes = if (duplicate) originalBytes.getValue(original.asset.id) else newGpxBytes()
        val hold = holdWorker()
        try {
            model.import(importUri { bytes.inputStream() }, true)
            val before = model.state
            assertTrue(before.cancellable)
            if (close) store.clear() else model.cancel()
            hold.release.countDown()
            hold.future.get(20, TimeUnit.SECONDS)
            if (close) {
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(before, model.state)
            } else {
                drain()
                assertFalse(model.state.busy)
                assertTrue(model.state.message.orEmpty().contains("已取消"))
                assertNull(model.state.duplicateCandidate)
                closeModel()
            }
            assertImportUnchanged()
            assertReopened(baseline)
        } finally { hold.release.countDown() }
    }

    @Test fun readingImportCancel() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val uri = importUri {
            object : FilterInputStream(newGpxBytes().inputStream()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                    return super.read(buffer, offset, length)
                }
                override fun close() { closed.incrementAndGet(); super.close() }
            }
        }
        try {
            model.import(uri, true)
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            model.cancel()
            release.countDown()
            drain()
            assertFalse(model.state.busy)
            assertTrue(model.state.message.orEmpty().contains("已取消"))
            assertEquals(1, closed.get())
            closeModel()
            assertImportUnchanged()
            assertReopened(baseline)
        } finally { release.countDown() }
    }

    @Test fun committingImportCancel() = committedImportStop(close = false)
    @Test fun committingImportClear() = committedImportStop(close = true)

    @Test fun intentCancelFailure() = failedCommitRecovery(CommitBoundary.INTENT_SAVED, cancelled = true)
    @Test fun publishedCancelFailure() = failedCommitRecovery(CommitBoundary.FILE_PUBLISHED, cancelled = true)
    @Test fun rowsCancelFailure() = failedCommitRecovery(CommitBoundary.ROWS_INSERTED, cancelled = true)
    @Test fun intentIoFailure() = failedCommitRecovery(CommitBoundary.INTENT_SAVED, cancelled = false)
    @Test fun publishedIoFailure() = failedCommitRecovery(CommitBoundary.FILE_PUBLISHED, cancelled = false)
    @Test fun rowsIoFailure() = failedCommitRecovery(CommitBoundary.ROWS_INSERTED, cancelled = false)

    private fun failedCommitRecovery(stage: CommitBoundary, cancelled: Boolean) {
        importBoundary = { boundary ->
            if (boundary == stage) {
                if (cancelled) throw CancellationException("synthetic commit interruption")
                else throw IOException("synthetic commit interruption")
            }
        }
        val bytes = newGpxBytes()
        model.import(importUri { bytes.inputStream() }, true)
        drain()
        assertFalse(model.state.busy)
        assertFalse(model.state.cancellable)
        assertFalse(model.state.message.orEmpty().contains("已取消"))
        assertNotNull(model.state.error)
        assertEquals("", model.state.progress)
        val pending = db.imports().pendingImports().single()
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        val retained = if (stage == CommitBoundary.INTENT_SAVED) files.partFile(pending.assetId)
            else files.finalFile(pending.assetId)
        assertArrayEquals(bytes, retained.readBytes())
        if (stage != CommitBoundary.INTENT_SAVED) {
            // Recovery resumes finish directly; it does not re-create an already durable intent.
            model.refresh()
            drain()
            assertTrue(model.state.recoveryWarning.orEmpty().contains("待恢复"))
            assertEquals(baseline, model.state.activities)
            assertEquals(listOf(pending), db.imports().pendingImports())
            assertArrayEquals(bytes, retained.readBytes())
        }
        closeModel()
        db.close()
        db = openDb()
        assertEquals(listOf(pending), db.imports().pendingImports())
        assertArrayEquals(bytes, retained.readBytes())
        val reopened = GpxRepository(db, files, clock, ZoneOffset.UTC)
        val recovered = reopened.recover()
        assertEquals(1, recovered.recovered)
        assertEquals(0, recovered.pending)
        assertEquals(0, recovered.unindexedFiles)
        assertEquals(0, reopened.recover().recovered)
        val saved = reopened.history()
        assertEquals(3, saved.size)
        val added = saved.single { it.activity.id == pending.operationId }
        assertEquals(pending.assetId, added.asset.id)
        assertArrayEquals(bytes, checkNotNull(files.storedFile(added.asset)).readBytes())
        baseline.forEach { old -> assertEquals(old, saved.single { it.activity.id == old.activity.id }) }
        originalBytes = originalBytes + (added.asset.id to bytes)
        assertReopened(saved)
    }

    @Test fun visibleRecoveryIsIdempotent() {
        importBoundary = { if (it == CommitBoundary.ROWS_INSERTED) throw CancellationException("synthetic rollback") }
        val bytes = newGpxBytes()
        model.import(importUri { bytes.inputStream() }, true)
        drain()
        assertNotNull(model.state.error)
        assertNull(model.state.message)
        val pending = db.imports().pendingImports().single()
        importBoundary = {}
        model.refresh()
        drain()
        assertNull(model.state.error)
        assertTrue(model.state.recoveryWarning.orEmpty().contains("已恢复 1"))
        assertEquals(3, model.state.activities.size)
        val added = model.state.activities.single { it.activity.id == pending.operationId }
        assertEquals(pending.assetId, added.asset.id)
        assertTrue(db.imports().pendingImports().isEmpty())
        model.refresh()
        drain()
        assertEquals(3, model.state.activities.size)
        assertNull(model.state.recoveryWarning)
        model.import(importUri { bytes.inputStream() }, true)
        drain()
        assertEquals(added.activity.id, model.state.duplicateCandidate?.activity?.id)
        assertEquals(3, db.imports().activities().size)
        model.cancelDuplicateImport()
        assertNull(model.state.duplicateCandidate)
        closeModel()
        originalBytes = originalBytes + (added.asset.id to bytes)
        assertReopened(baseline + added)
    }

    private fun committedImportStop(close: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        importBoundary = { boundary ->
            if (boundary == CommitBoundary.INTENT_SAVED) {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
        }
        val bytes = newGpxBytes()
        try {
            model.import(importUri { bytes.inputStream() }, true)
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            assertEquals(1, db.imports().pendingImports().size)
            // Keep the posted commit-state update queued, testing a late cancel click.
            val before = model.state
            if (close) store.clear() else model.cancel()
            release.countDown()
            if (close) {
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(before, model.state)
            } else {
                drain()
                drain() // Opening the imported detail schedules its own preview work.
                assertFalse(model.state.busy)
                assertTrue(model.state.message.orEmpty().contains("已保存"))
                assertFalse(model.state.message.orEmpty().contains("已取消"))
                closeModel()
            }
            val saved = GpxRepository(db, files, clock, ZoneOffset.UTC).history()
            assertEquals(3, saved.size)
            assertTrue(db.imports().pendingImports().isEmpty())
            val added = saved.single { row -> baseline.none { it.activity.id == row.activity.id } }
            assertArrayEquals(bytes, checkNotNull(files.storedFile(added.asset)).readBytes())
            baseline.forEach { old -> assertEquals(old, saved.single { it.activity.id == old.activity.id }) }
            originalBytes = originalBytes + (added.asset.id to bytes)
            assertReopened(saved)
        } finally { release.countDown() }
    }

    @Test fun refreshFailureStopsLoading() {
        model.select(original.activity.id)
        drain()
        assertFalse(model.state.loadingPhotos)
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER refresh_failure BEFORE UPDATE ON track_assets
            BEGIN SELECT RAISE(ABORT, 'REFRESH_TEST_FAILURE'); END
        """)
        try {
            model.refresh()
            assertTrue(model.state.loadingPhotos)
            drain()
            assertFalse(model.state.loading)
            assertFalse(model.state.loadingPhotos)
            assertFalse(model.state.trackPreviewLoading)
            assertFalse(model.state.checkingGpxShare)
            assertTrue(model.state.photoLoadFailed)
            assertEquals("", model.state.progress)
            assertNotNull(model.state.error)
            assertEquals(original.activity.id, model.state.selectedId)
            assertEquals(baseline, model.state.activities)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER refresh_failure")
        }
        model.refresh()
        drain()
        assertFalse(model.state.loading)
        assertFalse(model.state.loadingPhotos)
        assertFalse(model.state.photoLoadFailed)
        assertNull(model.state.error)
        closeModel()
        assertReopened(baseline)
    }

    @Test fun failedCleanupBlocksExport() {
        model.preparePersonalArchive()
        drain()
        assertNotNull(model.state.pendingArchiveRequestId)
        val artifact = archiveFiles().single()
        val bytes = artifact.readBytes()
        artifact.writeBytes(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        model.personalArchiveDestinationPicked(null)
        drain()
        assertTrue(model.state.error.orEmpty().contains("清理"))
        model.preparePersonalArchive()
        drain()
        assertNull(model.state.pendingArchiveRequestId)
        assertEquals(listOf(artifact), archiveFiles())
        assertTrue(model.state.archiveExportCleanupPending)
        artifact.writeBytes(bytes)
        model.retryPersonalArchiveCleanup()
        drain()
        assertFalse(model.state.archiveExportCleanupPending)
        assertNull(model.state.pendingArchiveRequestId)
        assertTrue(archiveFiles().isEmpty())
        assertTrue(model.state.message.orEmpty().contains("取消"))
        assertFalse(model.state.message.orEmpty().contains("已保存"))
        model.preparePersonalArchive()
        drain()
        assertNotNull(model.state.pendingArchiveRequestId)
        assertEquals(1, archiveFiles().size)
        model.personalArchiveDestinationPicked(null)
        drain()
        assertNull(model.state.error)
        assertTrue(archiveFiles().isEmpty())
        closeModel()
        assertReopened(baseline)
    }

    @Test fun pickerCleanupRetry() = failedExportCleanup(pickerFailure = true)
    @Test fun copyCleanupRetry() = failedExportCleanup(pickerFailure = false)

    private fun failedExportCleanup(pickerFailure: Boolean) {
        model.preparePersonalArchive()
        drain()
        val artifact = archiveFiles().single()
        val bytes = artifact.readBytes()
        artifact.writeBytes(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        if (pickerFailure) model.personalArchivePickerFailed()
        else model.personalArchiveDestinationPicked(Uri.parse("file:///never-write-this-test-target.zip"))
        drain()
        assertTrue(model.state.archiveExportCleanupPending)
        assertNull(model.state.message)
        assertTrue(model.state.error.orEmpty().contains("清理"))
        val failureMessage = if (pickerFailure) "无法打开系统保存窗口，档案包未导出。"
            else personalArchiveCopyFailureMessage(true)
        assertTrue(model.state.error.orEmpty().contains(failureMessage))
        model.preparePersonalArchive()
        drain()
        assertNull(model.state.pendingArchiveRequestId)
        assertEquals(listOf(artifact), archiveFiles())
        artifact.writeBytes(bytes)
        model.retryPersonalArchiveCleanup()
        drain()
        assertFalse(model.state.archiveExportCleanupPending)
        assertNull(model.state.pendingArchiveRequestId)
        assertNull(model.state.message)
        assertEquals(failureMessage, model.state.error)
        assertFalse(model.state.error.orEmpty().contains("清理"))
        assertTrue(archiveFiles().isEmpty())
        closeModel()
        assertReopened(baseline)
    }

    @Test fun savedCopyCleanupRetry() {
        model.preparePersonalArchive()
        drain()
        val artifact = archiveFiles().single()
        val bytes = artifact.readBytes()
        var opens = 0
        var writes = 0
        var closes = 0
        val output = object : ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                writes++
                super.write(buffer, offset, length)
            }
            override fun close() {
                closes++
                artifact.writeBytes(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
                super.close()
            }
        }
        val destination = Uri.parse("content://lifecycle-test/export/${UUID.randomUUID()}")
        shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) { opens++; output }
        model.personalArchiveDestinationPicked(destination)
        drain()
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(1, opens)
        assertTrue(writes > 0)
        assertEquals(1, closes)
        assertTrue(model.state.archiveExportCleanupPending)
        assertTrue(model.state.message.orEmpty().contains("已保存"))
        assertTrue(model.state.error.orEmpty().contains("清理"))
        val savedMessage = model.state.message
        val writeCount = writes
        artifact.writeBytes(bytes)
        model.retryPersonalArchiveCleanup()
        drain()
        assertFalse(model.state.archiveExportCleanupPending)
        assertEquals(savedMessage, model.state.message)
        assertNull(model.state.error)
        assertNull(model.state.pendingArchiveRequestId)
        assertEquals(1, opens)
        assertEquals(writeCount, writes)
        assertEquals(1, closes)
        assertArrayEquals(bytes, output.toByteArray())
        assertTrue(archiveFiles().isEmpty())
        closeModel()
        assertReopened(baseline)
    }

    @Test fun pendingCleanupClear() {
        model.preparePersonalArchive()
        drain()
        val artifact = archiveFiles().single()
        val bytes = artifact.readBytes()
        artifact.writeBytes(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        model.personalArchiveDestinationPicked(null)
        drain()
        assertTrue(model.state.archiveExportCleanupPending)
        artifact.writeBytes(bytes)
        val closedState = model.state
        closeModel()
        assertSame(closedState, model.state)
        assertTrue(archiveFiles().isEmpty())
        assertReopened(baseline)
    }

    @Test fun titleAfterClear() = editAfterClear(title = true)
    @Test fun notesAfterClear() = editAfterClear(title = false)

    private fun editAfterClear(title: Boolean) {
        val hold = holdWorker()
        try {
            if (title) model.saveTitle(original.activity.id, original.activity.revision, "  关闭后保存标题  ")
            else model.saveNotes(original.activity.id, original.activity.revision, "关闭后保存备注\n第二行")
            val closedState = model.state
            assertTrue(closedState.busy)
            store.clear()
            hold.release.countDown()
            hold.future.get(20, TimeUnit.SECONDS)
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(closedState, model.state)
            val expected = original.activity.copy(revision = original.activity.revision + 1,
                title = if (title) "关闭后保存标题" else original.activity.title,
                notes = if (title) original.activity.notes else "关闭后保存备注\n第二行")
            assertEquals(expected, db.imports().activity(original.activity.id))
            assertReopened(baseline.map { if (it.activity.id == expected.id) it.copy(activity = expected) else it })
        } finally { hold.release.countDown() }
    }

    @Test fun queuedUpdateAfterClear() {
        model.saveTitle(original.activity.id, original.activity.revision, "已写入标题")
        executor.submit {}.get(20, TimeUnit.SECONDS) // Leave the already posted update queued on the paused main looper.
        assertTrue(model.state.busy)
        val closedState = model.state
        closeModel()
        assertSame(closedState, model.state)
        val saved = db.imports().activity(original.activity.id)
        assertEquals("已写入标题", saved.title)
        assertEquals(original.activity.revision + 1, saved.revision)
        assertReopened(baseline.map { if (it.activity.id == saved.id) it.copy(activity = saved) else it })
    }

    @Test fun restorePreviewClear() {
        val uri = Uri.parse("content://lifecycle-test/restore/${UUID.randomUUID()}")
        val bytes = newRestoreFixture().bytes
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        val unrelated = File(cache, "unrelated-cache.txt").apply { writeText("keep") }
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        assertEquals(1, preview.activitiesToAdd)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        assertTrue(staging.walkTopDown().any { it.isFile })
        val closedState = model.state
        closeModel()
        assertSame(closedState, model.state)
        assertFalse(staging.exists())
        assertEquals("keep", unrelated.readText())
        assertReopened(baseline)
    }

    @Test fun restoredCleanupCanRetry() {
        val archive = newRestoreFixture()
        val uri = Uri.parse("content://lifecycle-test/restored/${UUID.randomUUID()}")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { archive.bytes.inputStream() }
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep unknown") }
        model.commitPersonalArchiveRestore(preview)
        drain()
        assertEquals(3, db.imports().activities().size)
        assertTrue(model.state.message.orEmpty().contains("恢复完成"))
        assertTrue(model.state.archiveRestoreCleanupPending)
        assertTrue(model.state.error.orEmpty().contains("清理"))
        assertEquals("keep unknown", sentinel.readText())
        model.commitPersonalArchiveRestore(preview)
        model.preparePersonalArchiveRestore(uri)
        drain()
        assertEquals(3, db.imports().activities().size)
        assertNull(model.state.archiveRestorePreview)
        assertEquals(listOf(staging), File(cache, "personal-archive-restore").listFiles().orEmpty().toList())
        assertTrue(sentinel.delete()) // Only the test removes its own unowned sentinel.
        model.cancelPersonalArchiveRestore()
        drain()
        assertFalse(model.state.archiveRestoreCleanupPending)
        assertTrue(model.state.message.orEmpty().contains("恢复完成"))
        assertFalse(model.state.message.orEmpty().contains("已取消"))
        assertNull(model.state.error)
        assertFalse(staging.exists())
        assertEquals(3, db.imports().activities().size)
        val expected = SavedActivity(archive.saved.activity.copy(assetId = original.asset.id),
            original.asset, archive.saved.summary)
        closeModel()
        assertReopened(baseline + expected)
    }

    @Test fun restoreCancelCanRetry() {
        val archive = newRestoreFixture()
        val uri = restoreUri(archive)
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep") }
        model.cancelPersonalArchiveRestore()
        drain()
        assertTrue(model.state.archiveRestoreCleanupPending)
        model.commitPersonalArchiveRestore(preview)
        model.preparePersonalArchiveRestore(uri)
        drain()
        assertNull(model.state.archiveRestorePreview)
        assertEquals(2, db.imports().activities().size)
        assertEquals("keep", sentinel.readText())
        assertTrue(sentinel.delete())
        model.cancelPersonalArchiveRestore()
        drain()
        assertFalse(model.state.archiveRestoreCleanupPending)
        assertTrue(model.state.message.orEmpty().contains("已取消恢复"))
        assertFalse(staging.exists())
        closeModel()
        assertReopened(baseline)
    }

    @Test fun restoreFailureKeepsReason() {
        val archive = newRestoreFixture()
        val uri = restoreUri(archive)
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep") }
        db.imports().markAsset(original.asset.id, "corrupt", clock.millis())
        model.commitPersonalArchiveRestore(preview)
        drain()
        val reason = personalArchiveRestoreErrorMessage(PersonalArchiveRestoreException("PREVIEW_STALE"))
        assertNull(model.state.message)
        assertTrue(model.state.error.orEmpty().contains(reason))
        assertTrue(model.state.archiveRestoreCleanupPending)
        assertEquals(2, db.imports().activities().size)
        assertTrue(sentinel.delete())
        db.imports().markAsset(original.asset.id, original.asset.state, original.asset.verifiedAtMs)
        model.cancelPersonalArchiveRestore()
        drain()
        assertFalse(model.state.archiveRestoreCleanupPending)
        assertNull(model.state.message)
        assertEquals(reason, model.state.error)
        assertFalse(staging.exists())
        model.preparePersonalArchiveRestore(uri)
        drain()
        val fresh = checkNotNull(model.state.archiveRestorePreview)
        assertNotEquals(preview.restoreId, fresh.restoreId)
        model.commitPersonalArchiveRestore(fresh)
        drain()
        assertEquals(3, db.imports().activities().size)
        closeModel()
        assertReopened(baseline + restoredActivity(archive))
    }

    @Test fun restoredCleanupClear() = committedRestoreCleanupClose(closeBeforeCommit = false)
    @Test fun restoredCleanupDuringClear() = committedRestoreCleanupClose(closeBeforeCommit = true)

    private fun committedRestoreCleanupClose(closeBeforeCommit: Boolean) {
        val archive = newRestoreFixture()
        model.preparePersonalArchiveRestore(restoreUri(archive))
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val sentinel = File(staging, "unknown.txt").apply { writeText("keep") }
        if (closeBeforeCommit) {
            val hold = holdWorker()
            try {
                model.commitPersonalArchiveRestore(preview)
                val before = model.state
                store.clear()
                hold.release.countDown()
                hold.future.get(20, TimeUnit.SECONDS)
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(before, model.state)
                assertEquals("keep", sentinel.readText())
                assertTrue(sentinel.delete())
                assertTrue(LocalImports.restoreArchives(app).cancelRestore(preview))
            } finally { hold.release.countDown() }
        } else {
            model.commitPersonalArchiveRestore(preview)
            drain()
            assertTrue(model.state.archiveRestoreCleanupPending)
            assertTrue(sentinel.delete())
            val before = model.state
            closeModel()
            assertSame(before, model.state)
        }
        assertFalse(staging.exists())
        assertEquals(3, db.imports().activities().size)
        assertReopened(baseline + restoredActivity(archive))
    }

    @Test fun restoreCallbacksAfterClear() {
        val archive = newRestoreFixture()
        val uri = restoreUri(archive)
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        val before = model.state
        closeModel()
        model.personalArchiveRestorePickerCancelled()
        model.archiveRestorePickerFailed()
        model.preparePersonalArchiveRestore(uri)
        model.cancelPersonalArchiveRestore()
        model.commitPersonalArchiveRestore(preview)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(before, model.state)
        assertTrue(File(cache, "personal-archive-restore").listFiles().orEmpty().isEmpty())
        assertReopened(baseline)
    }

    private fun restoreUri(archive: RestoreFixture): Uri = Uri.parse("content://lifecycle-test/restore/${UUID.randomUUID()}").also {
        shadowOf(app.contentResolver).registerInputStreamSupplier(it) { archive.bytes.inputStream() }
    }

    private fun restoredActivity(archive: RestoreFixture) = SavedActivity(
        archive.saved.activity.copy(assetId = original.asset.id), original.asset, archive.saved.summary)

    @Test fun confirmedRestoreClear() {
        val archive = newRestoreFixture()
        val uri = Uri.parse("content://lifecycle-test/confirmed/${UUID.randomUUID()}")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { archive.bytes.inputStream() }
        model.preparePersonalArchiveRestore(uri)
        drain()
        val preview = checkNotNull(model.state.archiveRestorePreview)
        assertEquals(1, preview.activitiesToAdd)
        val staging = File(cache, "personal-archive-restore").listFiles().orEmpty().single()
        val hold = holdWorker()
        try {
            model.commitPersonalArchiveRestore(preview)
            val closedState = model.state
            assertTrue(closedState.busy)
            store.clear()
            hold.release.countDown()
            hold.future.get(20, TimeUnit.SECONDS)
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(closedState, model.state)
            val expected = SavedActivity(archive.saved.activity.copy(assetId = original.asset.id),
                original.asset, archive.saved.summary)
            assertEquals(expected.activity, db.imports().activity(archive.saved.activity.id))
            assertEquals(3, db.imports().activities().size)
            assertFalse(staging.exists())
            assertReopened(baseline + expected)
            assertTrue(GpxRepository(db, files, clock, ZoneOffset.UTC).loadTrack(expected) is SavedTrackLoadResult.Loaded)
        } finally { hold.release.countDown() }
    }

    @Test fun generatingExportClear() {
        val hold = holdWorker()
        try {
            model.preparePersonalArchive()
            val closedState = model.state
            store.clear()
            hold.release.countDown()
            hold.future.get(20, TimeUnit.SECONDS)
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(closedState, model.state)
            assertNull(model.state.pendingArchiveRequestId)
            assertTrue(archiveFiles().isEmpty())
            assertReopened(baseline)
        } finally { hold.release.countDown() }
    }

    @Test fun latePickerAfterClear() {
        model.preparePersonalArchive()
        drain()
        assertNotNull(model.state.pendingArchiveRequestId)
        val output = ByteArrayOutputStream()
        val destination = Uri.parse("content://lifecycle-test/destination/${UUID.randomUUID()}")
        shadowOf(app.contentResolver).registerOutputStream(destination, output)
        val closedState = model.state
        closeModel()
        model.personalArchiveDestinationPicked(destination)
        model.personalArchivePickerFailed()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(closedState, model.state)
        assertEquals(0, output.size())
        assertTrue(archiveFiles().isEmpty())
        assertReopened(baseline)
    }

    private data class WorkerHold(val release: CountDownLatch, val future: Future<*>)

    private fun holdWorker(): WorkerHold {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val future = executor.submit {
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS)) { "Worker barrier was not released" }
        }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        return WorkerHold(release, future)
    }

    private fun closeModel() {
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertReopened(expected: List<SavedActivity>) {
        db.close()
        db = openDb()
        val actual = GpxRepository(db, files, clock, ZoneOffset.UTC).history()
        assertEquals(expected.sortedBy { it.activity.id }, actual.sortedBy { it.activity.id })
        actual.forEach { saved ->
            assertArrayEquals(originalBytes.getValue(saved.asset.id), checkNotNull(files.storedFile(saved.asset)).readBytes())
        }
    }

    private data class RestoreFixture(val bytes: ByteArray, val saved: SavedActivity)

    private fun newRestoreFixture(): RestoreFixture {
        val sourceDb = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "source.db").absolutePath)
            .allowMainThreadQueries().build()
        try {
            val sourceRoot = temp.newFolder("source-private")
            val sourceTracks = PrivateTrackFiles(sourceRoot, syncDirectory = {})
            val sourcePhotos = ActivityPhotoFiles(sourceRoot, syncDirectory = {})
            val source = GpxRepository(sourceDb, sourceTracks, clock, ZoneOffset.UTC)
            source.importGpx(UUID.randomUUID().toString(), { originalBytes.getValue(original.asset.id).inputStream() },
                "restorable.gpx", CoordinateSystem.WGS84)
            val saved = source.history().single()
            val archives = PersonalArchiveRepository(sourceDb, sourceTracks, sourcePhotos, temp.newFolder("source-cache"), clock)
            val artifact = archives.createPersonalArchive()
            val bytes = artifact.file.readBytes()
            assertTrue(archives.deleteTemporaryArchive(artifact))
            return RestoreFixture(bytes, saved)
        } finally { sourceDb.close() }
    }
}
