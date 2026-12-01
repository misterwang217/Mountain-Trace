package com.example.shanji.dev.recording

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import java.io.Closeable
import java.util.UUID

const val RECORDING_SERVICE_CONTRACT_VERSION = "recording-fgs/0.1-draft"

enum class RecordingStatus {
    IDLE,
    STARTING,
    WAITING_FOR_FIRST_FIX,
    RECORDING,
    PAUSED,
    STOPPING,
    COMPLETED,
    EMPTY_STOPPED,
    PERMISSION_REQUIRED,
    LOCATION_DISABLED,
    GPS_PROVIDER_UNAVAILABLE,
    RECOVERY_REQUIRED,
    FAILED,
}

enum class RecordingLocationPrecision { NONE, APPROXIMATE, PRECISE }
enum class RecordingNotificationVisibility { VISIBLE, MAY_BE_HIDDEN }

data class RecordingServiceState(
    val sessionId: String?,
    val status: RecordingStatus,
    val durableSequence: Long = 0,
    val durablePointCount: Long = 0,
    val segmentIndex: Int = 0,
    val reasonCode: String? = null,
    val locationPrecision: RecordingLocationPrecision = RecordingLocationPrecision.NONE,
    val notificationVisibility: RecordingNotificationVisibility = RecordingNotificationVisibility.MAY_BE_HIDDEN,
    val latestHorizontalAccuracyM: Double? = null,
    val lastSampleIntervalMs: Long? = null,
    val samplingStartedElapsedRealtimeNanos: Long? = null,
    val lastAcceptedElapsedRealtimeNanos: Long? = null,
    /** Read-only startup sidecar summary; no coordinates or recording-sequence substitution. */
    val startupObservationState: String? = null,
    val startupRetentionStatus: String? = null,
    val startupObservationCount: Int = 0,
    val startupAckCount: Int = 0,
    val startupReason: String? = null,
    val startupWindowSessionId: String? = null,
    val startupRegistrationEpoch: Long? = null,
    val currentRegistrationEpoch: Long? = null,
    val startupSegmentIndex: Int? = null,
    val startupObservationGap: Boolean = false,
    val startupFirstObservationOrdinal: Long? = null,
    val startupFirstReceivedElapsedNanos: Long? = null,
    val startupFirstAckElapsedNanos: Long? = null,
    val startupStatePublishedElapsedNanos: Long? = null,
    val latestVerticalAccuracyM: Double? = null,

) {
    internal fun toBroadcastIntent(context: Context): Intent = Intent(ACTION_STATE_CHANGED)
        .setPackage(context.packageName)
        .putExtra(EXTRA_SESSION_ID, sessionId)
        .putExtra(EXTRA_STATUS, status.name)
        .putExtra(EXTRA_DURABLE_SEQUENCE, durableSequence)
        .putExtra(EXTRA_DURABLE_POINT_COUNT, durablePointCount)
        .putExtra(EXTRA_SEGMENT_INDEX, segmentIndex)
        .putExtra(EXTRA_REASON_CODE, reasonCode)
        .putExtra(EXTRA_LOCATION_PRECISION, locationPrecision.name)
        .putExtra(EXTRA_NOTIFICATION_VISIBILITY, notificationVisibility.name)
        .putExtra(EXTRA_LATEST_ACCURACY_M, latestHorizontalAccuracyM ?: Double.NaN)
        .putExtra(EXTRA_LATEST_VERTICAL_ACCURACY_M, latestVerticalAccuracyM ?: Double.NaN)
        .putExtra(EXTRA_LAST_SAMPLE_INTERVAL_MS, lastSampleIntervalMs ?: -1L)
        .putExtra(EXTRA_SAMPLING_STARTED_NANOS, samplingStartedElapsedRealtimeNanos ?: -1L)
        .putExtra(EXTRA_LAST_ACCEPTED_NANOS, lastAcceptedElapsedRealtimeNanos ?: -1L)
        .putExtra(EXTRA_STARTUP_STATE, startupObservationState)
        .putExtra(EXTRA_STARTUP_RETENTION, startupRetentionStatus)
        .putExtra(EXTRA_STARTUP_COUNT, startupObservationCount)
        .putExtra(EXTRA_STARTUP_ACK_COUNT, startupAckCount)
        .putExtra(EXTRA_STARTUP_REASON, startupReason)
        .putExtra(EXTRA_STARTUP_SESSION, startupWindowSessionId)
        .putExtra(EXTRA_STARTUP_EPOCH, startupRegistrationEpoch ?: -1L)
        .putExtra(EXTRA_CURRENT_EPOCH, currentRegistrationEpoch ?: -1L)
        .putExtra(EXTRA_STARTUP_SEGMENT, startupSegmentIndex ?: -1)
        .putExtra(EXTRA_STARTUP_GAP, startupObservationGap)
        .putExtra(EXTRA_STARTUP_FIRST_ORDINAL, startupFirstObservationOrdinal ?: -1L)
        .putExtra(EXTRA_STARTUP_FIRST_RECEIVED_NANOS, startupFirstReceivedElapsedNanos ?: -1L)
        .putExtra(EXTRA_STARTUP_FIRST_ACK_NANOS, startupFirstAckElapsedNanos ?: -1L)
        .putExtra(EXTRA_STARTUP_PUBLISHED_NANOS, startupStatePublishedElapsedNanos ?: -1L)

    companion object {
        const val ACTION_STATE_CHANGED = "com.example.shanji.dev.recording.STATE_CHANGED"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_STATUS = "status"
        const val EXTRA_DURABLE_SEQUENCE = "durable_sequence"
        const val EXTRA_DURABLE_POINT_COUNT = "durable_point_count"
        const val EXTRA_SEGMENT_INDEX = "segment_index"
        const val EXTRA_REASON_CODE = "reason_code"
        const val EXTRA_LOCATION_PRECISION = "location_precision"
        const val EXTRA_NOTIFICATION_VISIBILITY = "notification_visibility"
        const val EXTRA_LATEST_ACCURACY_M = "latest_horizontal_accuracy_m"
        const val EXTRA_LATEST_VERTICAL_ACCURACY_M = "latest_vertical_accuracy_m"
        const val EXTRA_LAST_SAMPLE_INTERVAL_MS = "last_sample_interval_ms"
        const val EXTRA_SAMPLING_STARTED_NANOS = "sampling_started_elapsed_nanos"
        const val EXTRA_LAST_ACCEPTED_NANOS = "last_accepted_elapsed_nanos"
        const val EXTRA_STARTUP_STATE = "startup_observation_state"
        const val EXTRA_STARTUP_RETENTION = "startup_retention_status"
        const val EXTRA_STARTUP_COUNT = "startup_observation_count"
        const val EXTRA_STARTUP_ACK_COUNT = "startup_ack_count"
        const val EXTRA_STARTUP_REASON = "startup_reason"
        const val EXTRA_STARTUP_SESSION = "startup_window_session_id"
        const val EXTRA_STARTUP_EPOCH = "startup_registration_epoch"
        const val EXTRA_CURRENT_EPOCH = "current_registration_epoch"
        const val EXTRA_STARTUP_SEGMENT = "startup_segment_index"
        const val EXTRA_STARTUP_GAP = "startup_observation_gap"
        const val EXTRA_STARTUP_FIRST_ORDINAL = "startup_first_observation_ordinal"
        const val EXTRA_STARTUP_FIRST_RECEIVED_NANOS = "startup_first_received_elapsed_nanos"
        const val EXTRA_STARTUP_FIRST_ACK_NANOS = "startup_first_ack_elapsed_nanos"
        const val EXTRA_STARTUP_PUBLISHED_NANOS = "startup_state_published_elapsed_nanos"

        fun fromBroadcastIntent(intent: Intent): RecordingServiceState? {
            if (intent.action != ACTION_STATE_CHANGED) return null
            val status = intent.getStringExtra(EXTRA_STATUS)?.let { value ->
                RecordingStatus.entries.firstOrNull { it.name == value }
            } ?: return null
            val precision = intent.getStringExtra(EXTRA_LOCATION_PRECISION)?.let { value ->
                RecordingLocationPrecision.entries.firstOrNull { it.name == value }
            } ?: RecordingLocationPrecision.NONE
            val visibility = intent.getStringExtra(EXTRA_NOTIFICATION_VISIBILITY)?.let { value ->
                RecordingNotificationVisibility.entries.firstOrNull { it.name == value }
            } ?: RecordingNotificationVisibility.MAY_BE_HIDDEN
            val accuracy = intent.getDoubleExtra(EXTRA_LATEST_ACCURACY_M, Double.NaN)
                .takeIf { it.isFinite() && it >= 0.0 }
            val interval = intent.getLongExtra(EXTRA_LAST_SAMPLE_INTERVAL_MS, -1L).takeIf { it >= 0L }
            return RecordingServiceState(
                sessionId = intent.getStringExtra(EXTRA_SESSION_ID),
                status = status,
                durableSequence = intent.getLongExtra(EXTRA_DURABLE_SEQUENCE, 0L).coerceAtLeast(0L),
                durablePointCount = intent.getLongExtra(EXTRA_DURABLE_POINT_COUNT, 0L).coerceAtLeast(0L),
                segmentIndex = intent.getIntExtra(EXTRA_SEGMENT_INDEX, 0).coerceAtLeast(0),
                reasonCode = intent.getStringExtra(EXTRA_REASON_CODE),
                locationPrecision = precision,
                notificationVisibility = visibility,
                latestHorizontalAccuracyM = accuracy,
                latestVerticalAccuracyM = intent.getDoubleExtra(EXTRA_LATEST_VERTICAL_ACCURACY_M, Double.NaN)
                    .takeIf { it.isFinite() && it >= 0.0 },
                lastSampleIntervalMs = interval,
                samplingStartedElapsedRealtimeNanos = intent.getLongExtra(EXTRA_SAMPLING_STARTED_NANOS, -1L).takeIf { it >= 0L },
                lastAcceptedElapsedRealtimeNanos = intent.getLongExtra(EXTRA_LAST_ACCEPTED_NANOS, -1L).takeIf { it >= 0L },
                startupObservationState = intent.getStringExtra(EXTRA_STARTUP_STATE),
                startupRetentionStatus = intent.getStringExtra(EXTRA_STARTUP_RETENTION),
                startupObservationCount = intent.getIntExtra(EXTRA_STARTUP_COUNT, 0),
                startupAckCount = intent.getIntExtra(EXTRA_STARTUP_ACK_COUNT, 0),
                startupReason = intent.getStringExtra(EXTRA_STARTUP_REASON),
                startupWindowSessionId = intent.getStringExtra(EXTRA_STARTUP_SESSION),
                startupRegistrationEpoch = intent.getLongExtra(EXTRA_STARTUP_EPOCH, -1L).takeIf { it >= 0L },
                currentRegistrationEpoch = intent.getLongExtra(EXTRA_CURRENT_EPOCH, -1L).takeIf { it >= 0L },
                startupSegmentIndex = intent.getIntExtra(EXTRA_STARTUP_SEGMENT, -1).takeIf { it >= 0 },
                startupObservationGap = intent.getBooleanExtra(EXTRA_STARTUP_GAP, false),
                startupFirstObservationOrdinal = intent.getLongExtra(EXTRA_STARTUP_FIRST_ORDINAL, -1L).takeIf { it >= 0L },
                startupFirstReceivedElapsedNanos = intent.getLongExtra(EXTRA_STARTUP_FIRST_RECEIVED_NANOS, -1L).takeIf { it >= 0L },
                startupFirstAckElapsedNanos = intent.getLongExtra(EXTRA_STARTUP_FIRST_ACK_NANOS, -1L).takeIf { it >= 0L },
                startupStatePublishedElapsedNanos = intent.getLongExtra(EXTRA_STARTUP_PUBLISHED_NANOS, -1L).takeIf { it >= 0L },
            )
        }
    }
}

