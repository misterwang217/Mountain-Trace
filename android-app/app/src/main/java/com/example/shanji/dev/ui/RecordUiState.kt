package com.example.shanji.dev.ui

import com.example.shanji.dev.data.JournalTail
import com.example.shanji.dev.data.RecoveryAction
import com.example.shanji.dev.data.RecoveryInspection
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.domain.track.HikingRecordingQualityPolicy
import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.recording.RecordingLocationPrecision
import com.example.shanji.dev.recording.RecordingNotificationVisibility
import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import com.example.shanji.dev.recording.validReadyReceipt

/** UI-facing facts from the recording adapter. They describe observed state, never optimistic clicks. */
enum class RecordPhase {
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
    RECOVERY_REQUIRED,
    FAILED,
}

enum class LocationAccess {
    UNKNOWN,
    NOT_GRANTED,
    APPROXIMATE,
    PRECISE,
    SYSTEM_LOCATION_DISABLED,
    PERMANENTLY_DENIED,
}

enum class NotificationAccess {
    UNKNOWN,
    GRANTED,
    DENIED,
    NOT_REQUIRED,
}

enum class NotificationVisibility {
    UNKNOWN,
    VISIBLE,
    MAY_BE_HIDDEN,
}

enum class RecordFailure {
    PERMISSION_REVOKED,
    LOCATION_UNAVAILABLE,
    SERVICE_START_FAILED,
    GPS_PROVIDER_UNAVAILABLE,
    ACTIVE_SESSION_EXISTS,
    JOURNAL_RECOVERY_REQUIRED,
    SAVE_FAILED,
    STORAGE_FAILURE,
    UNKNOWN,
}

enum class RecordAction {
    REQUEST_LOCATION_PERMISSION,
    OPEN_LOCATION_SETTINGS,
    REQUEST_NOTIFICATION_PERMISSION,
    OPEN_NOTIFICATION_SETTINGS,
    START,
    PAUSE,
    RESUME,
    FINISH,
    CHECK_RECOVERY,
    RESUME_RECOVERED,
    FINISH_RECOVERED,
    ABANDON_EMPTY_RECOVERED,
    REPAIR_RECOVERED_TAIL,
}

data class DurableRecordCheckpoint(
    val durableSequence: Long,
    val savedPointCount: Long,
    val segmentIndex: Int?,
) {
    init {
        require(durableSequence >= 0) { "durableSequence must be non-negative" }
        require(savedPointCount >= 0) { "savedPointCount must be non-negative" }
        require(segmentIndex == null || segmentIndex >= 0) { "segmentIndex must be non-negative" }
    }
}

data class RecordUiState(
    val controllerAvailable: Boolean = false,
    val phase: RecordPhase = RecordPhase.IDLE,
    val activeSessionId: String? = null,
    val locationAccess: LocationAccess = LocationAccess.UNKNOWN,
    val notificationAccess: NotificationAccess = NotificationAccess.UNKNOWN,
    val resumableExistingSession: Boolean = false,
    /** Only Repository-confirmed points belong here. In-memory pending samples are excluded. */
    val checkpoint: DurableRecordCheckpoint? = null,
    val failure: RecordFailure? = null,
    val notificationVisible: Boolean? = null,
    val notificationVisibility: NotificationVisibility = NotificationVisibility.UNKNOWN,
    val hasRecoverableSession: Boolean = false,
    val recoveryCheckPending: Boolean = false,
    val recoveryRequestMessage: String? = null,
    val recoveryRequestAction: RecordAction? = null,
    val recoveryInspection: RecoveryInspection? = null,
    val emptyRecordAbandoned: Boolean = false,
    val savedTrackSketch: SavedTrackSketch? = null,
    /** Latest location callback facts; these may describe a rejected, unsaved sample. */
    val latestHorizontalAccuracyM: Double? = null,
    val latestVerticalAccuracyM: Double? = null,
    val lastSampleIntervalMs: Long? = null,
    val sampleQualityMessage: String? = null,
    val samplingStartedElapsedRealtimeNanos: Long? = null,
    val lastAcceptedElapsedRealtimeNanos: Long? = null,
    val startupObservationPresentation: StartupObservationPresentation? = null,
    /** Volatile diagnostic facts; receipt is not a rendered-screen timestamp. */
    val startupTiming: StartupTimingTrace? = null,
)

enum class SavedTrackSketchStatus { EMPTY, LOADING, AVAILABLE, UNAVAILABLE }

internal enum class SavedTrackSketchDisplay { EMPTY, LOADING, AVAILABLE, UNAVAILABLE }

internal data class SavedTrackSketchPresentation(
    val display: SavedTrackSketchDisplay,
    val message: String? = null,
)

internal const val SAVED_TRACK_SKETCH_BOUNDARY_COPY =
    "仅显示已确认保存的轨迹点。此为本机草图，没有底图，也不是导航。"

internal const val SAVED_TRACK_CONNECTION_COPY =
    "同段相邻保存点以直线连接，距离按连线估算；定位缺失期间的实际路线可能不同。"

