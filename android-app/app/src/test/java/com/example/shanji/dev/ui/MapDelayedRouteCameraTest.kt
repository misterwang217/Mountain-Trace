package com.example.shanji.dev.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.widget.FrameLayout
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.ui.map.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real GPX/VM IO and production decision/scheduler; camera execution and SDK readiness are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapDelayedRouteCameraTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var dbFile: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var photos: ActivityPhotoFiles
    private lateinit var baseline: List<SavedActivity>
    private lateinit var bytes: Map<String, ByteArray>
    private lateinit var summaries: Map<String, SummaryRow>
    private lateinit var photo: ActivityPhotoRow
    private lateinit var photoBytes: ByteArray
    private lateinit var model: MapViewModel
    private lateinit var executor: ExecutorService
    private lateinit var camera: CameraHarness
    private val source = FakeSource()
    private val store = ViewModelStore()
    private val locals = linkedMapOf<String, Any?>()
    private var barrier: SuspendedPostHandler? = null
    private val clock = Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC)
    private val fix = MapLocationFix(Wgs84Coordinate(31.2, 121.4), 8f, false)
    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, dbFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun drain() { executor.submit {}.get(20, TimeUnit.SECONDS); idle() }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        dbFile = File(temp.root, "delayed-route.db")
        db = openDb()
        val root = temp.newFolder("private")
        files = PrivateTrackFiles(root, syncDirectory = {})
        photos = ActivityPhotoFiles(root, syncDirectory = {})
        val repo = GpxRepository(db, files, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repo.importGpx(UUID.randomUUID().toString(), { raw.inputStream() }, name, CoordinateSystem.WGS84)
        }
        baseline = repo.history()
        bytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        summaries = baseline.associate { it.activity.summaryId to db.imports().summary(it.activity.summaryId) }
        val png = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
        }.toByteArray()
        val photoRepo = ActivityPhotoRepository(db, photos, clock)
        val attached = photoRepo.attachPhoto(baseline[0].activity.id, "image/png") { png.inputStream() }
        assertTrue(photoRepo.savePhotoCaption(attached.activityId, attached.id, null, "camera-preserve"))
        photo = checkNotNull(db.imports().activityPhoto(attached.id))
        photoBytes = checkNotNull(photos.resolveVerified(photo)).readBytes()
        synchronized(LocalImports) {
            mapOf("database" to db, "repository" to repo).forEach { (name, value) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                locals[name] = field.get(null)
                field.set(null, value)
            }
        }
        model = MapViewModel(app, source, MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }.get(model) as ExecutorService
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
        camera = CameraHarness()
    }

    @After fun cleanup() {
        barrier?.release?.countDown()
        if (::camera.isInitialized) camera.scheduler.destroy()
        store.clear()
        if (::executor.isInitialized) assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        idle()
        synchronized(LocalImports) {
            locals.forEach { (name, value) ->
                LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
            }
        }
        if (::db.isInitialized) db.close()
    }

    private fun suspendRead(activity: SavedActivity) {
        barrier = SuspendedPostHandler()
        MapViewModel::class.java.getDeclaredField("main").apply { isAccessible = true }.set(model, barrier)
        model.selectActivity(activity)
        assertTrue(checkNotNull(barrier).entered.await(20, TimeUnit.SECONDS))
        assertTrue(model.state.loadingTrack)
        assertNull(model.state.displayTrack)
    }
    private fun locate() {
        assertFalse(model.requestCurrentLocation())
        source.callbacks.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertEquals(fix, model.state.locationFix)
        assertFalse(model.state.locating)
        camera.render()
        idle()
    }
    private fun releaseRead(activity: SavedActivity) {
        checkNotNull(barrier).release.countDown()
        drain()
        assertFalse(model.state.loadingTrack)
        assertEquals(activity.activity.id, model.state.selectedActivityId)
        assertEquals(activity.summary.pointCount, model.state.trackOutline!!.sourcePointCount)
        assertNotNull(model.state.displayTrack)
        camera.render(); idle()
    }
    private fun reselectFits(activity: SavedActivity) {
        val before = camera.moves.size
        model.selectActivity(activity)
        camera.render()
        drain()
        camera.render(); idle()
        assertEquals(before + 1, camera.moves.size)
        assertEquals(MapCameraIntent.ROUTE, camera.moves.last())
        assertEquals(fix, model.state.locationFix)
        assertTrue(model.state.routeCameraRequestId > model.state.locationRequestId)
    }
    private fun preservedAndReopened() {
        fun checkData() {
            assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
            baseline.forEach {
                assertEquals(it.activity, db.imports().activity(it.activity.id))
                assertEquals(it.asset, db.imports().asset(it.asset.id))
                assertEquals(summaries.getValue(it.activity.summaryId), db.imports().summary(it.activity.summaryId))
                assertArrayEquals(bytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes())
            }
            assertEquals(listOf(photo), db.imports().activityPhotos(photo.activityId))
            assertArrayEquals(photoBytes, checkNotNull(photos.resolveVerified(photo)).readBytes())
            assertTrue(db.imports().pendingImports().isEmpty())
            assertNull(db.sessions().active())
        }
        checkData(); db.close(); db = openDb(); checkData()
    }

    @Test fun delayedRealRoutePostCannotOverrideNewPositionAndSameActivityCanRecenter() {
        val activity = baseline.single { it.summary.pointCount > 1 }
        suspendRead(activity)
        camera.render() // Empty route intent remains pending until the actual reader finishes.
        locate()
        assertEquals(listOf(MapCameraIntent.POSITION), camera.moves)
        assertTrue(model.state.locationRequestId > model.state.routeCameraRequestId)
        releaseRead(activity)
        assertEquals(listOf(MapCameraIntent.POSITION), camera.moves)
        reselectFits(activity)
        preservedAndReopened()
    }

    @Test fun queuedOldRouteCameraIsCancelledWhileNextReadWaitsAndLateGeometryDoesNotStealPosition() {
        model.selectActivity(baseline[0]); drain()
        camera.render() // Actual production scheduler posts the route camera, main has not executed it.
        assertTrue(camera.moves.isEmpty())
        val next = baseline[1]
        suspendRead(next)
        camera.render() // Explicit selection invalidates the queued old route even before new geometry exists.
        locate()
        assertEquals(listOf(MapCameraIntent.POSITION), camera.moves)
        releaseRead(next)
        assertEquals(listOf(MapCameraIntent.POSITION), camera.moves)
        reselectFits(next)
        preservedAndReopened()
    }

    /** Models only the host's camera scheduling seam, not SDK overlays or moveCamera. */
    private inner class CameraHarness {
        val view = FrameLayout(app).apply { layout(0, 0, 800, 600) }
        val scheduler = MapCameraScheduler(view).apply { ready(); resume() }
        val moves = mutableListOf<MapCameraIntent>()
        private var consumed = -1L
        private var previous: MapScreenState? = null
        fun render() {
            val state = model.state
            val old = previous
            val decision = mapCameraDecision(old == null || old.displayTrack != state.displayTrack,
                old == null || old.locationFix != state.locationFix || old.locationRequestId != state.locationRequestId,
                state.displayTrack?.displayPointCount?.let { it > 0 } == true,
                state.locationFix != null, state.routeCameraRequestId, state.locationRequestId, consumed)
            previous = state
            if (decision.invalidate) scheduler.cancel()
            if (decision.intent != MapCameraIntent.NONE) {
                scheduler.submit(decision.intent, { moves += decision.intent; true }, { consumed = decision.consumedId })
            }
        }
    }
    private class FakeSource : MapLocationSource {
        val callbacks = mutableListOf<(MapLocationResult) -> Unit>()
        override fun access() = MapLocationAccess(precise = true, approximate = false, enabled = true)
        override fun request(callback: (MapLocationResult) -> Unit) { callbacks += callback }
        override fun cancel() = Unit
    }
    // Pause a real worker after computing its GPX result but before it enqueues the real VM update.
    private class SuspendedPostHandler : Handler(Looper.getMainLooper()) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val first = AtomicBoolean(true)
        override fun sendMessageAtTime(message: Message, uptimeMillis: Long): Boolean {
            if (Thread.currentThread() !== Looper.getMainLooper().thread && first.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
            return super.sendMessageAtTime(message, uptimeMillis)
        }
    }
}