sealed interface RecordingRequestResult {
    data class Queued(val sessionId: String, val locationPrecision: RecordingLocationPrecision) : RecordingRequestResult
    data object PermissionRequired : RecordingRequestResult
    data object LocationDisabled : RecordingRequestResult
    data object GpsProviderUnavailable : RecordingRequestResult
    data object InvalidSessionId : RecordingRequestResult
    data object StartNotAllowed : RecordingRequestResult
}

internal data class RecordingRequirements(
    val precision: RecordingLocationPrecision,
    val locationEnabled: Boolean,
    val gpsProviderEnabled: Boolean,
)

internal fun recordingPreflightFailure(requirements: RecordingRequirements): RecordingStatus? = when {
    requirements.precision == RecordingLocationPrecision.NONE -> RecordingStatus.PERMISSION_REQUIRED
    !requirements.locationEnabled -> RecordingStatus.LOCATION_DISABLED
    !requirements.gpsProviderEnabled -> RecordingStatus.GPS_PROVIDER_UNAVAILABLE
    else -> null
}

/** Runs the persistence operation only while at least approximate location access remains granted. */
internal fun <T : Any> writeWithLocationAccess(
    precision: RecordingLocationPrecision,
    onAccessRevoked: () -> Unit,
    write: () -> T,
): T? {
    if (precision == RecordingLocationPrecision.NONE) {
        onAccessRevoked()
        return null
    }
    return write()
}

