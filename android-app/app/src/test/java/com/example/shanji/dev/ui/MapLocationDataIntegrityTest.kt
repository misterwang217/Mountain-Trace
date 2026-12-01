package com.example.shanji.dev.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Transient map requests exercise the real VM without a platform listener or AMap SDK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapLocationDataIntegrityTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var root: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var photoFiles: ActivityPhotoFiles
    private lateinit var baseline: List<SavedActivity>
    private lateinit var originalBytes: Map<String, ByteArray>
    private lateinit var summaries: Map<String, SummaryRow>
    private lateinit var photo: ActivityPhotoRow
    private lateinit var photoBytes: ByteArray
    private lateinit var session: ActiveSessionRow
    private lateinit var journalBytes: ByteArray
    private lateinit var model: MapViewModel
    private lateinit var executor: ExecutorService
    private lateinit var source: FakeSource
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC)
    private val sessionId = "00000000-0000-0000-0000-000000000001"
    private val fix = MapLocationFix(Wgs84Coordinate(31.2, 121.4), 12f, false)

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        databaseFile = File(temp.root, "map-location.db")
        db = openDb()
        files = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, name, CoordinateSystem.WGS84)
        }
        baseline = repository.history()
        originalBytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        summaries = baseline.associate { it.activity.summaryId to db.imports().summary(it.activity.summaryId) }
        val encoded = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
        }.toByteArray()
        val photos = ActivityPhotoRepository(db, photoFiles, clock)
        val attached = photos.attachPhoto(baseline[0].activity.id, "image/png") { encoded.inputStream() }
        assertTrue(photos.savePhotoCaption(attached.activityId, attached.id, null, "preserve-caption"))
        photo = checkNotNull(db.imports().activityPhoto(attached.id))
        photoBytes = checkNotNull(photoFiles.resolveVerified(photo)).readBytes()
        val sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        var row = sessions.beginRecording(sessionId, sessions.start(sessionId).revision)
        for (sequence in 1L..2L) {
            val sample = RecordedSample(sessionId, sequence, 0, 30.0, 120.0 + sequence / 10_000.0,
                1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
                "gps", 5.0, 100.0, null, 1_790_000_000_050 + sequence * 1000)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(sessionId, row.revision, sample, SampleQualityPolicy()).status)
            row = db.sessions().session(sessionId)!!
        }
        session = sessions.pause(sessionId, row.revision)
        journalBytes = File(root, session.journalRelativePath).readBytes()
        synchronized(LocalImports) {
            mapOf("database" to db, "repository" to repository).forEach { (name, value) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                previousLocals[name] = field.get(null)
                field.set(null, value)
            }
        }
        source = FakeSource()
        // This seam supplies external SDK readiness, never a location result or expected VM state.
        model = MapViewModel(app, source, MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }.get(model) as ExecutorService
        model.onMapVisible()
        model.onMapForeground(true)
        model.onSurfaceReady()
        model.selectActivity(baseline[0])
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertEquals(baseline[0].activity.id, model.state.selectedActivityId)
        assertNotNull(model.state.trackOutline)
        assertNotNull(model.state.displayTrack)
        assertTrue(source.callbacks.isEmpty())
    }

    @After fun teardown() {
        try {
            store.clear()
            if (::executor.isInitialized) assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            idle()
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
    private fun request() {
        val before = source.callbacks.size
        assertFalse(model.requestCurrentLocation())
        assertEquals(before + 1, source.callbacks.size)
        assertTrue(model.state.locating)
    }
    private fun assertRowsAndBytes() {
        assertEquals(baseline, GpxRepository(db, files, clock, ZoneOffset.UTC).history())
        baseline.forEach {
            assertEquals(it.asset, db.imports().asset(it.asset.id))
            assertEquals(it.activity, db.imports().activity(it.activity.id))
            assertEquals(summaries.getValue(it.activity.summaryId), db.imports().summary(it.activity.summaryId))
            assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes())
        }
        assertEquals(listOf(photo), db.imports().activityPhotos(photo.activityId))
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(photo)).readBytes())
        assertEquals(session, db.sessions().session(sessionId))
        assertEquals(session, db.sessions().active())
        assertArrayEquals(journalBytes, File(root, session.journalRelativePath).readBytes())
        assertTrue(db.imports().pendingImports().isEmpty())
    }
    private fun assertReopened() {
        assertRowsAndBytes()
        db.close()
        db = openDb()
        assertRowsAndBytes()
    }

    @Test fun acceptedCurrentFixAndRepeatedCenterIntentPreserveSavedData() {
        request()
        source.callbacks[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertEquals(fix, model.state.locationFix)
        assertFalse(model.state.locating)
        val firstRequest = model.state.locationRequestId
        request()
        source.callbacks[1](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertEquals(fix, model.state.locationFix)
        assertTrue(model.state.locationRequestId > firstRequest)
        assertEquals(baseline[0].activity.id, model.state.selectedActivityId)
        assertNotNull(model.state.displayTrack)
        model.selectActivity(baseline[1])
        assertTrue(model.state.routeCameraRequestId > model.state.locationRequestId)
        assertSame(fix, model.state.locationFix)
        assertTrue(model.state.loadingTrack)
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertFalse(model.state.loadingTrack)
        assertEquals(baseline[1].activity.id, model.state.selectedActivityId)
        assertSame(fix, model.state.locationFix)
        assertNotNull(model.state.displayTrack)
        assertNotNull(model.state.trackOutline)
        assertEquals(baseline[1].summary.pointCount, model.state.trackOutline!!.sourcePointCount)
        assertReopened()
    }

    @Test fun hiddenPageDropsPostedAndLateFixBeforeNewRequestSucceeds() {
        request()
        source.callbacks[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos())) // Already posted, not delivered to VM state yet.
        model.onMapHidden()
        val hidden = model.state
        idle()
        assertSame(hidden, model.state)
        assertNull(model.state.locationFix)
        assertFalse(model.state.locating)
        assertTrue(source.cancellations > 0)
        model.onMapVisible()
        model.onMapForeground(true)
        model.onSurfaceReady()
        request()
        source.callbacks[0](MapLocationResult.Failed("old request"))
        idle()
        assertTrue(model.state.locating)
        source.callbacks[1](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertEquals(fix, model.state.locationFix)
        assertReopened()
    }

    @Test fun clearedViewModelDropsPendingFixAndDoesNotRequestAgain() {
        request()
        source.callbacks[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        val closed = model.state
        idle()
        source.callbacks[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(closed, model.state)
        assertFalse(model.requestCurrentLocation())
        assertEquals(1, source.callbacks.size)
        assertTrue(source.cancellations > 0)
        assertReopened()
    }

    private class FakeSource : MapLocationSource {
        val callbacks = mutableListOf<(MapLocationResult) -> Unit>()
        var cancellations = 0
        override fun access() = MapLocationAccess(precise = true, approximate = false, enabled = true)
        override fun request(callback: (MapLocationResult) -> Unit) { callbacks += callback }
        override fun cancel() { cancellations++ }
    }
}