/** Preview facts are tied to the exact durable checkpoint that produced them. */
data class SavedTrackSketch(
    val sessionId: String,
    val durableSequence: Long,
    val savedPointCount: Long,
    val status: SavedTrackSketchStatus,
    val outline: TrackOutline? = null,
    val fieldTrialSelection: com.example.shanji.dev.domain.track.FieldTrialSelection? = null,
    val distance: Metric? = null,
    val totalTime: Metric? = null,
    val segmentCount: Int? = null,
    val message: String? = null,
    val displayTrack: MapDisplayTrack? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(durableSequence >= 0L && savedPointCount >= 0L)
        require(status == SavedTrackSketchStatus.AVAILABLE || outline == null)
        require(status == SavedTrackSketchStatus.AVAILABLE || distance == null)
        require(status == SavedTrackSketchStatus.AVAILABLE || totalTime == null)
        require(status == SavedTrackSketchStatus.AVAILABLE || segmentCount == null)
        require(status == SavedTrackSketchStatus.AVAILABLE || displayTrack == null)
        require(segmentCount == null || segmentCount >= 0)
    }
}

internal data class SavedTrackCheckpointKey(
    val sessionId: String,
    val durableSequence: Long,
    val savedPointCount: Long,
)

internal fun shouldReadSavedTrackCheckpoint(
    previous: SavedTrackCheckpointKey?,
    current: SavedTrackCheckpointKey,
): Boolean = previous != current

internal fun savedSketchMatchesCheckpoint(
    sketch: SavedTrackSketch?,
    sessionId: String,
    durableSequence: Long,
    savedPointCount: Long,
): Boolean = sketch?.sessionId == sessionId && sketch.durableSequence == durableSequence &&
    sketch.savedPointCount == savedPointCount

internal fun shouldShowSavedTrackSketch(state: RecordUiState): Boolean =
    state.activeSessionId != null && state.phase in setOf(
        RecordPhase.STARTING,
        RecordPhase.WAITING_FOR_FIRST_FIX,
        RecordPhase.RECORDING,
        RecordPhase.PAUSED,
        RecordPhase.STOPPING,
        RecordPhase.PERMISSION_REQUIRED,
        RecordPhase.LOCATION_DISABLED,
        RecordPhase.RECOVERY_REQUIRED,
        RecordPhase.FAILED,
    )

internal fun presentSavedTrackSketch(
    sketch: SavedTrackSketch?,
    checkpointMatches: Boolean,
    checkpointPointCount: Long,
): SavedTrackSketchPresentation {
    if (!checkpointMatches) return if (checkpointPointCount == 0L) {
        SavedTrackSketchPresentation(SavedTrackSketchDisplay.EMPTY,
            "还没有已安全保存的轨迹点；收到并保存首个有效点后会显示草图。")
    } else SavedTrackSketchPresentation(SavedTrackSketchDisplay.LOADING,
        "检查点刚刚更新，正在读取最新已保存轨迹…")
    return when (sketch?.status) {
        SavedTrackSketchStatus.EMPTY -> SavedTrackSketchPresentation(SavedTrackSketchDisplay.EMPTY,
            "还没有已安全保存的轨迹点；收到并保存首个有效点后会显示草图。")
        SavedTrackSketchStatus.LOADING, null -> if (checkpointPointCount == 0L) {
            SavedTrackSketchPresentation(SavedTrackSketchDisplay.EMPTY,
                "还没有已安全保存的轨迹点；收到并保存首个有效点后会显示草图。")
        } else SavedTrackSketchPresentation(SavedTrackSketchDisplay.LOADING, "正在读取已安全保存的轨迹…")
        SavedTrackSketchStatus.UNAVAILABLE -> SavedTrackSketchPresentation(
            SavedTrackSketchDisplay.UNAVAILABLE,
            sketch.message ?: "暂时无法安全读取已保存轨迹；不会显示未确认的点。",
        )
        SavedTrackSketchStatus.AVAILABLE -> SavedTrackSketchPresentation(SavedTrackSketchDisplay.AVAILABLE)
    }
}

enum class RecordActionStyle {
    PRIMARY,
    SECONDARY,
    DESTRUCTIVE,
}

data class RecordActionPresentation(
    val action: RecordAction,
    val label: String,
    val style: RecordActionStyle,
)

data class RecordPagePresentation(
    val statusLabel: String,
    val title: String,
    val message: String,
    val permissionExplanation: String,
    val checkpoint: DurableRecordCheckpoint?,
    val failureMessage: String?,
    val notificationMessage: String?,
    val actions: List<RecordActionPresentation>,
    val busy: Boolean,
)

