package com.example.shanji.dev.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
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
class ActivitySelectionLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var photoFiles: ActivityPhotoFiles
    private lateinit var photos: ActivityPhotoRepository
    private lateinit var baseline: List<SavedActivity>
    private lateinit var originalBytes: Map<String, ByteArray>
    private lateinit var originalPhotos: List<ActivityPhotoRow>
    private lateinit var originalPhotoBytes: Map<String, ByteArray>
    private lateinit var model: ImportViewModel
    private lateinit var executor: ExecutorService
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-02T00:00:00Z"), ZoneOffset.UTC)
    private val a get() = baseline[0]
    private val b get() = baseline[1]

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        databaseFile = File(temp.root, "sel.db")
        db = openDb()
        val root = temp.newFolder("private")
        files = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, name, CoordinateSystem.WGS84)
        }
        baseline = repository.history()
        originalBytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        val png = ByteArrayOutputStream().also { output ->
            val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)) }
            finally { bitmap.recycle() }
        }.toByteArray()
        photos = ActivityPhotoRepository(db, photoFiles, clock)
        originalPhotos = baseline.map { item -> photos.attachPhoto(item.activity.id, "image/png") { png.inputStream() } }
        originalPhotoBytes = originalPhotos.associate { it.id to checkNotNull(photoFiles.resolveVerified(it)).readBytes() }
        synchronized(LocalImports) {
            mapOf("database" to db, "repository" to repository, "photoRepository" to photos).forEach { (name, value) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                previousLocals[name] = field.get(null)
                field.set(null, value)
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
            if (::executor.isInitialized) assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            synchronized(LocalImports) {
                previousLocals.forEach { (name, value) ->
                    LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
                }
            }
            if (::db.isInitialized) db.close()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun workerFinished() { executor.submit {}.get(20, TimeUnit.SECONDS) }
    private fun drain() { workerFinished(); idle() }

    private fun blockWorker(): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        return release
    }

    private fun assertNewDetailPending() {
        assertEquals(a.activity.id, model.state.selectedId)
        assertTrue(model.state.loadingPhotos)
        assertTrue(model.state.checkingGpxShare)
        assertTrue(model.state.trackPreviewLoading)
        assertFalse(model.state.photoLoadFailed)
        assertFalse(model.state.trackPreviewLoaded)
        assertTrue(model.state.photoPreviews.isEmpty())
        assertNull(model.state.gpxShareIntent)
        assertNull(model.state.trackOutline)
        assertNull(model.state.trackPreviewMessage)
    }

    private fun assertLatestDetail() {
        assertEquals(a.activity.id, model.state.selectedId)
        assertFalse(model.state.loadingPhotos)
        assertFalse(model.state.checkingGpxShare)
        assertFalse(model.state.trackPreviewLoading)
        assertFalse(model.state.photoLoadFailed)
        assertTrue(model.state.trackPreviewLoaded)
        val expected = photos.photosForActivity(a.activity.id)
        assertEquals(expected.map { it.id }, model.state.photoPreviews.map { it.photoId })
        assertEquals(expected.map { it.caption }, model.state.photoPreviews.map { it.caption })
        val track = GpxImporter().parse(originalBytes.getValue(a.asset.id).inputStream(), CoordinateSystem.WGS84)
        assertEquals(track.track.pointCount, model.state.trackOutline!!.sourcePointCount)
        assertNull(model.state.trackPreviewMessage)
    }

    private fun assertPreserved() {
        val expectedPhotos = baseline.flatMap { photos.photosForActivity(it.activity.id) }
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        db.close()
        db = openDb()
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        assertEquals(expectedPhotos, baseline.flatMap { db.imports().activityPhotos(it.activity.id) })
        assertTrue(db.imports().pendingImports().isEmpty())
        baseline.forEach { assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes()) }
        originalPhotos.forEach { assertArrayEquals(originalPhotoBytes.getValue(it.id), checkNotNull(photoFiles.resolveVerified(it)).readBytes()) }
    }

    @Test fun returnToSameActivity() = repeatedSelection(viaOther = false, oldFailure = false)
    @Test fun switchBackToActivity() = repeatedSelection(viaOther = true, oldFailure = false)
    @Test fun oldSelectionFailure() = repeatedSelection(viaOther = false, oldFailure = true)

    private fun repeatedSelection(viaOther: Boolean, oldFailure: Boolean) {
        val source = checkNotNull(files.storedFile(a.asset))
        if (oldFailure) source.writeText("fixture temporarily unavailable GPX")
        val release: CountDownLatch
        try {
            model.select(a.activity.id)
            workerFinished() // First A result exists, but its posted update has not run.
            release = blockWorker()
        } finally { if (oldFailure) source.writeBytes(originalBytes.getValue(a.asset.id)) }
        try {
            val photo = photos.photosForActivity(a.activity.id).single()
            assertTrue(photos.savePhotoCaption(a.activity.id, photo.id, null, "最新说明"))
            model.select(if (viaOther) b.activity.id else null)
            model.select(a.activity.id)
            assertNewDetailPending()
            idle() // Only the stale first A update can run; the later reads are still blocked.
            assertNewDetailPending()
        } finally { release.countDown() }
        drain()
        assertLatestDetail()
        assertPreserved()
    }

    @Test fun selectionBeforeRefresh() {
        model.select(a.activity.id)
        workerFinished()
        val release = blockWorker()
        try {
            // This button is enabled during the initial detail read in ImportLibrary.
            model.refresh()
            assertTrue(model.state.loading)
            assertNewDetailPending()
            idle()
            assertTrue(model.state.loading)
            assertNewDetailPending()
        } finally { release.countDown() }
        drain()
        assertFalse(model.state.loading)
        assertLatestDetail()
        assertPreserved()
    }

    @Test fun oldRefreshSuccess() = refreshBeforeSelection(failed = false)
    @Test fun oldRefreshFailure() = refreshBeforeSelection(failed = true)

    private fun refreshBeforeSelection(failed: Boolean) {
        model.select(a.activity.id)
        drain()
        if (failed) db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER refresh_fault BEFORE UPDATE ON track_assets BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        val release: CountDownLatch
        try {
            model.refresh()
            workerFinished()
            release = blockWorker()
        } finally { if (failed) db.openHelper.writableDatabase.execSQL("DROP TRIGGER refresh_fault") }
        try {
            // Direct ViewModel scheduling coverage: the detail return button is disabled during refresh.
            model.select(a.activity.id)
            assertNewDetailPending()
            idle()
            assertFalse(model.state.loading) // Global refresh completion must still be delivered.
            assertEquals(baseline, model.state.activities)
            if (failed) assertNotNull(model.state.error)
            assertNewDetailPending()
        } finally { release.countDown() }
        drain()
        assertLatestDetail()
        assertPreserved()
    }
}