sealed interface RecoveryCommandRequest {
    data class Queued(val requestId: String, val sessionId: String) : RecoveryCommandRequest
    data object InvalidSessionId : RecoveryCommandRequest
    data object InspectionRequired : RecoveryCommandRequest
    data object PermissionRequired : RecoveryCommandRequest
    data object LocationDisabled : RecoveryCommandRequest
    data object GpsProviderUnavailable : RecoveryCommandRequest
    data object StartNotAllowed : RecoveryCommandRequest
}

/** Internal request payload; the UI never constructs a writer-quiescence proof. */
internal data class RecoveredActionRequest(
    val requestId: String,
    val expectedRevision: Long,
    val expectedJournalSizeBytes: Long,
    val expectedJournalSha256: String?,
)

/** Package-scoped, non-exported response envelope for repository inspections. */
internal object RecoveryInspectionBroadcast {
    const val ACTION_RESULT = "com.example.shanji.dev.recording.RECOVERY_INSPECTION_RESULT"
    const val EXTRA_REQUEST_ID = "recovery_request_id"

    private const val EXTRA_SESSION_ID = "recovery_session_id"
    private const val EXTRA_REVISION = "recovery_inspected_revision"
    private const val EXTRA_ROW_STATE = "recovery_row_state"
    private const val EXTRA_ACTIVE_SLOT = "recovery_active_slot"
    private const val EXTRA_DURABLE_SEQUENCE = "recovery_durable_sequence"
    private const val EXTRA_DURABLE_COUNT = "recovery_durable_point_count"
    private const val EXTRA_SEGMENT = "recovery_segment"
    private const val EXTRA_JOURNAL_VERSION = "recovery_journal_version"
    private const val EXTRA_JOURNAL_TAIL = "recovery_journal_tail"
    private const val EXTRA_VALID_COUNT = "recovery_valid_entry_count"
    private const val EXTRA_LAST_SEQUENCE = "recovery_last_sequence"
    private const val EXTRA_PREFIX_MATCHES = "recovery_prefix_matches"
    private const val EXTRA_UNCONFIRMED_COUNT = "recovery_unconfirmed_count"
    private const val EXTRA_JOURNAL_SIZE = "recovery_journal_size"
    private const val EXTRA_JOURNAL_SHA256 = "recovery_journal_sha256"
    private const val EXTRA_STATUS = "recovery_status"
    private const val EXTRA_ALLOWED_ACTIONS = "recovery_allowed_actions"
    private const val EXTRA_REASON = "recovery_reason"
    private const val EXTRA_STARTED_AT = "recovery_started_at_ms"
    private const val EXTRA_CHECKPOINT_AT = "recovery_checkpoint_at_ms"

