package com.example.shanji.dev.ui

import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.ui.map.*
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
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

/** Real VM/executor and verified synthetic GPX repository, with a barrier around reads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapHistoryLatestLoadTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var repository: GpxRepository
    private lateinit var activities: List<SavedActivity>
    private lateinit var model: MapViewModel
    private lateinit var executor: ExecutorService
    private val store = ViewModelStore()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val reads = Collections.synchronizedList(mutableListOf<String>())

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, ImportDatabase::class.java).allowMainThreadQueries().build()
        repository = GpxRepository(db, PrivateTrackFiles(temp.newFolder("tracks"), syncDirectory = {}))
        val ids = listOf("single_point.gpx", "normal_multitrack_multisegment.gpx", "missing_elevation.gpx").map { name ->
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, name,
                CoordinateSystem.WGS84).activityId
        }
        activities = ids.map { id -> repository.history().single { it.activity.id == id } }
    }

    private fun create(reader: (SavedActivity) -> SavedTrackLoadResult) {
        model = MapViewModel(RuntimeEnvironment.getApplication(), FakeSource(), MapScreenState(), reader)
        store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(model) as ExecutorService
    }

    private fun blockingReader(failFirst: Boolean = false): (SavedActivity) -> SavedTrackLoadResult = { activity ->
        reads += activity.activity.id
        if (activity.activity.id == activities[0].activity.id) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            if (failFirst) throw IllegalStateException("synthetic-read-failure")
        }
        repository.loadTrack(activity)
    }

    private fun startBlockedRead(failFirst: Boolean = false) {
        create(blockingReader(failFirst))
        model.selectActivity(activities[0])
        assertTrue(entered.await(10, TimeUnit.SECONDS))
    }

    private fun drain() {
        executor.submit {}.get(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun cleanup() {
        release.countDown(); store.clear()
        if (::executor.isInitialized) assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle(); db.close()
    }

    @Test fun runningReadSkipsIntermediateSelectionsAndLatestVerifiedRouteWins() {
        startBlockedRead()
        model.selectActivity(activities[1]); model.selectActivity(activities[2])
        release.countDown(); drain()
        assertEquals(listOf(activities[0].activity.id, activities[2].activity.id), reads.toList())
        assertEquals(activities[2].activity.id, model.state.selectedActivityId)
        assertFalse(model.state.loadingTrack)
        assertNull(model.state.trackError)
        val track = (repository.loadTrack(activities[2]) as SavedTrackLoadResult.Loaded).track
        assertEquals(track.segments.flatMap { it.points.map { point -> point.coordinate } },
            model.state.displayTrack!!.segments.flatten())
    }

    @Test fun oneHundredQueuedSelectionsReadOnlyTheLatestBeforeWorkerStarts() {
        create { activity -> reads += activity.activity.id; repository.loadTrack(activity) }
        executor.execute { entered.countDown(); release.await() }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        repeat(100) { model.selectActivity(activities[it % 3]) }
        release.countDown(); drain()
        assertEquals(listOf(activities[0].activity.id), reads.toList())
        assertEquals(activities[0].activity.id, model.state.selectedActivityId)
        assertFalse(model.state.loadingTrack)
    }

    @Test fun clearingSelectionDiscardsPendingAndIgnoresLateRunningResult() {
        startBlockedRead()
        model.selectActivity(activities[1]); model.selectActivity(null)
        val cleared = model.state
        release.countDown(); drain()
        assertEquals(listOf(activities[0].activity.id), reads.toList())
        assertSame(cleared, model.state)
        assertNull(model.state.displayTrack)
        assertFalse(model.state.loadingTrack)
    }

    @Test fun withdrawingConsentDiscardsPendingAndDoesNotRestoreLateRoute() {
        startBlockedRead()
        model.selectActivity(activities[1]); model.withdrawConsent()
        val withdrawn = model.state
        release.countDown(); drain()
        assertEquals(listOf(activities[0].activity.id), reads.toList())
        assertSame(withdrawn, model.state)
        assertNull(model.state.selectedActivityId)
        assertNull(model.state.displayTrack)
    }

    @Test fun oldFailureCannotReplaceNewSuccessAndCurrentFailureCanBeRetried() {
        startBlockedRead(failFirst = true)
        model.selectActivity(activities[2]); release.countDown(); drain()
        assertEquals(activities[2].activity.id, model.state.selectedActivityId)
        assertNotNull(model.state.displayTrack)
        assertNull(model.state.trackError)
        model.selectActivity(activities[0]); drain()
        assertEquals(MAP_TRACK_FAILURE_MESSAGE, model.state.trackError)
        assertFalse(model.state.loadingTrack)
        model.selectActivity(activities[2]); drain()
        assertNotNull(model.state.displayTrack)
        assertNull(model.state.trackError)
    }

    @Test fun closingBeforeWorkerStartsDiscardsQueuedReadAndRejectsFurtherSelections() {
        create { activity -> reads += activity.activity.id; repository.loadTrack(activity) }
        executor.execute { entered.countDown(); release.await() }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        model.selectActivity(activities[0]); store.clear()
        val closedState = model.state
        release.countDown()
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        model.selectActivity(activities[2]); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(reads.isEmpty())
        assertSame(closedState, model.state)
    }

    @Test fun closingBeforeMainPostDoesNotApplyAlreadyReadRoute() {
        create { activity -> reads += activity.activity.id; repository.loadTrack(activity) }
        model.selectActivity(activities[0])
        executor.submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(model.state.loadingTrack) // Main looper is paused; actual result is queued.
        store.clear(); val closedState = model.state
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(closedState, model.state)
        assertNull(model.state.displayTrack)
    }

    @Test fun rejectedExecutorShowsReadErrorInsteadOfThrowingOrSpinning() {
        create { activity -> reads += activity.activity.id; repository.loadTrack(activity) }
        executor.shutdown()
        model.selectActivity(activities[0])
        assertFalse(model.state.loadingTrack)
        assertEquals(MAP_TRACK_FAILURE_MESSAGE, model.state.trackError)
        assertEquals(activities[0].activity.id, model.state.selectedActivityId)
        assertTrue(reads.isEmpty())
    }

    @Test fun switchingPresentationSourceKeepsSelectedHistoricalReadAvailable() {
        startBlockedRead()
        model.selectActivity(activities[2])
        val intent = model.state.routeCameraRequestId
        model.onTrackSourceChanged()
        assertTrue(model.state.routeCameraRequestId > intent)
        release.countDown(); drain()
        assertEquals(listOf(activities[0].activity.id, activities[2].activity.id), reads.toList())
        assertEquals(activities[2].activity.id, model.state.selectedActivityId)
        assertFalse(model.state.loadingTrack)
        assertNotNull(model.state.displayTrack)
    }

    @Test fun alreadyPostedOldResultCannotEndNewSelectionLoading() {
        create { activity ->
            reads += activity.activity.id
            if (activity.activity.id == activities[2].activity.id) {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            }
            repository.loadTrack(activity)
        }
        model.selectActivity(activities[0]); executor.submit {}.get(10, TimeUnit.SECONDS)
        model.selectActivity(activities[2]); assertTrue(entered.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(activities[2].activity.id, model.state.selectedActivityId)
        assertTrue(model.state.loadingTrack)
        assertNull(model.state.displayTrack)
        release.countDown(); drain()
        assertFalse(model.state.loadingTrack)
        assertNotNull(model.state.displayTrack)
    }

    private class FakeSource : MapLocationSource {
        override fun access() = MapLocationAccess(true, false, true)
        override fun request(callback: (MapLocationResult) -> Unit) = Unit
        override fun cancel() = Unit
    }
}
