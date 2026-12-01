package com.example.shanji.dev.ui

import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.domain.track.NormalizedTrackPoint
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.recording.RecordingLocationPrecision
import com.example.shanji.dev.recording.RecordingNotificationVisibility
import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordPresentationTest {
    @Test fun providerUnavailableOffersSettingsInsteadOfStartingASecondRecord() {
        val mapped = recordUiStateFromService(RecordingServiceState(
            "pending-record", RecordingStatus.GPS_PROVIDER_UNAVAILABLE,
            reasonCode = "GPS_PROVIDER_UNAVAILABLE", locationPrecision = RecordingLocationPrecision.PRECISE,
        ))
        assertEquals(listOf(RecordAction.OPEN_LOCATION_SETTINGS),
            presentRecordState(mapped).actions.map { it.action })
        assertFalse(mapped.resumableExistingSession)
    }

    @Test fun providerBlockedRecordWithConfirmedPointsCanFinishWithoutLocation() {
        listOf(RecordingStatus.LOCATION_DISABLED, RecordingStatus.GPS_PROVIDER_UNAVAILABLE).forEach { status ->
            val mapped = recordUiStateFromService(RecordingServiceState(
                "saved-record", status, durableSequence = 2, durablePointCount = 2,
                reasonCode = status.name, locationPrecision = RecordingLocationPrecision.PRECISE,
            ))
            listOf(LocationAccess.SYSTEM_LOCATION_DISABLED, LocationAccess.PRECISE).forEach { access ->
                val page = presentRecordState(mapped.copy(locationAccess = access))
                assertEquals(listOf(RecordAction.OPEN_LOCATION_SETTINGS, RecordAction.FINISH),
                    page.actions.map { it.action })
                assertEquals(2L, page.checkpoint!!.savedPointCount)
            }
        }
    }

    @Test fun providerBlockedStateWithoutConfirmedSessionDoesNotOfferFinish() {
        listOf(RecordingStatus.LOCATION_DISABLED, RecordingStatus.GPS_PROVIDER_UNAVAILABLE).forEach { status ->
            val mapped = recordUiStateFromService(RecordingServiceState(null, status,
                reasonCode = status.name, locationPrecision = RecordingLocationPrecision.PRECISE))
            assertEquals(listOf(RecordAction.OPEN_LOCATION_SETTINGS),
                presentRecordState(mapped).actions.map { it.action })
        }
        val ready = recordUiStateFromService(RecordingServiceState("pending-record", RecordingStatus.PAUSED,
            locationPrecision = RecordingLocationPrecision.PRECISE,
            notificationVisibility = RecordingNotificationVisibility.VISIBLE))
        assertEquals(listOf(RecordAction.RESUME, RecordAction.FINISH),
            presentRecordState(ready).actions.map { it.action })
    }

    @Test
    fun storageFailureKeepsPendingSaveReachable() {
        val sessionId = "00000000-0000-0000-0000-000000000001"
        val service = RecordingServiceState(sessionId, RecordingStatus.RECOVERY_REQUIRED,
            reasonCode = "STORAGE_FAILURE", locationPrecision = RecordingLocationPrecision.NONE)
        val mapped = recordUiStateFromService(service)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, mapped.phase)
        assertEquals(RecordFailure.STORAGE_FAILURE, mapped.failure)
        assertTrue(mapped.hasRecoverableSession)
        assertEquals(listOf(RecordAction.CHECK_RECOVERY), presentRecordState(mapped).actions.map { it.action })
        val receipt = recoveryInspection(RecoveryInspectionStatus.FINALIZATION_PENDING, 2,
            actions = setOf(RecoveryAction.FINISH), journalSha256 = "a".repeat(64)).copy(rowState = "finalizing")
        val previous = mapped.copy(recoveryInspection = receipt)
        val refreshed = mergeRecordUiStateFromService(service, previous)
        assertTrue(shouldPreserveRecoveryReceipt(service.status, null, hasReceipt = true))
        val retained = refreshed.copy(recoveryInspection = previous.recoveryInspection,
            hasRecoverableSession = previous.hasRecoverableSession)
        assertEquals(listOf(RecordAction.FINISH_RECOVERED, RecordAction.CHECK_RECOVERY),
            presentRecordState(retained).actions.map { it.action })
        assertTrue(canConfirmRecordAction(retained, RecordAction.FINISH_RECOVERED))
    }

    @Test
    fun pendingSaveOffersConfirmedRetryWithoutLocation() {
        val receipt = recoveryInspection(RecoveryInspectionStatus.FINALIZATION_PENDING, 2,
            actions = setOf(RecoveryAction.FINISH), journalSha256 = "a".repeat(64))
            .copy(rowState = "finalizing", journalTail = null, confirmedPrefixMatches = null)
        val state = RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED,
            locationAccess = LocationAccess.NOT_GRANTED, recoveryInspection = receipt)
        listOf(receipt, receipt.copy(journalSizeBytes = 0, journalSha256 = null)).forEach { current ->
            val page = presentRecordState(state.copy(recoveryInspection = current))
            assertEquals("等待保存", page.statusLabel)
            assertEquals(listOf(RecordAction.FINISH_RECOVERED, RecordAction.CHECK_RECOVERY), page.actions.map { it.action })
            assertEquals("重试保存记录", page.actions.first().label)
            assertTrue(page.message.contains("不会继续采样"))
            assertTrue(canConfirmRecordAction(state.copy(recoveryInspection = current), RecordAction.FINISH_RECOVERED))
            assertFalse(canConfirmRecordAction(state.copy(recoveryInspection = current), RecordAction.RESUME_RECOVERED))
        }
        val dispatched = mutableListOf<RecordAction>()
        val pending = mutableListOf<RecordAction>()
        handleAction(RecordAction.FINISH_RECOVERED, dispatched::add, pending::add)
        assertTrue(dispatched.isEmpty())
        assertEquals(listOf(RecordAction.FINISH_RECOVERED), pending)
    }

    @Test
    fun invalidPendingSaveReceiptHasNoRetry() {
        val receipt = recoveryInspection(RecoveryInspectionStatus.FINALIZATION_PENDING, 2,
            actions = setOf(RecoveryAction.FINISH), journalSha256 = "a".repeat(64)).copy(rowState = "finalizing")
        listOf(receipt.copy(rowState = "recoverable"), receipt.copy(activeSlot = null),
            receipt.copy(inspectedRevision = null), receipt.copy(durablePointCount = 0),
            receipt.copy(journalSha256 = null), receipt.copy(allowedActions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH)))
            .forEach { current ->
                val state = RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = current)
                assertEquals(listOf(RecordAction.CHECK_RECOVERY), presentRecordState(state).actions.map { it.action })
                assertFalse(canConfirmRecordAction(state, RecordAction.FINISH_RECOVERED))
            }
    }

    @Test
    fun finishAlwaysRequiresConfirmationBeforeDispatch() {
        val dispatched = mutableListOf<RecordAction>()
        val pending = mutableListOf<RecordAction>()
        handleAction(RecordAction.FINISH, dispatched::add, pending::add)
        assertTrue(dispatched.isEmpty())
        assertEquals(listOf(RecordAction.FINISH), pending)
        handleAction(RecordAction.PAUSE, dispatched::add, pending::add)
        assertEquals(listOf(RecordAction.PAUSE), dispatched)
    }

    @Test
    fun confirmationRejectsActionsUnavailableInCurrentState() {
        val waiting = RecordUiState(controllerAvailable = true, phase = RecordPhase.WAITING_FOR_FIRST_FIX)
        assertTrue(canConfirmRecordAction(waiting, RecordAction.FINISH))
        assertFalse(canConfirmRecordAction(waiting.copy(phase = RecordPhase.STOPPING), RecordAction.FINISH))
        assertFalse(canConfirmRecordAction(waiting.copy(phase = RecordPhase.COMPLETED), RecordAction.FINISH))
        assertFalse(canConfirmRecordAction(waiting.copy(controllerAvailable = false), RecordAction.FINISH))
        assertFalse(canConfirmRecordAction(waiting, RecordAction.FINISH_RECOVERED))
    }

    @Test
    fun disconnectedControllerNeverOffersActionsOrClaimsAnIdleRecordingService() {
        val page = presentRecordState(RecordUiState())

        assertEquals("服务未接入", page.statusLabel)
        assertTrue(page.title.contains("尚未接入"))
        assertTrue(page.actions.isEmpty())
        assertTrue(page.message.contains("不会启动定位"))
    }

    @Test
    fun savedTrackSketchReadsOnlyNewSessionOrDurableCheckpoint() {
        val saved = SavedTrackCheckpointKey("session-a", 8, 8)
        assertFalse(shouldReadSavedTrackCheckpoint(saved, saved))
        assertTrue(shouldReadSavedTrackCheckpoint(saved, saved.copy(sessionId = "session-b")))
        assertTrue(shouldReadSavedTrackCheckpoint(saved, saved.copy(durableSequence = 9, savedPointCount = 9)))
        assertTrue(shouldReadSavedTrackCheckpoint(saved, saved.copy(savedPointCount = 7)))
        assertTrue(shouldShowSavedTrackSketch(RecordUiState(activeSessionId = "session-a", phase = RecordPhase.RECORDING)))
        assertFalse(shouldShowSavedTrackSketch(RecordUiState(activeSessionId = "session-a", phase = RecordPhase.COMPLETED)))
    }

    @Test
    fun savedTrackSketchStatesHideStaleDataAndExplainEmptyLoadingAndFailure() {
        val onePoint = TrackOutline(
            listOf(com.example.shanji.dev.domain.track.TrackOutlineSegment(listOf(NormalizedTrackPoint(0.5f, 0.5f)))),
            sourcePointCount = 1,
            displayPointCount = 1,
        )
        val sketch = SavedTrackSketch(
            sessionId = "session-a",
            durableSequence = 1,
            savedPointCount = 1,
            status = SavedTrackSketchStatus.AVAILABLE,
            outline = onePoint,
            distance = Metric.missing("m", "insufficient_points", "one_point"),
            totalTime = Metric.missing("s", "insufficient_points", "one_point"),
            segmentCount = 1,
        )
        assertTrue(savedSketchMatchesCheckpoint(sketch, "session-a", 1, 1))
        assertFalse(savedSketchMatchesCheckpoint(sketch, "session-a", 2, 2))
        assertEquals(SavedTrackSketchDisplay.AVAILABLE,
            presentSavedTrackSketch(sketch, checkpointMatches = true, checkpointPointCount = 1).display)
        val stale = presentSavedTrackSketch(sketch, checkpointMatches = false, checkpointPointCount = 2)
        assertEquals(SavedTrackSketchDisplay.LOADING, stale.display)
        assertFalse(stale.message.orEmpty().contains("路线草图"))

        val empty = presentSavedTrackSketch(null, checkpointMatches = false, checkpointPointCount = 0)
        assertEquals(SavedTrackSketchDisplay.EMPTY, empty.display)
        assertTrue(empty.message.orEmpty().contains("还没有已安全保存"))
        val loading = presentSavedTrackSketch(
            sketch.copy(status = SavedTrackSketchStatus.LOADING, outline = null, distance = null, totalTime = null, segmentCount = null),
            checkpointMatches = true,
            checkpointPointCount = 1,
        )
        assertEquals(SavedTrackSketchDisplay.LOADING, loading.display)
        val unavailable = presentSavedTrackSketch(
            sketch.copy(status = SavedTrackSketchStatus.UNAVAILABLE, outline = null, distance = null, totalTime = null,
                segmentCount = null, message = "已保存记录需要检查；不会展示未确认点。"),
            checkpointMatches = true,
            checkpointPointCount = 1,
        )
        assertEquals(SavedTrackSketchDisplay.UNAVAILABLE, unavailable.display)
        assertTrue(unavailable.message.orEmpty().contains("不会展示未确认点"))
        assertTrue(savedTrackSketchCaption(onePoint).contains("暂时不能连成路线"))
        assertTrue(savedTrackSketchCaption(TrackOutline(emptyList(), 0, 0)).contains("没有可绘制"))
    }

    @Test
    fun savedTrackSketchCopyAndMetricsDoNotInventValuesOrNavigation() {
        assertTrue(SAVED_TRACK_SKETCH_BOUNDARY_COPY.contains("本机草图"))
        assertTrue(SAVED_TRACK_SKETCH_BOUNDARY_COPY.contains("没有底图"))
        assertTrue(SAVED_TRACK_SKETCH_BOUNDARY_COPY.contains("不是导航"))
        assertEquals("未知（暂无可靠数值）", savedTrackMetricText(null))
        assertTrue(savedTrackMetricText(Metric.missing("m", "insufficient_points", "one_point")).startsWith("未知"))
        assertTrue(savedTrackMetricText(Metric.known(1200.0, "m")).contains("1200.0 m"))
        assertTrue(confirmedProgressUnavailableMessage("JOURNAL_TAIL_NOT_CLEAN").contains("未确认的点不会显示"))
    }

    @Test
    fun preciseLocationRequiresNotificationPermissionReviewBeforeStart() {
        val page = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.IDLE,
                locationAccess = LocationAccess.PRECISE,
                notificationAccess = NotificationAccess.UNKNOWN,
            ),
        )

        assertEquals(listOf(RecordAction.REQUEST_NOTIFICATION_PERMISSION), page.actions.map { it.action })
        assertTrue(page.notificationMessage.orEmpty().contains("拒绝后仍可记录"))
    }

    @Test
    fun deniedNotificationPermissionStillAllowsExplicitStartAndSettingsGuidance() {
        val page = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.IDLE,
                locationAccess = LocationAccess.PRECISE,
                notificationAccess = NotificationAccess.DENIED,
            ),
        )

        assertEquals(
            listOf(RecordAction.START, RecordAction.OPEN_NOTIFICATION_SETTINGS),
            page.actions.map { it.action },
        )
        assertTrue(page.actions.first().label.contains("仍然"))
        assertTrue(page.notificationMessage.orEmpty().contains("仍可开始记录"))
    }

    @Test
    fun approximateLocationCanRecordAfterNotificationChoiceWithAccuracyCaveat() {
        val page = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.IDLE,
                locationAccess = LocationAccess.APPROXIMATE,
                notificationAccess = NotificationAccess.GRANTED,
            ),
        )

        assertEquals(RecordAction.START, page.actions.first().action)
        assertEquals("用大致位置开始", page.actions.first().label)
        assertEquals("仅大致定位", page.statusLabel)
        assertTrue(page.message.contains("仍可开始记录"))
        assertTrue(page.permissionExplanation.contains("不超过20米"))
        assertTrue(page.permissionExplanation.contains("等不到有效点"))
        assertTrue(page.permissionExplanation.contains("不保证实际位置偏差"))
    }

    @Test fun approximateWaitingAndRecordingOfferSettingsWithoutReplacingControlsOrCheckpoint() {
        val checkpoint = DurableRecordCheckpoint(12, 8, 1)
        listOf(RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING).forEach { phase ->
            val state = RecordUiState(controllerAvailable = true, phase = phase, activeSessionId = "record",
                locationAccess = LocationAccess.APPROXIMATE, checkpoint = checkpoint)
            val page = presentRecordState(state)
            val expectedControls = if (phase == RecordPhase.RECORDING) listOf(RecordAction.PAUSE, RecordAction.FINISH)
                else listOf(RecordAction.FINISH)
            assertEquals(expectedControls + RecordAction.OPEN_LOCATION_SETTINGS, page.actions.map { it.action })
            assertEquals(checkpoint, page.checkpoint)
            assertTrue(page.permissionExplanation.contains("不会放宽门槛"))
            assertTrue(canConfirmRecordAction(state, RecordAction.OPEN_LOCATION_SETTINGS))
            assertFalse(canConfirmRecordAction(state, RecordAction.START))
            val precise = presentRecordState(state.copy(locationAccess = LocationAccess.PRECISE))
            assertEquals(expectedControls, precise.actions.map { it.action })
            assertFalse(precise.permissionExplanation.contains("只有大致"))
        }
    }

    @Test fun approximateRecoveryOffersSettingsOnlyAfterReadyReceiptAllowsExplicitResume() {
        val receipt = recoveryInspection(RecoveryInspectionStatus.READY, 8,
            actions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH), journalSha256 = "a".repeat(64))
        val state = RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED,
            activeSessionId = receipt.sessionId, locationAccess = LocationAccess.APPROXIMATE,
            hasRecoverableSession = true, recoveryInspection = receipt)
        assertEquals(listOf(RecordAction.RESUME_RECOVERED, RecordAction.FINISH_RECOVERED,
            RecordAction.CHECK_RECOVERY, RecordAction.OPEN_LOCATION_SETTINGS),
            presentRecordState(state).actions.map { it.action })
        assertEquals(emptyList<RecordActionPresentation>(), presentRecordState(state.copy(recoveryCheckPending = true)).actions)
        assertEquals(listOf(RecordAction.CHECK_RECOVERY), presentRecordState(state.copy(recoveryInspection = null)).actions.map { it.action })
        assertEquals(listOf(RecordAction.CHECK_RECOVERY), presentRecordState(state.copy(
            recoveryInspection = receipt.copy(status = RecoveryInspectionStatus.CORRUPT))).actions.map { it.action })
    }

    @Test fun approximateSettingsRemainUniqueAndNotificationChoiceStillGatesStart() {
        val state = RecordUiState(controllerAvailable = true, locationAccess = LocationAccess.APPROXIMATE)
        listOf(RecordPhase.IDLE, RecordPhase.PAUSED, RecordPhase.PERMISSION_REQUIRED,
            RecordPhase.LOCATION_DISABLED, RecordPhase.FAILED).forEach { phase ->
            val page = presentRecordState(state.copy(phase = phase, resumableExistingSession = true,
                failure = if (phase == RecordPhase.FAILED) RecordFailure.GPS_PROVIDER_UNAVAILABLE else null))
            assertEquals(1, page.actions.count { it.action == RecordAction.OPEN_LOCATION_SETTINGS })
        }
        assertFalse(canConfirmRecordAction(state, RecordAction.START))
        assertTrue(canConfirmRecordAction(state, RecordAction.REQUEST_NOTIFICATION_PERMISSION))
        assertTrue(canConfirmRecordAction(state.copy(notificationAccess = NotificationAccess.GRANTED), RecordAction.START))
        assertTrue(presentRecordState(state.copy(phase = RecordPhase.STOPPING)).actions.isEmpty())
        assertTrue(presentRecordState(state.copy(controllerAvailable = false)).actions.isEmpty())
    }

    @Test
    fun locationPermissionAndSystemSettingAreSeparateGates() {
        val denied = presentRecordState(
            RecordUiState(controllerAvailable = true, locationAccess = LocationAccess.NOT_GRANTED),
        )
        val approximate = presentRecordState(
            RecordUiState(controllerAvailable = true, locationAccess = LocationAccess.APPROXIMATE),
        )
        val disabled = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.LOCATION_DISABLED),
        )

        assertEquals(RecordAction.REQUEST_LOCATION_PERMISSION, denied.actions.single().action)
        assertEquals(
            listOf(RecordAction.REQUEST_NOTIFICATION_PERMISSION, RecordAction.OPEN_LOCATION_SETTINGS),
            approximate.actions.map { it.action },
        )
        assertEquals(RecordAction.OPEN_LOCATION_SETTINGS, disabled.actions.single().action)
    }

    @Test
    fun recordingAndPausedSessionsOfferOnlyValidControls() {
        val recording = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.RECORDING,
                locationAccess = LocationAccess.PRECISE,
                notificationVisibility = NotificationVisibility.MAY_BE_HIDDEN,
            ),
        )
        val paused = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.PAUSED,
                locationAccess = LocationAccess.PRECISE,
                notificationAccess = NotificationAccess.NOT_REQUIRED,
            ),
        )

        assertEquals(
            listOf(RecordAction.PAUSE, RecordAction.FINISH, RecordAction.OPEN_NOTIFICATION_SETTINGS),
            recording.actions.map { it.action },
        )
        assertTrue(recording.notificationMessage.orEmpty().contains("可能仍在运行"))
        assertEquals(listOf(RecordAction.RESUME, RecordAction.FINISH), paused.actions.map { it.action })
    }

    @Test
    fun waitingForFirstFixCanStopWithoutClaimingAnActivityWasCreated() {
        val page = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.WAITING_FOR_FIRST_FIX),
        )

        assertEquals(RecordAction.FINISH, page.actions.single().action)
        assertTrue(page.message.contains("不会保存空活动"))
    }

    @Test
    fun recoveryWithoutReceiptOnlyOffersReadOnlyInspection() {
        val page = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.RECOVERY_REQUIRED,
                hasRecoverableSession = true,
                checkpoint = DurableRecordCheckpoint(durableSequence = 12, savedPointCount = 9, segmentIndex = 1),
            ),
        )

        assertEquals(RecordAction.CHECK_RECOVERY, page.actions.single().action)
        assertEquals(9L, page.checkpoint?.savedPointCount)
        assertTrue(page.message.contains("检查不会启动定位"))
    }

    @Test
    fun onlyCleanReadyInspectionWithDurablePointsOffersContinueOrFinish() {
        val ready = recoveryInspection(
            status = RecoveryInspectionStatus.READY,
            points = 9,
            journalTail = JournalTail.CLEAN,
            prefixMatches = true,
            actions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH),
        )
        val readyPage = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.RECOVERY_REQUIRED,
                locationAccess = LocationAccess.PRECISE,
                recoveryInspection = ready,
            ),
        )
        assertEquals(
            listOf(RecordAction.RESUME_RECOVERED, RecordAction.FINISH_RECOVERED, RecordAction.CHECK_RECOVERY),
            readyPage.actions.map { it.action },
        )
        assertFalse(readyPage.message.contains(ready.sessionId))
        assertFalse(readyPage.message.contains(ready.journalSha256.orEmpty()))

        val zeroPoint = ready.copy(durablePointCount = 0)
        val zeroPage = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = zeroPoint),
        )
        assertEquals(listOf(RecordAction.CHECK_RECOVERY), zeroPage.actions.map { it.action })

        val readyWithAbandon = ready.copy(allowedActions = setOf(
            RecoveryAction.RESUME,
            RecoveryAction.FINISH,
            RecoveryAction.ABANDON_EMPTY,
        ))
        val readyWithAbandonPage = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = readyWithAbandon),
        )
        assertFalse(readyWithAbandonPage.actions.any { it.action == RecordAction.ABANDON_EMPTY_RECOVERED })

        val unclean = ready.copy(journalTail = JournalTail.PARTIAL)
        val uncleanPage = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = unclean),
        )
        assertEquals(listOf(RecordAction.CHECK_RECOVERY), uncleanPage.actions.map { it.action })

        val permissionPage = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.RECOVERY_REQUIRED,
                locationAccess = LocationAccess.NOT_GRANTED,
                recoveryInspection = ready,
            ),
        )
        assertEquals(
            listOf(RecordAction.REQUEST_LOCATION_PERMISSION, RecordAction.FINISH_RECOVERED, RecordAction.CHECK_RECOVERY),
            permissionPage.actions.map { it.action },
        )
    }

    @Test
    fun onlyVerifiedZeroPointReceiptOffersConfirmedAbandonment() {
        val zeroPoint = recoveryInspection(
            status = RecoveryInspectionStatus.ZERO_POINT,
            points = 0,
            observedLastSequence = null,
            journalSha256 = "a".repeat(64),
            actions = setOf(RecoveryAction.ABANDON_EMPTY),
        )
        val page = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = zeroPoint),
        )

        assertEquals(
            listOf(RecordAction.ABANDON_EMPTY_RECOVERED, RecordAction.CHECK_RECOVERY),
            page.actions.map { it.action },
        )
        assertEquals("放弃这条空记录？", ABANDON_EMPTY_CONFIRMATION_TITLE)
        assertTrue(ABANDON_EMPTY_CONFIRMATION_TEXT.contains("不会生成徒步活动"))
        assertTrue(ABANDON_EMPTY_CONFIRMATION_TEXT.contains("审计记录会保留"))
        assertEquals("放弃空记录", ABANDON_EMPTY_CONFIRMATION_LABEL)

        val invalidReceipts = listOf(
            zeroPoint.copy(durablePointCount = 1),
            zeroPoint.copy(durableSequence = 1),
            zeroPoint.copy(journalTail = JournalTail.PARTIAL),
            zeroPoint.copy(observedLastSequence = 0),
            zeroPoint.copy(unconfirmedEntryCount = 1),
            zeroPoint.copy(journalSha256 = "invalid"),
            zeroPoint.copy(allowedActions = setOf(RecoveryAction.ABANDON_EMPTY, RecoveryAction.FINISH)),
            zeroPoint.copy(status = RecoveryInspectionStatus.CORRUPT),
        )
        invalidReceipts.forEach { receipt ->
            val invalidPage = presentRecordState(
                RecordUiState(controllerAvailable = true, phase = RecordPhase.RECOVERY_REQUIRED, recoveryInspection = receipt),
            )
            assertEquals("$receipt must not offer abandonment", listOf(RecordAction.CHECK_RECOVERY), invalidPage.actions.map { it.action })
        }
    }

    @Test
    fun abandonedEmptyRecordShowsOutcomeAndAllowsNewRecording() {
        val state = RecordUiState(
            controllerAvailable = true,
            phase = RecordPhase.EMPTY_STOPPED,
            emptyRecordAbandoned = true,
            locationAccess = LocationAccess.PRECISE,
            notificationAccess = NotificationAccess.GRANTED,
        )

        val page = presentRecordState(state)

        assertEquals("空记录已停止", page.title)
        assertTrue(page.message.contains("没有生成徒步活动"))
        assertTrue(page.message.contains("审计记录已保留"))
        assertTrue(page.actions.any { it.action == RecordAction.START })
        assertFalse(page.actions.any { it.action == RecordAction.ABANDON_EMPTY_RECOVERED })
    }

    @Test
    fun nonReadyRecoveryStatesAreDiagnosticOnly() {
        RecoveryInspectionStatus.entries.filter { it != RecoveryInspectionStatus.READY }.forEach { status ->
            val page = presentRecordState(
                RecordUiState(
                    controllerAvailable = true,
                    phase = RecordPhase.RECOVERY_REQUIRED,
                    recoveryInspection = recoveryInspection(status = status, points = 9),
                ),
            )
            assertEquals("$status must only allow read-only reinspection", listOf(RecordAction.CHECK_RECOVERY), page.actions.map { it.action })
            assertTrue("$status must show durable point count", page.message.contains("9 个轨迹点"))
        }
    }

    @Test
    fun recoveryReceiptsMustMatchLatestRequestAndSameSession() {
        assertTrue(matchesRecoveryReceipt("request-2", "request-2", "session-a", "session-a"))
        assertFalse(matchesRecoveryReceipt("request-1", "request-2", "session-a", "session-a"))
        assertFalse(matchesRecoveryReceipt("request-2", "request-2", "session-b", "session-a"))
        assertFalse(matchesRecoveryReceipt("request-2", null, "session-a", "session-a"))
    }

    @Test
    fun sessionNotRunningRecoveryReceiptDoesNotShowGenericFailureOrBypassReadyGates() {
        val ready = recoveryInspection(
            status = RecoveryInspectionStatus.READY,
            points = 9,
            actions = setOf(RecoveryAction.RESUME, RecoveryAction.FINISH),
        )
        val ui = recordUiStateFromService(
            RecordingServiceState(
                sessionId = ready.sessionId,
                status = RecordingStatus.RECOVERY_REQUIRED,
                reasonCode = "SESSION_NOT_RUNNING",
                locationPrecision = RecordingLocationPrecision.PRECISE,
            ),
        ).copy(recoveryInspection = ready)

        val page = presentRecordState(ui)

        assertNull(ui.failure)
        assertNull(page.failureMessage)
        assertEquals(
            listOf(RecordAction.RESUME_RECOVERED, RecordAction.FINISH_RECOVERED, RecordAction.CHECK_RECOVERY),
            page.actions.map { it.action },
        )
    }

    @Test
    fun recoveryReasonMappingDoesNotHideRealStorageFailure() {
        val ui = recordUiStateFromService(
            RecordingServiceState(
                sessionId = "session-storage-failure",
                status = RecordingStatus.FAILED,
                reasonCode = "STORAGE_FAILURE",
            ),
        )

        val page = presentRecordState(ui)

        assertEquals(RecordFailure.STORAGE_FAILURE, ui.failure)
        assertTrue(page.failureMessage.orEmpty().contains("本机存储"))
    }

    @Test
    fun recoveryRequestSurvivesStartingBroadcastUntilReceiptOrCompletion() {
        val requestId = "resume-request"
        val sessionId = "session-a"

        // RESUME_RECOVERED publishes STARTING before the writer returns its inspection receipt.
        assertFalse(recoveryRequestResolvedByState(RecoveryAction.RESUME, RecordingStatus.STARTING))
        assertFalse(recoveryRequestResolvedByState(RecoveryAction.RESUME, RecordingStatus.FAILED))
        assertTrue(matchesRecoveryReceipt(requestId, requestId, sessionId, sessionId))
        assertTrue(recoveryRequestResolvedByState(RecoveryAction.RESUME, RecordingStatus.RECORDING))

        // FINISH_RECOVERED remains pending through STOPPING and resolves at COMPLETED.
        assertFalse(recoveryRequestResolvedByState(RecoveryAction.FINISH, RecordingStatus.STOPPING))
        assertTrue(recoveryRequestResolvedByState(RecoveryAction.FINISH, RecordingStatus.COMPLETED))
        assertFalse(recoveryRequestResolvedByState(RecoveryAction.ABANDON_EMPTY, RecordingStatus.STOPPING))
        assertTrue(recoveryRequestResolvedByState(RecoveryAction.ABANDON_EMPTY, RecordingStatus.EMPTY_STOPPED))
        assertTrue(isEmptyAbandonmentCompletion(RecoveryAction.ABANDON_EMPTY, null, RecordingStatus.EMPTY_STOPPED))
        assertTrue(isEmptyAbandonmentCompletion(null, RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY, RecordingStatus.EMPTY_STOPPED))
        assertFalse(isEmptyAbandonmentCompletion(null, RecoveryInspectionStatus.ZERO_POINT, RecordingStatus.EMPTY_STOPPED))

        // The service sends the diagnostic receipt before its RECOVERY_REQUIRED state broadcast.
        assertTrue(shouldPreserveRecoveryReceipt(RecordingStatus.RECOVERY_REQUIRED, null, hasReceipt = true))
        assertFalse(shouldPreserveRecoveryReceipt(RecordingStatus.RECOVERY_REQUIRED, "newer-request", hasReceipt = true))
        assertFalse(shouldPreserveRecoveryReceipt(RecordingStatus.RECORDING, null, hasReceipt = true))
    }

    private fun recoveryInspection(
        status: RecoveryInspectionStatus,
        points: Long?,
        journalTail: JournalTail? = JournalTail.CLEAN,
        prefixMatches: Boolean? = true,
        actions: Set<RecoveryAction> = emptySet(),
        observedLastSequence: Long? = points,
        journalSha256: String? = "private-hash",
    ) = RecoveryInspection(
        sessionId = "00000000-0000-0000-0000-000000000001",
        inspectedRevision = 4,
        rowState = "recoverable",
        activeSlot = "primary",
        durableSequence = points,
        durablePointCount = points,
        currentSegmentNo = 1,
        journalFormatVersion = "v1",
        journalTail = journalTail,
        validEntryCount = points?.toInt(),
        observedLastSequence = observedLastSequence,
        confirmedPrefixMatches = prefixMatches,
        unconfirmedEntryCount = 0,
        journalSizeBytes = 128,
        journalSha256 = journalSha256,
        status = status,
        allowedActions = actions,
        reasonCode = "UNKNOWN_TEST_REASON",
    )

    @Test
    fun checkpointsExposeOnlyDurableFactsAndNoDerivedTimestamp() {
        val checkpoint = DurableRecordCheckpoint(durableSequence = 18, savedPointCount = 14, segmentIndex = 2)
        val page = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.RECORDING, checkpoint = checkpoint),
        )

        assertEquals(checkpoint, page.checkpoint)
        assertNull(page.failureMessage)
        assertFalse(page.message.contains("分钟"))
    }

    @Test
    fun stoppingDoesNotOfferDuplicateCommandsAndErrorsUseSafeCopy() {
        val stopping = presentRecordState(
            RecordUiState(controllerAvailable = true, phase = RecordPhase.STOPPING),
        )
        val failure = presentRecordState(
            RecordUiState(
                controllerAvailable = true,
                phase = RecordPhase.FAILED,
                failure = RecordFailure.STORAGE_FAILURE,
            ),
        )

        assertTrue(stopping.actions.isEmpty())
        assertTrue(stopping.busy)
        assertTrue(failure.failureMessage.orEmpty().contains("本机存储"))
        assertFalse(failure.failureMessage.orEmpty().contains("Exception"))
    }

    @Test
    fun serviceSnapshotMapsPersistedFactsAndNotificationVisibilityWithoutRecalculation() {
        val ui = recordUiStateFromService(
            RecordingServiceState(
                sessionId = "session-id",
                status = RecordingStatus.RECORDING,
                durableSequence = 21,
                durablePointCount = 17,
                segmentIndex = 2,
                locationPrecision = RecordingLocationPrecision.PRECISE,
                notificationVisibility = RecordingNotificationVisibility.MAY_BE_HIDDEN,
                latestHorizontalAccuracyM = 9999.0,
                lastSampleIntervalMs = 125000,
            ),
            notificationAccess = NotificationAccess.DENIED,
        )
        val page = presentRecordState(ui)
        val activeSession = recordUiStateFromService(
            RecordingServiceState("s", RecordingStatus.FAILED, reasonCode = "ACTIVE_SESSION_EXISTS"),
        )

        assertEquals(RecordPhase.RECORDING, ui.phase)
        assertEquals(RecordFailure.ACTIVE_SESSION_EXISTS, activeSession.failure)
        assertEquals(17L, page.checkpoint?.savedPointCount)
        assertEquals(21L, page.checkpoint?.durableSequence)
        assertEquals(2, page.checkpoint?.segmentIndex)
        assertTrue(page.notificationMessage.orEmpty().contains("可能仍在运行"))
        assertFalse(page.message.contains("9999"))
        assertFalse(page.message.contains("125000"))
    }

    @Test
    fun firstIdleSnapshotPreservesActivityConfirmedMissingLocationPermission() {
        val activityState = RecordUiState(
            controllerAvailable = true,
            phase = RecordPhase.IDLE,
            locationAccess = LocationAccess.NOT_GRANTED,
            notificationAccess = NotificationAccess.UNKNOWN,
        )

        val merged = mergeRecordUiStateFromService(
            RecordingServiceState(sessionId = null, status = RecordingStatus.IDLE),
            activityState,
        )
        val page = presentRecordState(merged)

        assertEquals(LocationAccess.NOT_GRANTED, merged.locationAccess)
        assertEquals("未授权", page.statusLabel)
        assertEquals(RecordAction.REQUEST_LOCATION_PERMISSION, page.actions.single().action)
    }

    @Test
    fun outOfOrderEmptyIdleSnapshotCannotEraseKnownSession() {
        val idle = RecordingServiceState(sessionId = null, status = RecordingStatus.IDLE)

        assertTrue(shouldIgnoreEmptyIdleSnapshot(idle, "known-session"))
        assertFalse(shouldIgnoreEmptyIdleSnapshot(idle, null))
    }

    @Test
    fun revokedPermissionKeepsCheckpointAndRestorationOffersResumeNotStart() {
        val revoked = RecordingServiceState(
            sessionId = "existing-session",
            status = RecordingStatus.PERMISSION_REQUIRED,
            durableSequence = 12,
            durablePointCount = 8,
            segmentIndex = 1,
            reasonCode = "LOCATION_ACCESS_REVOKED",
            locationPrecision = RecordingLocationPrecision.NONE,
        )
        val withoutPermission = mergeRecordUiStateFromService(
            revoked,
            RecordUiState(
                controllerAvailable = true,
                locationAccess = LocationAccess.NOT_GRANTED,
                notificationAccess = NotificationAccess.GRANTED,
            ),
        )
        val restored = mergeRecordUiStateFromService(
            revoked.copy(
                status = RecordingStatus.PAUSED,
                locationPrecision = RecordingLocationPrecision.APPROXIMATE,
            ),
            withoutPermission.copy(locationAccess = LocationAccess.APPROXIMATE),
        )
        val blockedPage = presentRecordState(withoutPermission)
        val restoredPage = presentRecordState(restored)

        assertTrue(withoutPermission.resumableExistingSession)
        assertEquals(8L, blockedPage.checkpoint?.savedPointCount)
        assertEquals(RecordAction.REQUEST_LOCATION_PERMISSION, blockedPage.actions.single().action)
        assertEquals("权限已恢复，可以继续本次记录", restoredPage.title)
        assertEquals(RecordAction.RESUME, restoredPage.actions.first().action)
        assertEquals("恢复本次记录", restoredPage.actions.first().label)
        assertFalse(restoredPage.actions.any { it.action == RecordAction.START })
        assertNull(restoredPage.failureMessage)
    }

    @Test
    fun activeSessionWithApproximatePermissionRemainsRecording() {
        val approximateState = mergeRecordUiStateFromService(
            RecordingServiceState(
                sessionId = "existing-session",
                status = RecordingStatus.RECORDING,
                locationPrecision = RecordingLocationPrecision.APPROXIMATE,
            ),
            RecordUiState(
                controllerAvailable = true,
                locationAccess = LocationAccess.APPROXIMATE,
                notificationAccess = NotificationAccess.NOT_REQUIRED,
            ),
        )
        val page = presentRecordState(approximateState)

        assertEquals(RecordPhase.RECORDING, approximateState.phase)
        assertEquals("记录中", page.statusLabel)
        assertTrue(page.permissionExplanation.contains("不超过20米"))
        assertTrue(page.permissionExplanation.contains("缺测"))
        assertFalse(page.actions.any { it.action == RecordAction.REQUEST_LOCATION_PERMISSION })
    }
}