    fun toIntent(context: Context, requestId: String, inspection: RecoveryInspection): Intent =
        Intent(ACTION_RESULT)
            .setPackage(context.packageName)
            .putExtra(EXTRA_REQUEST_ID, requestId)
            .putExtra(EXTRA_SESSION_ID, inspection.sessionId)
            .putExtra(EXTRA_REVISION, inspection.inspectedRevision ?: -1L)
            .putExtra(EXTRA_ROW_STATE, inspection.rowState)
            .putExtra(EXTRA_ACTIVE_SLOT, inspection.activeSlot)
            .putExtra(EXTRA_DURABLE_SEQUENCE, inspection.durableSequence ?: -1L)
            .putExtra(EXTRA_DURABLE_COUNT, inspection.durablePointCount ?: -1L)
            .putExtra(EXTRA_SEGMENT, inspection.currentSegmentNo ?: -1)
            .putExtra(EXTRA_JOURNAL_VERSION, inspection.journalFormatVersion)
            .putExtra(EXTRA_JOURNAL_TAIL, inspection.journalTail?.name)
            .putExtra(EXTRA_VALID_COUNT, inspection.validEntryCount ?: -1)
            .putExtra(EXTRA_LAST_SEQUENCE, inspection.observedLastSequence ?: -1L)
            .putExtra(EXTRA_PREFIX_MATCHES, when (inspection.confirmedPrefixMatches) {
                true -> 1
                false -> 0
                null -> -1
            })
            .putExtra(EXTRA_UNCONFIRMED_COUNT, inspection.unconfirmedEntryCount.coerceAtLeast(0))
            .putExtra(EXTRA_JOURNAL_SIZE, inspection.journalSizeBytes ?: -1L)
            .putExtra(EXTRA_JOURNAL_SHA256, inspection.journalSha256)
            .putExtra(EXTRA_STATUS, inspection.status.name)
            .putExtra(EXTRA_ALLOWED_ACTIONS, inspection.allowedActions.map { it.name }.toTypedArray())
            .putExtra(EXTRA_REASON, inspection.reasonCode)
            .putExtra(EXTRA_STARTED_AT, inspection.startedAtMs ?: -1L)
            .putExtra(EXTRA_CHECKPOINT_AT, inspection.lastCheckpointAtMs ?: -1L)

    fun fromIntent(intent: Intent): Pair<String, RecoveryInspection>? {
        if (intent.action != ACTION_RESULT) return null
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return null
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return null
        val status = intent.getStringExtra(EXTRA_STATUS)?.let { value ->
            RecoveryInspectionStatus.entries.firstOrNull { it.name == value }
        } ?: return null
        val tail = intent.getStringExtra(EXTRA_JOURNAL_TAIL)?.let { value ->
            JournalTail.entries.firstOrNull { it.name == value }
        }
        val allowedActions = intent.getStringArrayExtra(EXTRA_ALLOWED_ACTIONS).orEmpty()
            .mapNotNull { value -> RecoveryAction.entries.firstOrNull { it.name == value } }
            .toSet()
        val prefixMatches = when (intent.getIntExtra(EXTRA_PREFIX_MATCHES, -1)) {
            1 -> true
            0 -> false
            else -> null
        }
        return requestId to RecoveryInspection(
            sessionId = sessionId,
            inspectedRevision = intent.getLongExtra(EXTRA_REVISION, -1L).takeIf { it >= 0L },
            rowState = intent.getStringExtra(EXTRA_ROW_STATE),
            activeSlot = intent.getStringExtra(EXTRA_ACTIVE_SLOT),
            durableSequence = intent.getLongExtra(EXTRA_DURABLE_SEQUENCE, -1L).takeIf { it >= 0L },
            durablePointCount = intent.getLongExtra(EXTRA_DURABLE_COUNT, -1L).takeIf { it >= 0L },
            currentSegmentNo = intent.getIntExtra(EXTRA_SEGMENT, -1).takeIf { it >= 0 },
            journalFormatVersion = intent.getStringExtra(EXTRA_JOURNAL_VERSION),
            journalTail = tail,
            validEntryCount = intent.getIntExtra(EXTRA_VALID_COUNT, -1).takeIf { it >= 0 },
            observedLastSequence = intent.getLongExtra(EXTRA_LAST_SEQUENCE, -1L).takeIf { it >= 0L },
            confirmedPrefixMatches = prefixMatches,
            unconfirmedEntryCount = intent.getIntExtra(EXTRA_UNCONFIRMED_COUNT, 0).coerceAtLeast(0),
            journalSizeBytes = intent.getLongExtra(EXTRA_JOURNAL_SIZE, -1L).takeIf { it >= 0L },
            journalSha256 = intent.getStringExtra(EXTRA_JOURNAL_SHA256),
            status = status,
            allowedActions = allowedActions,
            reasonCode = intent.getStringExtra(EXTRA_REASON),
            startedAtMs = intent.getLongExtra(EXTRA_STARTED_AT, -1L).takeIf { it >= 0L },
            lastCheckpointAtMs = intent.getLongExtra(EXTRA_CHECKPOINT_AT, -1L).takeIf { it >= 0L },
        )
    }
}

