package com.example.shanji.dev.ui

import android.os.Looper
import android.os.Handler
import android.os.SystemClock
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.example.shanji.dev.domain.track.NormalizedTrackPoint
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.domain.track.TrackOutlineSegment
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class RecordScrollStabilityTest {
    private lateinit var frameClock: BroadcastFrameClock
    private lateinit var recomposer: Recomposer
    private lateinit var recomposerJob: Job
    @Test fun retainedPreviewCannotCrossSessionOrShowFutureOrUnconfirmedPoints() {
        val previous = SavedTrackSketch("a", 2, 2, SavedTrackSketchStatus.AVAILABLE,
            outline = outline, segmentCount = 1)
        assertSame(previous, confirmedPreviewForRefresh(previous, "a", 3, 3))
        assertNull(confirmedPreviewForRefresh(previous, "b", 3, 3))
        assertNull(confirmedPreviewForRefresh(previous, "a", 1, 3))
        assertNull(confirmedPreviewForRefresh(previous, "a", 3, 1))
        assertNull(confirmedPreviewForRefresh(previous, "a", 0, 0))
        assertNull(confirmedPreviewForRefresh(SavedTrackSketch("a", 2, 2,
            SavedTrackSketchStatus.LOADING), "a", 3, 3))
        assertNull(confirmedPreviewForRefresh(null, "a", 3, 3))
    }

    @Test fun refreshDoesNotRemoveAndRecreateAnAlreadyConfirmedOutline() {
        val sketch = mutableStateOf(SavedTrackSketch("a", 2, 2,
            SavedTrackSketchStatus.AVAILABLE, outline = outline, segmentCount = 1))
        val checkpoint = mutableStateOf(2L)
        var created = 0
        var disposed = 0
        var rendered = ""
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            controller.get().setContent(parent = recomposer) {
                com.example.shanji.dev.ui.theme.ShanjiTheme(com.example.shanji.dev.data.AppTheme.LIGHT) {
                    val revision = "${checkpoint.value}:${sketch.value.status}"
                    SideEffect { rendered = revision }
                    SavedTrackSketchCard("a", checkpoint.value, checkpoint.value, sketch.value,
                        loadingIndicator = { Spacer(Modifier.size(40.dp)) },
                        previewContent = { snapshot ->
                            // The online preview must receive the retained confirmed snapshot,
                            // not the loading checkpoint without display coordinates.
                            assertEquals(SavedTrackSketchStatus.AVAILABLE, snapshot.status)
                            assertEquals("a", snapshot.sessionId)
                            DisposableEffect(Unit) { created++; onDispose { disposed++ } }
                            TrackOutlineCanvas(checkNotNull(snapshot.outline))
                        })
                }
            }
            val view = controller.get().window.decorView
            settle(view)
            assertEquals("2:AVAILABLE", rendered)
            assertEquals(1, created)
            checkpoint.value = 3L
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.LOADING)
            settle(view)
            assertEquals("3:LOADING", rendered)
            assertEquals("Confirmed outline must remain mounted during ordinary refresh", 0, disposed)
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.AVAILABLE,
                outline = outline, segmentCount = 1)
            settle(view)
            assertEquals("3:AVAILABLE", rendered)
            assertEquals(1, created)
            assertEquals(0, disposed)
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.UNAVAILABLE,
                message = "无法安全读取新检查点")
            settle(view)
            assertEquals("3:UNAVAILABLE", rendered)
            assertEquals("Read failures must not silently retain the previous preview", 1, disposed)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun checkpointReloadKeepsTheVisiblePreviewCardHeight() {
        val sketch = mutableStateOf(SavedTrackSketch("a", 2, 2,
            SavedTrackSketchStatus.AVAILABLE, outline = outline, segmentCount = 1))
        val checkpoint = mutableStateOf(2L)
        var cardHeight = 0
        var rendered = ""
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            controller.get().setContent(parent = recomposer) {
                com.example.shanji.dev.ui.theme.ShanjiTheme(com.example.shanji.dev.data.AppTheme.LIGHT) {
                    val revision = "${checkpoint.value}:${sketch.value.status}"
                    SideEffect { rendered = revision }
                    SavedTrackSketchCard("a", checkpoint.value, checkpoint.value, sketch.value,
                        loadingIndicator = { Spacer(Modifier.size(40.dp)) },
                        modifier = Modifier.onGloballyPositioned { cardHeight = it.size.height })
                }
            }
            val view = controller.get().window.decorView
            settle(view)
            assertEquals("2:AVAILABLE", rendered)
            val availableHeight = cardHeight
            assertTrue(availableHeight > 0)
            checkpoint.value = 3L
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.LOADING)
            settle(view)
            assertEquals("3:LOADING", rendered)
            assertEquals("The visible card must not collapse while its new checkpoint is read",
                availableHeight, cardHeight)
        } finally { controller.pause().stop().destroy() }
    }

    @After fun drainDisposedCompositionWork() {
        try {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
        } finally {
            recomposer.cancel()
            recomposerJob.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun shorterSampleStatusAfterNewPointDoesNotClampTheWholeRecordPageScroll() {
        val initial = RecordUiState(phase = RecordPhase.RECORDING, activeSessionId = "a",
            checkpoint = DurableRecordCheckpoint(2, 2, 0),
            sampleQualityMessage = sampleRejectionMessage("horizontal_accuracy"),
            savedTrackSketch = SavedTrackSketch("a", 2, 2, SavedTrackSketchStatus.AVAILABLE,
                outline = outline, segmentCount = 1))
        val checkpointCount = mutableStateOf(2L)
        val scroll = ScrollState(0)
        var renderedCount = 0L
        // Keep the page STARTED: this layout test drives checkpoints itself and
        // must not run the screen's independent one-second foreground age timer.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().pause()
        try {
            controller.get().setContent(parent = recomposer) {
                com.example.shanji.dev.ui.theme.ShanjiTheme(com.example.shanji.dev.data.AppTheme.LIGHT) {
                    val count = checkpointCount.value
                    val currentState = if (count == 2L) initial else initial.copy(
                        checkpoint = DurableRecordCheckpoint(count, count, 0),
                        latestHorizontalAccuracyM = 4.0, lastSampleIntervalMs = 5_000,
                        sampleQualityMessage = null,
                        savedTrackSketch = initial.savedTrackSketch!!.copy(durableSequence = count, savedPointCount = count))
                    SideEffect { renderedCount = count }
                    Box(Modifier.height(240.dp).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                            RecordScreen(currentState, onAction = {})
                        }
                    }
                }
            }
            val view = controller.get().window.decorView
            settle(view)
            scroll.dispatchRawDelta(scroll.maxValue.toFloat())
            settle(view)
            val position = scroll.value
            assertTrue(position > 0)
            val maximum = scroll.maxValue
            checkpointCount.value = 3L
            settle(view)
            assertEquals(3L, renderedCount)
            assertEquals("New point with shorter status must not clamp the page scroll", position, scroll.value)
            assertTrue("The page must retain its previously occupied height", scroll.maxValue >= maximum)
        } finally { controller.stop().destroy() }
    }

    @Before fun configureFrameClock() {
        // Robolectric replaces Android loopers between tests; Compose's cached default
        // dispatcher can still reference a previous test's Choreographer. Use a fresh
        // dispatcher and explicitly driven frame clock for this layout-only harness.
        frameClock = BroadcastFrameClock()
        val dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher()
        val context = dispatcher + frameClock
        recomposer = Recomposer(context)
        recomposerJob = CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    private val outline = TrackOutline(listOf(TrackOutlineSegment(listOf(
        NormalizedTrackPoint(0.1f, 0.2f), NormalizedTrackPoint(0.8f, 0.9f),
    ))), sourcePointCount = 2, displayPointCount = 2)

    @Test fun checkpointReadsPreserveScrollAndANewSessionResetsItsReservedSpace() {
        val sketch = mutableStateOf(SavedTrackSketch("a", 2, 2,
            SavedTrackSketchStatus.AVAILABLE, outline = outline, segmentCount = 1))
        val checkpoint = mutableStateOf(2L)
        val scroll = ScrollState(0)
        var rendered: String? = null
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            controller.get().setContent(parent = recomposer) {
                com.example.shanji.dev.ui.theme.ShanjiTheme(com.example.shanji.dev.data.AppTheme.LIGHT) {
                    val renderedState = "${sketch.value.sessionId}:${checkpoint.value}:${sketch.value.status}"
                    SideEffect { rendered = renderedState }
                    Box(Modifier.height(240.dp).fillMaxWidth()) {
                    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                        Spacer(Modifier.height(100.dp))
                        SavedTrackSketchCard(sketch.value.sessionId, checkpoint.value,
                            checkpoint.value, sketch.value,
                            // Keep the production card/layout; this test does not exercise rotation.
                            loadingIndicator = { Spacer(Modifier.size(40.dp)) })
                    }
                    }
                }
            }
            val view = controller.get().window.decorView
            settle(view)
            assertEquals("a:2:AVAILABLE", rendered)
            assertTrue("Available preview must create a scrollable page", scroll.maxValue > 0)
            scroll.dispatchRawDelta(scroll.maxValue.toFloat())
            settle(view)
            val position = scroll.value
            val viewport = scroll.viewportSize
            val maximum = scroll.maxValue
            checkpoint.value = 3L
            // The old checkpoint must remain hidden even before the reader publishes LOADING.
            settle(view)
            assertEquals("a:3:AVAILABLE", rendered)
            assertEquals("The test viewport must remain fixed", viewport, scroll.viewportSize)
            assertEquals(position, scroll.value)
            assertTrue(scroll.maxValue >= maximum)
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.LOADING)
            settle(view)
            assertEquals("a:3:LOADING", rendered)
            assertEquals("The test viewport must remain fixed", viewport, scroll.viewportSize)
            assertEquals(position, scroll.value)
            assertTrue(scroll.maxValue >= maximum)
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.UNAVAILABLE,
                message = "暂时无法安全读取已保存轨迹")
            settle(view)
            assertEquals("a:3:UNAVAILABLE", rendered)
            assertEquals("The test viewport must remain fixed", viewport, scroll.viewportSize)
            assertEquals(position, scroll.value)
            assertTrue(scroll.maxValue >= maximum)
            sketch.value = SavedTrackSketch("a", 3, 3, SavedTrackSketchStatus.AVAILABLE,
                outline = outline, segmentCount = 1)
            settle(view)
            assertEquals("a:3:AVAILABLE", rendered)
            assertEquals("The test viewport must remain fixed", viewport, scroll.viewportSize)
            assertEquals(position, scroll.value)

            // A new recording replaces the session in this same screen/composition.
            val oldMaximum = scroll.maxValue
            checkpoint.value = 0L
            sketch.value = SavedTrackSketch("b", 0, 0, SavedTrackSketchStatus.EMPTY)
            settle(view)
            assertEquals("The replacement session must actually be composed", "b:0:EMPTY", rendered)
            assertEquals(viewport, scroll.viewportSize)
            assertTrue("oldMax=$oldMaximum newMax=${scroll.maxValue} viewport=${scroll.viewportSize} rendered=$rendered",
                scroll.maxValue < oldMaximum)
        } finally { controller.pause().stop().destroy() }
    }

    private fun settle(view: View) {
        repeat(8) {
            Snapshot.sendApplyNotifications()
            view.requestLayout()
            shadowOf(Looper.getMainLooper()).idle()
            frameClock.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            // Respect the Robolectric window dimensions instead of alternating a forced 320px
            // viewport with its normal traversal. The scroll viewport is fixed in Compose.
            val width = view.width.takeIf { it > 0 } ?: 480
            val height = view.height.takeIf { it > 0 } ?: 800
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            // Compose processes pending owner measure/layout work while drawing as well.
            view.draw(Canvas())
        }
    }
}