fun presentRecordState(state: RecordUiState): RecordPagePresentation {
    val status = when {
        !state.controllerAvailable -> PageStatus(
            statusLabel = "服务未接入",
            title = "手机记录尚未接入",
            message = "目前不会启动定位或创建活动。接入后，只有你主动开始记录时才会启动定位服务。",
        )
        state.phase in setOf(RecordPhase.PERMISSION_REQUIRED, RecordPhase.PAUSED) &&
            state.resumableExistingSession && state.failure == RecordFailure.PERMISSION_REVOKED &&
            state.locationAccess in setOf(LocationAccess.PRECISE, LocationAccess.APPROXIMATE) -> PageStatus(
            "等待你继续",
            "权限已恢复，可以继续本次记录",
            "已保存的检查点仍在。点击“恢复本次记录”后才会继续采集。",
        )
        state.phase in setOf(RecordPhase.PERMISSION_REQUIRED, RecordPhase.PAUSED) &&
            state.resumableExistingSession && state.failure == RecordFailure.PERMISSION_REVOKED -> PageStatus(
            "定位权限已撤回",
            "本次记录已停止采样",
            "最近确认保存的检查点仍保留。恢复定位权限后，可以继续本次记录。",
        )
        state.phase == RecordPhase.IDLE && state.locationAccess != LocationAccess.PRECISE -> when (state.locationAccess) {
            LocationAccess.NOT_GRANTED,
            LocationAccess.PERMANENTLY_DENIED -> PageStatus(
                "未授权",
                "需要定位权限",
                "允许定位权限后，才能开始手机轨迹记录。",
            )
            LocationAccess.SYSTEM_LOCATION_DISABLED -> PageStatus(
                "系统定位已关闭",
                "请先打开系统定位",
                "打开系统定位后再回来开始记录。",
            )
            LocationAccess.APPROXIMATE -> PageStatus(
                "仅大致定位",
                "大致位置可能无法留下轨迹",
                "仍可开始记录。" + approximateRecordingExplanation(),
            )
            LocationAccess.UNKNOWN -> PageStatus(
                "权限待检查",
                "正在确认定位权限",
                "确认前不会启动记录服务。",
            )
            LocationAccess.PRECISE -> error("Handled above")
        }
        else -> when (state.phase) {
            RecordPhase.IDLE -> PageStatus("空闲", "准备开始记录", "开始后先停稳等待定位稳定（至少15秒）；稳定前不保存轨迹点和这段行程。")
            RecordPhase.STARTING -> PageStatus("启动中", "正在准备记录", "正在检查权限和启动记录服务；收到成功状态前不会显示为记录中。")
            RecordPhase.WAITING_FOR_FIRST_FIX -> PageStatus("等候定位", "正在等待 GPS 定位", "尚未收到有效定位点；此时停止不会保存空活动。")
            RecordPhase.RECORDING -> PageStatus("记录中", "正在记录徒步", "轨迹点只有在确认保存后才计入已保存数量。")
            RecordPhase.PAUSED -> PageStatus("已暂停", "记录已暂停", "暂停期间不采集移动轨迹；继续时会开始新的一段。")
            RecordPhase.STOPPING -> PageStatus("保存中", "正在结束并保存", "正在安全保存已确认的轨迹点。请稍候，不要重复结束。")
            RecordPhase.COMPLETED -> PageStatus("已保存", "本次记录已完成", "活动已收到完成回执。")
            RecordPhase.EMPTY_STOPPED -> if (state.emptyRecordAbandoned) {
                PageStatus("已停止", "空记录已停止", "没有生成徒步活动。放弃处理的审计记录已保留，可以开始新记录。")
            } else PageStatus("已停止", "没有保存活动", "等待到有效 GPS 定位前已停止，本次没有建立活动。")
            RecordPhase.PERMISSION_REQUIRED -> PageStatus("未授权", "需要定位权限", "允许定位权限后，才能开始手机轨迹记录。")
            RecordPhase.LOCATION_DISABLED -> PageStatus("系统定位已关闭", "请先打开系统定位", "打开系统定位后返回，查看记录状态；已有记录需要明确继续。")
            RecordPhase.RECOVERY_REQUIRED -> recoveryPageStatus(state)
            RecordPhase.FAILED -> PageStatus("失败", "记录遇到问题", "请根据错误说明检查状态。未收到保存回执的点不会显示为已保存。")
        }
    }

    val actions = when {
        !state.controllerAvailable -> emptyList()
        state.phase in setOf(RecordPhase.IDLE, RecordPhase.COMPLETED, RecordPhase.EMPTY_STOPPED) -> startActions(state)
        state.phase == RecordPhase.FAILED && state.failure == RecordFailure.GPS_PROVIDER_UNAVAILABLE ->
            providerBlockedActions(state)
        state.phase == RecordPhase.FAILED && state.failure == RecordFailure.SERVICE_START_FAILED -> startActions(state)
        state.phase == RecordPhase.PERMISSION_REQUIRED && state.resumableExistingSession ->
            resumeActions(state, "恢复本次记录")
        state.phase == RecordPhase.PERMISSION_REQUIRED -> startActions(state)
        state.phase == RecordPhase.LOCATION_DISABLED -> providerBlockedActions(state)
        else -> when (state.phase) {
            RecordPhase.IDLE,
            RecordPhase.COMPLETED,
            RecordPhase.EMPTY_STOPPED -> emptyList()
            RecordPhase.STARTING,
            RecordPhase.STOPPING,
            RecordPhase.PERMISSION_REQUIRED,
            RecordPhase.LOCATION_DISABLED,
            RecordPhase.FAILED -> emptyList()
            RecordPhase.RECOVERY_REQUIRED -> recoveryActions(state)
            RecordPhase.WAITING_FOR_FIRST_FIX -> listOf(
                RecordActionPresentation(RecordAction.FINISH, "停止等待", RecordActionStyle.SECONDARY),
            )
            RecordPhase.RECORDING -> listOf(
                RecordActionPresentation(RecordAction.PAUSE, "暂停", RecordActionStyle.SECONDARY),
                RecordActionPresentation(RecordAction.FINISH, "结束并保存", RecordActionStyle.PRIMARY),
            ) + if (showNotificationSettings(state)) listOf(notificationSettingsAction()) else emptyList()
            RecordPhase.PAUSED -> resumeActions(
                state,
                if (state.failure == RecordFailure.PERMISSION_REVOKED && state.resumableExistingSession) "恢复本次记录" else "继续记录",
            ) + listOf(
                RecordActionPresentation(RecordAction.FINISH, "结束并保存", RecordActionStyle.SECONDARY),
            ) + if (showNotificationSettings(state)) listOf(notificationSettingsAction()) else emptyList()
        }
    }

    return RecordPagePresentation(
        statusLabel = status.statusLabel,
        title = status.title,
        message = status.message,
        permissionExplanation = permissionExplanation(state.locationAccess),
        checkpoint = state.checkpoint,
        failureMessage = state.failure
            ?.takeUnless {
                it == RecordFailure.PERMISSION_REVOKED && state.resumableExistingSession &&
                    state.phase in setOf(RecordPhase.PERMISSION_REQUIRED, RecordPhase.PAUSED) &&
                    state.locationAccess in setOf(LocationAccess.PRECISE, LocationAccess.APPROXIMATE)
            }
            ?.let(::failureMessage),
        notificationMessage = notificationMessage(state),
        actions = actions + if (state.controllerAvailable && state.locationAccess == LocationAccess.APPROXIMATE &&
            (state.phase in setOf(RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING) ||
                actions.any { it.action == RecordAction.RESUME_RECOVERED }) &&
            actions.none { it.action == RecordAction.OPEN_LOCATION_SETTINGS }) listOf(
            RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "设置精确位置", RecordActionStyle.SECONDARY),
        ) else emptyList(),
        busy = state.phase in setOf(RecordPhase.STARTING, RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.STOPPING) ||
            (state.phase == RecordPhase.RECOVERY_REQUIRED && state.recoveryCheckPending),
    )
}