internal fun validReadyReceipt(inspection: RecoveryInspection, action: RecoveryAction): Boolean =
    RecordingServiceController.isCanonicalSessionIdForRecovery(inspection.sessionId) &&
        inspection.durablePointCount != null && inspection.durablePointCount > 0L &&
        inspection.durableSequence != null && inspection.durableSequence > 0L &&
        inspection.activeSlot == "primary" && inspection.inspectedRevision != null && inspection.inspectedRevision >= 0L &&
        inspection.journalSizeBytes != null && inspection.journalSizeBytes >= 0L &&
        action in inspection.allowedActions && (
            (inspection.status == RecoveryInspectionStatus.READY &&
                inspection.journalTail == JournalTail.CLEAN && inspection.confirmedPrefixMatches == true &&
                inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true) ||
            (inspection.status == RecoveryInspectionStatus.FINALIZATION_PENDING &&
                inspection.rowState == "finalizing" && action == RecoveryAction.FINISH &&
                inspection.allowedActions == setOf(RecoveryAction.FINISH) &&
                (inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true ||
                    (inspection.journalSizeBytes == 0L && inspection.journalSha256 == null)))
        )

internal fun validZeroPointAbandonReceipt(inspection: RecoveryInspection): Boolean =
    RecordingServiceController.isCanonicalSessionIdForRecovery(inspection.sessionId) &&
        inspection.status == RecoveryInspectionStatus.ZERO_POINT &&
        inspection.durablePointCount == 0L && inspection.durableSequence == 0L &&
        inspection.activeSlot == "primary" && inspection.inspectedRevision != null && inspection.inspectedRevision >= 0L &&
        inspection.journalTail == JournalTail.CLEAN && inspection.validEntryCount == 0 &&
        inspection.observedLastSequence == null && inspection.confirmedPrefixMatches == true &&
        inspection.unconfirmedEntryCount == 0 &&
        inspection.journalSizeBytes != null && inspection.journalSizeBytes > 0L &&
        inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
        RecoveryAction.ABANDON_EMPTY in inspection.allowedActions

internal fun validTailRepairReceipt(inspection: RecoveryInspection): Boolean =
    RecordingServiceController.isCanonicalSessionIdForRecovery(inspection.sessionId) &&
        inspection.status == RecoveryInspectionStatus.TAIL_REPAIRABLE &&
        inspection.activeSlot == "primary" &&
        inspection.inspectedRevision != null && inspection.inspectedRevision >= 0L &&
        inspection.durableSequence != null && inspection.durableSequence >= 0L &&
        inspection.durablePointCount != null && inspection.durablePointCount >= 0L &&
        inspection.confirmedPrefixMatches == true &&
        inspection.journalTail != null &&
        (inspection.journalTail != JournalTail.CLEAN || inspection.unconfirmedEntryCount > 0) &&
        inspection.journalSizeBytes != null && inspection.journalSizeBytes > 0L &&
        inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
        RecoveryAction.REPAIR_TAIL in inspection.allowedActions

/** Rechecked service-side gate; a displayed receipt is never sufficient on its own. */
internal fun recoveredActionReceiptMatches(
    current: RecoveryInspection,
    sessionId: String,
    request: RecoveredActionRequest,
    action: RecoveryAction,
): Boolean = validReadyReceipt(current, action) &&
    current.sessionId == sessionId &&
    current.inspectedRevision == request.expectedRevision &&
    current.journalSizeBytes == request.expectedJournalSizeBytes &&
    current.journalSha256 == request.expectedJournalSha256

internal fun emptyAbandonReceiptMatches(
    current: RecoveryInspection,
    sessionId: String,
    request: RecoveredActionRequest,
): Boolean = validZeroPointAbandonReceipt(current) &&
    current.sessionId == sessionId &&
    current.inspectedRevision == request.expectedRevision &&
    current.journalSizeBytes == request.expectedJournalSizeBytes &&
    current.journalSha256 == request.expectedJournalSha256

internal fun tailRepairReceiptMatches(
    current: RecoveryInspection,
    sessionId: String,
    request: RecoveredActionRequest,
): Boolean = validTailRepairReceipt(current) &&
    current.sessionId == sessionId &&
    current.inspectedRevision == request.expectedRevision &&
    current.journalSizeBytes == request.expectedJournalSizeBytes &&
    current.journalSha256 == request.expectedJournalSha256

/** A failed command must not look successful merely because a subsequent inspection is clean. */
internal fun rejectedTailRepairInspection(current: RecoveryInspection, reason: String): RecoveryInspection =
    current.copy(
        status = if (current.status == RecoveryInspectionStatus.BUSY) current.status
            else RecoveryInspectionStatus.CHANGED,
        allowedActions = emptySet(),
        reasonCode = reason,
    )

internal fun statusAfterRejectedRecoveredAction(status: RecoveryInspectionStatus): RecordingStatus =
    when (status) {
        RecoveryInspectionStatus.ALREADY_COMPLETED -> RecordingStatus.COMPLETED
        RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY -> RecordingStatus.EMPTY_STOPPED
        else -> RecordingStatus.RECOVERY_REQUIRED
    }

/** The durable ending intent can be retried without acquiring location permission. */
internal fun isPendingFinalization(rowState: String?, activeSlot: String?): Boolean =
    rowState == "finalizing" && activeSlot == "primary"

