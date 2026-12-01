package com.example.shanji.dev.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.GnssMeasurementsEvent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.content.ContextCompat
import com.example.shanji.dev.data.ActiveSessionConflictException
import com.example.shanji.dev.data.ActiveSessionRepository
import com.example.shanji.dev.data.AbandonEmptySessionRequest
import com.example.shanji.dev.data.CheckpointConflictException
import com.example.shanji.dev.data.EmptySessionAbandonmentRejectedException
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.PersonalRouteRepository
import com.example.shanji.dev.data.JournalNeedsRecoveryException
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.data.RecordedSessionFinalizer
import com.example.shanji.dev.data.RepairSessionRequest
import com.example.shanji.dev.data.SessionRepairRejectedException
import com.example.shanji.dev.data.WriterQuiescenceProof
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.PressureObservation
import com.example.shanji.dev.domain.track.RecordedSampleValidator
import com.example.shanji.dev.domain.track.HikingRecordingQualityPolicy
import com.example.shanji.dev.domain.track.SampleDecisionStatus
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executors
import java.io.File
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import com.example.shanji.dev.recording.startup.*

/** Owns platform sampling while started by an explicit, visible user action. */
class RecordingLocationService : Service() {
    private val pressureCapture by lazy { RecordingPressureCapture(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "shanji-recording-writer").apply { isDaemon = true }
    }
    // Candidate for future hiking receipts; field calibration is still required. The device's
    // reported accuracy is an uncertainty estimate, not a guarantee of true position error.
    private val samplePolicy = HikingRecordingQualityPolicy.create()
    private val validator = RecordedSampleValidator()
    // Separate per registration, including resume; injected only by isolation tests.
    internal var startFixGateFactory: () -> RecordingStartFixGate = { RecordingStartFixGate() }
    private var samplingDiagnostics: SamplingDiagnosticLog? = null
    private var qualityDiagnostics: LocationQualityDiagnosticLog? = null
    private var gnssDiagnostics: RecordingGnssDiagnostics? = null // Main thread only; debug builds.
    private var motionDiagnostics: RecordingMotionDiagnostics? = null
    private var motionLog: MotionDiagnosticLog? = null
    private var rawGnssDiagnostics: RecordingRawGnssDiagnostics? = null
    private var rawGnssLog: RawGnssDiagnosticLog? = null
    private var rawObservationLog: RawGnssObservationLog? = null
    private var previousRawEpoch: Pair<String, RawGnssObservationEpoch>? = null // Main thread only.
    private var rawObservationOrdinal = 0L
    private val qualityLogSelection = RecordingQualityLogSelection() // Writer thread only.
    private var samplingDiagnosticDispatcher = SamplingDiagnosticDispatcher.shared

    private var startupRuntime: StartupObservationRuntime? = null // Debug only; gate/timer main thread.
    private var startupWriter: ThreadPoolExecutor? = null // Independent, bounded diagnostic queue.
    private var startupCommandTiming: Triple<String, Long?, Long>? = null
    private var startupDisabledReason: String? = null
    // Test seam replaces only the independent append operation, never recorder persistence.
    internal var startupAppendFactory: ((StartupWindowToken, (StartupWindowToken) -> Boolean) -> ((StartupObservation) -> StartupStoreAppendResult))? = null

    private lateinit var locationManager: LocationManager
    private var database: ImportDatabase? = null
    private var sessions: ActiveSessionRepository? = null
    private var finalizer: RecordedSessionFinalizer? = null
    @Volatile private var activeRow: com.example.shanji.dev.data.ActiveSessionRow? = null // Written by the serial writer.
    private var previousElapsedRealtimeNanos: Long? = null // Writer thread only.
    // Selection belongs to the pending new session, including pause/resume before its first fix.
    private var pendingRouteSelection: Triple<String, String?, Long?>? = null // Writer thread only.
    // Epoch-tagged display facts only; never persisted or used to accept/reject samples.
    @Volatile private var samplingWindow: Pair<Long, Long>? = null
    @Volatile private var lastAcceptedFix: Pair<Long, Long>? = null