private fun recoveryPageStatus(state: RecordUiState): PageStatus {
    if (state.recoveryCheckPending) {
        return PageStatus("正在检查", "正在检查已保存记录", "正在核对已保存轨迹。检查期间不会启动定位或修改记录。")
    }
    val inspection = state.recoveryInspection
        ?: return PageStatus(
            "需要恢复检查",
            "发现未完成记录",
            listOfNotNull(
                "先检查已保存数据，再决定是否继续或结束本次记录。检查不会启动定位。",
                state.recoveryRequestMessage,
            ).joinToString(" "),
        )
    val points = inspection.durablePointCount?.coerceAtLeast(0)
    val pointText = points?.let { "已安全保存 $it 个轨迹点。" } ?: "已保存点数暂时无法确认。"
    val detail = when (inspection.status) {
        RecoveryInspectionStatus.READY -> "已保存数据通过检查。"
        RecoveryInspectionStatus.ZERO_POINT -> "检查结果显示没有已保存的轨迹点。"
        RecoveryInspectionStatus.TAIL_REPAIRABLE -> "记录文件末尾有未确认数据。可以确认备份并修复；不会自动开始或结束记录。"
        RecoveryInspectionStatus.DB_AHEAD -> "数据库与记录文件进度不一致，需要进一步检查。"
        RecoveryInspectionStatus.MISSING -> "找不到对应的记录文件。"
        RecoveryInspectionStatus.CORRUPT -> "记录文件无法通过完整性检查。"
        RecoveryInspectionStatus.FINALIZATION_PENDING -> "上次结束保存尚未完成。可确认重试保存；不会继续采样。"
        RecoveryInspectionStatus.IDENTITY_CONFLICT -> "记录身份信息不一致，需要进一步检查。"
        RecoveryInspectionStatus.NO_ACTIVE_SESSION -> "没有找到可恢复的未完成记录。"
        RecoveryInspectionStatus.ORPHAN_JOURNAL -> "发现未关联到活动记录的文件。"
        RecoveryInspectionStatus.ALREADY_COMPLETED -> "这条记录已经结束。"
        RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY -> "这条空记录已经放弃，相关审计记录已保留。"
        RecoveryInspectionStatus.BUSY -> "记录服务仍在处理数据，当前只显示已确认保存的信息。"
        RecoveryInspectionStatus.CHANGED -> "检查期间记录状态发生变化，这份检查结果不能用于继续或结束操作。"
    }
    val message = listOf(pointText, detail, state.recoveryRequestMessage).filterNotNull().joinToString(" ")
    return PageStatus(
        statusLabel = when (inspection.status) {
            RecoveryInspectionStatus.READY -> "检查通过"
            RecoveryInspectionStatus.FINALIZATION_PENDING -> "等待保存"
            RecoveryInspectionStatus.BUSY -> "处理中"
            RecoveryInspectionStatus.CHANGED -> "状态已变化"
            RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY -> "已放弃"
            else -> "暂不能继续"
        },
        title = when (inspection.status) {
            RecoveryInspectionStatus.READY -> "已保存记录可以处理"
            RecoveryInspectionStatus.FINALIZATION_PENDING -> "记录尚未完成保存"
            RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY -> "空记录已停止"
            else -> "记录需要进一步检查"
        },
        message = message,
    )
}

