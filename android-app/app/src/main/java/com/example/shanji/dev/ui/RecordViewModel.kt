package com.example.shanji.dev.ui

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.data.ActiveSessionRepository
import com.example.shanji.dev.data.ConfirmedProgressSnapshotResult
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.recording.RecordingRequestResult
import com.example.shanji.dev.recording.RecoveryCommandRequest
import com.example.shanji.dev.recording.RecordingServiceController
import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import com.example.shanji.dev.recording.validReadyReceipt
import com.example.shanji.dev.FieldTrialConfiguration
import com.example.shanji.dev.domain.track.RecordedTrackProjector
import java.util.concurrent.Executors
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class RecordViewModel internal constructor(application: Application,
    private val progressReader: ((SavedTrackCheckpointKey) -> ConfirmedProgressSnapshotResult)?,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, null)
    internal constructor(application: Application,
        progressReader: ((SavedTrackCheckpointKey) -> ConfirmedProgressSnapshotResult)?,
        stateReceiptClock: () -> Long,
    ) : this(application, progressReader) { this.stateReceiptClock = stateReceiptClock }

    private var stateReceiptClock: () -> Long = { android.os.SystemClock.elapsedRealtimeNanos() }
    var state by mutableStateOf(RecordUiState())
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var sessionId: String? = null
    private var observer: Closeable? = null
    private var recoveryObserver: Closeable? = null
    private var observerEpoch = 0L
    private var latestRecoveryRequestId: String? = null
    private var pendingRecoveryAction: RecoveryAction? = null
    private val sketchExecutor = Executors.newSingleThreadExecutor()
    private val latestSketchWork = LatestTaskRunner(sketchExecutor)
    private val sketchClosed = AtomicBoolean(false)
    private var activeSessionRepository: ActiveSessionRepository? = null
    private var requestedSketchCheckpoint: SavedTrackCheckpointKey? = null
    private val sketchReadGeneration = AtomicLong(0L)
    private val recoveryTimeout = Runnable {
        val hadPendingRequest = latestRecoveryRequestId != null
        latestRecoveryRequestId = null
        pendingRecoveryAction = null
        if (hadPendingRequest && state.recoveryCheckPending) {
            state = state.copy(
                recoveryCheckPending = false,
                recoveryRequestMessage = "暂未收到操作结果。可以重新检查已保存记录。",
            )
        }
    }

    fun observeWhileVisible(context: Context) {
        if (sketchClosed.get() || observer != null) return
        val epoch = ++observerEpoch
        // The receipt listener must be registered before an inspect command can be submitted.
        recoveryObserver = RecordingServiceController.observeRecoveryInspection(context) { requestId, inspection ->
            mainHandler.post {
                if (!sketchClosed.get() && observerEpoch == epoch) receiveRecoveryInspection(requestId, inspection)
            }
        }
        observer = RecordingServiceController.observe(context) { serviceState ->
            mainHandler.post {
                if (!sketchClosed.get() && observerEpoch == epoch) receive(serviceState)
            }
        }
        // Register first so the service snapshot cannot race past the receiver.
        RecordingServiceController.refresh(context, sessionId)
    }

    fun stopObserving() {
        if (sketchClosed.get()) return
        releaseObservers()
        state = state.copy(recoveryCheckPending = false, recoveryInspection = null)
    }

    private fun releaseObservers() {
        observerEpoch++
        observer?.close()
        observer = null
        recoveryObserver?.close()
        recoveryObserver = null
        latestRecoveryRequestId = null
        pendingRecoveryAction = null
        mainHandler.removeCallbacks(recoveryTimeout)
    }

    fun refreshAccess(locationAccess: LocationAccess, notificationAccess: NotificationAccess) {
        if (sketchClosed.get()) return
        state = state.copy(
            controllerAvailable = true,
            locationAccess = locationAccess,
            notificationAccess = notificationAccess,
            recoveryRequestAction = if (locationAccess in setOf(LocationAccess.PRECISE, LocationAccess.APPROXIMATE)) {
                null
            } else state.recoveryRequestAction,
        )
    }

    fun reconcileLocationAccess(context: Context, fineGranted: Boolean, coarseGranted: Boolean): Boolean =
        !sketchClosed.get() && RecordingServiceController.reconcileLocationAccess(context, fineGranted, coarseGranted)

    fun handleServiceRequestResult(result: RecordingRequestResult, preservePhaseOnPermissionIssue: Boolean = false) {
        if (sketchClosed.get()) return
        when (result) {
            is RecordingRequestResult.Queued -> {
                sessionId = result.sessionId
            }
            RecordingRequestResult.PermissionRequired -> state = state.copy(
                phase = if (preservePhaseOnPermissionIssue) state.phase else RecordPhase.PERMISSION_REQUIRED,
                locationAccess = LocationAccess.NOT_GRANTED,
                failure = null,
            )
            RecordingRequestResult.LocationDisabled -> state = state.copy(
                phase = if (preservePhaseOnPermissionIssue) state.phase else RecordPhase.LOCATION_DISABLED,
                locationAccess = LocationAccess.SYSTEM_LOCATION_DISABLED,
                failure = null,
            )
            RecordingRequestResult.GpsProviderUnavailable -> state = state.copy(
                phase = RecordPhase.FAILED,
                failure = RecordFailure.GPS_PROVIDER_UNAVAILABLE,
            )
            RecordingRequestResult.InvalidSessionId,
            RecordingRequestResult.StartNotAllowed -> state = state.copy(
                phase = RecordPhase.FAILED,
                failure = RecordFailure.SERVICE_START_FAILED,
            )
        }
    }

    fun start(context: Context, routeId: String? = null, routeRevision: Long? = null) {
        if (sketchClosed.get()) return
        // START is only offered for a new activity. Do not let a prior completed ID
        // make a later empty IDLE snapshot look like an active-session update.
        sessionId = null
        requestedSketchCheckpoint = null
        invalidateSketchWork()
        state = state.copy(
            activeSessionId = null,
            checkpoint = null,
            resumableExistingSession = false,
            emptyRecordAbandoned = false,
            savedTrackSketch = null,
        )
        val result = RecordingServiceController.start(context, routeId = routeId, routeRevision = routeRevision)
        handleServiceRequestResult(result)
        if (result is RecordingRequestResult.Queued) RecordingServiceController.refresh(context, result.sessionId)
    }

    fun pause(context: Context) {
        if (sketchClosed.get()) return
        sessionId?.let {
            RecordingServiceController.pause(context, it)
            RecordingServiceController.refresh(context, it)
        }
    }

    fun resume(context: Context) {
        if (sketchClosed.get()) return
        sessionId?.let {
            val result = RecordingServiceController.resume(context, it)
            handleServiceRequestResult(result, preservePhaseOnPermissionIssue = true)
            if (result is RecordingRequestResult.Queued) RecordingServiceController.refresh(context, it)
        }
    }

    fun finish(context: Context) {
        if (sketchClosed.get()) return
        sessionId?.let {
            RecordingServiceController.finish(context, it)
            RecordingServiceController.refresh(context, it)
        }
    }

    fun checkRecovery(context: Context) {
        if (sketchClosed.get()) return
        val id = sessionId ?: return
        state = state.copy(recoveryCheckPending = true, recoveryInspection = null, recoveryRequestMessage = null)
        when (val result = RecordingServiceController.inspectRecovery(context, id)) {
            is RecoveryCommandRequest.Queued -> {
                latestRecoveryRequestId = result.requestId
                pendingRecoveryAction = null
                state = state.copy(hasRecoverableSession = result.sessionId == id)
                armRecoveryTimeout()
            }
            RecoveryCommandRequest.InvalidSessionId -> recoveryRequestRejected("无法识别这条记录，请刷新记录状态后重试。")
            RecoveryCommandRequest.StartNotAllowed -> recoveryRequestRejected("暂时无法检查记录，请保持应用打开后重试。")
            RecoveryCommandRequest.InspectionRequired -> recoveryRequestRejected("检查状态已过期，请重新检查已保存记录。")
            RecoveryCommandRequest.PermissionRequired -> recoveryRequestRejected("检查已保存记录不需要定位权限，请重新检查。")
            RecoveryCommandRequest.LocationDisabled -> recoveryRequestRejected("检查已保存记录不需要开启系统定位，请重新检查。")
            RecoveryCommandRequest.GpsProviderUnavailable -> recoveryRequestRejected("检查已保存记录不需要 GPS，请重新检查。")
        }
    }

    fun resumeRecovered(context: Context) = actOnRecovery(context, RecoveryAction.RESUME)

    fun finishRecovered(context: Context) = actOnRecovery(context, RecoveryAction.FINISH)

    fun abandonEmptyRecovered(context: Context) = actOnRecovery(context, RecoveryAction.ABANDON_EMPTY)

    fun repairRecovered(context: Context) = actOnRecovery(context, RecoveryAction.REPAIR_TAIL)

    private fun actOnRecovery(context: Context, action: RecoveryAction) {
        if (sketchClosed.get()) return
        val inspection = state.recoveryInspection ?: return
        if (state.recoveryCheckPending || state.activeSessionId != inspection.sessionId) return
        val receiptValid = when (action) {
            RecoveryAction.ABANDON_EMPTY -> canAbandonEmptyRecovery(inspection)
            RecoveryAction.REPAIR_TAIL -> canRepairRecoveredTail(state)
            else -> canActOnRecovery(inspection, action)
        }
        if (!receiptValid) return
        state = state.copy(recoveryCheckPending = true, recoveryInspection = null, recoveryRequestMessage = null)
        val result = when (action) {
            RecoveryAction.RESUME -> RecordingServiceController.resumeRecovered(context, inspection)
            RecoveryAction.FINISH -> RecordingServiceController.finishRecovered(context, inspection)
            RecoveryAction.ABANDON_EMPTY -> RecordingServiceController.abandonEmptyRecovered(context, inspection)
            RecoveryAction.REPAIR_TAIL -> RecordingServiceController.repairRecovered(context, inspection)
        }
        if (action == RecoveryAction.REPAIR_TAIL && result !is RecoveryCommandRequest.Queued) {
            recoveryActionRejected("修复请求未被接受，未确认完成；请重新检查记录后再操作。", null)
            return
        }
        when (result) {
            is RecoveryCommandRequest.Queued -> {
                latestRecoveryRequestId = result.requestId
                pendingRecoveryAction = action
                armRecoveryTimeout()
            }
            RecoveryCommandRequest.InvalidSessionId -> recoveryActionRejected("无法识别这条记录，请重新检查。", inspection)
            RecoveryCommandRequest.StartNotAllowed -> recoveryActionRejected("暂时无法处理这条记录。请保持应用打开并重新检查。", null)
            RecoveryCommandRequest.InspectionRequired -> recoveryActionRejected("检查结果已过期，请重新检查后再操作。", null)
            RecoveryCommandRequest.PermissionRequired -> recoveryActionRejected(
                "继续记录需要定位权限。授权后可以继续同一条记录；结束记录不需要定位权限。",
                inspection,
                RecordAction.REQUEST_LOCATION_PERMISSION,
                LocationAccess.NOT_GRANTED,
            )
            RecoveryCommandRequest.LocationDisabled -> recoveryActionRejected(
                "继续记录前需要打开系统定位；也可以结束并保存已确认的数据。",
                inspection,
                RecordAction.OPEN_LOCATION_SETTINGS,
                LocationAccess.SYSTEM_LOCATION_DISABLED,
            )
            RecoveryCommandRequest.GpsProviderUnavailable -> recoveryActionRejected(
                "设备当前没有可用的 GPS 定位。检查设备定位设置，或结束并保存已确认的数据。",
                inspection,
                RecordAction.OPEN_LOCATION_SETTINGS,
                LocationAccess.SYSTEM_LOCATION_DISABLED,
            )
        }
    }

    private fun receiveRecoveryInspection(requestId: String, inspection: RecoveryInspection) {
        if (!matchesRecoveryReceipt(requestId, latestRecoveryRequestId, inspection.sessionId, sessionId)) return
        val repairing = pendingRecoveryAction == RecoveryAction.REPAIR_TAIL
        val checking = pendingRecoveryAction == null
        latestRecoveryRequestId = null
        pendingRecoveryAction = null
        mainHandler.removeCallbacks(recoveryTimeout)
        if (repairing) {
            state = repairedRecoveryState(state, inspection)
            if (state.recoveryInspection == inspection) reloadMatchingSketch(inspection)
            return
        }
        state = state.copy(
            recoveryCheckPending = false,
            recoveryInspection = inspection,
            recoveryRequestMessage = null,
            recoveryRequestAction = null,
            hasRecoverableSession = inspection.status != RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY,
            phase = if (inspection.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY) {
                RecordPhase.EMPTY_STOPPED
            } else state.phase,
            emptyRecordAbandoned = inspection.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY ||
                state.emptyRecordAbandoned,
            failure = if (inspection.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY) null else state.failure,
            resumableExistingSession = if (inspection.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY) {
                false
            } else state.resumableExistingSession,
        )
        val sketch = state.savedTrackSketch
        if (checking && inspection.status == RecoveryInspectionStatus.READY &&
            hasVerifiedCleanRecoveryInspection(state, inspection) &&
            inspection.validEntryCount?.toLong() == inspection.durablePointCount &&
            sketch?.status == SavedTrackSketchStatus.UNAVAILABLE &&
            savedSketchMatchesCheckpoint(sketch, inspection.sessionId,
                checkNotNull(inspection.durableSequence), checkNotNull(inspection.durablePointCount))) {
            reloadMatchingSketch(inspection)
        }
    }

    private fun reloadMatchingSketch(inspection: RecoveryInspection) {
        val checkpoint = state.checkpoint ?: return
        if (checkpoint.durableSequence != inspection.durableSequence ||
            checkpoint.savedPointCount != inspection.durablePointCount) return
        requestedSketchCheckpoint = null
        scheduleSavedTrackSketch(SavedTrackCheckpointKey(inspection.sessionId,
            checkpoint.durableSequence, checkpoint.savedPointCount))
    }

    private fun recoveryRequestRejected(message: String) {
        latestRecoveryRequestId = null
        pendingRecoveryAction = null
        mainHandler.removeCallbacks(recoveryTimeout)
        state = state.copy(
            recoveryCheckPending = false,
            recoveryInspection = null,
            recoveryRequestMessage = message,
            recoveryRequestAction = null,
        )
    }

    private fun recoveryActionRejected(
        message: String,
        inspection: RecoveryInspection?,
        action: RecordAction? = null,
        locationAccess: LocationAccess? = null,
    ) {
        latestRecoveryRequestId = null
        pendingRecoveryAction = null
        mainHandler.removeCallbacks(recoveryTimeout)
        state = state.copy(
            recoveryCheckPending = false,
            recoveryInspection = inspection,
            recoveryRequestMessage = message,
            recoveryRequestAction = action,
            locationAccess = locationAccess ?: state.locationAccess,
        )
    }

    private fun armRecoveryTimeout() {
        mainHandler.removeCallbacks(recoveryTimeout)
        mainHandler.postDelayed(recoveryTimeout, RECOVERY_RESULT_TIMEOUT_MS)
    }

    private fun receive(serviceState: RecordingServiceState) {
        if (shouldIgnoreEmptyIdleSnapshot(serviceState, sessionId)) return
        val stateReceivedElapsedNanos = runCatching { stateReceiptClock() }.getOrNull()
        if (serviceState.sessionId != null) {
            sessionId = serviceState.sessionId
        }
        val emptyAbandonmentCompleted = isEmptyAbandonmentCompletion(
            pendingRecoveryAction,
            state.recoveryInspection?.status,
            serviceState.status,
        )
        if (recoveryRequestResolvedByState(pendingRecoveryAction, serviceState.status)) {
            latestRecoveryRequestId = null
            pendingRecoveryAction = null
            mainHandler.removeCallbacks(recoveryTimeout)
        }
        val mapped = mergeRecordUiStateFromService(serviceState, state)
        val mappedState = if (serviceState.status == RecordingStatus.RECOVERY_REQUIRED && latestRecoveryRequestId != null) {
            mapped.copy(recoveryCheckPending = true, recoveryInspection = null, recoveryRequestMessage = null)
        } else if (shouldPreserveRecoveryReceipt(serviceState.status, latestRecoveryRequestId, state.recoveryInspection != null)) {
            mapped.copy(
                recoveryInspection = state.recoveryInspection,
                recoveryRequestMessage = state.recoveryRequestMessage,
                recoveryRequestAction = state.recoveryRequestAction,
                hasRecoverableSession = state.hasRecoverableSession,
            )
        } else mapped
        state = if (emptyAbandonmentCompleted) {
            mappedState.copy(
                phase = RecordPhase.EMPTY_STOPPED,
                emptyRecordAbandoned = true,
                failure = null,
                resumableExistingSession = false,
                recoveryCheckPending = false,
                recoveryInspection = null,
                hasRecoverableSession = false,
            )
        } else mappedState
        state = state.copy(startupTiming = startupTimingTrace(serviceState, stateReceivedElapsedNanos))
        scheduleSavedTrackSketch(serviceState)
    }

    private fun scheduleSavedTrackSketch(serviceState: RecordingServiceState) {
        if (sketchClosed.get()) return
        val id = serviceState.sessionId
        if (id == null || serviceState.status == RecordingStatus.EMPTY_STOPPED || serviceState.status == RecordingStatus.IDLE) {
            requestedSketchCheckpoint = null
            invalidateSketchWork()
            if (state.savedTrackSketch != null) state = state.copy(savedTrackSketch = null)
            return
        }
        val mayReadConfirmedSnapshot = serviceState.status in setOf(
            RecordingStatus.STARTING,
            RecordingStatus.WAITING_FOR_FIRST_FIX,
            RecordingStatus.RECORDING,
            RecordingStatus.PAUSED,
            RecordingStatus.STOPPING,
            RecordingStatus.PERMISSION_REQUIRED,
            RecordingStatus.LOCATION_DISABLED,
            RecordingStatus.RECOVERY_REQUIRED,
            RecordingStatus.FAILED,
        )
        if (!mayReadConfirmedSnapshot) {
            requestedSketchCheckpoint = null
            invalidateSketchWork()
            return
        }

        val key = SavedTrackCheckpointKey(id, serviceState.durableSequence, serviceState.durablePointCount)
        scheduleSavedTrackSketch(key)
    }

    private fun scheduleSavedTrackSketch(key: SavedTrackCheckpointKey) {
        if (sketchClosed.get()) return
        if (!shouldReadSavedTrackCheckpoint(requestedSketchCheckpoint, key)) return
        val readGeneration = sketchReadGeneration.incrementAndGet()
        requestedSketchCheckpoint = key
        if (key.savedPointCount == 0L && key.durableSequence == 0L) {
            latestSketchWork.discardPending()
            state = state.copy(savedTrackSketch = SavedTrackSketch(
                sessionId = key.sessionId,
                durableSequence = key.durableSequence,
                savedPointCount = key.savedPointCount,
                status = SavedTrackSketchStatus.EMPTY,
            ))
            return
        }

        state = state.copy(savedTrackSketch = SavedTrackSketch(
            sessionId = key.sessionId,
            durableSequence = key.durableSequence,
            savedPointCount = key.savedPointCount,
            status = SavedTrackSketchStatus.LOADING,
        ))
        val submitted = latestSketchWork.submit {
            if (sketchClosed.get() || sketchReadGeneration.get() != readGeneration) return@submit
            val result = runCatching {
                progressReader?.invoke(key) ?: confirmedProgressRepository().readConfirmedProgressSnapshot(
                    key.sessionId,
                    key.durableSequence,
                    key.savedPointCount,
                )
            }.getOrElse { ConfirmedProgressSnapshotResult.Unavailable("PROGRESS_SNAPSHOT_UNAVAILABLE") }
            if (sketchClosed.get() || sketchReadGeneration.get() != readGeneration) return@submit
            val sketch = when (result) {
                is ConfirmedProgressSnapshotResult.Unavailable -> SavedTrackSketch(
                    sessionId = key.sessionId,
                    durableSequence = key.durableSequence,
                    savedPointCount = key.savedPointCount,
                    status = SavedTrackSketchStatus.UNAVAILABLE,
                    message = confirmedProgressUnavailableMessage(result.reasonCode),
                )
                is ConfirmedProgressSnapshotResult.Available -> {
                    val snapshot = result.snapshot
                    if (snapshot.sessionId != key.sessionId || snapshot.durableSequence != key.durableSequence ||
                        snapshot.durablePointCount != key.savedPointCount || snapshot.samples.size.toLong() != key.savedPointCount ||
                        snapshot.journalTail != JournalTail.CLEAN) {
                        SavedTrackSketch(
                            sessionId = key.sessionId,
                            durableSequence = key.durableSequence,
                            savedPointCount = key.savedPointCount,
                            status = SavedTrackSketchStatus.UNAVAILABLE,
                            message = "读取内容与当前安全检查点不一致；草图暂不可用，不会显示未确认的点。",
                        )
                    } else runCatching {
                        val projection = RecordedTrackProjector.project(snapshot.samples, confirmSegmentStarts = true,
                            fieldTrialMode = FieldTrialConfiguration.mode)
                        SavedTrackSketch(
                            sessionId = key.sessionId,
                            durableSequence = key.durableSequence,
                            savedPointCount = key.savedPointCount,
                            status = SavedTrackSketchStatus.AVAILABLE,
                            outline = projection.outline,
                            fieldTrialSelection = projection.fieldTrialSelection,
                            distance = projection.distance,
                            totalTime = projection.totalTime,
                            segmentCount = projection.segmentCount,
                            displayTrack = projection.displayTrack,
                        )
                    }.getOrElse {
                        SavedTrackSketch(
                            sessionId = key.sessionId,
                            durableSequence = key.durableSequence,
                            savedPointCount = key.savedPointCount,
                            status = SavedTrackSketchStatus.UNAVAILABLE,
                            message = "暂时无法生成已保存轨迹草图；不会显示未确认的点。",
                        )
                    }
                }
            }
            mainHandler.post {
                if (sketchClosed.get() || sketchReadGeneration.get() != readGeneration ||
                    requestedSketchCheckpoint != key || state.activeSessionId != key.sessionId ||
                    state.checkpoint?.durableSequence != key.durableSequence ||
                    state.checkpoint?.savedPointCount != key.savedPointCount) return@post
                state = state.copy(savedTrackSketch = sketch)
            }
        }
        if (!submitted && !sketchClosed.get()) {
            state = state.copy(savedTrackSketch = SavedTrackSketch(
                sessionId = key.sessionId, durableSequence = key.durableSequence,
                savedPointCount = key.savedPointCount, status = SavedTrackSketchStatus.UNAVAILABLE,
                message = "暂时无法安排轨迹读取；不会显示未确认的点。",
            ))
        }
    }

    private fun invalidateSketchWork() {
        sketchReadGeneration.incrementAndGet()
        latestSketchWork.discardPending()
    }

    @Synchronized
    private fun confirmedProgressRepository(): ActiveSessionRepository = activeSessionRepository ?: ActiveSessionRepository(
        ImportDatabase.open(getApplication()), getApplication<Application>().filesDir,
    ).also { activeSessionRepository = it }

    override fun onCleared() {
        sketchClosed.set(true)
        invalidateSketchWork()
        latestSketchWork.close()
        sketchExecutor.shutdown()
        releaseObservers()
        super.onCleared()
    }
}

