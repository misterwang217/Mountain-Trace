package com.example.shanji.dev.ui

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
class ImportClosedCallbacksTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var repository: GpxRepository
    private lateinit var original: SavedActivity
    private lateinit var bytes: ByteArray
    private lateinit var model: ImportViewModel
    private lateinit var executor: ExecutorService
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-02T00:00:00Z"), ZoneOffset.UTC)

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        databaseFile = File(temp.root, "late.db")
        db = openDb()
        val root = temp.newFolder("private")
        val cache = temp.newFolder("cache")
        files = PrivateTrackFiles(root, syncDirectory = {})
        val photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx")).use { it.readBytes() }
        repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, "old.gpx", CoordinateSystem.WGS84)
        original = repository.history().single()
        val replacements = mapOf(
            "database" to db, "repository" to repository,
            "photoRepository" to ActivityPhotoRepository(db, photoFiles, clock),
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

    private fun drain() {
        executor.submit {}.get(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun closePage() {
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertPreserved() {
        assertEquals(listOf(original), repository.history())
        assertTrue(db.imports().pendingImports().isEmpty())
        assertArrayEquals(bytes, checkNotNull(files.storedFile(original.asset)).readBytes())
        db.close()
        db = openDb()
        repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        assertEquals(listOf(original), repository.history())
        assertArrayEquals(bytes, checkNotNull(files.storedFile(original.asset)).readBytes())
    }

    @Test fun pickerCallbacksAfterClear() {
        closePage()
        val before = model.state
        listOf<() -> Unit>(
            { model.pickerCancelled() }, { model.pickerFailed() },
            { model.originalGpxPickerFailed() }, { model.saveOriginalGpx(original.activity.id, null) },
            { model.import(Uri.parse("content://late/import"), false) },
        ).forEach { callback -> callback(); assertSame(before, model.state) }
        assertPreserved()
    }

    @Test fun activityActionsAfterClear() {
        model.select(original.activity.id)
        drain()
        val reads = AtomicInteger()
        val source = Uri.parse("content://late/new")
        shadowOf(app.contentResolver).registerInputStreamSupplier(source) { reads.incrementAndGet(); bytes.inputStream() }
        val destination = Uri.parse("content://external-documents/late/export")
        val output = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(destination, output)
        closePage()
        val before = model.state
        listOf<() -> Unit>(
            { model.select(original.activity.id) }, { model.select(null) }, { model.refresh() },
            { model.import(source, true) },
            { model.saveTitle(original.activity.id, original.activity.revision, "late title") },
            { model.saveNotes(original.activity.id, original.activity.revision, "late notes") },
            { model.saveOriginalGpx(original.activity.id, destination) },
        ).forEach { callback -> callback(); assertSame(before, model.state) }
        assertEquals(0, reads.get())
        assertEquals(0, output.size())
        assertPreserved()
    }

    @Test fun duplicateActionsAfterClear() {
        val source = Uri.parse("content://late/duplicate")
        shadowOf(app.contentResolver).registerInputStreamSupplier(source) { bytes.inputStream() }
        model.import(source, true)
        drain()
        assertNotNull(model.state.duplicateCandidate)
        model.requestDuplicateSaveConfirmation()
        assertTrue(model.state.duplicateSaveConfirmed)
        closePage()
        val before = model.state
        listOf<() -> Unit>(
            { model.saveDuplicateAsNew() }, { model.returnToDuplicateChoices() },
            { model.requestDuplicateSaveConfirmation() }, { model.openDuplicateActivity() },
            { model.cancelDuplicateImport() },
        ).forEach { callback -> callback(); assertSame(before, model.state) }
        assertPreserved()
    }
}