internal fun recoveryActions(state: RecordUiState): List<RecordActionPresentation> {
    if (state.recoveryCheckPending) return emptyList()
    val inspection = state.recoveryInspection
    if (inspection == null) {
        return if (state.hasRecoverableSession) listOf(
            RecordActionPresentation(
                RecordAction.CHECK_RECOVERY,
                if (state.recoveryRequestMessage == null) "检查已保存记录" else "重新检查记录",
                RecordActionStyle.PRIMARY,
            ),
        ) else emptyList()
    }
    val inspectAgain = RecordActionPresentation(
        RecordAction.CHECK_RECOVERY,
        "重新检查记录",
        RecordActionStyle.SECONDARY,
    )
    if (canRepairRecoveredTail(state)) return listOf(
        RecordActionPresentation(RecordAction.REPAIR_RECOVERED_TAIL, "修复日志尾部…", RecordActionStyle.PRIMARY),
        inspectAgain,
    )
    if (canAbandonEmptyRecovery(inspection)) {
        return listOf(
            RecordActionPresentation(RecordAction.ABANDON_EMPTY_RECOVERED, "放弃空记录", RecordActionStyle.DESTRUCTIVE),
            inspectAgain,
        )
    }
    if (inspection.status == RecoveryInspectionStatus.FINALIZATION_PENDING &&
        validReadyReceipt(inspection, RecoveryAction.FINISH)) return listOf(
        RecordActionPresentation(RecordAction.FINISH_RECOVERED, "重试保存记录", RecordActionStyle.PRIMARY),
        inspectAgain,
    )
    if (inspection.status != RecoveryInspectionStatus.READY ||
        inspection.durablePointCount == null || inspection.durablePointCount <= 0 ||
        inspection.journalTail != JournalTail.CLEAN || inspection.confirmedPrefixMatches != true ||
        !inspection.allowedActions.containsAll(setOf(RecoveryAction.RESUME, RecoveryAction.FINISH))) return listOf(inspectAgain)
    val actions = mutableListOf<RecordActionPresentation>()
    val permissionAction = state.recoveryRequestAction ?: when (state.locationAccess) {
        LocationAccess.NOT_GRANTED -> RecordAction.REQUEST_LOCATION_PERMISSION
        LocationAccess.PERMANENTLY_DENIED,
        LocationAccess.SYSTEM_LOCATION_DISABLED -> RecordAction.OPEN_LOCATION_SETTINGS
        else -> null
    }
    permissionAction?.let { action ->
        actions += RecordActionPresentation(
            action,
            if (action == RecordAction.REQUEST_LOCATION_PERMISSION) "授权定位权限" else "打开定位设置",
            RecordActionStyle.PRIMARY,
        )
    }
    val locationGranted = state.locationAccess in setOf(LocationAccess.PRECISE, LocationAccess.APPROXIMATE)
    if (locationGranted && RecoveryAction.RESUME in inspection.allowedActions) {
        actions += RecordActionPresentation(RecordAction.RESUME_RECOVERED, "继续本次记录", RecordActionStyle.PRIMARY)
    }
    if (RecoveryAction.FINISH in inspection.allowedActions) {
        actions += RecordActionPresentation(RecordAction.FINISH_RECOVERED, "结束并保存", RecordActionStyle.SECONDARY)
    }
    actions += inspectAgain
    return actions
}

internal fun canAbandonEmptyRecovery(inspection: RecoveryInspection): Boolean =
    inspection.status == RecoveryInspectionStatus.ZERO_POINT &&
        inspection.durablePointCount == 0L && inspection.durableSequence == 0L &&
        inspection.activeSlot == "primary" && inspection.inspectedRevision != null &&
        inspection.journalFormatVersion != null && inspection.journalTail == JournalTail.CLEAN &&
        inspection.validEntryCount == 0 && inspection.observedLastSequence == null &&
        inspection.confirmedPrefixMatches == true && inspection.unconfirmedEntryCount == 0 &&
        inspection.journalSizeBytes != null && inspection.journalSizeBytes >= 0L &&
        inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
        inspection.allowedActions == setOf(RecoveryAction.ABANDON_EMPTY)

internal const val ABANDON_EMPTY_CONFIRMATION_TITLE = "放弃这条空记录？"
internal const val ABANDON_EMPTY_CONFIRMATION_TEXT =
    "检查确认这条记录没有已保存轨迹点。放弃后不会生成徒步活动；本次处理的审计记录会保留。"
internal const val ABANDON_EMPTY_CONFIRMATION_LABEL = "放弃空记录"

internal fun canRepairRecoveredTail(state: RecordUiState): Boolean {
    val inspection = state.recoveryInspection ?: return false
    return state.phase == RecordPhase.RECOVERY_REQUIRED && !state.recoveryCheckPending &&
        state.activeSessionId == inspection.sessionId && canRepairTailInspection(inspection)
}

