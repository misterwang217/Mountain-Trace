package com.example.shanji.dev.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.ui.map.MapLocationController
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
class MapLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var baseline: List<SavedActivity>
    private lateinit var originalBytes: Map<String, ByteArray>
    private lateinit var model: MapViewModel
    private lateinit var executor: ExecutorService
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-02T00:00:00Z"), ZoneOffset.UTC)

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        databaseFile = File(temp.root, "map.db")
        db = openDb()
        files = PrivateTrackFiles(temp.newFolder("private"), syncDirectory = {})
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, name, CoordinateSystem.WGS84)
        }
        baseline = repository.history()
        originalBytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        synchronized(LocalImports) {
            mapOf("database" to db, "repository" to repository).forEach { (name, value) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                previousLocals[name] = field.get(null)
                field.set(null, value)
            }
        }
        // Lifecycle tests disable SDK capability explicitly; private build Key configuration
        // may still be available through merged test resources even with Manifest.NONE.
        MapConsentRepository(app).setAccepted(true)
        model = MapViewModel(app, MapLocationController(app),
            MapScreenState(hasKey = false, consentAccepted = true))
        assertFalse(model.state.hasKey)
        assertTrue(model.state.consentAccepted)
        store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(model) as ExecutorService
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
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        assertTrue(db.imports().pendingImports().isEmpty())
        baseline.forEach { assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes()) }
        db.close()
        db = openDb()
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        baseline.forEach { assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes()) }
    }

    @Test fun lateSelection() {
        model.selectActivity(baseline[0])
        drain()
        assertNotNull(model.state.trackOutline)
        closePage()
        val before = model.state
        model.selectActivity(baseline[1])
        assertSame(before, model.state)
        model.selectActivity(null)
        assertSame(before, model.state)
        assertPreserved()
    }

    @Test fun lateSurfaceCallbacks() {
        closePage()
        val before = model.state
        listOf<() -> Unit>(
            { model.onSurfaceFailure("late failure") }, { model.deferConsent() },
            { model.reviewConsent() }, { model.onMapVisible() },
            { model.retryInitialization() }, { model.acceptConsent() },
        ).forEach { callback -> callback(); assertSame(before, model.state) }
        assertTrue(MapConsentRepository(app).isAccepted())
        assertPreserved()
    }

    @Test fun lateWithdrawal() {
        closePage()
        val before = model.state
        model.withdrawConsent()
        assertTrue(MapConsentRepository(app).isAccepted())
        assertSame(before, model.state)
        assertPreserved()
    }

    @Test fun postedResultClear() {
        model.selectActivity(baseline[0])
        // Wait for repository work, leaving its main-thread callback pending.
        executor.submit {}.get(20, TimeUnit.SECONDS)
        assertTrue(model.state.loadingTrack)
        val before = model.state
        closePage()
        assertSame(before, model.state)
        assertPreserved()
    }

    @Test fun queuedResultClear() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.execute {
            entered.countDown()
            try { release.await(20, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            model.selectActivity(baseline[0])
            assertTrue(model.state.loadingTrack)
            val before = model.state
            closePage()
            assertSame(before, model.state)
            assertPreserved()
        } finally { release.countDown() }
    }

    @Test fun latestSelectionAndClear() {
        model.selectActivity(baseline[0])
        model.selectActivity(baseline[1])
        drain()
        assertEquals(baseline[1].activity.id, model.state.selectedActivityId)
        val expected = GpxImporter().parse(originalBytes.getValue(baseline[1].asset.id).inputStream(), CoordinateSystem.WGS84)
        assertEquals(expected.track.pointCount, model.state.trackOutline!!.sourcePointCount)
        assertFalse(model.state.loadingTrack)
        model.selectActivity(baseline[0])
        model.selectActivity(baseline[1])
        model.selectActivity(null)
        drain()
        assertNull(model.state.selectedActivityId)
        assertNull(model.state.trackOutline)
        assertNull(model.state.displayTrack)
        assertNull(model.state.trackError)
        assertFalse(model.state.loadingTrack)
        assertPreserved()
    }
}