    @Volatile private var acceptingLocations = false
    @Volatile private var locationRegistrationEpoch = 0L // Advanced on the main thread; checked again by the writer.
    @Volatile private var currentSessionId: String? = null
    private val publicationLock = Any()
    @Volatile private var currentState: RecordingServiceState? = null
    @Volatile private var foregroundStarted = false
    @Volatile private var foregroundStartId = 0 // Last command that successfully established this foreground lifecycle.
    @Volatile private var latestStartId = 0
    private var locationListener: LocationListener? = null // Main thread only.
    private var listenerSessionId: String? = null // Diagnostic ownership only; main thread, alongside the listener.
    @Volatile private var locationPrecision = RecordingLocationPrecision.NONE

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LocationManager::class.java)
        createNotificationChannel()
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            startupRuntime = runCatching { createStartupRuntime() }.getOrNull()
            val diagnosticOrigin = SystemClock.elapsedRealtimeNanos()
            samplingDiagnostics = SamplingDiagnosticLog(
                File(filesDir, "diagnostics/recording-sampling.jsonl"), diagnosticOrigin,
            )
            qualityDiagnostics = LocationQualityDiagnosticLog(File(filesDir, "diagnostics/recording-quality.jsonl"),
                diagnosticOrigin, checkNotNull(samplingDiagnostics).instanceToken)
            gnssDiagnostics = RecordingGnssDiagnostics(
                {
                    ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        locationManager.registerGnssStatusCallback(it, mainHandler)
                },
                { locationManager.unregisterGnssStatusCallback(it) }, SystemClock::elapsedRealtimeNanos)
            rawGnssLog = RawGnssDiagnosticLog(File(filesDir, "diagnostics/recording-raw-gnss.jsonl"),
                checkNotNull(samplingDiagnostics).instanceToken)
            rawObservationLog = RawGnssObservationLog(File(filesDir, "diagnostics/recording-raw-observations.jsonl"),
                checkNotNull(samplingDiagnostics).instanceToken)
            rawGnssDiagnostics = RecordingRawGnssDiagnostics(
                register = {
                    ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        LocationManagerCompat.registerGnssMeasurementsCallback(locationManager, it, mainHandler)
                },
                unregister = { LocationManagerCompat.unregisterGnssMeasurementsCallback(locationManager, it) },
                now = SystemClock::elapsedRealtimeNanos,
                onSnapshot = ::traceRawGnssSnapshot, onRawEvent = ::traceRawGnssEvent)
            motionLog = MotionDiagnosticLog(File(filesDir, "diagnostics/recording-motion.jsonl"),
                checkNotNull(samplingDiagnostics).instanceToken)
            val sensors = getSystemService(SensorManager::class.java)
            var platformListener: Pair<MotionDiagnosticListener, SensorEventListener>? = null
            motionDiagnostics = RecordingMotionDiagnostics(register@{ target ->
                val sensor = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return@register false
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        runCatching { target.receive(event.timestamp,
                            event.values.getOrNull(0)?.toDouble() ?: Double.NaN,
                            event.values.getOrNull(1)?.toDouble() ?: Double.NaN,
                            event.values.getOrNull(2)?.toDouble() ?: Double.NaN) }
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                platformListener = target to listener
                sensors.registerListener(listener, sensor, 100_000, mainHandler)
            }, { target ->
                platformListener?.takeIf { it.first === target }?.let {
                    platformListener = null; sensors?.unregisterListener(it.second)
                }
            }, SystemClock::elapsedRealtimeNanos)
            traceLater(SamplingDiagnosticEvent.SERVICE_CREATED, diagnosticSessionId = null)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val serviceReceivedAtElapsedNanos = SystemClock.elapsedRealtimeNanos()
        latestStartId = startId
        val action = intent?.action
        val sessionId = RecordingServiceController.requestedSessionId(intent)
        when (action) {
            RecordingServiceController.actionStart(), RecordingServiceController.actionResume() -> {
                if (sessionId == null) {
                    publish(RecordingServiceState(null, RecordingStatus.FAILED, reasonCode = REASON_INVALID_SESSION))
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (currentSessionId != null && currentSessionId != sessionId) {
                    publish(RecordingServiceState(
                        currentSessionId,
                        RecordingStatus.RECOVERY_REQUIRED,
                        reasonCode = REASON_ACTIVE_SESSION_EXISTS,
                        locationPrecision = locationPrecision,
                    ))
                    return START_NOT_STICKY
                }
                if (action == RecordingServiceController.actionStart() && currentSessionId == sessionId &&
                    currentState?.status in setOf(
                        RecordingStatus.STARTING,
                        RecordingStatus.WAITING_FOR_FIRST_FIX,
                        RecordingStatus.RECORDING,
                        RecordingStatus.PAUSED,
                    )
                ) {
                    currentState?.let(::publish)
                    return START_NOT_STICKY
                }
                val ownedBeforeCommand = currentSessionId == sessionId
                val requirements = RecordingServiceController.requirementsFor(this)
                val preflight = recordingPreflightFailure(requirements)
                if (preflight != null) {
                    if (ownedBeforeCommand) {
                        acceptingLocations = false
                        removeLocationUpdates()
                        locationPrecision = requirements.precision
                        if (requirements.precision == RecordingLocationPrecision.NONE) {
                            revokeLocationAccess(sessionId, activeRow, startId)
                        } else {
                            publish(stateFor(sessionId, preflight, preflight.name, activeRow))
                        }
                        return START_NOT_STICKY
                    }
                    publish(RecordingServiceState(
                        sessionId,
                        preflight,
                        reasonCode = preflight.name,
                        locationPrecision = requirements.precision,
                    ))
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (action == RecordingServiceController.actionResume() && ownedBeforeCommand &&
                    currentState?.status in setOf(RecordingStatus.STARTING,
                        RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING)) {
                    currentState?.let(::publish)
                    return START_NOT_STICKY
                }
                currentSessionId = sessionId
                locationPrecision = requirements.precision
                try {
                    promoteToLocationForeground(sessionId)
                } catch (_: SecurityException) {
                    publish(RecordingServiceState(
                        sessionId,
                        RecordingStatus.PERMISSION_REQUIRED,
                        reasonCode = RecordingStatus.PERMISSION_REQUIRED.name,
                        locationPrecision = requirements.precision,
                    ))
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                startupCommandTiming = Triple(sessionId, RecordingServiceController.requestedButtonElapsedNanos(intent), serviceReceivedAtElapsedNanos)
                if (action == RecordingServiceController.actionStart()) beginNewSession(sessionId, startId,
                    RecordingServiceController.requestedRouteId(intent), RecordingServiceController.requestedRouteRevision(intent))
                else resumeSession(sessionId, startId, ownedBeforeCommand)
            }

            RecordingServiceController.actionPause() -> {
                // A direct command may only stop the recorder owned by this service instance.
                if (sessionId != currentSessionId) {
                    if (currentSessionId == null && !foregroundStarted &&
                        locationListener == null && !acceptingLocations) stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (sessionId == null) {
                    publish(RecordingServiceState(null, RecordingStatus.FAILED, reasonCode = REASON_INVALID_SESSION))
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                acceptingLocations = false
                removeLocationUpdates()
                pauseSession(sessionId)
            }

            RecordingServiceController.actionFinish() -> {
                // A direct command may only stop the recorder owned by this service instance.
                if (sessionId != currentSessionId) {
                    if (currentSessionId == null && !foregroundStarted &&
                        locationListener == null && !acceptingLocations) stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (sessionId == null) {
                    publish(RecordingServiceState(null, RecordingStatus.FAILED, reasonCode = REASON_INVALID_SESSION))
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                acceptingLocations = false
                removeLocationUpdates()
                publish(stateFor(sessionId, RecordingStatus.STOPPING))
                finishSession(sessionId, startId)
            }

            RecordingServiceController.actionRefresh() -> refreshState(sessionId, startId)

            RecordingServiceController.actionReconcileLocationAccess() -> reconcileLocationAccess(startId)

            RecordingServiceController.actionInspectRecovery() -> {
                val requestId = RecordingServiceController.requestedRecoveryRequestId(intent)
                if (sessionId == null || requestId == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                inspectRecovery(sessionId, requestId, startId)
            }

            RecordingServiceController.actionResumeRecovered(), RecordingServiceController.actionFinishRecovered() -> {
                if (action == RecordingServiceController.actionResumeRecovered() && sessionId != null) {
                    startupCommandTiming = Triple(sessionId, RecordingServiceController.requestedButtonElapsedNanos(intent), serviceReceivedAtElapsedNanos)
                }
                val requestId = RecordingServiceController.requestedRecoveryRequestId(intent)
                val request = RecordingServiceController.requestedRecoveredAction(intent)
                val actionForCommand = if (action == RecordingServiceController.actionResumeRecovered()) {
                    RecoveryAction.RESUME
                } else RecoveryAction.FINISH
                if (sessionId == null || requestId == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (request == null || request.requestId != requestId) {
                    if (sessionId != null) {
                        writer.execute {
                            sendRecoveryInspection(requestId, inspectWithoutProof(sessionId))
                        }
                    }
                    return START_NOT_STICKY
                }
                performRecoveredAction(sessionId, request, actionForCommand, startId)
            }

            RecordingServiceController.actionAbandonEmptyRecovered() -> {
                val requestId = RecordingServiceController.requestedRecoveryRequestId(intent)
                val request = RecordingServiceController.requestedRecoveredAction(intent)
                if (sessionId == null || requestId == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (request == null || request.requestId != requestId) {
                    writer.execute {
                        sendRecoveryInspection(requestId, inspectWithoutProof(sessionId))
                    }
                    return START_NOT_STICKY
                }
                abandonEmptySession(sessionId, request, startId)
            }

            RecordingServiceController.actionRepairRecovered() -> {
                val requestId = RecordingServiceController.requestedRecoveryRequestId(intent)
                val request = RecordingServiceController.requestedRecoveredAction(intent)
                if (sessionId == null || requestId == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                if (request == null || request.requestId != requestId) {
                    writer.execute {
                        sendRecoveryInspection(requestId, rejectedTailRepairInspection(
                            inspectWithoutProof(sessionId), "INVALID_INSPECTION_RECEIPT"))
                        stopAfterCommand(startId, removeForeground = false)
                    }
                    return START_NOT_STICKY
                }
                repairRecoveredSession(sessionId, request, startId)
            }

            else -> {
                publish(RecordingServiceState(sessionId, RecordingStatus.FAILED, reasonCode = REASON_UNKNOWN_COMMAND))
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        acceptingLocations = false
        removeLocationUpdates()
        // A service/process stop is not user intent to archive. Leave the active row for explicit recovery.
        traceLater(SamplingDiagnosticEvent.SERVICE_DESTROYED, diagnosticSessionId = null)
        startupWriter?.shutdown()
        writer.shutdown()
        super.onDestroy()
    }

    private fun beginNewSession(sessionId: String, startId: Int, routeId: String?, routeRevision: Long?) {
        publish(stateFor(sessionId, RecordingStatus.STARTING))
        writer.execute {
            try {
                val store = ensureStore()
                val active = store.sessions().active()
                if (active != null) {
                    publish(stateFor(active.id, RecordingStatus.RECOVERY_REQUIRED, REASON_ACTIVE_SESSION_EXISTS, active))
                    stopAfterCommand(startId)
                    return@execute
                }
                val selection = pendingRouteSelection?.takeIf { it.first == sessionId }
                    ?: Triple(sessionId, routeId, routeRevision)
                require(RecordingServiceController.validRouteSelection(selection.second, selection.third)) { "Invalid route selection" }
                val selectedRouteId = selection.second
                if (selectedRouteId != null) {
                    val route = checkNotNull(PersonalRouteRepository(store).get(selectedRouteId)) { "Missing route" }
                    check(route.revision == selection.third) { "Stale route revision" }
                    check(sha256(route.gpxBytes) == route.sha256) { "Route integrity failure" }
                }
                pendingRouteSelection = selection
                activeRow = null
                previousElapsedRealtimeNanos = null
                publish(stateFor(sessionId, RecordingStatus.WAITING_FOR_FIRST_FIX))
                mainHandler.post { requestLocationUpdates(sessionId) }
            } catch (failure: Exception) {
                fail(sessionId, failureReason(failure), startId)
            }
        }
    }

    private fun resumeSession(sessionId: String, startId: Int, ownedBeforeCommand: Boolean) {
        val pendingOnly = ownedBeforeCommand && activeRow == null && currentState?.status in setOf(
            RecordingStatus.PAUSED, RecordingStatus.LOCATION_DISABLED, RecordingStatus.GPS_PROVIDER_UNAVAILABLE)
        if (pendingOnly) {
            publish(stateFor(sessionId, RecordingStatus.WAITING_FOR_FIRST_FIX))
            mainHandler.post { requestLocationUpdates(sessionId) }
            return
        }
        // Publish the pending explicit command before queuing its writer task so repeated
        // user requests do not resume the same row twice and create extra segments.
        publish(stateFor(sessionId, RecordingStatus.STARTING))
        writer.execute {
            try {
                val store = ensureStore()
                val row = store.sessions().session(sessionId)
                if (row == null || row.activeSlot != "primary") {
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_SESSION_NOT_ACTIVE))
                    stopAfterCommand(startId)
                    return@execute
                }
                val recovery = ensureSessions().recover(sessionId)
                if (recovery.status != com.example.shanji.dev.data.SessionRecoveryStatus.READY) {
                    activeRow = recovery.session
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_JOURNAL_RECOVERY_REQUIRED, recovery.session))
                    stopAfterCommand(startId)
                    return@execute
                }
                val resumed = ensureSessions().resume(sessionId, recovery.session.revision)
                activeRow = store.sessions().session(sessionId) ?: resumed
                previousElapsedRealtimeNanos = null
                publish(stateFor(sessionId, RecordingStatus.RECORDING, row = activeRow))
                mainHandler.post { requestLocationUpdates(sessionId) }
            } catch (failure: Exception) {
                fail(sessionId, failureReason(failure), startId)
            }
        }
    }

    private fun pauseSession(sessionId: String) {
        writer.execute {
            try {
                val store = ensureStore()
                val row = activeRow?.takeIf { it.id == sessionId } ?: store.sessions().session(sessionId)
                if (row == null) {
                    publish(stateFor(sessionId, RecordingStatus.PAUSED))
                    return@execute
                }
                if (activeRow?.id != sessionId) {
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_SESSION_NOT_RUNNING, row))
                    return@execute
                }
                if (row.state != "recording") {
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_SESSION_NOT_RECORDING, row))
                    return@execute
                }
                val paused = ensureSessions().pause(sessionId, row.revision)
                activeRow = store.sessions().session(sessionId) ?: paused
                previousElapsedRealtimeNanos = null
                publish(stateFor(sessionId, RecordingStatus.PAUSED, row = activeRow))
            } catch (failure: Exception) {
                fail(sessionId, failureReason(failure), null)
            }
        }
    }

    private fun finishSession(sessionId: String, startId: Int) {
        writer.execute {
            try {
                val store = ensureStore()
                val row = store.sessions().session(sessionId)
                if (row == null) {
                    publish(stateFor(sessionId, RecordingStatus.EMPTY_STOPPED))
                    stopAfterCommand(startId)
                    return@execute
                }
                if (row.durablePointCount == 0L) {
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_EMPTY_SESSION_REQUIRES_DISCARD, row))
                    stopAfterCommand(startId)
                    return@execute
                }
                ensureFinalizer().complete(sessionId, row.revision)
                val completed = store.sessions().session(sessionId)
                publish(stateFor(sessionId, RecordingStatus.COMPLETED, row = completed))
                stopAfterCommand(startId)
            } catch (failure: Exception) {
                val reason = failureReason(failure)
                val row = runCatching { ensureStore().sessions().session(sessionId) }.getOrNull()
                publish(stateFor(
                    sessionId,
                    if (reason == REASON_JOURNAL_RECOVERY_REQUIRED || isPendingFinalization(row?.state, row?.activeSlot))
                        RecordingStatus.RECOVERY_REQUIRED else RecordingStatus.FAILED,
                    reason,
                    row,
                ))
                stopAfterCommand(startId)
            }
        }
    }

    private fun refreshState(sessionId: String?, startId: Int) {
        writer.execute {
            try {
                val store = ensureStore()
                val row = if (sessionId != null) store.sessions().session(sessionId) else store.sessions().active()
                val requirements = RecordingServiceController.requirementsFor(this)
                val actualPrecision = requirements.precision
                // A live recorder exists before its first accepted point creates a durable row.
                // Refresh the owned snapshot without erasing its last sampling receipt.
                val owned = currentState?.takeIf {
                    it.sessionId != null && it.sessionId == currentSessionId &&
                        (it.status in setOf(RecordingStatus.STARTING, RecordingStatus.WAITING_FOR_FIRST_FIX,
                            RecordingStatus.RECORDING, RecordingStatus.PAUSED, RecordingStatus.LOCATION_DISABLED,
                            RecordingStatus.GPS_PROVIDER_UNAVAILABLE) ||
                            it.status == RecordingStatus.PERMISSION_REQUIRED &&
                            it.reasonCode == REASON_LOCATION_ACCESS_REVOKED) &&
                        (sessionId == null || sessionId == it.sessionId || row == null)
                }
                if (owned != null) {
                    val ownedId = checkNotNull(owned.sessionId)
                    if (actualPrecision == RecordingLocationPrecision.NONE) {
                        revokeLocationAccess(ownedId, activeRow, startId)
                        return@execute
                    }
                    locationPrecision = actualPrecision
                    val preflight = recordingPreflightFailure(requirements)
                    when {
                        owned.status in setOf(RecordingStatus.STARTING, RecordingStatus.WAITING_FOR_FIRST_FIX,
                            RecordingStatus.RECORDING) && preflight != null -> {
                            acceptingLocations = false
                            publish(stateFor(ownedId, preflight, preflight.name, activeRow))
                            mainHandler.post { removeLocationUpdates() }
                        }
                        owned.reasonCode == REASON_LOCATION_ACCESS_REVOKED ->
                            publish(stateFor(ownedId, RecordingStatus.PAUSED, REASON_LOCATION_ACCESS_REVOKED, activeRow))
                        owned.status in setOf(RecordingStatus.LOCATION_DISABLED,
                            RecordingStatus.GPS_PROVIDER_UNAVAILABLE) && preflight == null ->
                            publish(stateFor(ownedId, RecordingStatus.PAUSED, row = activeRow))
                        else -> publish(owned.copy(locationPrecision = actualPrecision))
                    }
                    stopAfterCommand(startId, removeForeground = false)
                    return@execute
                }
                when {
                    row == null -> publish(RecordingServiceState(null, RecordingStatus.IDLE))
                    row.state == "completed" -> publish(stateFor(row.id, RecordingStatus.COMPLETED, row = row))
                    isPendingFinalization(row.state, row.activeSlot) -> publish(stateFor(
                        row.id, RecordingStatus.RECOVERY_REQUIRED, REASON_SESSION_NOT_RUNNING, row))
                    // Permission revocation applies to a recorder owned by this process. A cold
                    // durable session must remain inspectable/finalizable without location access.
                    actualPrecision == RecordingLocationPrecision.NONE && currentSessionId == row.id &&
                        (currentState?.status in setOf(
                            RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING, RecordingStatus.PAUSED,
                        ) || currentState?.status == RecordingStatus.PERMISSION_REQUIRED &&
                            currentState?.reasonCode == REASON_LOCATION_ACCESS_REVOKED) -> {
                        revokeLocationAccess(row.id, row, startId)
                        return@execute
                    }
                    currentSessionId == row.id && currentState?.status in setOf(
                        RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING, RecordingStatus.PAUSED,
                    ) -> {
                        locationPrecision = actualPrecision
                        publish(stateFor(row.id, currentState!!.status, row = activeRow ?: row))
                    }
                    currentSessionId == row.id && currentState?.reasonCode == REASON_LOCATION_ACCESS_REVOKED -> {
                        // Permission restoration does not restart sampling. Offer an explicit resume path.
                        locationPrecision = actualPrecision
                        publish(stateFor(row.id, RecordingStatus.PAUSED, REASON_LOCATION_ACCESS_REVOKED, activeRow ?: row))
                    }
                    else -> publish(stateFor(row.id, RecordingStatus.RECOVERY_REQUIRED, REASON_SESSION_NOT_RUNNING, row))
                }
                stopAfterCommand(startId, removeForeground = false)
            } catch (failure: Exception) {
                publish(RecordingServiceState(sessionId, RecordingStatus.FAILED, reasonCode = failureReason(failure)))
                stopAfterCommand(startId, removeForeground = false)
            }
        }
    }

    private fun reconcileLocationAccess(startId: Int) {
        // The Activity snapshot is only a trigger. Read the current OS permission state here to
        // avoid acting on a permission grant/revocation that raced with the service command.
        refreshState(sessionId = null, startId = startId)
    }

    private fun inspectRecovery(sessionId: String, requestId: String, startId: Int) {
        val eligibleAtDispatch = isRecoverySessionQuiescent(sessionId)
        if (eligibleAtDispatch && currentSessionId == sessionId) {
            acceptingLocations = false
            removeLocationUpdates()
        }
        writer.execute {
            try {
                val inspection = if (eligibleAtDispatch && isRecoverySessionQuiescentOnWriter(sessionId)) {
                    inspectWithQuiescenceProof(sessionId)
                } else inspectWithoutProof(sessionId)
                sendRecoveryInspection(requestId, inspection)
                if (eligibleAtDispatch) stopAfterCommand(startId)
            } catch (failure: Exception) {
                sendRecoveryInspection(requestId, failedInspection(sessionId, failure))
                if (eligibleAtDispatch) stopAfterCommand(startId)
            }
        }
    }

    private fun performRecoveredAction(
        sessionId: String,
        request: com.example.shanji.dev.recording.RecoveredActionRequest,
        action: RecoveryAction,
        startId: Int,
    ) {
        if (action == RecoveryAction.ABANDON_EMPTY) {
            abandonEmptySession(sessionId, request, startId)
            return
        }
        if (action == RecoveryAction.REPAIR_TAIL) {
            repairRecoveredSession(sessionId, request, startId)
            return
        }
        val eligibleAtDispatch = isRecoverySessionQuiescent(sessionId)
        if (!eligibleAtDispatch) {
            writer.execute {
                sendRecoveryInspection(request.requestId, inspectWithoutProof(sessionId))
            }
            return
        }
        if (currentSessionId == sessionId && currentState?.status == RecordingStatus.RECOVERY_REQUIRED) {
            acceptingLocations = false
            removeLocationUpdates()
        }

        var startedForegroundForResume = false
        if (action == RecoveryAction.RESUME) {
            val requirements = RecordingServiceController.requirementsFor(this)
            val preflight = recordingPreflightFailure(requirements)
            if (preflight != null) {
                publish(RecordingServiceState(
                    sessionId,
                    preflight,
                    reasonCode = if (preflight == RecordingStatus.PERMISSION_REQUIRED)
                        REASON_LOCATION_ACCESS_REVOKED else preflight.name,
                    locationPrecision = requirements.precision,
                ))
                reportRecoveryInspectionAfterBarrier(sessionId, request.requestId, startId)
                return
            }
            currentSessionId = sessionId
            locationPrecision = requirements.precision
            publish(stateFor(sessionId, RecordingStatus.STARTING, REASON_RECOVERY_ACTION_PENDING))
            if (!foregroundStarted) {
                try {
                    promoteToLocationForeground(sessionId)
                    startedForegroundForResume = true
                } catch (_: SecurityException) {
                    publish(stateFor(sessionId, RecordingStatus.PERMISSION_REQUIRED, REASON_LOCATION_ACCESS_REVOKED))
                    reportRecoveryInspectionAfterBarrier(sessionId, request.requestId, startId)
                    return
                }
            }
        }

        writer.execute {
            try {
                if (!isRecoveredActionQuiescentOnWriter(sessionId, action)) {
                    sendRecoveryInspection(request.requestId, inspectWithoutProof(sessionId))
                    if (startedForegroundForResume) stopAfterCommand(startId)
                    return@execute
                }

                val current = inspectWithQuiescenceProof(sessionId)
                val receiptMatches = recoveredActionReceiptMatches(current, sessionId, request, action)
                if (!receiptMatches) {
                    val response = if (current.status in setOf(RecoveryInspectionStatus.READY,
                            RecoveryInspectionStatus.FINALIZATION_PENDING)) {
                        current.copy(
                            status = RecoveryInspectionStatus.CHANGED,
                            allowedActions = emptySet(),
                            reasonCode = "INSPECTION_RECEIPT_CHANGED",
                        )
                    } else current
                    sendRecoveryInspection(request.requestId, response)
                    val nextState = statusAfterRejectedRecoveredAction(response.status)
                    val row = if (nextState == RecordingStatus.COMPLETED) {
                        ensureStore().sessions().session(sessionId)
                    } else activeRow ?: ensureStore().sessions().session(sessionId)
                    publish(stateFor(sessionId, nextState,
                        response.reasonCode ?: response.status.name, row))
                    stopAfterCommand(startId)
                    return@execute
                }

                when (action) {
                    RecoveryAction.RESUME -> resumeInspectedSession(sessionId, request.requestId, startId)
                    RecoveryAction.FINISH -> finishInspectedSession(sessionId, current, request.requestId, startId)
                    RecoveryAction.ABANDON_EMPTY, RecoveryAction.REPAIR_TAIL -> Unit // Routed before the READY-only gate above.
                }
            } catch (failure: Exception) {
                val refreshed = runCatching { inspectWithQuiescenceProof(sessionId) }.getOrNull()
                if (refreshed != null) sendRecoveryInspection(request.requestId, refreshed)
                val reason = failureReason(failure)
                val row = runCatching { ensureStore().sessions().session(sessionId) }.getOrNull()
                publish(stateFor(
                    sessionId,
                    if (reason == REASON_JOURNAL_RECOVERY_REQUIRED || reason == REASON_ACTIVE_SESSION_EXISTS ||
                        isPendingFinalization(row?.state, row?.activeSlot))
                        RecordingStatus.RECOVERY_REQUIRED else RecordingStatus.FAILED,
                    reason,
                    row,
                ))
                stopAfterCommand(startId)
            }
        }
    }

    private fun abandonEmptySession(
        sessionId: String,
        request: com.example.shanji.dev.recording.RecoveredActionRequest,
        startId: Int,
    ) {
        val eligibleAtDispatch = isRecoverySessionQuiescent(sessionId)
        if (!eligibleAtDispatch) {
            writer.execute { sendRecoveryInspection(request.requestId, inspectWithoutProof(sessionId)) }
            return
        }
        if (currentSessionId == sessionId && currentState?.status == RecordingStatus.RECOVERY_REQUIRED) {
            acceptingLocations = false
            removeLocationUpdates()
        }

        writer.execute {
            try {
                if (!isRecoverySessionQuiescentOnWriter(sessionId)) {
                    sendRecoveryInspection(request.requestId, inspectWithoutProof(sessionId))
                    return@execute
                }

                val (proof, current) = inspectWithQuiescenceProofAndProof(sessionId)
                if (!emptyAbandonReceiptMatches(current, sessionId, request)) {
                    val response = if (current.status == RecoveryInspectionStatus.ZERO_POINT) {
                        current.copy(
                            status = RecoveryInspectionStatus.CHANGED,
                            allowedActions = emptySet(),
                            reasonCode = "INSPECTION_RECEIPT_CHANGED",
                        )
                    } else current
                    sendRecoveryInspection(request.requestId, response)
                    if (response.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY) {
                        val row = ensureStore().sessions().session(sessionId)
                        activeRow = row
                        publish(stateFor(sessionId, RecordingStatus.EMPTY_STOPPED,
                            REASON_USER_ABANDONED_EMPTY, row))
                    } else {
                        publish(stateFor(
                            sessionId,
                            RecordingStatus.RECOVERY_REQUIRED,
                            response.reasonCode ?: response.status.name,
                            activeRow ?: ensureStore().sessions().session(sessionId),
                        ))
                    }
                    stopAfterCommand(startId)
                    return@execute
                }

                val abandoned = ensureSessions().abandonEmptySession(
                    AbandonEmptySessionRequest(
                        sessionId = sessionId,
                        expectedRevision = request.expectedRevision,
                        expectedJournalSizeBytes = request.expectedJournalSizeBytes,
                        expectedJournalSha256 = requireNotNull(request.expectedJournalSha256),
                    ),
                    proof,
                )
                activeRow = abandoned
                publish(stateFor(sessionId, RecordingStatus.EMPTY_STOPPED,
                    REASON_USER_ABANDONED_EMPTY, abandoned))
                stopAfterCommand(startId)
            } catch (failure: EmptySessionAbandonmentRejectedException) {
                reportEmptyAbandonmentRejection(sessionId, request.requestId, failure.reasonCode, startId)
            } catch (failure: Exception) {
                reportEmptyAbandonmentRejection(sessionId, request.requestId, failureReason(failure), startId)
            }
        }
    }

    private fun repairRecoveredSession(sessionId: String, request: RecoveredActionRequest, startId: Int) {
        if (!isRecoverySessionQuiescent(sessionId)) {
            writer.execute {
                sendRecoveryInspection(request.requestId, rejectedTailRepairInspection(
                    inspectWithoutProof(sessionId), "WRITER_QUIESCENCE_REQUIRED"))
                stopAfterCommand(startId, removeForeground = false)
            }
            return
        }
        // Never stop a healthy or different recorder in response to a repair command.
        acceptingLocations = false
        removeLocationUpdates()
        writer.execute {
            try {
                if (!isRecoverySessionQuiescentOnWriter(sessionId)) {
                    sendRecoveryInspection(request.requestId, rejectedTailRepairInspection(
                        inspectWithoutProof(sessionId), "WRITER_QUIESCENCE_REQUIRED"))
                    return@execute
                }
                val (proof, current) = inspectWithQuiescenceProofAndProof(sessionId)
                if (!tailRepairReceiptMatches(current, sessionId, request)) {
                    val response = rejectedTailRepairInspection(current, "INSPECTION_RECEIPT_CHANGED")
                    sendRecoveryInspection(request.requestId, response)
                    return@execute
                }
                ensureSessions().repairInspectedSession(
                    RepairSessionRequest(sessionId, request.expectedRevision,
                        request.expectedJournalSizeBytes, requireNotNull(request.expectedJournalSha256)),
                    proof,
                )
                val refreshed = inspectWithQuiescenceProof(sessionId)
                // Repair only prepares a fresh inspection. Resume/finish still require user confirmation.
                if (currentSessionId == null || currentSessionId == sessionId) {
                    activeRow = ensureStore().sessions().session(sessionId)
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED,
                        refreshed.reasonCode ?: refreshed.status.name, activeRow))
                }
                sendRecoveryInspection(request.requestId, refreshed)
            } catch (failure: Exception) {
                val refreshed = runCatching {
                    if (isRecoverySessionQuiescentOnWriter(sessionId)) inspectWithQuiescenceProof(sessionId)
                    else inspectWithoutProof(sessionId)
                }.getOrElse { checkFailure ->
                    if (checkFailure is Exception) failedInspection(sessionId, checkFailure) else throw checkFailure
                }
                val reason = if (failure is SessionRepairRejectedException) failure.reasonCode else failureReason(failure)
                val rejection = rejectedTailRepairInspection(refreshed, reason)
                if (currentSessionId == null || currentSessionId == sessionId) {
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, reason))
                }
                sendRecoveryInspection(request.requestId, rejection)
            } finally {
                stopAfterCommand(startId, removeForeground = false)
            }
        }
    }

    private fun reportEmptyAbandonmentRejection(
        sessionId: String,
        requestId: String,
        reasonCode: String,
        startId: Int,
    ) {
        val inspection = runCatching { inspectWithQuiescenceProof(sessionId) }
            .getOrElse { failure ->
                if (failure is Exception) failedInspection(sessionId, failure) else throw failure
            }
            .copy(reasonCode = reasonCode)
        sendRecoveryInspection(requestId, inspection)
        if (inspection.status == RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY) {
            val row = ensureStore().sessions().session(sessionId)
            activeRow = row
            publish(stateFor(sessionId, RecordingStatus.EMPTY_STOPPED,
                REASON_USER_ABANDONED_EMPTY, row))
        } else {
            publish(stateFor(
                sessionId,
                RecordingStatus.RECOVERY_REQUIRED,
                reasonCode,
                activeRow ?: ensureStore().sessions().session(sessionId),
            ))
        }
        stopAfterCommand(startId)
    }

    private fun resumeInspectedSession(sessionId: String, requestId: String, startId: Int) {
        val store = ensureStore()
        val recovery = ensureSessions().recover(sessionId)
        if (recovery.status != com.example.shanji.dev.data.SessionRecoveryStatus.READY) {
            sendRecoveryInspection(requestId, inspectWithQuiescenceProof(sessionId))
            publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_JOURNAL_RECOVERY_REQUIRED, recovery.session))
            stopAfterCommand(startId)
            return
        }
        val resumed = ensureSessions().resume(sessionId, recovery.session.revision)
        activeRow = store.sessions().session(sessionId) ?: resumed
        previousElapsedRealtimeNanos = null
        currentSessionId = sessionId
        publish(stateFor(sessionId, RecordingStatus.RECORDING, row = activeRow))
        mainHandler.post { requestLocationUpdates(sessionId) }
    }

    private fun finishInspectedSession(
        sessionId: String,
        inspected: RecoveryInspection,
        requestId: String,
        startId: Int,
    ) {
        val revision = inspected.inspectedRevision ?: throw CheckpointConflictException()
        ensureFinalizer().complete(sessionId, revision)
        val completed = ensureStore().sessions().session(sessionId)
        publish(stateFor(sessionId, RecordingStatus.COMPLETED, row = completed))
        stopAfterCommand(startId)
    }

    private fun isRecoverySessionQuiescent(sessionId: String): Boolean {
        if (currentSessionId == null) return !acceptingLocations && locationListener == null
        return currentSessionId == sessionId && currentState?.status == RecordingStatus.RECOVERY_REQUIRED
    }

    /** Called only on the serial writer after earlier sample tasks have drained. */
    private fun isRecoverySessionQuiescentOnWriter(sessionId: String): Boolean =
        !acceptingLocations && (currentSessionId == null || (currentSessionId == sessionId &&
            currentState?.status == RecordingStatus.RECOVERY_REQUIRED))

    /** Allows the temporary STARTING state created by an explicit recovered-resume command. */
    private fun isRecoveredActionQuiescentOnWriter(sessionId: String, action: RecoveryAction): Boolean {
        if (acceptingLocations) return false
        return when {
            currentSessionId == null -> true
            currentSessionId != sessionId -> false
            currentState?.status == RecordingStatus.RECOVERY_REQUIRED -> true
            action == RecoveryAction.RESUME && currentState?.status == RecordingStatus.STARTING &&
                currentState?.reasonCode == REASON_RECOVERY_ACTION_PENDING -> true
            else -> false
        }
    }

    private fun inspectWithQuiescenceProof(sessionId: String): RecoveryInspection {
        return inspectWithQuiescenceProofAndProof(sessionId).second
    }

    private fun inspectWithQuiescenceProofAndProof(
        sessionId: String,
    ): Pair<WriterQuiescenceProof, RecoveryInspection> {
        val row = ensureStore().sessions().session(sessionId)
        val proof = WriterQuiescenceProof(sessionId, row?.revision)
        return proof to ensureSessions().inspectRecovery(sessionId, proof)
    }

    private fun inspectWithoutProof(sessionId: String): RecoveryInspection =
        ensureSessions().inspectRecovery(sessionId, null)

    private fun failedInspection(sessionId: String, failure: Exception): RecoveryInspection =
        RecoveryInspection(
            sessionId = sessionId,
            inspectedRevision = null,
            rowState = null,
            activeSlot = null,
            durableSequence = null,
            durablePointCount = null,
            currentSegmentNo = null,
            journalFormatVersion = null,
            journalTail = null,
            validEntryCount = null,
            observedLastSequence = null,
            confirmedPrefixMatches = null,
            unconfirmedEntryCount = 0,
            journalSizeBytes = null,
            journalSha256 = null,
            status = RecoveryInspectionStatus.CORRUPT,
            allowedActions = emptySet(),
            reasonCode = failureReason(failure),
        )

    private fun sendRecoveryInspection(requestId: String, inspection: RecoveryInspection) {
        sendBroadcast(RecoveryInspectionBroadcast.toIntent(this, requestId, inspection))
    }

    private fun reportRecoveryInspectionAfterBarrier(sessionId: String, requestId: String, startId: Int) {
        writer.execute {
            val inspection = runCatching { inspectWithQuiescenceProof(sessionId) }
                .getOrElse { failure ->
                    if (failure is Exception) failedInspection(sessionId, failure) else throw failure
                }
            sendRecoveryInspection(requestId, inspection)
            stopAfterCommand(startId)
        }
    }

    private fun requestLocationUpdates(sessionId: String) {
        if (currentSessionId != sessionId) return
        try {
            val requirements = RecordingServiceController.requirementsFor(this)
            val preflight = recordingPreflightFailure(requirements)
            if (preflight != null) {
                acceptingLocations = false
                removeLocationUpdates()
                publish(stateFor(sessionId, preflight, preflight.name))
                return
            }
            locationPrecision = requirements.precision
            // An earlier registration can leave snapshots queued on the application writer.
            // Session identity alone cannot distinguish registrations of that same session.
            removeLocationUpdates()
            val registrationEpoch = locationRegistrationEpoch
            val startFixGate = startFixGateFactory()
            val registeredAtElapsedNanos = SystemClock.elapsedRealtimeNanos()
            samplingWindow = registrationEpoch to registeredAtElapsedNanos
            traceLater(SamplingDiagnosticEvent.LISTENER_REQUESTED, registrationEpoch, diagnosticSessionId = sessionId)
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (!acceptingLocations || currentSessionId != sessionId ||
                        locationRegistrationEpoch != registrationEpoch) {
                        traceLater(SamplingDiagnosticEvent.CALLBACK_IGNORED, registrationEpoch, ignoredCallbackReason(sessionId, registrationEpoch), sessionId)
                        return
                    }
                    val actualPrecision = RecordingServiceController.requirementsFor(this@RecordingLocationService).precision
                    if (actualPrecision == RecordingLocationPrecision.NONE) {
                        traceLater(SamplingDiagnosticEvent.CALLBACK_IGNORED, registrationEpoch, "access_revoked", sessionId)
                        acceptingLocations = false
                        revokeLocationAccess(sessionId, activeRow, latestStartId)
                        return
                    }
                    locationPrecision = actualPrecision
                    val receivedAtMs = System.currentTimeMillis()
                    val receivedAtElapsedNanos = SystemClock.elapsedRealtimeNanos()
                    val snapshot = Location(location)
                    val pressure = pressureCapture.at(snapshot.elapsedRealtimeNanos, receivedAtElapsedNanos)
                    val startupCaptured = runCatching { startupRuntime?.capture { identity ->
                        StartupObservation(identity, activeRow?.takeIf { it.id == sessionId }?.currentSegmentNo ?: 0,
                            snapshot.elapsedRealtimeNanos, receivedAtElapsedNanos, snapshot.latitude, snapshot.longitude,
                            snapshot.provider, if (snapshot.hasAccuracy()) snapshot.accuracy.toDouble() else null,
                            snapshot.isFromMockProvider, observedAtUtcMillis = snapshot.time, receivedAtUtcMillis = receivedAtMs)
                    } }.getOrNull()
                    // Immutable quality capture at receipt; never retained as a platform Location or used by policy.
                    val quality = qualityDiagnostics?.let {
                        runCatching {
                            LocationQualitySnapshot.capture(snapshot, receivedAtElapsedNanos,
                                gnssDiagnostics?.snapshot(receivedAtElapsedNanos) ?: GnssQualitySnapshot("inactive")).copy(
                                    motion = runCatching { motionDiagnostics?.snapshot(snapshot.elapsedRealtimeNanos, receivedAtElapsedNanos) }.getOrNull())
                        }.getOrNull()
                    }
                    writer.execute { recordLocationWithStartup(sessionId, snapshot, receivedAtMs, registrationEpoch,
                        registeredAtElapsedNanos, receivedAtElapsedNanos, quality, startupCaptured, pressure, startFixGate) }
                }

                override fun onProviderDisabled(provider: String) {
                    if (provider != LocationManager.GPS_PROVIDER || currentSessionId != sessionId ||
                        locationRegistrationEpoch != registrationEpoch) return
                    traceLater(SamplingDiagnosticEvent.PROVIDER_DISABLED, registrationEpoch, diagnosticSessionId = sessionId)
                    acceptingLocations = false
                    removeLocationUpdates()
                    val disabledEpoch = locationRegistrationEpoch
                    writer.execute {
                        if (locationRegistrationEpoch != disabledEpoch || currentSessionId != sessionId) return@execute
                        val row = activeRow
                        val requirements = RecordingServiceController.requirementsFor(this@RecordingLocationService)
                        if (requirements.precision == RecordingLocationPrecision.NONE) {
                            revokeLocationAccess(sessionId, row, latestStartId)
                            return@execute
                        }
                        val blocked = recordingPreflightFailure(requirements)
                        publish(stateFor(sessionId, blocked ?: RecordingStatus.PAUSED, blocked?.name, row))
                    }
                }
            }
            locationListener = listener
            listenerSessionId = sessionId
            acceptingLocations = true
            pressureCapture.start(registeredAtElapsedNanos)
            runCatching { startStartupObservation(sessionId, registrationEpoch, registeredAtElapsedNanos) }
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                SAMPLE_INTERVAL_MS,
                MIN_DISTANCE_METERS,
                listener,
                mainHandler.looper,
            )
            traceLater(SamplingDiagnosticEvent.LISTENER_REGISTERED, registrationEpoch, diagnosticSessionId = sessionId)
            gnssDiagnostics?.start()
            rawGnssDiagnostics?.start(registrationEpoch)
            motionDiagnostics?.start()
            if (activeRow == null) publish(stateFor(sessionId, RecordingStatus.WAITING_FOR_FIRST_FIX))
            else publish(stateFor(sessionId, RecordingStatus.RECORDING, row = activeRow))
        } catch (_: SecurityException) {
            pressureCapture.stop()
            traceLater(SamplingDiagnosticEvent.LISTENER_REQUEST_FAILED, diagnosticSessionId = sessionId)
            revokeLocationAccess(sessionId, activeRow, latestStartId)
        } catch (_: IllegalArgumentException) {
            pressureCapture.stop()
            traceLater(SamplingDiagnosticEvent.LISTENER_REQUEST_FAILED, diagnosticSessionId = sessionId)
            acceptingLocations = false
            runCatching { startupRuntime?.close("REGISTRATION_FAILED") }
            publish(stateFor(sessionId, RecordingStatus.GPS_PROVIDER_UNAVAILABLE, RecordingStatus.GPS_PROVIDER_UNAVAILABLE.name, activeRow))
        }
    }

    // Preserve the original internal entry point used by existing isolation regressions.
    private fun recordLocation(sessionId: String, location: Location, receivedAtMs: Long, registrationEpoch: Long,
        registeredAtElapsedNanos: Long, receivedAtElapsedNanos: Long, quality: LocationQualitySnapshot?) =
        recordLocationWithStartup(sessionId, location, receivedAtMs, registrationEpoch, registeredAtElapsedNanos,
            receivedAtElapsedNanos, quality, null)

    private fun recordLocationWithStartup(
        sessionId: String,
        location: Location,
        receivedAtMs: Long,
        registrationEpoch: Long,
        registeredAtElapsedNanos: Long,
        receivedAtElapsedNanos: Long,
        quality: LocationQualitySnapshot?,
        startupCaptured: StartupCapturedObservation?,
        pressure: PressureObservation? = null,
        startFixGate: RecordingStartFixGate? = null,
    ) {
        var qualityAccepted = false
        val priorDurablePoints = activeRow?.durablePointCount ?: 0L
        val writerDelayMs = ((SystemClock.elapsedRealtimeNanos() - receivedAtElapsedNanos) / 1_000_000L).coerceAtLeast(0L)
        var outcome: SamplingDiagnosticEvent? = null
        var outcomeReason: String? = null
        try {
            if (!acceptingLocations || currentSessionId != sessionId ||
                locationRegistrationEpoch != registrationEpoch) {
                outcome = SamplingDiagnosticEvent.CALLBACK_IGNORED
                outcomeReason = ignoredCallbackReason(sessionId, registrationEpoch)
                return
            }
            val initialPrecision = RecordingServiceController.requirementsFor(this).precision
            if (initialPrecision == RecordingLocationPrecision.NONE) {
                revokeLocationAccess(sessionId, activeRow, latestStartId)
                return
            }
            locationPrecision = initialPrecision
            // Use the observation's monotonic time, not UTC or writer execution time. Historical
            // journals are unchanged; this fence applies only to new platform callbacks.
            val observationFailure = when {
                location.isFromMockProvider -> "mock_location"
                location.elapsedRealtimeNanos < registeredAtElapsedNanos ||
                    location.elapsedRealtimeNanos > receivedAtElapsedNanos -> "location_observation_time"
                else -> null
            }
            if (observationFailure != null) {
                if (startFixGate?.ready == false) startFixGate.reset()
                outcome = SamplingDiagnosticEvent.CALLBACK_REJECTED
                outcomeReason = observationFailure
                val row = activeRow
                publish(stateFor(sessionId,
                    if (row == null) RecordingStatus.WAITING_FOR_FIRST_FIX else RecordingStatus.RECORDING,
                    observationFailure, row, latestAccuracy = location.horizontalAccuracyMetersOrNull(),
                    latestVerticalAccuracy = location.verticalAccuracyMetersOrNull()))
                return
            }
            val previousElapsed = previousElapsedRealtimeNanos
            val actualIntervalMs = previousElapsed?.let {
                ((location.elapsedRealtimeNanos - it) / 1_000_000L).takeIf { interval -> interval >= 0L }
            }
            val row = activeRow
            val sample = RecordedSample(
                sessionId = sessionId,
                sequence = (row?.durableSequence ?: 0L) + 1L,
                segmentIndex = row?.currentSegmentNo ?: 0,
                latitudeDeg = location.latitude,
                longitudeDeg = location.longitude,
                capturedAtMsUtc = location.time,
                elapsedRealtimeNanos = location.elapsedRealtimeNanos,
                provider = location.provider?.takeIf(String::isNotBlank) ?: LocationManager.GPS_PROVIDER,
                horizontalAccuracyM = location.horizontalAccuracyMetersOrNull(),
                altitudeM = location.altitudeMetersOrNull(),
                verticalAccuracyM = location.verticalAccuracyMetersOrNull(),
                receivedAtMsUtc = receivedAtMs,
                pressure = pressure,
            )
            if (startFixGate != null && !startFixGate.ready) {
                val initial = validator.decide(sample, null, samplePolicy)
                val valid = initial.status == SampleDecisionStatus.ACCEPTED
                if (!valid) startFixGate.reset()
                if (!valid || !startFixGate.observe(sample.elapsedRealtimeNanos, receivedAtElapsedNanos,
                        sample.horizontalAccuracyM)) {
                    outcome = SamplingDiagnosticEvent.CALLBACK_REJECTED
                    outcomeReason = if (valid) "startup_stabilizing" else initial.reason
                    publish(stateFor(sessionId,
                        if (row == null) RecordingStatus.WAITING_FOR_FIRST_FIX else RecordingStatus.RECORDING,
                        outcomeReason, row, sample.horizontalAccuracyM, actualIntervalMs, sample.verticalAccuracyM))
                    previousElapsedRealtimeNanos = location.elapsedRealtimeNanos
                    return
                }
            }
            if (row == null) {
                val firstDecision = validator.decide(sample, null, samplePolicy)
                if (firstDecision.status != SampleDecisionStatus.ACCEPTED) {
                    outcome = SamplingDiagnosticEvent.CALLBACK_REJECTED
                    outcomeReason = firstDecision.reason
                    publish(stateFor(sessionId, RecordingStatus.WAITING_FOR_FIRST_FIX, firstDecision.reason,
                        latestAccuracy = sample.horizontalAccuracyM, actualIntervalMs = actualIntervalMs,
                        latestVerticalAccuracy = sample.verticalAccuracyM))
                    previousElapsedRealtimeNanos = location.elapsedRealtimeNanos
                    return
                }
                val store = ensureStore()
                if (store.sessions().active() != null) {
                    outcome = SamplingDiagnosticEvent.CALLBACK_IGNORED
                    outcomeReason = "active_session_exists"
                    acceptingLocations = false
                    publish(stateFor(sessionId, RecordingStatus.RECOVERY_REQUIRED, REASON_ACTIVE_SESSION_EXISTS))
                    mainHandler.post { removeLocationUpdates() }
                    return
                }
                val selection = pendingRouteSelection?.takeIf { it.first == sessionId }
                val starting = ensureSessions().start(sessionId, selection?.second, selection?.third)
                val recording = ensureSessions().beginRecording(sessionId, starting.revision)
                activeRow = store.sessions().session(sessionId) ?: recording
            }
            val current = activeRow ?: throw ActiveSessionConflictException()
            val writePrecision = RecordingServiceController.requirementsFor(this).precision
            val decision = writeWithLocationAccess(
                precision = writePrecision,
                onAccessRevoked = { revokeLocationAccess(sessionId, activeRow, latestStartId) },
            ) {
                ensureSessions().appendCheckpoint(sessionId, current.revision, sample, samplePolicy)
            } ?: return
            locationPrecision = writePrecision
            previousElapsedRealtimeNanos = location.elapsedRealtimeNanos
            if (decision.status != SampleDecisionStatus.ACCEPTED) {
                outcome = SamplingDiagnosticEvent.CALLBACK_REJECTED
                outcomeReason = decision.reason
                publish(stateFor(sessionId, RecordingStatus.RECORDING, decision.reason, activeRow,
                    sample.horizontalAccuracyM, actualIntervalMs, sample.verticalAccuracyM))
                return
            }
            qualityAccepted = true
            outcome = SamplingDiagnosticEvent.CHECKPOINT_ACCEPTED
            activeRow = ensureStore().sessions().session(sessionId)
                ?: throw ActiveSessionConflictException()
            lastAcceptedFix = registrationEpoch to sample.elapsedRealtimeNanos
            publish(stateFor(sessionId, RecordingStatus.RECORDING, row = activeRow,
                latestAccuracy = sample.horizontalAccuracyM, actualIntervalMs = actualIntervalMs,
                latestVerticalAccuracy = sample.verticalAccuracyM))
        } catch (failure: SecurityException) {
            acceptingLocations = false
            fail(sessionId, REASON_LOCATION_ACCESS_REVOKED, null)
        } catch (failure: Exception) {
            acceptingLocations = false
            fail(sessionId, failureReason(failure), null)
        } finally {
            runCatching {
                startupRuntime?.submitDecision(startupCaptured,
                    when (outcome) {
                        SamplingDiagnosticEvent.CHECKPOINT_ACCEPTED -> StartupInputDisposition.OBSERVED
                        SamplingDiagnosticEvent.CALLBACK_REJECTED -> StartupInputDisposition.REJECTED
                        else -> StartupInputDisposition.INVALID
                    }, outcomeReason ?: outcome?.name ?: "RECORDER_DECISION_UNAVAILABLE")
            }
            // Capture remains at receipt; selection runs only after the existing durable decision.
            // Diagnostic failure, throttling or queue pressure can never change that decision.
            runCatching {
                if (qualityLogSelection.shouldLog(sessionId, registrationEpoch,
                        receivedAtElapsedNanos, qualityAccepted, outcomeReason)) {
                    // Keep original receipt time and pre-write count even though logging is deferred.
                    trace(SamplingDiagnosticEvent.CALLBACK_RECEIVED, receivedAtElapsedNanos, registrationEpoch,
                        durablePoints = priorDurablePoints, writerDelayMs = writerDelayMs, diagnosticSessionId = sessionId)
                    outcome?.let { trace(it, receivedAtElapsedNanos, registrationEpoch, outcomeReason, diagnosticSessionId = sessionId) }
                    val log = qualityDiagnostics
                    val motionTarget = motionLog
                    if (log != null && quality != null && (qualityAccepted || (acceptingLocations &&
                            currentSessionId == sessionId && locationRegistrationEpoch == registrationEpoch))) {
                        samplingDiagnosticDispatcher.offer {
                            val qualityWritten = log.append(sessionId, registrationEpoch, receivedAtElapsedNanos, quality)
                            val motionWritten = quality.motion?.let { motionTarget?.append(sessionId, registrationEpoch,
                                location.elapsedRealtimeNanos, it) } ?: true
                            qualityWritten && motionWritten
                        }
                    }
                }
            }
        }
    }

    private fun ensureStore(): ImportDatabase = database ?: ImportDatabase.open(applicationContext).also { database = it }

    private fun ensureSessions(): ActiveSessionRepository = sessions ?: ActiveSessionRepository(
        ensureStore(), filesDir,
    ).also { sessions = it }

    private fun ensureFinalizer(): RecordedSessionFinalizer = finalizer ?: RecordedSessionFinalizer(
        ensureStore(), filesDir,
    ).also { finalizer = it }

    private fun promoteToLocationForeground(sessionId: String) {
        val notification = buildNotification(sessionId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStartId = latestStartId
        foregroundStarted = true
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ))
    }

    private fun buildNotification(sessionId: String): Notification {
        val paused = currentState?.status == RecordingStatus.PAUSED
        val title = NOTIFICATION_TITLE
        val text = recordingNotificationText(currentState)
        val openIntent = recordingNotificationOpenIntent(this)
        val openPending = PendingIntent.getActivity(
            this, OPEN_REQUEST_CODE, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val firstAction = if (paused) RecordingServiceController.actionResume() else RecordingServiceController.actionPause()
        val firstLabel = if (paused) NOTIFICATION_RESUME_ACTION else NOTIFICATION_PAUSE_ACTION
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPending)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, firstLabel, servicePendingIntent(firstAction, sessionId, firstAction.hashCode()))
            .addAction(0, "查看记录", openPending)
            .build()
    }

    private fun servicePendingIntent(action: String, sessionId: String, requestCode: Int): PendingIntent {
        val intent = RecordingServiceController.requestIntent(this, action, sessionId)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun publish(state: RecordingServiceState): Unit = synchronized(publicationLock) {
        val decorated = runCatching { withStartupObservation(state) }.getOrElse {
            state.copy(startupObservationState = null, startupRetentionStatus = null, startupObservationCount = 0,
                startupAckCount = 0, startupReason = null, startupWindowSessionId = null, startupRegistrationEpoch = null,
                currentRegistrationEpoch = null, startupSegmentIndex = null, startupObservationGap = false, startupFirstObservationOrdinal = null, startupFirstReceivedElapsedNanos = null,
                startupFirstAckElapsedNanos = null, startupStatePublishedElapsedNanos = null)
        }
        val visibleState = decorated.copy(notificationVisibility = notificationVisibility())
            .withStartupPublicationTime { SystemClock.elapsedRealtimeNanos() }
        currentState = visibleState
        sendBroadcast(visibleState.toBroadcastIntent(this))
        if (foregroundStarted) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(state.sessionId ?: ""))
        }
    }

    private fun notificationVisibility(): RecordingNotificationVisibility {
        val permissionGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val appNotificationsEnabled = androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
        val channelEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).getNotificationChannel(NOTIFICATION_CHANNEL_ID)?.importance !=
                NotificationManager.IMPORTANCE_NONE
        } else true
        return if (permissionGranted && appNotificationsEnabled && channelEnabled) {
            RecordingNotificationVisibility.VISIBLE
        } else RecordingNotificationVisibility.MAY_BE_HIDDEN
    }

    private fun stateFor(
        sessionId: String,
        status: RecordingStatus,
        reasonCode: String? = null,
        row: com.example.shanji.dev.data.ActiveSessionRow? = null,
        latestAccuracy: Double? = null,
        actualIntervalMs: Long? = null,
        latestVerticalAccuracy: Double? = null,
    ): RecordingServiceState {
        val effectiveRow = row ?: activeRow?.takeIf { it.id == sessionId }
        val timingActive = acceptingLocations && currentSessionId == sessionId &&
            status in setOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING)
        val epoch = locationRegistrationEpoch
        return RecordingServiceState(
            sessionId = sessionId,
            status = status,
            durableSequence = effectiveRow?.durableSequence ?: 0L,
            durablePointCount = effectiveRow?.durablePointCount ?: 0L,
            segmentIndex = effectiveRow?.currentSegmentNo ?: 0,
            reasonCode = reasonCode,
            locationPrecision = locationPrecision,
            latestHorizontalAccuracyM = latestAccuracy,
            latestVerticalAccuracyM = latestVerticalAccuracy,
            lastSampleIntervalMs = actualIntervalMs,
            samplingStartedElapsedRealtimeNanos = samplingWindow?.takeIf { timingActive && it.first == epoch }?.second,
            lastAcceptedElapsedRealtimeNanos = lastAcceptedFix?.takeIf { timingActive && it.first == epoch }?.second,
        )
    }

    private fun failureReason(failure: Exception): String = when (failure) {
        is SecurityException -> REASON_LOCATION_ACCESS_REVOKED
        is JournalNeedsRecoveryException, is CheckpointConflictException -> REASON_JOURNAL_RECOVERY_REQUIRED
        is ActiveSessionConflictException -> REASON_ACTIVE_SESSION_EXISTS
        else -> REASON_STORAGE_FAILURE
    }

    private fun fail(sessionId: String, reasonCode: String, startId: Int?) {
        traceLater(SamplingDiagnosticEvent.RECORDING_FAILED, diagnosticSessionId = sessionId)
        acceptingLocations = false
        val row = runCatching { database?.sessions()?.session(sessionId) }.getOrNull()
        publish(stateFor(sessionId, RecordingStatus.FAILED, reasonCode, row))
        mainHandler.post {
            acceptingLocations = false
            removeLocationUpdates()
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            if (startId != null) stopSelfResult(startId) else stopSelf()
        }
    }

    private fun revokeLocationAccess(
        sessionId: String,
        row: com.example.shanji.dev.data.ActiveSessionRow?,
        startId: Int,
    ) {
        traceLater(SamplingDiagnosticEvent.ACCESS_REVOKED, diagnosticSessionId = sessionId)
        acceptingLocations = false
        locationPrecision = RecordingLocationPrecision.NONE
        publish(stateFor(sessionId, RecordingStatus.PERMISSION_REQUIRED, REASON_LOCATION_ACCESS_REVOKED, row))
        mainHandler.post {
            if (currentSessionId != null && currentSessionId != sessionId) return@post
            if (currentSessionId == sessionId && currentState?.reasonCode != REASON_LOCATION_ACCESS_REVOKED) return@post
            if (currentSessionId == sessionId) removeLocationUpdates()
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelfResult(startId)
        }
    }

    private fun stopAfterCommand(startId: Int, removeForeground: Boolean = true) {
        mainHandler.post {
            // REFRESH does not establish a foreground; a later successful START/RESUME does.
            // Compare the original command ID, even if an old writer queues this stop late.
            if (startId < foregroundStartId) return@post
            if (removeForeground) {
                if (foregroundStarted) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foregroundStarted = false
                }
                stopSelfResult(startId)
            } else if (!foregroundStarted) {
                stopSelfResult(startId)
            }
        }
    }

    private fun removeLocationUpdates() {
        pressureCapture.stop()
        runCatching { startupRuntime?.close("REGISTRATION_ENDED") }
        rawGnssDiagnostics?.stop()
        previousRawEpoch = null
        gnssDiagnostics?.stop()
        motionDiagnostics?.stop()
        val removedEpoch = locationRegistrationEpoch
        locationRegistrationEpoch += 1L
        val listener = locationListener ?: return
        val removedSessionId = listenerSessionId
        val removed = runCatching { locationManager.removeUpdates(listener) }.isSuccess
        locationListener = null
        listenerSessionId = null
        traceLater(if (removed) SamplingDiagnosticEvent.LISTENER_REMOVED else SamplingDiagnosticEvent.LISTENER_REMOVAL_FAILED,
            removedEpoch, diagnosticSessionId = removedSessionId)
    }

    private fun createStartupRuntime(): StartupObservationRuntime {
        val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(16),
            { task -> Thread(task, "shanji-startup-observation-writer").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
        startupWriter = executor
        // Explicit debug experiment only: 5m/20s/8 is not calibrated positioning accuracy.
        return StartupObservationRuntime(ExperimentalStartupPolicy(5.0, 15_000_000_000L, 20_000_000_000L, 8, 64), 16,
            SystemClock::elapsedRealtimeNanos,
            schedule = { delayNanos, action ->
                val runnable = Runnable { runCatching { action() } }
                val delayMillis = delayNanos / 1_000_000L + if (delayNanos % 1_000_000L != 0L) 1L else 0L
                if (!mainHandler.postDelayed(runnable, delayMillis)) throw IllegalStateException("timer unavailable")
                val cancel: () -> Unit = { mainHandler.removeCallbacks(runnable) }
                cancel
            }, postMain = { action ->
                if (!mainHandler.post { runCatching { action() } }) throw IllegalStateException("main dispatcher unavailable")
            }, writer = executor,
            appendFactory = { token, guard ->
                startupAppendFactory?.invoke(token, guard) ?: run {
                    val store = StartupObservationStore(File(filesDir, "startup-observations"),
                        StartupObservationStoreLimits(8192, 32768, 8_388_608, 64, 128, 32768), guard)
                    val operation: (StartupObservation) -> StartupStoreAppendResult = { observation -> store.append(token, observation) }
                    operation
                }
            }, authorized = { token ->
                acceptingLocations && currentSessionId == token.sessionId && locationRegistrationEpoch == token.registrationEpoch &&
                    (activeRow?.takeIf { it.id == token.sessionId }?.currentSegmentNo ?: 0) == token.segmentIndex &&
                    runCatching { recordingPreflightFailure(RecordingServiceController.requirementsFor(this)) == null }.getOrDefault(false)
            }, onSnapshot = { snapshot ->
                runCatching {
                    synchronized(publicationLock) {
                        val token = snapshot.window
                        val state = currentState
                        if (token != null && state != null && acceptingLocations &&
                            currentSessionId == token.sessionId && state.sessionId == token.sessionId &&
                            locationRegistrationEpoch == token.registrationEpoch && state.segmentIndex == token.segmentIndex) {
                            publish(state)
                        }
                    }
                }
            })
    }

    private fun startStartupObservation(sessionId: String, registration: Long, registered: Long) {
        if (startupRuntime == null) return
        val timing = startupCommandTiming?.takeIf { it.first == sessionId }
        val button = timing?.second
        val service = timing?.third
        if (button == null || service == null || button > service || service > registered) {
            startupDisabledReason = "MISSING_OR_INVALID_COMMAND_CLOCK"
            return
        }
        startupDisabledReason = null
        runCatching {
            startupRuntime?.start(StartupWindowToken.withDuration(sessionId, registration,
                activeRow?.takeIf { it.id == sessionId }?.currentSegmentNo ?: 0, button, service, registered, 20_000_000_000L))
        }.onFailure { startupDisabledReason = "STARTUP_RUNTIME_UNAVAILABLE" }
    }

    private fun withStartupObservation(state: RecordingServiceState): RecordingServiceState {
        if (startupRuntime == null) return state.copy(startupFirstObservationOrdinal = null,
            startupFirstReceivedElapsedNanos = null, startupFirstAckElapsedNanos = null, startupStatePublishedElapsedNanos = null)
        val epoch = locationRegistrationEpoch
        val snapshot = startupRuntime?.snapshot?.takeIf { value -> value.window?.let { token ->
            token.sessionId == state.sessionId && token.registrationEpoch == epoch && token.segmentIndex == state.segmentIndex
        } == true }
        if (snapshot == null) {
            val disabled = startupDisabledReason?.takeIf { acceptingLocations && state.sessionId == currentSessionId }
            return state.copy(startupObservationState = disabled?.let { "DISABLED" },
                startupRetentionStatus = disabled?.let { "UNAVAILABLE" }, startupObservationCount = 0, startupAckCount = 0,
                startupReason = disabled, startupWindowSessionId = disabled?.let { state.sessionId },
                startupRegistrationEpoch = disabled?.let { epoch }, currentRegistrationEpoch = epoch,
                startupSegmentIndex = disabled?.let { state.segmentIndex }, startupObservationGap = disabled != null, startupFirstObservationOrdinal = null, startupFirstReceivedElapsedNanos = null,
                startupFirstAckElapsedNanos = null, startupStatePublishedElapsedNanos = null)
        }
        return state.copy(startupObservationState = snapshot.observation.observationState.name,
            startupRetentionStatus = snapshot.retentionStatus.name, startupObservationCount = snapshot.receivedCount,
            startupAckCount = snapshot.ackCount, startupReason = snapshot.reason,
            startupWindowSessionId = snapshot.window?.sessionId, startupRegistrationEpoch = snapshot.window?.registrationEpoch,
            currentRegistrationEpoch = epoch, startupSegmentIndex = snapshot.window?.segmentIndex,
            startupObservationGap = snapshot.gapDetected,
            startupFirstObservationOrdinal = snapshot.firstObservationOrdinal,
            startupFirstReceivedElapsedNanos = snapshot.firstObservationReceivedElapsedNanos,
            startupFirstAckElapsedNanos = snapshot.firstObservationAckElapsedNanos,
            startupStatePublishedElapsedNanos = null)
    }

    private fun traceRawGnssEvent(event: GnssMeasurementsEvent, generation: Long, receipt: Long) {
        val log = rawObservationLog ?: return
        val sessionId = currentSessionId ?: return
        if (!acceptingLocations || generation != locationRegistrationEpoch) return
        val ordinal = rawObservationOrdinal++
        val epoch = runCatching { RawGnssObservation.capture(event, generation, receipt) }.getOrNull() ?: return
        val checkedAt = SystemClock.elapsedRealtimeNanos()
        val previous = previousRawEpoch?.takeIf { it.first == sessionId && it.second.registration == generation }?.second
        val quality = runCatching { RawGnssObservation.timeQuality(epoch, checkedAt, previous) }.getOrNull() ?: return
        previousRawEpoch = sessionId to epoch
        // Capture immutable scalar facts; no platform event or Service enters the writer queue.
        samplingDiagnosticDispatcher.offer { log.append(sessionId, generation, ordinal, checkedAt, epoch, quality) }
    }

    // Independent debug facts: never fed into sample acceptance, coordinates or navigation.
    private fun traceRawGnssSnapshot(value: RawGnssDiagnosticSnapshot) {
        val log = rawGnssLog ?: return
        val sessionId = currentSessionId ?: return
        val registration = locationRegistrationEpoch
        if (!acceptingLocations || value.generation != registration) return
        val loggedAt = SystemClock.elapsedRealtimeNanos()
        samplingDiagnosticDispatcher.offer { log.append(sessionId, registration, loggedAt, value) }
    }

    private fun traceLater(event: SamplingDiagnosticEvent, registration: Long = locationRegistrationEpoch, reason: String? = null,
        diagnosticSessionId: String? = currentSessionId) {
        if (samplingDiagnostics == null) return
        val observedAt = SystemClock.elapsedRealtimeNanos()
        val durablePoints = activeRow?.durablePointCount ?: 0L
        trace(event, observedAt, registration, reason, durablePoints, diagnosticSessionId = diagnosticSessionId)
    }

    private fun trace(event: SamplingDiagnosticEvent, elapsedNanos: Long, registration: Long, reason: String? = null,
        durablePoints: Long = activeRow?.durablePointCount ?: 0L, writerDelayMs: Long? = null,
        diagnosticSessionId: String? = currentSessionId) {
        val log = samplingDiagnostics ?: return
        // Capture values and the logger, not the Service or Location. File I/O cannot delay checkpoints.
        // durablePoints is the service's active-row snapshot, not a certified count for the source token.
        samplingDiagnosticDispatcher.offer {
            log.append(event, elapsedNanos, registration, durablePoints, reason, writerDelayMs, diagnosticSessionId)
        }
    }

    private fun ignoredCallbackReason(sessionId: String, registration: Long): String = when {
        locationRegistrationEpoch != registration -> "stale_registration"
        currentSessionId != sessionId -> "other_session"
        else -> "inactive_registration"
    }

    private fun Location.horizontalAccuracyMetersOrNull(): Double? =
        if (hasAccuracy()) accuracy.toDouble() else null

    private fun Location.altitudeMetersOrNull(): Double? = if (hasAltitude()) altitude else null

    private fun Location.verticalAccuracyMetersOrNull(): Double? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasVerticalAccuracy()) verticalAccuracyMeters.toDouble() else null

    companion object {
        private const val NOTIFICATION_ID = 0x534A
        private const val NOTIFICATION_CHANNEL_ID = "recording-location"
        private const val NOTIFICATION_CHANNEL_NAME = "轨迹记录"
        private const val NOTIFICATION_TITLE = "山迹轨迹记录"
        private const val NOTIFICATION_PAUSE_ACTION = "暂停"
        private const val NOTIFICATION_RESUME_ACTION = "继续"
        private const val SAMPLE_INTERVAL_MS = 5_000L // Calibration request only; Android does not guarantee this callback cadence.
        private const val MIN_DISTANCE_METERS = 0f
        private const val OPEN_REQUEST_CODE = 1

        private const val REASON_INVALID_SESSION = "INVALID_SESSION_ID"
        private const val REASON_UNKNOWN_COMMAND = "UNKNOWN_COMMAND"
        private const val REASON_ACTIVE_SESSION_EXISTS = "ACTIVE_SESSION_EXISTS"
        private const val REASON_SESSION_NOT_ACTIVE = "SESSION_NOT_ACTIVE"
        private const val REASON_SESSION_NOT_RUNNING = "SESSION_NOT_RUNNING"
        private const val REASON_SESSION_NOT_RECORDING = "SESSION_NOT_RECORDING"
        private const val REASON_EMPTY_SESSION_REQUIRES_DISCARD = "EMPTY_SESSION_REQUIRES_DISCARD_POLICY"
        private const val REASON_USER_ABANDONED_EMPTY = "USER_ABANDONED_EMPTY"
        private const val REASON_JOURNAL_RECOVERY_REQUIRED = "JOURNAL_RECOVERY_REQUIRED"
        private const val REASON_LOCATION_ACCESS_REVOKED = "LOCATION_ACCESS_REVOKED"
        private const val REASON_RECOVERY_ACTION_PENDING = "RECOVERY_ACTION_PENDING"
        private const val REASON_STORAGE_FAILURE = "STORAGE_FAILURE"
    }
}

/** Timestamp of the broadcast API entry, never a screen-render or delivery receipt. */
internal fun RecordingServiceState.withStartupPublicationTime(now: () -> Long?): RecordingServiceState {
    val validIdentity = startupFirstObservationOrdinal?.let { it >= 0L } == true &&
        startupFirstReceivedElapsedNanos?.let { it >= 0L } == true &&
        sessionId != null && startupWindowSessionId == sessionId &&
        startupRegistrationEpoch != null && startupRegistrationEpoch == currentRegistrationEpoch &&
        startupSegmentIndex == segmentIndex
    val published = if (validIdentity) runCatching { now() }.getOrNull()?.takeIf { it >= 0L } else null
    return copy(startupStatePublishedElapsedNanos = published)
}