internal fun canRepairTailInspection(inspection: RecoveryInspection): Boolean =
    inspection.status == RecoveryInspectionStatus.TAIL_REPAIRABLE &&
        inspection.activeSlot == "primary" && inspection.confirmedPrefixMatches == true &&
        inspection.inspectedRevision != null && inspection.inspectedRevision >= 0L &&
        inspection.durablePointCount != null && inspection.durablePointCount >= 0L &&
        inspection.durableSequence != null && inspection.durableSequence >= 0L &&
        inspection.journalFormatVersion != null && inspection.journalTail != null &&
        inspection.unconfirmedEntryCount >= 0 &&
        (inspection.journalTail != JournalTail.CLEAN || inspection.unconfirmedEntryCount > 0) &&
        inspection.journalSizeBytes != null && inspection.journalSizeBytes > 0L &&
        inspection.journalSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
        inspection.allowedActions == setOf(RecoveryAction.REPAIR_TAIL)

internal const val REPAIR_TAIL_CONFIRMATION_TITLE = "备份并修复记录日志尾部？"
internal const val REPAIR_TAIL_CONFIRMATION_TEXT =
    "先在应用私有目录保留完整旧日志备份（仅留在本机，不包含在个人档案包中），再让工作日志仅保留已确认保存的轨迹点。未确认尾部从工作日志移出，但完整原日志备份仍保留，不会计入活动。此操作不会自动开始、结束记录或新增活动；成功后还需另行确认继续、结束，或放弃空记录。"
internal const val REPAIR_TAIL_CONFIRMATION_LABEL = "备份并修复尾部"

private fun providerBlockedActions(state: RecordUiState): List<RecordActionPresentation> = buildList {
    add(RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "打开定位设置", RecordActionStyle.SECONDARY))
    if (!state.activeSessionId.isNullOrBlank() && (state.checkpoint?.savedPointCount ?: 0L) > 0L) {
        add(RecordActionPresentation(RecordAction.FINISH, "结束并保存", RecordActionStyle.SECONDARY))
    }
}

private fun resumeActions(state: RecordUiState, label: String): List<RecordActionPresentation> = when (state.locationAccess) {
    LocationAccess.NOT_GRANTED -> listOf(
        RecordActionPresentation(RecordAction.REQUEST_LOCATION_PERMISSION, "授权定位权限", RecordActionStyle.PRIMARY),
    )
    LocationAccess.PERMANENTLY_DENIED,
    LocationAccess.SYSTEM_LOCATION_DISABLED -> listOf(
        RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "打开定位设置", RecordActionStyle.SECONDARY),
    )
    LocationAccess.UNKNOWN -> emptyList()
    LocationAccess.PRECISE,
    LocationAccess.APPROXIMATE -> buildList {
        add(RecordActionPresentation(RecordAction.RESUME, label, RecordActionStyle.PRIMARY))
        if (state.locationAccess == LocationAccess.APPROXIMATE) {
            add(RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "设置精确位置", RecordActionStyle.SECONDARY))
        }
    }
}

private fun startActions(state: RecordUiState): List<RecordActionPresentation> {
    when (state.locationAccess) {
        LocationAccess.NOT_GRANTED -> return listOf(
            RecordActionPresentation(RecordAction.REQUEST_LOCATION_PERMISSION, "授权定位权限", RecordActionStyle.PRIMARY),
        )
        LocationAccess.PERMANENTLY_DENIED,
        LocationAccess.SYSTEM_LOCATION_DISABLED -> return listOf(
            RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "打开定位设置", RecordActionStyle.SECONDARY),
        )
        LocationAccess.UNKNOWN -> return emptyList()
        LocationAccess.PRECISE,
        LocationAccess.APPROXIMATE -> Unit
    }
    val approximateSettings = if (state.locationAccess == LocationAccess.APPROXIMATE) listOf(
        RecordActionPresentation(RecordAction.OPEN_LOCATION_SETTINGS, "设置精确位置", RecordActionStyle.SECONDARY),
    ) else emptyList()
    val startLabel = if (state.locationAccess == LocationAccess.APPROXIMATE) "用大致位置开始" else "开始记录"
    val start = RecordActionPresentation(RecordAction.START, startLabel, RecordActionStyle.PRIMARY)
    val actions = when (state.notificationAccess) {
        NotificationAccess.UNKNOWN -> listOf(
            RecordActionPresentation(
                RecordAction.REQUEST_NOTIFICATION_PERMISSION,
                "了解并设置记录通知",
                RecordActionStyle.SECONDARY,
            ),
        )
        NotificationAccess.GRANTED,
        NotificationAccess.NOT_REQUIRED -> listOf(start)
        NotificationAccess.DENIED -> listOf(
            RecordActionPresentation(RecordAction.START, "仍然开始记录", RecordActionStyle.PRIMARY),
            notificationSettingsAction(),
        )
    }
    return actions + approximateSettings
}

private fun showNotificationSettings(state: RecordUiState): Boolean =
    state.notificationAccess == NotificationAccess.DENIED ||
        state.notificationVisibility == NotificationVisibility.MAY_BE_HIDDEN

private fun notificationSettingsAction() = RecordActionPresentation(
    RecordAction.OPEN_NOTIFICATION_SETTINGS,
    "查看通知设置",
    RecordActionStyle.SECONDARY,
)

