package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.location.LocationManager
import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecordingServiceContractTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun preciseAndApproximateLocationCanStartOnlyWithEnabledGps() {
        assertNull(recordingPreflightFailure(RecordingRequirements(
            RecordingLocationPrecision.PRECISE, locationEnabled = true, gpsProviderEnabled = true,
        )))
        assertNull(recordingPreflightFailure(RecordingRequirements(
            RecordingLocationPrecision.APPROXIMATE, locationEnabled = true, gpsProviderEnabled = true,
        )))
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, recordingPreflightFailure(RecordingRequirements(
            RecordingLocationPrecision.NONE, locationEnabled = true, gpsProviderEnabled = true,
        )))
        assertEquals(RecordingStatus.LOCATION_DISABLED, recordingPreflightFailure(RecordingRequirements(
            RecordingLocationPrecision.PRECISE, locationEnabled = false, gpsProviderEnabled = true,
        )))
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE, recordingPreflightFailure(RecordingRequirements(
            RecordingLocationPrecision.PRECISE, locationEnabled = true, gpsProviderEnabled = false,
        )))
    }

    @Test
    fun deniedLocationPermissionIsReturnedToUiWithoutStartingService() {
        val result = RecordingServiceController.start(context, "00000000-0000-0000-0000-000000000001")

        assertEquals(RecordingRequestResult.PermissionRequired, result)
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test
    fun permissionRevokedDuringStartOrResumeReturnsPermissionRequired() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        var attempts = 0
        val deniedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? {
                attempts++
                throw SecurityException("Location access revoked after preflight")
            }
        }
        val sessionId = "00000000-0000-0000-0000-000000000001"

        assertEquals(RecordingRequestResult.PermissionRequired,
            RecordingServiceController.start(deniedContext, sessionId))
        assertEquals(RecordingRequestResult.PermissionRequired,
            RecordingServiceController.resume(deniedContext, sessionId))
        assertEquals(2, attempts)
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test
    fun revokedLocationPermissionSkipsQueuedCheckpointWrite() {
        var writeAttempts = 0
        var revocationSignals = 0

        val result = writeWithLocationAccess(
            precision = RecordingLocationPrecision.NONE,
            onAccessRevoked = { revocationSignals++ },
        ) {
            writeAttempts++
            "checkpoint"
        }

        assertNull(result)
        assertEquals(0, writeAttempts)
        assertEquals(1, revocationSignals)
    }

    @Test
    fun approximateLocationPermissionContinuesCheckpointWrites() {
        var writeAttempts = 0
        var revocationSignals = 0

        val result = writeWithLocationAccess(
            precision = RecordingLocationPrecision.APPROXIMATE,
            onAccessRevoked = { revocationSignals++ },
        ) {
            writeAttempts++
            "checkpoint"
        }

        assertEquals("checkpoint", result)
        assertEquals(1, writeAttempts)
        assertEquals(0, revocationSignals)
    }

    @Test
    fun visibleActivityCanQueuePermissionReconciliation() {
        val queued = RecordingServiceController.reconcileLocationAccess(
            context,
            fineGranted = false,
            coarseGranted = false,
        )
        val intent = shadowOf(context).nextStartedService

        assertEquals(true, queued)
        assertNotNull(intent)
        assertEquals(RecordingServiceController.actionReconcileLocationAccess(), intent?.action)
        assertEquals(false, intent?.getBooleanExtra("fine_location_granted", true))
        assertEquals(false, intent?.getBooleanExtra("coarse_location_granted", true))
    }

    @Test
    fun recoveryInspectionQueuesExactSessionAndReturnsRequestId() {
        val sessionId = "00000000-0000-0000-0000-000000000001"

        val result = RecordingServiceController.inspectRecovery(context, sessionId)
        val intent = shadowOf(context).nextStartedService

        assertEquals(RecoveryCommandRequest.Queued::class, result::class)
        assertNotNull(intent)
        assertEquals(RecordingServiceController.actionInspectRecovery(), intent?.action)
        assertEquals(sessionId, RecordingServiceController.requestedSessionId(intent))
        assertNotNull(RecordingServiceController.requestedRecoveryRequestId(intent))
    }

    @Test
    fun recoveryInspectionBroadcastRoundTripsDetailedReceiptAndRequestId() {
        val requestId = "00000000-0000-0000-0000-000000000002"
        val inspection = readyInspection().copy(startedAtMs = 1_790_784_000_000L, lastCheckpointAtMs = 1_790_784_060_000L)

        val intent = RecoveryInspectionBroadcast.toIntent(context, requestId, inspection)
        val roundTrip = RecoveryInspectionBroadcast.fromIntent(intent)

        assertEquals(requestId to inspection, roundTrip)
        assertEquals(context.packageName, intent.`package`)
        val legacy = intent.apply {
            removeExtra("recovery_started_at_ms")
            removeExtra("recovery_checkpoint_at_ms")
        }
        val legacyResult = RecoveryInspectionBroadcast.fromIntent(legacy)!!.second
        assertNull(legacyResult.startedAtMs)
        assertNull(legacyResult.lastCheckpointAtMs)
        assertEquals(inspection.allowedActions, legacyResult.allowedActions)
    }

    @Test
    fun recoveredWriteCommandsRequireReadyPositivePointReceipt() {
        val zeroPoint = readyInspection().copy(
            durableSequence = 0,
            durablePointCount = 0,
            validEntryCount = 0,
            observedLastSequence = null,
            status = RecoveryInspectionStatus.ZERO_POINT,
            allowedActions = emptySet(),
        )

        assertEquals(RecoveryCommandRequest.InspectionRequired,
            RecordingServiceController.finishRecovered(context, zeroPoint))
        assertNull(shadowOf(context).nextStartedService)

        val malformedReceipt = readyInspection().copy(journalSha256 = "not-a-sha256")
        assertEquals(RecoveryCommandRequest.InspectionRequired,
            RecordingServiceController.finishRecovered(context, malformedReceipt))
        assertNull(shadowOf(context).nextStartedService)

        val queued = RecordingServiceController.finishRecovered(context, readyInspection())
        val intent = shadowOf(context).nextStartedService

        assertEquals(RecoveryCommandRequest.Queued::class, queued::class)
        assertNotNull(intent)
        assertEquals(RecordingServiceController.actionFinishRecovered(), intent?.action)
        assertEquals(7L, intent?.getLongExtra("recovery_expected_revision", -1L))
        assertEquals(128L, intent?.getLongExtra("recovery_expected_journal_size", -1L))
        assertEquals("a".repeat(64), intent?.getStringExtra("recovery_expected_journal_sha256"))
    }

    @Test
    fun recoveredActionGateRejectsOldRevisionOrJournalFingerprintEvenWithSameRequestId() {
        val requestId = "00000000-0000-0000-0000-000000000003"
        val receipt = readyInspection()
        val request = RecoveredActionRequest(
            requestId = requestId,
            expectedRevision = receipt.inspectedRevision!!,
            expectedJournalSizeBytes = receipt.journalSizeBytes!!,
            expectedJournalSha256 = receipt.journalSha256!!,
        )

        assertTrue(recoveredActionReceiptMatches(receipt, receipt.sessionId, request, RecoveryAction.FINISH))
        assertFalse(recoveredActionReceiptMatches(
            receipt.copy(inspectedRevision = request.expectedRevision + 1),
            receipt.sessionId,
            request,
            RecoveryAction.FINISH,
        ))
        assertFalse(recoveredActionReceiptMatches(
            receipt.copy(journalSha256 = "b".repeat(64)),
            receipt.sessionId,
            request,
            RecoveryAction.FINISH,
        ))
        assertFalse(recoveredActionReceiptMatches(
            receipt.copy(journalSizeBytes = request.expectedJournalSizeBytes + 1),
            receipt.sessionId,
            request,
            RecoveryAction.FINISH,
        ))
        assertFalse(recoveredActionReceiptMatches(
            receipt.copy(status = RecoveryInspectionStatus.ALREADY_COMPLETED, allowedActions = emptySet()),
            receipt.sessionId,
            request.copy(requestId = requestId),
            RecoveryAction.FINISH,
        ))
        assertEquals(
            RecordingStatus.COMPLETED,
            statusAfterRejectedRecoveredAction(RecoveryInspectionStatus.ALREADY_COMPLETED),
        )
        assertEquals(
            RecordingStatus.RECOVERY_REQUIRED,
            statusAfterRejectedRecoveredAction(RecoveryInspectionStatus.CHANGED),
        )
    }

    @Test
    fun emptyAbandonCommandRequiresExactZeroPointReceiptAndCarriesCasFingerprint() {
        val nonEmpty = zeroPointInspection().copy(
            status = RecoveryInspectionStatus.READY,
            durablePointCount = 1,
            durableSequence = 1,
            validEntryCount = 1,
            observedLastSequence = 1,
            allowedActions = setOf(RecoveryAction.ABANDON_EMPTY),
        )
        assertEquals(RecoveryCommandRequest.InspectionRequired,
            RecordingServiceController.abandonEmptyRecovered(context, nonEmpty))
        assertNull(shadowOf(context).nextStartedService)

        val noPermissionedAction = zeroPointInspection().copy(allowedActions = emptySet())
        assertEquals(RecoveryCommandRequest.InspectionRequired,
            RecordingServiceController.abandonEmptyRecovered(context, noPermissionedAction))
        assertNull(shadowOf(context).nextStartedService)

        val inspection = zeroPointInspection()
        val queued = RecordingServiceController.abandonEmptyRecovered(context, inspection)
        val intent = shadowOf(context).nextStartedService

        assertTrue(queued is RecoveryCommandRequest.Queued)
        assertNotNull(intent)
        assertEquals(RecordingServiceController.actionAbandonEmptyRecovered(), intent?.action)
        assertEquals(inspection.sessionId, RecordingServiceController.requestedSessionId(intent))
        val request = RecordingServiceController.requestedRecoveredAction(intent)
        assertNotNull(request)
        assertEquals(11L, intent?.getLongExtra("recovery_expected_revision", -1L))
        assertEquals(96L, intent?.getLongExtra("recovery_expected_journal_size", -1L))
        assertEquals("c".repeat(64), intent?.getStringExtra("recovery_expected_journal_sha256"))
        val expectedRequest = RecoveredActionRequest(
            requestId = request!!.requestId,
            expectedRevision = 11,
            expectedJournalSizeBytes = 96,
            expectedJournalSha256 = "c".repeat(64),
        )
        assertTrue(emptyAbandonReceiptMatches(inspection, inspection.sessionId, expectedRequest))
        assertFalse(emptyAbandonReceiptMatches(
            inspection.copy(journalSha256 = "d".repeat(64)), inspection.sessionId, expectedRequest,
        ))
        assertFalse(emptyAbandonReceiptMatches(
            inspection.copy(inspectedRevision = 12), inspection.sessionId, expectedRequest,
        ))
        assertEquals(RecordingStatus.EMPTY_STOPPED,
            statusAfterRejectedRecoveredAction(RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY))
    }

    @Test
    fun tailRepairCommandCarriesReceiptWithoutLocationPermissionOrResumeAction() {
        val inspection = tailRepairInspection()
        val queued = RecordingServiceController.repairRecovered(context, inspection)
        assertTrue(queued is RecoveryCommandRequest.Queued)
        val intent = shadowOf(context).nextStartedService
        assertNotNull(intent)
        assertEquals(RecordingServiceController.actionRepairRecovered(), intent?.action)
        assertEquals(inspection.sessionId, RecordingServiceController.requestedSessionId(intent))
        val request = RecordingServiceController.requestedRecoveredAction(intent)!!
        assertEquals(inspection.inspectedRevision, request.expectedRevision)
        assertEquals(inspection.journalSizeBytes, request.expectedJournalSizeBytes)
        assertEquals(inspection.journalSha256, request.expectedJournalSha256)
        assertTrue(tailRepairReceiptMatches(inspection, inspection.sessionId, request))
        assertEquals((queued as RecoveryCommandRequest.Queued).requestId, request.requestId)
    }

    @Test
    fun tailRepairRejectsUnsafeOrNonRepairableReceiptsBeforeQueueing() {
        val receipt = tailRepairInspection()
        val invalid = listOf(
            receipt.copy(status = RecoveryInspectionStatus.READY),
            receipt.copy(status = RecoveryInspectionStatus.BUSY),
            receipt.copy(activeSlot = null),
            receipt.copy(inspectedRevision = -1),
            receipt.copy(durablePointCount = null),
            receipt.copy(durableSequence = -1),
            receipt.copy(confirmedPrefixMatches = false),
            receipt.copy(confirmedPrefixMatches = null),
            receipt.copy(journalTail = null),
            receipt.copy(journalTail = JournalTail.CLEAN, unconfirmedEntryCount = 0),
            receipt.copy(journalSizeBytes = 0),
            receipt.copy(journalSha256 = "invalid"),
            receipt.copy(allowedActions = emptySet()),
        )
        invalid.forEach {
            assertFalse(validTailRepairReceipt(it))
            assertEquals(RecoveryCommandRequest.InspectionRequired,
                RecordingServiceController.repairRecovered(context, it))
            assertNull(shadowOf(context).nextStartedService)
        }
        assertEquals(RecoveryCommandRequest.InvalidSessionId,
            RecordingServiceController.repairRecovered(context, receipt.copy(sessionId = "invalid")))
        assertNull(shadowOf(context).nextStartedService)
        assertTrue(validTailRepairReceipt(receipt.copy(journalTail = JournalTail.CLEAN, unconfirmedEntryCount = 1)))
        assertTrue(validTailRepairReceipt(receipt.copy(durablePointCount = 0, durableSequence = 0)))
    }

    @Test
    fun tailRepairRecheckRejectsChangedIdentityRevisionLengthAndHash() {
        val receipt = tailRepairInspection()
        val request = RecoveredActionRequest("request", receipt.inspectedRevision!!,
            receipt.journalSizeBytes!!, receipt.journalSha256!!)
        assertTrue(tailRepairReceiptMatches(receipt, receipt.sessionId, request))
        assertFalse(tailRepairReceiptMatches(receipt, "00000000-0000-0000-0000-000000000099", request))
        assertFalse(tailRepairReceiptMatches(receipt.copy(inspectedRevision = 12), receipt.sessionId, request))
        assertFalse(tailRepairReceiptMatches(receipt.copy(journalSizeBytes = 97), receipt.sessionId, request))
        assertFalse(tailRepairReceiptMatches(receipt.copy(journalSha256 = "d".repeat(64)), receipt.sessionId, request))
        assertFalse(tailRepairReceiptMatches(receipt.copy(confirmedPrefixMatches = false), receipt.sessionId, request))
        assertFalse(tailRepairReceiptMatches(receipt.copy(status = RecoveryInspectionStatus.CHANGED), receipt.sessionId, request))
    }

    @Test
    fun rejectedTailRepairCannotTurnCleanReinspectionIntoSuccess() {
        listOf(readyInspection(), zeroPointInspection(), tailRepairInspection()).forEach { current ->
            val rejected = rejectedTailRepairInspection(current, "REPAIR_FAILED")
            assertEquals(RecoveryInspectionStatus.CHANGED, rejected.status)
            assertTrue(rejected.allowedActions.isEmpty())
            assertEquals("REPAIR_FAILED", rejected.reasonCode)
        }
        val busy = rejectedTailRepairInspection(tailRepairInspection().copy(status = RecoveryInspectionStatus.BUSY), "BUSY")
        assertEquals(RecoveryInspectionStatus.BUSY, busy.status)
        assertTrue(busy.allowedActions.isEmpty())
    }

    @Test
    fun stateBroadcastContainsOnlyCheckpointAndDiagnosticFields() {
        val state = RecordingServiceState(
            sessionId = "00000000-0000-0000-0000-000000000001",
            status = RecordingStatus.RECORDING,
            durableSequence = 12,
            durablePointCount = 12,
            segmentIndex = 1,
            reasonCode = null,
            locationPrecision = RecordingLocationPrecision.PRECISE,
            notificationVisibility = RecordingNotificationVisibility.MAY_BE_HIDDEN,
            latestHorizontalAccuracyM = 8.5,
            latestVerticalAccuracyM = 13.4,
            lastSampleIntervalMs = 4_800,
            samplingStartedElapsedRealtimeNanos = 1_000_000_000L,
            lastAcceptedElapsedRealtimeNanos = 2_000_000_000L,
        )

        val intent = state.toBroadcastIntent(context)
        val roundTrip = RecordingServiceState.fromBroadcastIntent(intent)

        assertNotNull(roundTrip)
        assertEquals(state, roundTrip)
        assertNull(RecordingServiceState.fromBroadcastIntent(Intent(intent).apply {
            removeExtra(RecordingServiceState.EXTRA_LATEST_VERTICAL_ACCURACY_M)
        })!!.latestVerticalAccuracyM)
        assertEquals(context.packageName, intent.`package`)
        assertFalse(intent.hasExtra("latitude"))
        assertFalse(intent.hasExtra("longitude"))
        assertNull(RecordingServiceState.fromBroadcastIntent(Intent("unexpected")))
        val legacy = Intent(intent).apply {
            removeExtra(RecordingServiceState.EXTRA_SAMPLING_STARTED_NANOS)
            putExtra(RecordingServiceState.EXTRA_LAST_ACCEPTED_NANOS, -2L)
        }
        val withoutTiming = RecordingServiceState.fromBroadcastIntent(legacy)!!
        assertNull(withoutTiming.samplingStartedElapsedRealtimeNanos)
        assertNull(withoutTiming.lastAcceptedElapsedRealtimeNanos)
    }

    @Test
    fun startupSidecarRoundTripKeepsExplicitScopeAndCountsSeparateFromCheckpoint() {
        val state = RecordingServiceState("session", RecordingStatus.RECORDING,
            durableSequence = 2, durablePointCount = 2, segmentIndex = 3,
            startupObservationState = "LOCALLY_CONSISTENT", startupRetentionStatus = "ACKNOWLEDGED_PREFIX",
            startupObservationCount = 7, startupAckCount = 5, startupReason = "LOCAL_CONSISTENCY_NOT_ACCURACY",
            startupWindowSessionId = "session", startupRegistrationEpoch = 19,
            currentRegistrationEpoch = 19, startupSegmentIndex = 3, startupObservationGap = true)
        val broadcast = state.toBroadcastIntent(context)
        assertEquals(state, RecordingServiceState.fromBroadcastIntent(broadcast))
        assertFalse(broadcast.hasExtra("latitude")); assertFalse(broadcast.hasExtra("longitude"))
        assertEquals(2L, RecordingServiceState.fromBroadcastIntent(broadcast)!!.durablePointCount)
    }

    @Test
    fun legacyBroadcastHasNoInventedStartupWindowOrAcknowledgement() {
        val legacy = Intent(RecordingServiceState.ACTION_STATE_CHANGED)
            .putExtra(RecordingServiceState.EXTRA_SESSION_ID, "session")
            .putExtra(RecordingServiceState.EXTRA_STATUS, RecordingStatus.RECORDING.name)
        val state = RecordingServiceState.fromBroadcastIntent(legacy)!!
        assertNull(state.startupObservationState); assertNull(state.startupRetentionStatus)
        assertNull(state.startupWindowSessionId); assertNull(state.startupRegistrationEpoch)
        assertNull(state.currentRegistrationEpoch); assertNull(state.startupSegmentIndex)
        assertEquals(0, state.startupObservationCount); assertEquals(0, state.startupAckCount)
        assertFalse(state.startupObservationGap)
        val invalid = Intent(legacy).putExtra(RecordingServiceState.EXTRA_STARTUP_EPOCH, -5L)
            .putExtra(RecordingServiceState.EXTRA_STARTUP_SEGMENT, -9)
        assertNull(RecordingServiceState.fromBroadcastIntent(invalid)!!.startupRegistrationEpoch)
        assertNull(RecordingServiceState.fromBroadcastIntent(invalid)!!.startupSegmentIndex)
    }

    @Test
    fun missingCommandTimingIsUnknownRatherThanAServiceReceipt() {
        assertNull(RecordingServiceController.requestedButtonElapsedNanos(null))
        val legacy = RecordingServiceController.requestIntent(context, RecordingServiceController.actionStart(), "session")
        assertNull(RecordingServiceController.requestedButtonElapsedNanos(legacy))
        assertNull(RecordingServiceController.requestedButtonElapsedNanos(Intent(legacy).putExtra("button_elapsed_nanos", -1L)))
        assertEquals(0L, RecordingServiceController.requestedButtonElapsedNanos(Intent(legacy).putExtra("button_elapsed_nanos", 0L)))
        assertEquals(123L, RecordingServiceController.requestedButtonElapsedNanos(Intent(legacy).putExtra("button_elapsed_nanos", 123L)))
    }

    @Test
    fun startResumeAndRecoveryResumeCaptureCommandApiEntryButFinishDoesNot() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val commands = mutableListOf<Intent>()
        val sender = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? {
                commands.add(Intent(service)); return ComponentName(context, RecordingLocationService::class.java)
            }
            override fun startService(service: Intent): ComponentName? {
                commands.add(Intent(service)); return ComponentName(context, RecordingLocationService::class.java)
            }
        }
        val before = android.os.SystemClock.elapsedRealtimeNanos()
        val id = readyInspection().sessionId
        assertTrue(RecordingServiceController.start(sender, id) is RecordingRequestResult.Queued)
        assertTrue(RecordingServiceController.resume(sender, id) is RecordingRequestResult.Queued)
        assertTrue(RecordingServiceController.resumeRecovered(sender, readyInspection()) is RecoveryCommandRequest.Queued)
        val after = android.os.SystemClock.elapsedRealtimeNanos()
        assertEquals(3, commands.size)
        commands.forEach {
            val time = RecordingServiceController.requestedButtonElapsedNanos(it)
            assertNotNull(time); assertTrue(time!! in before..after)
        }
        RecordingServiceController.finish(sender, id)
        assertNull(RecordingServiceController.requestedButtonElapsedNanos(commands.last()))
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test fun startupTimingExtrasPreserveZeroAndTreatAbsentOrNegativeAsUnknown() {
        val state = RecordingServiceState("session", RecordingStatus.RECORDING,
            startupFirstObservationOrdinal = 0L, startupFirstReceivedElapsedNanos = 0L,
            startupFirstAckElapsedNanos = 12L, startupStatePublishedElapsedNanos = 13L)
        assertEquals(state, RecordingServiceState.fromBroadcastIntent(state.toBroadcastIntent(context)))
        val extras = listOf(RecordingServiceState.EXTRA_STARTUP_FIRST_ORDINAL,
            RecordingServiceState.EXTRA_STARTUP_FIRST_RECEIVED_NANOS,
            RecordingServiceState.EXTRA_STARTUP_FIRST_ACK_NANOS, RecordingServiceState.EXTRA_STARTUP_PUBLISHED_NANOS)
        fun assertUnknown(intent: Intent) {
            val parsed = RecordingServiceState.fromBroadcastIntent(intent)!!
            assertNull(parsed.startupFirstObservationOrdinal); assertNull(parsed.startupFirstReceivedElapsedNanos)
            assertNull(parsed.startupFirstAckElapsedNanos); assertNull(parsed.startupStatePublishedElapsedNanos)
        }
        assertUnknown(RecordingServiceState("session", RecordingStatus.RECORDING).toBroadcastIntent(context))
        assertUnknown(state.toBroadcastIntent(context).apply { extras.forEach { removeExtra(it) } })
        assertUnknown(state.toBroadcastIntent(context).apply { extras.forEach { putExtra(it, -2L) } })
    }

    @Test fun startupBroadcastTimestampRequiresExactIdentityAndToleratesUnknownClock() {
        val state = RecordingServiceState("session", RecordingStatus.RECORDING, segmentIndex = 2,
            startupWindowSessionId = "session", startupRegistrationEpoch = 3L, currentRegistrationEpoch = 3L,
            startupSegmentIndex = 2, startupFirstObservationOrdinal = 0L,
            startupFirstReceivedElapsedNanos = 20L, startupFirstAckElapsedNanos = 30L,
            startupStatePublishedElapsedNanos = 100L)
        assertEquals(0L, state.withStartupPublicationTime { 0L }.startupStatePublishedElapsedNanos)
        assertEquals(40L, state.withStartupPublicationTime { 40L }.startupStatePublishedElapsedNanos)
        assertNull(state.withStartupPublicationTime { null }.startupStatePublishedElapsedNanos)
        assertNull(state.withStartupPublicationTime { error("clock unavailable") }.startupStatePublishedElapsedNanos)
        assertNull(state.withStartupPublicationTime { -1L }.startupStatePublishedElapsedNanos)
        listOf(state.copy(startupWindowSessionId = "other"), state.copy(currentRegistrationEpoch = 4L),
            state.copy(startupSegmentIndex = 1), state.copy(startupFirstObservationOrdinal = null),
            state.copy(startupFirstReceivedElapsedNanos = null)).forEach {
            assertNull(it.withStartupPublicationTime { error("must not sample") }.startupStatePublishedElapsedNanos)
        }
        // A clock earlier than receipt remains a fact; no elapsed difference is invented here.
        assertEquals(10L, state.withStartupPublicationTime { 10L }.startupStatePublishedElapsedNanos)
    }

    private fun readyInspection() = RecoveryInspection(
        sessionId = "00000000-0000-0000-0000-000000000001",
        inspectedRevision = 7,
        rowState = "recording",
        activeSlot = "primary",
        durableSequence = 1,
        durablePointCount = 1,
        currentSegmentNo = 0,
        journalFormatVersion = "session-journal/1-draft",
        journalTail = JournalTail.CLEAN,
        validEntryCount = 1,
        observedLastSequence = 1,
        confirmedPrefixMatches = true,
        unconfirmedEntryCount = 0,
        journalSizeBytes = 128,
        journalSha256 = "a".repeat(64),
        status = RecoveryInspectionStatus.READY,
        allowedActions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH),
        reasonCode = null,
    )

    @Test fun pendingFinalizationAllowsOnlyNonLocationFinishWithExactReceipt() {
        val pending = readyInspection().copy(status = RecoveryInspectionStatus.FINALIZATION_PENDING,
            rowState = "finalizing", allowedActions = setOf(RecoveryAction.FINISH),
            journalTail = null, confirmedPrefixMatches = null, journalSizeBytes = 0, journalSha256 = null)
        assertTrue(validReadyReceipt(pending, RecoveryAction.FINISH))
        assertFalse(validReadyReceipt(pending, RecoveryAction.RESUME))
        assertFalse(validReadyReceipt(pending.copy(rowState = "recording"), RecoveryAction.FINISH))
        assertFalse(validReadyReceipt(pending.copy(durablePointCount = 0), RecoveryAction.FINISH))
        assertFalse(validReadyReceipt(pending.copy(allowedActions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH)), RecoveryAction.FINISH))
        assertEquals(RecoveryCommandRequest.InspectionRequired,
            RecordingServiceController.resumeRecovered(context, pending))
        assertNull(shadowOf(context).nextStartedService)
        assertTrue(RecordingServiceController.finishRecovered(context, pending) is RecoveryCommandRequest.Queued)
        val intent = shadowOf(context).nextStartedService!!
        assertEquals(RecordingServiceController.actionFinishRecovered(), intent.action)
        val request = RecordingServiceController.requestedRecoveredAction(intent)!!
        assertTrue(recoveredActionReceiptMatches(pending, pending.sessionId, request, RecoveryAction.FINISH))
        assertFalse(recoveredActionReceiptMatches(pending.copy(inspectedRevision = 8), pending.sessionId, request, RecoveryAction.FINISH))
        assertFalse(recoveredActionReceiptMatches(pending.copy(journalSizeBytes = 1), pending.sessionId, request, RecoveryAction.FINISH))
        assertFalse(recoveredActionReceiptMatches(pending.copy(journalSha256 = "b".repeat(64)), pending.sessionId, request, RecoveryAction.FINISH))
        listOf(RecordingServiceController.actionResumeRecovered(), RecordingServiceController.actionRepairRecovered(),
            RecordingServiceController.actionAbandonEmptyRecovered()).forEach { action ->
            assertNull(RecordingServiceController.requestedRecoveredAction(Intent(intent).setAction(action)))
        }
        assertNull(RecordingServiceController.requestedRecoveredAction(Intent(intent).putExtra("recovery_expected_journal_size", 1L)))
        assertFalse(validReadyReceipt(readyInspection().copy(journalSizeBytes = 0, journalSha256 = null), RecoveryAction.FINISH))
    }

    @Test fun onlyDurableEndingIntentOffersFinalizationRecovery() {
        assertTrue(isPendingFinalization("finalizing", "primary"))
        listOf("recording", "paused", "recoverable", "completed", "abandoned_empty", null).forEach {
            assertFalse(isPendingFinalization(it, "primary"))
        }
        assertFalse(isPendingFinalization("finalizing", null))
        assertFalse(isPendingFinalization("finalizing", "other"))
    }

    private fun tailRepairInspection() = zeroPointInspection().copy(
        durableSequence = 1,
        durablePointCount = 1,
        validEntryCount = 1,
        observedLastSequence = 1,
        journalTail = JournalTail.PARTIAL,
        status = RecoveryInspectionStatus.TAIL_REPAIRABLE,
        allowedActions = setOf(RecoveryAction.REPAIR_TAIL),
        reasonCode = "DAMAGED_TAIL_AFTER_CONFIRMED_PREFIX",
    )

    private fun zeroPointInspection() = RecoveryInspection(
        sessionId = "00000000-0000-0000-0000-000000000004",
        inspectedRevision = 11,
        rowState = "recording",
        activeSlot = "primary",
        durableSequence = 0,
        durablePointCount = 0,
        currentSegmentNo = 0,
        journalFormatVersion = "session-journal/1-draft",
        journalTail = JournalTail.CLEAN,
        validEntryCount = 0,
        observedLastSequence = null,
        confirmedPrefixMatches = true,
        unconfirmedEntryCount = 0,
        journalSizeBytes = 96,
        journalSha256 = "c".repeat(64),
        status = RecoveryInspectionStatus.ZERO_POINT,
        allowedActions = setOf(RecoveryAction.ABANDON_EMPTY),
        reasonCode = "NO_DURABLE_POINTS",
    )
}