/** Activity-facing API. Start/resume must be called from a visible Activity after runtime permissions are handled. */
object RecordingServiceController {
    private const val ACTION_START = "com.example.shanji.dev.recording.START"
    private const val ACTION_PAUSE = "com.example.shanji.dev.recording.PAUSE"
    private const val ACTION_RESUME = "com.example.shanji.dev.recording.RESUME"
    private const val ACTION_FINISH = "com.example.shanji.dev.recording.FINISH"
    private const val ACTION_REFRESH = "com.example.shanji.dev.recording.REFRESH"
    private const val ACTION_RECONCILE_LOCATION_ACCESS = "com.example.shanji.dev.recording.RECONCILE_LOCATION_ACCESS"
    private const val ACTION_INSPECT_RECOVERY = "com.example.shanji.dev.recording.INSPECT_RECOVERY"
    private const val ACTION_RESUME_RECOVERED = "com.example.shanji.dev.recording.RESUME_RECOVERED"
    private const val ACTION_FINISH_RECOVERED = "com.example.shanji.dev.recording.FINISH_RECOVERED"
    private const val ACTION_ABANDON_EMPTY_RECOVERED = "com.example.shanji.dev.recording.ABANDON_EMPTY_RECOVERED"
    private const val ACTION_REPAIR_RECOVERED = "com.example.shanji.dev.recording.REPAIR_RECOVERED"
    private const val EXTRA_COMMAND_SESSION_ID = "command_session_id"
    private const val EXTRA_ROUTE_ID = "reference_route_id"
    private const val EXTRA_ROUTE_REVISION = "reference_route_revision"
    private const val EXTRA_BUTTON_ELAPSED_NANOS = "button_elapsed_nanos"
    private const val EXTRA_FINE_LOCATION_GRANTED = "fine_location_granted"
    private const val EXTRA_COARSE_LOCATION_GRANTED = "coarse_location_granted"
    private const val EXTRA_REQUEST_ID = "recovery_request_id"
    private const val EXTRA_EXPECTED_REVISION = "recovery_expected_revision"
    private const val EXTRA_EXPECTED_JOURNAL_SIZE = "recovery_expected_journal_size"
    private const val EXTRA_EXPECTED_JOURNAL_SHA256 = "recovery_expected_journal_sha256"

    // This timestamp is command-API entry time, not the physical screen tap or UI publication time.
    fun start(context: Context, sessionId: String = UUID.randomUUID().toString(),
        routeId: String? = null, routeRevision: Long? = null): RecordingRequestResult {
        if (!validRouteSelection(routeId, routeRevision)) return RecordingRequestResult.StartNotAllowed
        return startLocationCommand(context, sessionId, ACTION_START, SystemClock.elapsedRealtimeNanos(), routeId, routeRevision)
    }

    fun resume(context: Context, sessionId: String): RecordingRequestResult =
        startLocationCommand(context, sessionId, ACTION_RESUME, SystemClock.elapsedRealtimeNanos())

    fun pause(context: Context, sessionId: String) = sendCommand(context, sessionId, ACTION_PAUSE)

    fun finish(context: Context, sessionId: String) = sendCommand(context, sessionId, ACTION_FINISH)

    /** Register while the UI is visible, then call refresh to receive a state snapshot. */
    fun observe(context: Context, listener: (RecordingServiceState) -> Unit): Closeable {
        val appContext = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                RecordingServiceState.fromBroadcastIntent(intent)?.let(listener)
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(RecordingServiceState.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return Closeable { appContext.unregisterReceiver(receiver) }
    }

    /** Call from a visible Activity; this starts only a short-lived command service when no recorder is running. */
    fun refresh(context: Context, sessionId: String? = null) {
        val intent = commandIntent(context, ACTION_REFRESH, sessionId)
        try {
            context.applicationContext.startService(intent)
        } catch (_: IllegalStateException) {
            // A caller outside a visible Activity must not work around Android background service limits.
        }
    }

    /**
     * Reconcile a visible UI's latest permission snapshot with the live recorder.
     * Call from a visible Activity. The service rechecks system permissions when it handles the command;
     * the Boolean only reports whether the command was queued, with its result sent through state broadcasts.
     */
    fun reconcileLocationAccess(context: Context, fineGranted: Boolean, coarseGranted: Boolean): Boolean {
        val appContext = context.applicationContext
        val intent = commandIntent(appContext, ACTION_RECONCILE_LOCATION_ACCESS, null)
            .putExtra(EXTRA_FINE_LOCATION_GRANTED, fineGranted)
            .putExtra(EXTRA_COARSE_LOCATION_GRANTED, coarseGranted)
        return try {
            appContext.startService(intent)
            true
        } catch (_: IllegalStateException) {
            false
        }
    }

    /** Call from a visible Activity; inspection never pauses a healthy recorder. */
    fun inspectRecovery(context: Context, sessionId: String): RecoveryCommandRequest {
        if (!isCanonicalUuid(sessionId)) return RecoveryCommandRequest.InvalidSessionId
        val requestId = UUID.randomUUID().toString()
        return queueRecoveryCommand(context, ACTION_INSPECT_RECOVERY, sessionId, requestId)
    }

    /** Observe before queueing inspection requests; result status (including BUSY) is asynchronous. */
    fun observeRecoveryInspection(
        context: Context,
        listener: (requestId: String, inspection: RecoveryInspection) -> Unit,
    ): Closeable {
        val appContext = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                RecoveryInspectionBroadcast.fromIntent(intent)?.let { (requestId, inspection) ->
                    listener(requestId, inspection)
                }
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(RecoveryInspectionBroadcast.ACTION_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return Closeable { appContext.unregisterReceiver(receiver) }
    }

    /** Pass the exact inspection receipt; the service re-inspects before accepting this confirmation. */
    fun resumeRecovered(context: Context, inspection: RecoveryInspection): RecoveryCommandRequest =
        queueConfirmedRecoveryAction(context, inspection, RecoveryAction.RESUME, ACTION_RESUME_RECOVERED, SystemClock.elapsedRealtimeNanos())

    /** Pass the exact inspection receipt; the service re-inspects before accepting this confirmation. */
    fun finishRecovered(context: Context, inspection: RecoveryInspection): RecoveryCommandRequest =
        queueConfirmedRecoveryAction(context, inspection, RecoveryAction.FINISH, ACTION_FINISH_RECOVERED)

    /** Call only after explicit user confirmation for a fresh ZERO_POINT inspection. */
    fun abandonEmptyRecovered(context: Context, inspection: RecoveryInspection): RecoveryCommandRequest {
        if (!isCanonicalUuid(inspection.sessionId)) return RecoveryCommandRequest.InvalidSessionId
        if (!validZeroPointAbandonReceipt(inspection)) return RecoveryCommandRequest.InspectionRequired
        val requestId = UUID.randomUUID().toString()
        val intent = commandIntent(context.applicationContext, ACTION_ABANDON_EMPTY_RECOVERED, inspection.sessionId)
            .putExtra(EXTRA_REQUEST_ID, requestId)
            .putExtra(EXTRA_EXPECTED_REVISION, inspection.inspectedRevision)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SIZE, inspection.journalSizeBytes)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SHA256, inspection.journalSha256)
        return try {
            context.applicationContext.startService(intent)
            RecoveryCommandRequest.Queued(requestId, inspection.sessionId)
        } catch (_: IllegalStateException) {
            RecoveryCommandRequest.StartNotAllowed
        }
    }