/** Maps only published service facts; it never derives distance, speed, duration or sample quality. */
fun recordUiStateFromService(
    serviceState: RecordingServiceState,
    notificationAccess: NotificationAccess = NotificationAccess.UNKNOWN,
): RecordUiState {
    val locationAccess = when {
        serviceState.status == RecordingStatus.LOCATION_DISABLED -> LocationAccess.SYSTEM_LOCATION_DISABLED
        serviceState.locationPrecision == RecordingLocationPrecision.PRECISE -> LocationAccess.PRECISE
        serviceState.locationPrecision == RecordingLocationPrecision.APPROXIMATE -> LocationAccess.APPROXIMATE
        serviceState.status == RecordingStatus.PERMISSION_REQUIRED -> LocationAccess.NOT_GRANTED
        else -> LocationAccess.UNKNOWN
    }
    val failure = when (serviceState.reasonCode) {
        "LOCATION_ACCESS_REVOKED" -> RecordFailure.PERMISSION_REVOKED
        "LOCATION_DISABLED" -> null
        "SESSION_NOT_RUNNING" -> if (serviceState.status == RecordingStatus.RECOVERY_REQUIRED) null else RecordFailure.UNKNOWN
        "GPS_PROVIDER_UNAVAILABLE" -> RecordFailure.GPS_PROVIDER_UNAVAILABLE
        "ACTIVE_SESSION_EXISTS" -> RecordFailure.ACTIVE_SESSION_EXISTS
        "JOURNAL_RECOVERY_REQUIRED" -> RecordFailure.JOURNAL_RECOVERY_REQUIRED
        "EMPTY_SESSION_REQUIRES_DISCARD_POLICY" -> RecordFailure.JOURNAL_RECOVERY_REQUIRED
        "STORAGE_FAILURE" -> RecordFailure.STORAGE_FAILURE
        "EMPTY_STOPPED" -> null
        null -> when (serviceState.status) {
            RecordingStatus.GPS_PROVIDER_UNAVAILABLE -> RecordFailure.GPS_PROVIDER_UNAVAILABLE
            RecordingStatus.FAILED -> RecordFailure.UNKNOWN
            else -> null
        }
        else -> if (serviceState.status in setOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING) &&
            sampleRejectionMessage(serviceState.reasonCode) != null) null else RecordFailure.UNKNOWN
    }
    val phase = when (serviceState.status) {
        RecordingStatus.IDLE -> RecordPhase.IDLE
        RecordingStatus.STARTING -> RecordPhase.STARTING
        RecordingStatus.WAITING_FOR_FIRST_FIX -> RecordPhase.WAITING_FOR_FIRST_FIX
        RecordingStatus.RECORDING -> RecordPhase.RECORDING
        RecordingStatus.PAUSED -> RecordPhase.PAUSED
        RecordingStatus.STOPPING -> RecordPhase.STOPPING
        RecordingStatus.COMPLETED -> RecordPhase.COMPLETED
        RecordingStatus.EMPTY_STOPPED -> RecordPhase.EMPTY_STOPPED
        RecordingStatus.PERMISSION_REQUIRED -> RecordPhase.PERMISSION_REQUIRED
        RecordingStatus.LOCATION_DISABLED -> RecordPhase.LOCATION_DISABLED
        RecordingStatus.RECOVERY_REQUIRED -> RecordPhase.RECOVERY_REQUIRED
        RecordingStatus.GPS_PROVIDER_UNAVAILABLE,
        RecordingStatus.FAILED -> RecordPhase.FAILED
    }
    return RecordUiState(
        controllerAvailable = true,
        phase = phase,
        activeSessionId = serviceState.sessionId,
        locationAccess = locationAccess,
        notificationAccess = notificationAccess,
        resumableExistingSession = serviceState.sessionId != null && (
            serviceState.status in setOf(
                RecordingStatus.WAITING_FOR_FIRST_FIX,
                RecordingStatus.RECORDING,
                RecordingStatus.PAUSED,
            ) || serviceState.status == RecordingStatus.PERMISSION_REQUIRED &&
            serviceState.reasonCode == "LOCATION_ACCESS_REVOKED"
        ),
        checkpoint = if (serviceState.durableSequence == 0L && serviceState.durablePointCount == 0L) null else {
            DurableRecordCheckpoint(
                durableSequence = serviceState.durableSequence,
                savedPointCount = serviceState.durablePointCount,
                segmentIndex = serviceState.segmentIndex,
            )
        },
        failure = failure,
        notificationVisibility = when (serviceState.notificationVisibility) {
            RecordingNotificationVisibility.VISIBLE -> NotificationVisibility.VISIBLE
            RecordingNotificationVisibility.MAY_BE_HIDDEN -> NotificationVisibility.MAY_BE_HIDDEN
        },
        notificationVisible = serviceState.notificationVisibility == RecordingNotificationVisibility.VISIBLE,
        hasRecoverableSession = serviceState.status == RecordingStatus.RECOVERY_REQUIRED && serviceState.sessionId != null,
        emptyRecordAbandoned = false,
        latestHorizontalAccuracyM = serviceState.latestHorizontalAccuracyM?.takeIf { it.isFinite() && it >= 0.0 },
        latestVerticalAccuracyM = serviceState.latestVerticalAccuracyM?.takeIf { it.isFinite() && it >= 0.0 },
        lastSampleIntervalMs = serviceState.lastSampleIntervalMs?.takeIf { it >= 0L },
        samplingStartedElapsedRealtimeNanos = serviceState.samplingStartedElapsedRealtimeNanos?.takeIf { it >= 0L },
        lastAcceptedElapsedRealtimeNanos = serviceState.lastAcceptedElapsedRealtimeNanos?.takeIf { it >= 0L },
        startupObservationPresentation = startupObservationPresentation(serviceState),
        sampleQualityMessage = if (serviceState.status in setOf(RecordingStatus.WAITING_FOR_FIRST_FIX, RecordingStatus.RECORDING))
            sampleRejectionMessage(serviceState.reasonCode) else null,
    )
}