internal fun confirmedProgressUnavailableMessage(reasonCode: String): String = when (reasonCode) {
    "JOURNAL_TAIL_NOT_CLEAN" -> "已保存记录需要检查，草图暂不可用；未确认的点不会显示。"
    "CHECKPOINT_MISMATCH", "JOURNAL_CHANGED", "SESSION_CHANGED" ->
        "记录状态刚刚变化；等待下一个安全检查点后会重新读取。"
    "SESSION_NOT_FOUND", "SESSION_NOT_PREVIEWABLE" -> "当前没有可读取的安全检查点。"
    else -> "暂时无法安全读取已保存轨迹；下一次安全检查点变化后会再检查。"
}

internal fun matchesRecoveryReceipt(
    requestId: String,
    expectedRequestId: String?,
    inspectionSessionId: String,
    expectedSessionId: String?,
): Boolean = requestId == expectedRequestId && inspectionSessionId == expectedSessionId

internal fun recoveryRequestResolvedByState(action: RecoveryAction?, status: RecordingStatus): Boolean = when {
    action == null && status in setOf(RecordingStatus.COMPLETED, RecordingStatus.FAILED, RecordingStatus.EMPTY_STOPPED) -> true
    action == RecoveryAction.RESUME && status == RecordingStatus.RECORDING -> true
    action == RecoveryAction.FINISH && status == RecordingStatus.COMPLETED -> true
    action == RecoveryAction.ABANDON_EMPTY && status == RecordingStatus.EMPTY_STOPPED -> true
    else -> false
}

internal fun isEmptyAbandonmentCompletion(
    pendingAction: RecoveryAction?,
    receiptStatus: RecoveryInspectionStatus?,
    serviceStatus: RecordingStatus,
): Boolean = serviceStatus == RecordingStatus.EMPTY_STOPPED && (
    pendingAction == RecoveryAction.ABANDON_EMPTY ||
        receiptStatus == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY
    )

internal fun shouldPreserveRecoveryReceipt(
    status: RecordingStatus,
    pendingRequestId: String?,
    hasReceipt: Boolean,
): Boolean = status == RecordingStatus.RECOVERY_REQUIRED && pendingRequestId == null && hasReceipt

private fun canActOnRecovery(inspection: RecoveryInspection, action: RecoveryAction): Boolean =
    validReadyReceipt(inspection, action)

private const val RECOVERY_RESULT_TIMEOUT_MS = 15_000L

internal fun shouldIgnoreEmptyIdleSnapshot(
    incoming: RecordingServiceState,
    currentSessionId: String?,
): Boolean = incoming.status == RecordingStatus.IDLE &&
    incoming.sessionId == null && currentSessionId != null
