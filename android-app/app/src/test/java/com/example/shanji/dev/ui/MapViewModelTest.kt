package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.TrackOutline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapViewModelTest {
    @Test fun checkpointReloadPauseAndResumeKeepBothMapViewportsUntilExplicitFit() {
        val start = com.example.shanji.dev.domain.track.Wgs84Coordinate(23.0, 113.0)
        val near = com.example.shanji.dev.domain.track.Wgs84Coordinate(23.0001, 113.0001)
        val far = com.example.shanji.dev.domain.track.Wgs84Coordinate(23.01, 113.01)
        val firstTrack = MapDisplayTrack(listOf(listOf(start, near)), 2, 2)
        val resumedTrack = MapDisplayTrack(listOf(listOf(start, near), listOf(far)), 3, 3)
        val base = MapScreenState(routeCameraRequestId = 42)
        val viewport = com.example.shanji.dev.domain.track.LocalRecordingViewport()
        var recording = RecordUiState(phase = RecordPhase.RECORDING, activeSessionId = "current",
            checkpoint = DurableRecordCheckpoint(2, 2, 0),
            savedTrackSketch = SavedTrackSketch("current", 2, 2, SavedTrackSketchStatus.AVAILABLE,
                displayTrack = firstTrack))
        var mapped = mapStateForCurrentRecording(base, recording)
        val initial = viewport.update(mapped.displayTrack!!)!!
        val originalPosition = initial.project(start)
        // The surface already consumed the explicit source-switch camera request.
        val consumedId = base.routeCameraRequestId
        val states = listOf(
            recording.copy(phase = RecordPhase.PAUSED),
            recording.copy(checkpoint = DurableRecordCheckpoint(3, 3, 0)), // old sketch is stale
            recording.copy(checkpoint = DurableRecordCheckpoint(3, 3, 0),
                savedTrackSketch = SavedTrackSketch("current", 3, 3, SavedTrackSketchStatus.AVAILABLE,
                    displayTrack = resumedTrack)),
        )
        states.forEachIndexed { index, state ->
            val next = mapStateForCurrentRecording(base, state)
            assertEquals(consumedId, next.routeCameraRequestId)
            val decision = com.example.shanji.dev.ui.map.mapCameraRenderDecision(
                mapped.displayTrack != next.displayTrack, false, false,
                next.displayTrack != null, false, next.routeCameraRequestId, next.locationRequestId, consumedId)
            assertEquals(com.example.shanji.dev.ui.map.MapCameraIntent.NONE, decision.intent)
            if (index == 1) {
                assertTrue(next.loadingTrack)
                assertNull(next.displayTrack) // stale geometry is not reused during the read
            }
            next.displayTrack?.let {
                org.junit.Assert.assertSame(initial, viewport.update(it))
                assertEquals(originalPosition, viewport.update(it)!!.project(start))
            }
            mapped = next
        }
        assertNull(initial.project(far))
        val fitted = viewport.fit(mapped.displayTrack!!)!!
        org.junit.Assert.assertNotSame(initial, fitted)
        org.junit.Assert.assertNotNull(fitted.project(far))
        org.junit.Assert.assertSame(fitted, viewport.update(resumedTrack))
    }

    @Test fun successfulOutlineOnlyLoadUsesLocalFallbackEvenWithSdkReady() {
        val outline = TrackOutline(emptyList(), 2_002, 2_002)
        val selected = MapScreenState(hasKey = true, consentAccepted = true, mapReady = true,
            selectedActivityId = "many-segments", loadingTrack = true)
        val loaded = applyMapTrackLoadResult(selected, true, Result.success(null), outline)
        assertEquals(outline, loaded.trackOutline)
        assertNull(loaded.displayTrack)
        assertNull(loaded.trackError)
        assertFalse(loaded.loadingTrack)
        assertTrue(shouldShowLocalMapOutline(loaded, false))
        assertEquals(selected, applyMapTrackLoadResult(selected, false, Result.success(null), outline))
    }

    @Test fun queuedCameraUpdatesOnlyApplyForLatestRenderAndAreInvalidatedByClearOrRelease() {
        val gate = MapTrackLoadGate()
        val applied = mutableListOf<String>()
        fun queuedRender(name: String): () -> Unit {
            val token = gate.begin()
            return { if (gate.isCurrent(token)) applied.add(name) }
        }
        val old = queuedRender("old")
        val latest = queuedRender("latest")
        latest()
        old()
        assertEquals(listOf("latest"), applied)
        val beforeClear = queuedRender("before-clear")
        gate.begin() // Empty render clears the track without scheduling a new camera.
        beforeClear()
        val beforeRelease = queuedRender("before-release")
        gate.begin() // Host destruction invalidates posted work.
        beforeRelease()
        assertEquals(listOf("latest"), applied)
    }

    private fun currentRecording(): RecordUiState {
        val outline = TrackOutline(emptyList(), 2, 0)
        val display = MapDisplayTrack(emptyList(), 2, 0)
        return RecordUiState(phase = RecordPhase.RECORDING, activeSessionId = "current",
            checkpoint = DurableRecordCheckpoint(2, 2, 0),
            savedTrackSketch = SavedTrackSketch("current", 2, 2, SavedTrackSketchStatus.AVAILABLE,
                outline = outline, displayTrack = display))
    }

    @Test fun currentAndPausedTrackUseOnlyTheMatchingSavedCheckpoint() {
        val recording = currentRecording()
        for (phase in listOf(RecordPhase.RECORDING, RecordPhase.PAUSED)) {
            val mapped = mapStateForCurrentRecording(MapScreenState(), recording.copy(phase = phase))
            assertEquals(recording.savedTrackSketch!!.outline, mapped.trackOutline)
            assertEquals(recording.savedTrackSketch.displayTrack, mapped.displayTrack)
            assertFalse(mapped.loadingTrack)
            assertFalse(canInitializeMapSdk(mapped))
            assertNull(mapped.selectedActivityId)
        }
    }

    @Test fun staleCheckpointCannotShowCurrentOrPreviouslySelectedRoute() {
        val current = currentRecording()
        val base = MapScreenState(selectedActivityId = "history",
            displayTrack = MapDisplayTrack(emptyList(), 3, 0), trackOutline = TrackOutline(emptyList(), 3, 0))
        val mismatches = listOf(
            current.copy(activeSessionId = "different"),
            current.copy(checkpoint = DurableRecordCheckpoint(3, 2, 0)),
            current.copy(checkpoint = DurableRecordCheckpoint(2, 3, 0)),
        )
        mismatches.forEach {
            val mapped = mapStateForCurrentRecording(base, it)
            assertTrue(mapped.loadingTrack)
            assertNull(mapped.displayTrack)
            assertNull(mapped.trackOutline)
            assertNull(mapped.selectedActivityId)
        }
    }

    @Test fun endingOrLosingCurrentSessionClearsItsPresentation() {
        val current = currentRecording()
        listOf(RecordPhase.COMPLETED, RecordPhase.EMPTY_STOPPED, RecordPhase.IDLE).forEach {
            val mapped = mapStateForCurrentRecording(MapScreenState(), current.copy(phase = it))
            assertNull(mapped.displayTrack)
            assertNull(mapped.trackOutline)
            assertFalse(mapped.loadingTrack)
        }
        assertNull(mapStateForCurrentRecording(MapScreenState(), current.copy(activeSessionId = null)).displayTrack)
    }

    @Test fun unavailableSnapshotNeverFallsBackToOldRouteAndEmptyWaitDoesNotSpin() {
        val current = currentRecording()
        val unavailable = current.copy(savedTrackSketch = SavedTrackSketch("current", 2, 2,
            SavedTrackSketchStatus.UNAVAILABLE, message = "读取失败"))
        val mapped = mapStateForCurrentRecording(MapScreenState(), unavailable)
        assertNull(mapped.displayTrack)
        assertNull(mapped.trackOutline)
        assertEquals("读取失败", mapped.trackError)
        val waiting = mapStateForCurrentRecording(MapScreenState(), current.copy(
            phase = RecordPhase.WAITING_FOR_FIRST_FIX, checkpoint = DurableRecordCheckpoint(0, 0, null),
            savedTrackSketch = null))
        assertFalse(waiting.loadingTrack)
        assertNull(waiting.displayTrack)
    }

    @Test
    fun localOutlineIsAvailableWithoutKeyConsentOrWorkingSdk() {
        val states = listOf(
            MapScreenState(),
            MapScreenState(hasKey = true),
            MapScreenState(hasKey = true, consentAccepted = true, mapInitializing = true),
            MapScreenState(hasKey = true, consentAccepted = true, sdkError = true),
        )
        states.forEach { assertTrue(shouldShowLocalMapOutline(it, false)) }
        val ready = MapScreenState(hasKey = true, consentAccepted = true, mapReady = true)
        assertFalse(shouldShowLocalMapOutline(ready, false))
        assertTrue(shouldShowLocalMapOutline(ready, true))
    }

    @Test
    fun verifiedLocalOutlineLoadsWithoutEnablingSdkAndFailureClearsIt() {
        val outline = TrackOutline(emptyList(), 0, 0)
        val selected = MapScreenState(selectedActivityId = "local", loadingTrack = true)
        val loaded = applyMapTrackLoadResult(
            selected, true, Result.success(MapDisplayTrack(emptyList(), 0, 0)), outline,
        )
        assertEquals(outline, loaded.trackOutline)
        assertFalse(loaded.loadingTrack)
        assertFalse(canInitializeMapSdk(loaded))
        val failed = applyMapTrackLoadResult(loaded, true, Result.failure(IllegalStateException()), outline)
        assertNull(failed.trackOutline)
        assertNull(failed.displayTrack)
        assertEquals(MAP_TRACK_FAILURE_MESSAGE, failed.trackError)
        assertNull(withdrawMapConsentState(loaded).trackOutline)
    }

    @Test
    fun staleReadCannotPublishItsLocalOutline() {
        val current = MapScreenState(selectedActivityId = "new", loadingTrack = true)
        val result = applyMapTrackLoadResult(
            current, false, Result.success(MapDisplayTrack(emptyList(), 1, 1)),
            TrackOutline(emptyList(), 1, 1),
        )
        assertEquals(current, result)
    }

    @Test
    fun keyAndConsentGateSdkAndMapSurface() {
        val noKey = MapScreenState(hasKey = false, consentAccepted = true, mapReady = true)
        assertFalse(canInitializeMapSdk(noKey))
        assertEquals(MapAccessMode.KEY_MISSING, mapAccessMode(noKey))

        val needsConsent = MapScreenState(hasKey = true, consentAccepted = false, mapReady = false)
        assertFalse(canInitializeMapSdk(needsConsent))
        assertEquals(MapAccessMode.CONSENT_REQUIRED, mapAccessMode(needsConsent))

        val accepted = acceptMapConsentState(needsConsent)
        assertTrue(canInitializeMapSdk(accepted))
        assertFalse(canInitializeMapSdk(accepted.copy(hasKey = false)))
        assertEquals(MapAccessMode.INITIALIZING, mapAccessMode(accepted))
        assertEquals(MapAccessMode.READY, mapAccessMode(accepted.copy(mapReady = true)))
        assertEquals(MapAccessMode.SDK_ERROR, mapAccessMode(accepted.copy(sdkError = true)))
    }

    @Test
    fun deferringConsentKeepsSdkDisabledAndReviewDoesNotGrantConsent() {
        val unaccepted = MapScreenState(hasKey = true)
        val deferred = unaccepted.copy(consentDeferred = true)
        assertFalse(canInitializeMapSdk(deferred))
        assertEquals(MapAccessMode.CONSENT_REQUIRED, mapAccessMode(deferred))
        assertFalse(deferred.consentAccepted)
    }

    @Test
    fun withdrawingConsentHidesMapAndClearsSelectedPresentationTrack() {
        val withTrack = MapScreenState(
            hasKey = true,
            consentAccepted = true,
            mapReady = true,
            selectedActivityId = "activity-1",
            displayTrack = MapDisplayTrack(listOf(emptyList()), sourcePointCount = 2, displayPointCount = 0),
        )

        val withdrawn = withdrawMapConsentState(withTrack)

        assertFalse(withdrawn.consentAccepted)
        assertFalse(withdrawn.mapReady)
        assertNull(withdrawn.selectedActivityId)
        assertNull(withdrawn.displayTrack)
        assertEquals(MapAccessMode.CONSENT_REQUIRED, mapAccessMode(withdrawn))
    }

    @Test
    fun trackLoadFailureIsExplicitAndLeavesSelectionAvailableForRetry() {
        val loading = MapScreenState(
            hasKey = true,
            consentAccepted = true,
            mapReady = true,
            selectedActivityId = "activity-1",
            loadingTrack = true,
        )

        val failed = applyMapTrackLoadResult(loading, requestIsCurrent = true, Result.failure(IllegalStateException()))

        assertFalse(failed.loadingTrack)
        assertEquals("activity-1", failed.selectedActivityId)
        assertEquals(MAP_TRACK_FAILURE_MESSAGE, failed.trackError)
        assertNull(failed.displayTrack)
    }

    @Test
    fun oldTrackReadCannotReplaceNewSelectionOrItsState() {
        val gate = MapTrackLoadGate()
        val oldRequest = gate.begin()
        gate.begin()
        val current = MapScreenState(
            hasKey = true,
            consentAccepted = true,
            mapReady = true,
            selectedActivityId = "new-activity",
            loadingTrack = true,
        )

        val result = applyMapTrackLoadResult(
            current,
            requestIsCurrent = gate.isCurrent(oldRequest),
            Result.success(MapDisplayTrack(emptyList(), sourcePointCount = 3, displayPointCount = 2)),
        )

        assertEquals(current, result)
        assertFalse(gate.isCurrent(oldRequest))
    }
}