/** Activity permission checks are authoritative; service IDLE/NONE snapshots cannot erase them. */
fun mergeRecordUiStateFromService(
    serviceState: RecordingServiceState,
    activityState: RecordUiState,
): RecordUiState {
    val mapped = recordUiStateFromService(serviceState, activityState.notificationAccess)
    return mapped.copy(
        locationAccess = activityState.locationAccess.takeIf { it != LocationAccess.UNKNOWN }
            ?: mapped.locationAccess,
        notificationAccess = activityState.notificationAccess,
        savedTrackSketch = activityState.savedTrackSketch?.takeIf { it.sessionId == serviceState.sessionId },
        emptyRecordAbandoned = mapped.emptyRecordAbandoned ||
            (serviceState.status == RecordingStatus.EMPTY_STOPPED && activityState.emptyRecordAbandoned),
    )
}

private fun notificationMessage(state: RecordUiState): String? = when {
    state.phase in setOf(
        RecordPhase.STARTING,
        RecordPhase.WAITING_FOR_FIRST_FIX,
        RecordPhase.RECORDING,
        RecordPhase.PAUSED,
        RecordPhase.STOPPING,
    ) && (state.notificationVisibility == NotificationVisibility.MAY_BE_HIDDEN || state.notificationVisible == false) ->
        "记录可能仍在运行，但系统通知栏里可能看不到持续记录通知。请留在应用内确认记录状态，或到系统设置开启山迹通知。"
    state.notificationAccess == NotificationAccess.DENIED ->
        "系统通知当前未开启。仍可开始记录，但通知栏可能不会显示持续记录通知；可到系统通知设置开启。"
    state.notificationAccess == NotificationAccess.UNKNOWN ->
        "开始前会先说明并请求记录通知权限。拒绝后仍可记录，但系统通知可能不会显示。"
    else -> null
}

private data class PageStatus(
    val statusLabel: String,
    val title: String,
    val message: String,
)

private fun approximateRecordingExplanation(): String {
    val limit = HikingRecordingQualityPolicy.MAX_HORIZONTAL_ACCURACY_M.toString().removeSuffix(".0")
    return "目前只有大致位置；记录仍要求系统报告精度不超过${limit}米，因此可能一直等不到有效点或出现缺测，不会放宽门槛保存粗定位。" +
        "建议在系统的山迹权限设置中允许精确位置；精确权限也不保证实际位置偏差或立即取得有效点。"
}

private fun permissionExplanation(access: LocationAccess): String = when (access) {
    LocationAccess.UNKNOWN -> "开始手机记录前需要定位权限。权限只用于你主动开始的轨迹记录，不会在首次打开应用时索取。"
    LocationAccess.NOT_GRANTED -> "记录需要定位权限。拒绝后仍可查看本地 GPX 档案；权限只用于你主动开始的记录。"
    LocationAccess.APPROXIMATE -> approximateRecordingExplanation()
    LocationAccess.PRECISE -> "已允许精确位置。定位只会在你主动开始记录时用于轨迹采集。"
    LocationAccess.SYSTEM_LOCATION_DISABLED -> "应用权限已授予，但系统定位已关闭。打开系统定位后才可以记录。"
    LocationAccess.PERMANENTLY_DENIED -> "定位权限已被系统拒绝。请从系统设置中允许定位权限；本地 GPX 档案仍可查看。"
}

private fun failureMessage(failure: RecordFailure): String = when (failure) {
    RecordFailure.PERMISSION_REVOKED -> "定位权限发生变化。请重新检查权限；已确认保存的检查点仍会保留。"
    RecordFailure.LOCATION_UNAVAILABLE -> "暂时没有可用定位。请检查系统定位后重新检查记录状态。"
    RecordFailure.SERVICE_START_FAILED -> "记录服务没有成功启动。请检查权限和系统定位后再试。"
    RecordFailure.GPS_PROVIDER_UNAVAILABLE -> "GPS定位服务当前不可用。打开定位设置后返回查看状态；已有记录需要明确继续。"
    RecordFailure.ACTIVE_SESSION_EXISTS -> "发现另一条未完成记录。当前不会再启动新记录。"
    RecordFailure.JOURNAL_RECOVERY_REQUIRED -> "记录文件需要恢复检查。已保存的数据不会被页面清除。"
    RecordFailure.SAVE_FAILED -> "保存遇到问题。页面中的检查点仅代表已确认写入的数据。"
    RecordFailure.STORAGE_FAILURE -> "本机存储遇到问题。请检查可用空间；未确认的点不会显示为已保存。"
    RecordFailure.UNKNOWN -> "记录遇到问题。已保存数据会保留，请重新检查当前状态。"
}
