package com.example.shanji.dev.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.recording.*
import com.example.shanji.dev.ui.map.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual service/controller/listeners and file database; all device locations are synthetic shadow callbacks.
 * No AMap SDK, MapView, network, device, or recorded-listener substitute is used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapRecordingLocationIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var root: File
    private lateinit var dbFile: File
    private lateinit var db: ImportDatabase
    private lateinit var tracks: PrivateTrackFiles
    private lateinit var photos: ActivityPhotoFiles
    private lateinit var oldActivities: List<SavedActivity>
    private lateinit var oldTrackBytes: Map<String, ByteArray>
    private lateinit var oldSummaries: Map<String, SummaryRow>
    private lateinit var oldPhoto: ActivityPhotoRow
    private lateinit var oldPhotoBytes: ByteArray
    private lateinit var service: RecordingLocationService
    private lateinit var writer: ExecutorService
    private lateinit var manager: LocationManager
    private lateinit var mapLocations: MapLocationController
    private val results = mutableListOf<MapLocationResult>()
    private val id = "00000000-0000-0000-0000-000000000079"
    private var startId = 0
    private val clock = Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC)

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, dbFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun recordingListener() = field("locationListener").get(service) as? LocationListener
    private fun listeners() = shadowOf(manager).getRequestLocationUpdateListeners().toList()
    private fun row() = checkNotNull(db.sessions().session(id))
    private fun journal() = File(root, row().journalRelativePath).readBytes()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun drain() {
        idle()
        writer.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        writer.submit {}.get(20, TimeUnit.SECONDS)
        idle()
    }
    private fun dispatch() {
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(id, RecordingServiceController.requestedSessionId(intent))
        service.onStartCommand(intent, 0, ++startId)
        drain()
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        dbFile = File(temp.root, "location-isolation.db")
        db = openDb()
        tracks = PrivateTrackFiles(root, syncDirectory = {})
        photos = ActivityPhotoFiles(root, syncDirectory = {})
        val imports = GpxRepository(db, tracks, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            imports.importGpx(UUID.randomUUID().toString(), { raw.inputStream() }, name, CoordinateSystem.WGS84)
        }
        oldActivities = imports.history()
        oldTrackBytes = oldActivities.associate { it.asset.id to checkNotNull(tracks.storedFile(it.asset)).readBytes() }
        oldSummaries = oldActivities.associate { it.activity.summaryId to db.imports().summary(it.activity.summaryId) }
        val png = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
        }.toByteArray()
        val photoRepo = ActivityPhotoRepository(db, photos, clock)
        val attached = photoRepo.attachPhoto(oldActivities[0].activity.id, "image/png") { png.inputStream() }
        assertTrue(photoRepo.savePhotoCaption(attached.activityId, attached.id, null, "protected-old-photo"))
        oldPhoto = checkNotNull(db.imports().activityPhoto(attached.id))
        oldPhotoBytes = checkNotNull(photos.resolveVerified(oldPhoto)).readBytes()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        // Supply the file fixture and the shared shadow platform manager, not listener/sample state.
        field("database").set(service, db)
        field("sessions").set(service, ActiveSessionRepository(db, root, syncDirectory = {}))
        field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        mapLocations = MapLocationController(app)
        assertTrue(RecordingServiceController.start(app, id) is RecordingRequestResult.Queued)
        dispatch()
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertNotNull(recordingListener())
        assertNull(db.sessions().session(id)) // START does not invent a saved point or durable session.
        deliver(LocationManager.GPS_PROVIDER, 1)
        assertEquals(1L, row().durablePointCount)
    }

    @After fun cleanup() {
        if (::mapLocations.isInitialized) mapLocations.cancel()
        if (::service.isInitialized) service.onDestroy()
        if (::writer.isInitialized) assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        idle()
        if (::db.isInitialized) db.close()
    }

    private fun deliver(provider: String, number: Int) {
        // The actual service requests five-second intervals; these are controlled test times.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        val fix = Location(provider).apply {
            latitude = 30.0
            longitude = 120.0 + number / 10_000.0
            accuracy = 5f
            altitude = 100.0
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        shadowOf(manager).simulateLocation(fix)
        drain()
    }

    private fun assertOldDataAndExactActivityIds(newRecording: Boolean) {
        val history = GpxRepository(db, tracks, clock, ZoneOffset.UTC).history()
        val ids = oldActivities.map { it.activity.id }.toSet() + if (newRecording) setOf(id) else emptySet()
        assertEquals(ids.size, history.size)
        assertEquals(ids, history.map { it.activity.id }.toSet())
        assertEquals(oldActivities, history.filter { it.activity.id != id })
        oldActivities.forEach {
            assertEquals(it.activity, db.imports().activity(it.activity.id))
            assertEquals(it.asset, db.imports().asset(it.asset.id))
            assertEquals(oldSummaries.getValue(it.activity.summaryId), db.imports().summary(it.activity.summaryId))
            assertArrayEquals(oldTrackBytes.getValue(it.asset.id), checkNotNull(tracks.storedFile(it.asset)).readBytes())
        }
        assertEquals(listOf(oldPhoto), db.imports().activityPhotos(oldPhoto.activityId))
        assertArrayEquals(oldPhotoBytes, checkNotNull(photos.resolveVerified(oldPhoto)).readBytes())
        assertTrue(db.imports().pendingImports().isEmpty())
    }

    private fun finishAndReopen(expectedPoints: Long) {
        mapLocations.cancel()
        RecordingServiceController.finish(app, id)
        dispatch()
        assertEquals(RecordingStatus.COMPLETED, state().status)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(recordingListener())
        assertTrue(listeners().isEmpty())
        val completed = row()
        assertEquals("completed", completed.state)
        assertNull(completed.activeSlot)
        assertEquals(expectedPoints, completed.durablePointCount)
        val saved = GpxRepository(db, tracks, clock, ZoneOffset.UTC).history().single { it.activity.id == id }
        val raw = checkNotNull(tracks.storedFile(saved.asset)).readBytes()
        assertEquals(raw.size.toLong(), saved.asset.byteSize)
        assertEquals(sha256(raw), saved.asset.sha256)
        assertEquals(saved.asset.sha256, saved.summary.inputSha256)
        val parsed = GpxImporter().parse(raw.inputStream(), CoordinateSystem.WGS84).track
        assertEquals(expectedPoints.toInt(), parsed.pointCount)
        assertEquals(expectedPoints.toInt(), saved.summary.pointCount)
        val confirmedJournal = journal()
        assertOldDataAndExactActivityIds(true)
        db.close()
        db = openDb()
        assertEquals(completed, row())
        assertNull(db.sessions().active())
        assertArrayEquals(confirmedJournal, journal())
        assertArrayEquals(raw, checkNotNull(tracks.storedFile(saved.asset)).readBytes())
        assertEquals(saved.activity, db.imports().activity(id))
        assertOldDataAndExactActivityIds(true)
    }

    @Test fun mapNetworkFixAndCancelLeaveRecorderGpsListenerAndJournalUntouched() {
        val listener = checkNotNull(recordingListener())
        val before = row()
        val bytes = journal()
        mapLocations.request(results::add)
        assertTrue(listeners().contains(listener))
        deliver(LocationManager.NETWORK_PROVIDER, 100)
        assertTrue(results.isEmpty())
        assertEquals(before, row()) // The recorder subscribes only to GPS, not this map network fix.
        assertArrayEquals(bytes, journal())
        assertTrue(listeners().contains(listener))
        assertEquals(2, listeners().size)
        mapLocations.cancel()
        assertEquals(listOf(listener), listeners())
        mapLocations.request(results::add)
        mapLocations.cancel()
        assertEquals(listOf(listener), listeners())
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        deliver(LocationManager.GPS_PROVIDER, 2)
        assertEquals(0, results.size)
        assertEquals(2L, row().durablePointCount)
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertSame(listener, recordingListener())
        assertOldDataAndExactActivityIds(false)
        finishAndReopen(2)
    }

    @Test fun sharedGpsFixIsRecordedOnceWhileMapCompletionRemovesOnlyItsOwnListener() {
        val listener = checkNotNull(recordingListener())
        val before = row().durablePointCount
        mapLocations.request(results::add)
        deliver(LocationManager.GPS_PROVIDER, 2)
        assertTrue(results.isEmpty())
        assertEquals(before + 1, row().durablePointCount) // Normal service reception, not a map write.
        assertEquals(before + 1, row().durableSequence)
        assertEquals(2, listeners().size)
        assertSame(listener, recordingListener())
        deliver(LocationManager.GPS_PROVIDER, 3)
        assertTrue(results.single() is MapLocationResult.Found)
        assertEquals(listOf(listener), listeners())
        assertEquals(1, results.size)
        assertEquals(before + 2, row().durablePointCount)
        assertOldDataAndExactActivityIds(false)
        finishAndReopen(3)
    }

    @Test fun pausedRecorderDoesNotSaveMapGpsFixAndActualFinishPreservesOldFiles() {
        RecordingServiceController.pause(app, id)
        dispatch()
        assertEquals(RecordingStatus.PAUSED, state().status)
        assertNull(recordingListener())
        assertFalse(field("acceptingLocations").getBoolean(service))
        val paused = row()
        val bytes = journal()
        mapLocations.request(results::add)
        deliver(LocationManager.GPS_PROVIDER, 100)
        assertTrue(results.isEmpty())
        deliver(LocationManager.GPS_PROVIDER, 101)
        assertTrue(results.single() is MapLocationResult.Found)
        assertTrue(listeners().isEmpty())
        assertEquals(paused, row())
        assertArrayEquals(bytes, journal())
        assertEquals(RecordingStatus.PAUSED, state().status)
        assertOldDataAndExactActivityIds(false)
        finishAndReopen(1)
    }
}