    /** Explicit tail repair is a non-location command; it neither resumes nor finalizes a record. */
    fun repairRecovered(context: Context, inspection: RecoveryInspection): RecoveryCommandRequest {
        if (!isCanonicalUuid(inspection.sessionId)) return RecoveryCommandRequest.InvalidSessionId
        if (!validTailRepairReceipt(inspection)) return RecoveryCommandRequest.InspectionRequired
        val requestId = UUID.randomUUID().toString()
        val intent = commandIntent(context.applicationContext, ACTION_REPAIR_RECOVERED, inspection.sessionId)
            .putExtra(EXTRA_REQUEST_ID, requestId)
            .putExtra(EXTRA_EXPECTED_REVISION, inspection.inspectedRevision)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SIZE, inspection.journalSizeBytes)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SHA256, inspection.journalSha256)
        return try {
            context.applicationContext.startService(intent)
            RecoveryCommandRequest.Queued(requestId, inspection.sessionId)
        } catch (_: IllegalStateException) {
            RecoveryCommandRequest.StartNotAllowed
        }
    }

    private fun queueConfirmedRecoveryAction(
        context: Context,
        inspection: RecoveryInspection,
        allowedAction: RecoveryAction,
        action: String,
        buttonElapsedNanos: Long? = null,
    ): RecoveryCommandRequest {
        if (!validReadyReceipt(inspection, allowedAction)) return RecoveryCommandRequest.InspectionRequired
        val appContext = context.applicationContext
        if (allowedAction == RecoveryAction.RESUME) {
            val requirements = requirementsFor(appContext)
            when (recordingPreflightFailure(requirements)) {
                RecordingStatus.PERMISSION_REQUIRED -> return RecoveryCommandRequest.PermissionRequired
                RecordingStatus.LOCATION_DISABLED -> return RecoveryCommandRequest.LocationDisabled
                RecordingStatus.GPS_PROVIDER_UNAVAILABLE -> return RecoveryCommandRequest.GpsProviderUnavailable
                else -> Unit
            }
        }
        val requestId = UUID.randomUUID().toString()
        val intent = commandIntent(appContext, action, inspection.sessionId, buttonElapsedNanos)
            .putExtra(EXTRA_REQUEST_ID, requestId)
            .putExtra(EXTRA_EXPECTED_REVISION, inspection.inspectedRevision)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SIZE, inspection.journalSizeBytes)
            .putExtra(EXTRA_EXPECTED_JOURNAL_SHA256, inspection.journalSha256)
        return try {
            if (allowedAction == RecoveryAction.RESUME) ContextCompat.startForegroundService(appContext, intent)
            else appContext.startService(intent)
            RecoveryCommandRequest.Queued(requestId, inspection.sessionId)
        } catch (_: SecurityException) {
            RecoveryCommandRequest.PermissionRequired
        } catch (_: IllegalStateException) {
            RecoveryCommandRequest.StartNotAllowed
        }
    }

    private fun queueRecoveryCommand(
        context: Context,
        action: String,
        sessionId: String,
        requestId: String,
    ): RecoveryCommandRequest {
        val appContext = context.applicationContext
        return try {
            appContext.startService(commandIntent(appContext, action, sessionId).putExtra(EXTRA_REQUEST_ID, requestId))
            RecoveryCommandRequest.Queued(requestId, sessionId)
        } catch (_: IllegalStateException) {
            RecoveryCommandRequest.StartNotAllowed
        }
    }

    private fun startLocationCommand(context: Context, sessionId: String, action: String, buttonElapsedNanos: Long,
        routeId: String? = null, routeRevision: Long? = null): RecordingRequestResult {
        if (!isCanonicalUuid(sessionId)) return RecordingRequestResult.InvalidSessionId
        val appContext = context.applicationContext
        val requirements = requirementsFor(appContext)
        val failure = recordingPreflightFailure(requirements)
        if (failure != null) return when (failure) {
            RecordingStatus.PERMISSION_REQUIRED -> RecordingRequestResult.PermissionRequired
            RecordingStatus.LOCATION_DISABLED -> RecordingRequestResult.LocationDisabled
            else -> RecordingRequestResult.GpsProviderUnavailable
        }
        try {
            val intent = commandIntent(appContext, action, sessionId, buttonElapsedNanos)
            routeId?.let { intent.putExtra(EXTRA_ROUTE_ID, it) }
            routeRevision?.let { intent.putExtra(EXTRA_ROUTE_REVISION, it) }
            ContextCompat.startForegroundService(appContext, intent)
        } catch (_: SecurityException) {
            return RecordingRequestResult.PermissionRequired
        } catch (_: IllegalStateException) {
            return RecordingRequestResult.StartNotAllowed
        }
        return RecordingRequestResult.Queued(sessionId, requirements.precision)
    }

    private fun sendCommand(context: Context, sessionId: String, action: String) {
        if (!isCanonicalUuid(sessionId)) return
        val appContext = context.applicationContext
        try {
            appContext.startService(commandIntent(appContext, action, sessionId))
        } catch (_: IllegalStateException) {
            // The visible Activity can retry; no background-start exemption is invented here.
        }
    }

    private fun commandIntent(context: Context, action: String, sessionId: String?, buttonElapsedNanos: Long? = null): Intent =
        Intent(context, RecordingLocationService::class.java)
            .setAction(action)
            .putExtra(EXTRA_COMMAND_SESSION_ID, sessionId)
            .apply { buttonElapsedNanos?.takeIf { it >= 0L }?.let { putExtra(EXTRA_BUTTON_ELAPSED_NANOS, it) } }

    internal fun requirementsFor(context: Context): RecordingRequirements {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val precision = when {
            fine -> RecordingLocationPrecision.PRECISE
            coarse -> RecordingLocationPrecision.APPROXIMATE
            else -> RecordingLocationPrecision.NONE
        }
        val manager = context.getSystemService(LocationManager::class.java)
        val locationEnabled = manager != null && LocationManagerCompat.isLocationEnabled(manager)
        val gpsEnabled = manager?.let {
            runCatching { it.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        } ?: false
        return RecordingRequirements(precision, locationEnabled, gpsEnabled)
    }

    private fun isCanonicalUuid(value: String): Boolean = isCanonicalSessionIdForRecovery(value)

    internal fun isCanonicalSessionIdForRecovery(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    internal fun requestIntent(context: Context, action: String, sessionId: String): Intent =
        commandIntent(context, action, sessionId)

    internal fun requestedSessionId(intent: Intent?): String? = intent?.getStringExtra(EXTRA_COMMAND_SESSION_ID)

    internal fun requestedRouteId(intent: Intent?): String? = intent?.getStringExtra(EXTRA_ROUTE_ID)
    internal fun requestedRouteRevision(intent: Intent?): Long? =
        intent?.takeIf { it.hasExtra(EXTRA_ROUTE_REVISION) }?.getLongExtra(EXTRA_ROUTE_REVISION, -1L)
    internal fun validRouteSelection(routeId: String?, revision: Long?): Boolean =
        if (routeId == null) revision == null else routeId.isNotBlank() && revision != null && revision > 0

    /** Command-API entry timing only. Missing legacy timing is never synthesized from service receipt time. */
    internal fun requestedButtonElapsedNanos(intent: Intent?): Long? =
        intent?.getLongExtra(EXTRA_BUTTON_ELAPSED_NANOS, -1L)?.takeIf { it >= 0L }


    internal fun actionStart() = ACTION_START
    internal fun actionPause() = ACTION_PAUSE
    internal fun actionResume() = ACTION_RESUME
    internal fun actionFinish() = ACTION_FINISH
    internal fun actionRefresh() = ACTION_REFRESH
    internal fun actionReconcileLocationAccess() = ACTION_RECONCILE_LOCATION_ACCESS
    internal fun actionInspectRecovery() = ACTION_INSPECT_RECOVERY
    internal fun actionResumeRecovered() = ACTION_RESUME_RECOVERED
    internal fun actionFinishRecovered() = ACTION_FINISH_RECOVERED
    internal fun actionAbandonEmptyRecovered() = ACTION_ABANDON_EMPTY_RECOVERED
    internal fun actionRepairRecovered() = ACTION_REPAIR_RECOVERED
    internal fun requestedRecoveryRequestId(intent: Intent?): String? = intent?.getStringExtra(EXTRA_REQUEST_ID)
    internal fun requestedRecoveredAction(intent: Intent?): RecoveredActionRequest? {
        val requestId = requestedRecoveryRequestId(intent) ?: return null
        val revision = intent?.getLongExtra(EXTRA_EXPECTED_REVISION, -1L)?.takeIf { it >= 0L } ?: return null
        val size = intent.getLongExtra(EXTRA_EXPECTED_JOURNAL_SIZE, -1L).takeIf { it >= 0L } ?: return null
        val sha = intent.getStringExtra(EXTRA_EXPECTED_JOURNAL_SHA256)
        if (sha == null) {
            if (intent.action != ACTION_FINISH_RECOVERED || size != 0L) return null
        } else if (!sha.matches(Regex("[0-9a-f]{64}"))) return null
        return RecoveredActionRequest(requestId, revision, size, sha)
    }
}
