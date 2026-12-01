package com.example.shanji.dev.ui

import com.example.shanji.dev.FieldTrialConfiguration

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.data.RecoveryInspectionStatus
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.domain.track.TrackOutline
import android.os.SystemClock
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner

@Composable
fun RecordScreen(
    state: RecordUiState = RecordUiState(),
    onAction: ((RecordAction) -> Unit)? = null,
    onViewHistory: (() -> Unit)? = null,
    selectedReference: com.example.shanji.dev.data.PersonalRouteRow? = null,
    onClearReference: (() -> Unit)? = null,
    onOpenRoutes: (() -> Unit)? = null,
    onOpenMap: (() -> Unit)? = null,
    latestActivity: SavedActivity? = null,
    historyLoading: Boolean = false,
    onOpenLatestActivity: (() -> Unit)? = null,
) {
    val page = presentRecordState(state)
    var pendingConfirmation by remember(state.activeSessionId, state.phase) { mutableStateOf<RecordAction?>(null) }
    var nowElapsedNanos by remember { mutableStateOf(SystemClock.elapsedRealtimeNanos()) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var pageResumed by remember(lifecycle) { mutableStateOf(lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            pageResumed = lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(state.activeSessionId, state.phase, state.samplingStartedElapsedRealtimeNanos, pageResumed) {
        if (pageResumed && (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX || state.phase == RecordPhase.RECORDING)) {
            while (true) {
                nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
                delay(1_000)
            }
        }
    }

    val showTrack = shouldShowSavedTrackSketch(state)
    val showPreparation = state.activeSessionId == null && !state.hasRecoverableSession &&
        !state.recoveryCheckPending && state.phase in setOf(
            RecordPhase.IDLE, RecordPhase.COMPLETED, RecordPhase.EMPTY_STOPPED,
            RecordPhase.PERMISSION_REQUIRED, RecordPhase.LOCATION_DISABLED,
        )
    val showStartBanner = showPreparation && state.controllerAvailable &&
        state.phase == RecordPhase.IDLE && state.locationAccess == LocationAccess.PRECISE
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("徒步记录", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            if (onViewHistory != null) TextButton(onClick = onViewHistory) { Text("活动历史") }
        }
        if (FieldTrialConfiguration.active) {
            Text(FieldTrialConfiguration.title, style = MaterialTheme.typography.titleMedium)
            Text(FieldTrialConfiguration.EXPLANATION, style = MaterialTheme.typography.bodySmall)
        }
        ShanjiPanel {
            Column {
                if (showStartBanner) RecordStartBanner(page.title)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val normalRecording = state.phase in setOf(RecordPhase.RECORDING, RecordPhase.PAUSED) &&
                        page.failureMessage == null
                    if (!showStartBanner) Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (normalRecording) {
                            Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(page.statusLabel, Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer)
                            }
                        } else {
                            Text(page.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold)
                            if (page.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                    if (showTrack) RecordMetricSummary(state)
                    if (!normalRecording && state.phase != RecordPhase.COMPLETED) {
                        val description = when {
                            state.controllerAvailable && state.phase == RecordPhase.IDLE && state.locationAccess == LocationAccess.PRECISE ->
                                "开始后请原地稍候，定位稳定后再出发。"
                            state.phase == RecordPhase.WAITING_FOR_FIRST_FIX -> "请在开阔处稍候，定位稳定后再出发。"
                            state.phase == RecordPhase.STARTING -> "正在启动定位，请稍候。"
                            state.phase == RecordPhase.STOPPING -> "正在保存轨迹，请稍候。"
                            else -> page.message
                        }
                        Text(description, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val startup = state.startupObservationPresentation?.takeIf { it.sessionId == state.activeSessionId }
                    if (startup?.lines?.any { it.contains("保存遇到问题") || it.contains("数据有缺口") } == true) {
                        Text("起步位置有未保存数据，请查看记录详情。", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    val fixAge = recordingValidFixAgeMessage(state, nowElapsedNanos)
                    if (fixAge?.contains("当前未确认新增有效点") == true) {
                        Text("暂未收到新的有效定位，请留意定位环境。", style = MaterialTheme.typography.bodySmall)
                    }
                    page.failureMessage?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }

                    if (page.notificationMessage != null && (state.notificationAccess == NotificationAccess.DENIED ||
                            state.notificationVisibility == NotificationVisibility.MAY_BE_HIDDEN || state.notificationVisible == false)) {
                        Text("系统可能不显示持续记录通知。", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (selectedReference != null && !showTrack) {
                        NextRecordingReference(selectedReference, onClearReference)
                    }
                    if (page.actions.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (page.actions.any { it.action == RecordAction.PAUSE || it.action == RecordAction.RESUME }) {
                                // Keep each operation on its own side while the service state changes.
                                // A second touch on Continue can never become a Pause command.
                                val pause = page.actions.firstOrNull { it.action == RecordAction.PAUSE }
                                val resume = page.actions.firstOrNull { it.action == RecordAction.RESUME }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { dispatchNormalRecordControl(RecordAction.PAUSE, page.actions, onAction) },
                                        enabled = pause != null && onAction != null,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(pause?.label ?: "暂停") }
                                    Button(
                                        onClick = { dispatchNormalRecordControl(RecordAction.RESUME, page.actions, onAction) },
                                        enabled = resume != null && onAction != null,
                                        modifier = Modifier.weight(1f),
                                    ) { Text(resume?.label ?: "继续记录") }
                                }
                            }
                            page.actions.filterNot { it.action == RecordAction.PAUSE || it.action == RecordAction.RESUME }.forEach { action ->
                                when (action.style) {
                                    RecordActionStyle.PRIMARY -> Button(
                                        onClick = { handleAction(action.action, onAction, pending = { pendingConfirmation = it }) },
                                        enabled = onAction != null,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        if (action.action == RecordAction.START) HikeIcon(Modifier.size(20.dp))
                                        Text(action.label, Modifier.padding(start = if (action.action == RecordAction.START) 8.dp else 0.dp))
                                    }
                                    RecordActionStyle.SECONDARY -> OutlinedButton(
                                        onClick = { handleAction(action.action, onAction, pending = { pendingConfirmation = it }) },
                                        enabled = onAction != null,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(action.label) }
                                    RecordActionStyle.DESTRUCTIVE -> TextButton(
                                        onClick = { handleAction(action.action, onAction, pending = { pendingConfirmation = it }) },
                                        enabled = onAction != null,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(action.label, color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                    if (page.actions.isNotEmpty() && onAction == null) {
                        Text("记录控制接口尚未接入；当前不会执行这些操作。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (showPreparation) {
            RecordPreparation(
                onOpenRoutes = onOpenRoutes,
                onOpenMap = onOpenMap,
                latestActivity = latestActivity,
                historyLoading = historyLoading,
                onOpenLatestActivity = onOpenLatestActivity,
                hasHistoryEntry = onViewHistory != null,
            )
        }

        if (showTrack) {
            SavedTrackSketchCard(
                sessionId = checkNotNull(state.activeSessionId),
                checkpointSequence = state.checkpoint?.durableSequence ?: 0L,
                checkpointPointCount = state.checkpoint?.savedPointCount ?: 0L,
                sketch = state.savedTrackSketch,
                previewContent = { RecordingTrackMap(it) },
            )
        }
        if (selectedReference != null && showTrack) {
            ShanjiPanel {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    NextRecordingReference(selectedReference, onClearReference)
                }
            }
        }
        ShanjiPanel {
            Column(Modifier.padding(horizontal = 12.dp)) {
                if (showTrack) {
                    ShanjiDisclosure("记录详情") {
                        RecordingSampleStatus(state, nowElapsedNanos)
                        recoveryMetadataLines(state).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        page.checkpoint?.let { checkpoint ->
                            Text("已安全保存 ${checkpoint.savedPointCount} 个点 · 序号 ${checkpoint.durableSequence}")
                            checkpoint.segmentIndex?.let { Text("当前记录段：${it + 1}") }
                        }
                        state.savedTrackSketch?.takeIf {
                            savedSketchMatchesCheckpoint(it, state.activeSessionId.orEmpty(),
                                state.checkpoint?.durableSequence ?: 0L, state.checkpoint?.savedPointCount ?: 0L)
                        }?.let { saved ->
                            recordedDistanceAuditLines(saved.outline?.recordedDistanceAudit).forEach { Text(it) }
                            Text(SAVED_TRACK_CONNECTION_COPY, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                }
                ShanjiDisclosure("定位权限") {
                    Text(page.permissionExplanation, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    pendingConfirmation?.let { action ->
        val retrySave = action == RecordAction.FINISH_RECOVERED &&
            state.recoveryInspection?.status == RecoveryInspectionStatus.FINALIZATION_PENDING
        AlertDialog(
            onDismissRequest = { pendingConfirmation = null },
            title = {
                Text(when (action) {
                    RecordAction.FINISH_RECOVERED -> if (retrySave) "重试保存这条记录？" else "结束本次记录？"
                    RecordAction.RESUME_RECOVERED -> "继续本次记录？"
                    RecordAction.ABANDON_EMPTY_RECOVERED -> ABANDON_EMPTY_CONFIRMATION_TITLE
                    RecordAction.REPAIR_RECOVERED_TAIL -> REPAIR_TAIL_CONFIRMATION_TITLE
                    else -> if (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) "停止等待定位？" else "结束并保存？"
                })
            },
            text = {
                Text(when (action) {
                    RecordAction.RESUME_RECOVERED -> "将继续同一条记录并重新开始定位采集。最近确认保存的轨迹点会保留。"
                    RecordAction.FINISH_RECOVERED -> if (retrySave) "将重试完成上次保存，保留已确认写入的轨迹点。不会重新开始定位采样。" else "将结束同一条记录并保存已确认写入的轨迹点。"
                    RecordAction.ABANDON_EMPTY_RECOVERED -> ABANDON_EMPTY_CONFIRMATION_TEXT
                    RecordAction.REPAIR_RECOVERED_TAIL -> REPAIR_TAIL_CONFIRMATION_TEXT
                    else -> if (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) {
                        "将停止本次定位等待。没有有效定位点时不会生成空活动；若停止前收到有效点，将按现有流程保存。"
                    } else "结束后会停止采样，并保存最后确认写入的轨迹点。"
                })
            },
            confirmButton = {
                TextButton(enabled = canConfirmRecordAction(state, action), onClick = {
                    pendingConfirmation = null
                    if (canConfirmRecordAction(state, action)) onAction?.invoke(action)
                }) {
                    Text(when (action) {
                        RecordAction.FINISH_RECOVERED -> if (retrySave) "重试保存记录" else "结束并保存"
                        RecordAction.RESUME_RECOVERED -> "继续本次记录"
                        RecordAction.ABANDON_EMPTY_RECOVERED -> ABANDON_EMPTY_CONFIRMATION_LABEL
                        RecordAction.REPAIR_RECOVERED_TAIL -> REPAIR_TAIL_CONFIRMATION_LABEL
                        else -> if (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) "停止等待" else "结束并保存"
                    })
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmation = null }) {
                    Text(if (action == RecordAction.FINISH && state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) {
                        "继续等待"
                    } else if (action == RecordAction.FINISH) "继续记录" else "返回")
                }
            },
        )
    }
}

@Composable
private fun RecordStartBanner(title: String) {
    Box(Modifier.fillMaxWidth().heightIn(min = 124.dp)) {
        ActivityCoverImage(null, Modifier.matchParentSize())
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            listOf(Color.Transparent, Color(0xB5163328)),
        )))
        Text(title, Modifier.align(Alignment.BottomStart).padding(16.dp),
            style = MaterialTheme.typography.headlineSmall, color = Color.White, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun RecordPreparation(
    onOpenRoutes: (() -> Unit)?,
    onOpenMap: (() -> Unit)?,
    latestActivity: SavedActivity?,
    historyLoading: Boolean,
    onOpenLatestActivity: (() -> Unit)?,
    hasHistoryEntry: Boolean,
) {
    if (onOpenRoutes != null || onOpenMap != null) {
        Text("出发工具", style = MaterialTheme.typography.titleMedium)
        ShanjiPanel {
            Column {
                if (onOpenRoutes != null) ShanjiEntry("个人路线库", onOpenRoutes,
                    icon = { ShanjiTabIcon(AppTab.MAP) }, subtitle = "选择参考路线或导入 GPX")
                if (onOpenRoutes != null && onOpenMap != null) {
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp), thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant)
                }
                if (onOpenMap != null) ShanjiEntry("徒步地图", onOpenMap,
                    icon = { ShanjiTabIcon(AppTab.RECORD) }, subtitle = "查看路线与地形")
            }
        }
    }
    if (hasHistoryEntry) {
        Text("最近活动", style = MaterialTheme.typography.titleMedium)
        ShanjiPanel {
            if (latestActivity != null && onOpenLatestActivity != null) {
                val activity = latestActivity.activity
                val metrics = latestActivity.summary.metrics
                ShanjiEntry(
                    activityDisplayName(activity.title, activity.origin, latestActivity.asset.originalName),
                    onOpenLatestActivity,
                    icon = { HikeIcon() },
                    subtitle = "${activityUiMetric(metrics.getValue("distance"), "distance")} · " +
                        activityUiMetric(metrics.getValue("total_time"), "time"),
                )
            } else {
                Text(if (historyLoading) "正在读取本机活动…" else "完成徒步后，可在这里查看最近活动。",
                    Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun NextRecordingReference(
    route: com.example.shanji.dev.data.PersonalRouteRow,
    onClear: (() -> Unit)?,
) {
    ShanjiDisclosure("下次参考：${route.title}") {
        PersonalRouteIdentity(route)
        Text("仅用于下次新记录。", style = MaterialTheme.typography.bodySmall)
        if (onClear != null) TextButton(onClick = onClear) { Text("取消参考路线") }
    }
}

@Composable
private fun RecordingSampleStatus(state: RecordUiState, nowElapsedNanos: Long) {
    val lines = recordingSampleLines(state)
    val startup = state.startupObservationPresentation?.takeIf { it.sessionId == state.activeSessionId }
    val age = recordingValidFixAgeMessage(state, nowElapsedNanos)
    if (lines.isEmpty() && startup == null && age == null) return
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    // A new accepted point can remove a rejection or shorten its age/interval text.
    // Keep this section's occupied height so controls and the preview below stay put.
    key(state.activeSessionId, configuration.screenWidthDp, density.density, density.fontScale) {
        var reservedHeight by remember { mutableStateOf(0.dp) }
        Box(Modifier.fillMaxWidth().heightIn(min = reservedHeight)) {
            Column(Modifier.fillMaxWidth().onGloballyPositioned { coordinates ->
                val measured = with(density) { coordinates.size.height.toDp() }
                if (measured > reservedHeight) reservedHeight = measured
            }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                startup?.let {
                    Text(it.title, style = MaterialTheme.typography.titleSmall)
                    it.lines.forEach { line -> Text(line, style = MaterialTheme.typography.bodySmall) }
                }
                age?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
internal fun SavedTrackSketchCard(
    sessionId: String,
    checkpointSequence: Long,
    checkpointPointCount: Long,
    sketch: SavedTrackSketch?,
    loadingIndicator: @Composable () -> Unit = { CircularProgressIndicator(strokeWidth = 2.dp) },
    modifier: Modifier = Modifier,
    outlineContent: @Composable (TrackOutline) -> Unit = { TrackOutlineCanvas(it) },
    previewContent: (@Composable (SavedTrackSketch) -> Unit)? = null,
) {
    // A durable checkpoint refresh must not shrink the page while its preview is read.
    // Reset this reservation for a new session or changed viewport/font scale.
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    // Recreate both the measurement node and its reservation when the scope changes.
    key(sessionId, configuration.screenWidthDp, density.density, density.fontScale) {
        var reservedHeight by remember { mutableStateOf(0.dp) }
        var lastConfirmed by remember { mutableStateOf<SavedTrackSketch?>(null) }
        val matchesCheckpoint = savedSketchMatchesCheckpoint(
            sketch, sessionId, checkpointSequence, checkpointPointCount,
        )
        val presentation = presentSavedTrackSketch(sketch, matchesCheckpoint, checkpointPointCount)
        val confirmed = sketch?.takeIf { matchesCheckpoint && it.status == SavedTrackSketchStatus.AVAILABLE }
        val reusable = confirmedPreviewForRefresh(lastConfirmed, sessionId, checkpointSequence, checkpointPointCount)
        val previous = reusable?.takeIf {
            presentation.display == SavedTrackSketchDisplay.LOADING && sketch?.status != SavedTrackSketchStatus.UNAVAILABLE
        }
        val visible = confirmed ?: previous
        SideEffect {
            when {
                confirmed != null -> lastConfirmed = confirmed
                presentation.display in setOf(SavedTrackSketchDisplay.EMPTY, SavedTrackSketchDisplay.UNAVAILABLE) ||
                    sketch?.status == SavedTrackSketchStatus.UNAVAILABLE || reusable == null -> lastConfirmed = null
            }
        }
        // Reserve preview space and measure only fresh content; measuring the
        // card's reserved minimum would feed it back into the next observation.
        Box(Modifier.fillMaxWidth().heightIn(min = reservedHeight)) {
            Card(
                modifier = modifier.fillMaxWidth().heightIn(min = reservedHeight),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                // Measure fresh content, not the card's reserved minimum. Keep the
                // visible surface stable; older confirmed data is explicitly labelled.
                Column(Modifier.fillMaxWidth().onGloballyPositioned { coordinates ->
                    val measuredHeight = with(density) { coordinates.size.height.toDp() }
                    if (measuredHeight > reservedHeight) reservedHeight = measuredHeight
                    }.padding(if (previewContent != null) 12.dp else 18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("轨迹预览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (previewContent == null) Text(SAVED_TRACK_SKETCH_BOUNDARY_COPY,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    when (if (visible != null) SavedTrackSketchDisplay.AVAILABLE else presentation.display) {
                        SavedTrackSketchDisplay.EMPTY -> Text(
                            if (previewContent != null) "保存首个有效定位后显示轨迹。" else presentation.message.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        SavedTrackSketchDisplay.LOADING -> {
                            loadingIndicator()
                            Text(presentation.message.orEmpty())
                        }
                        SavedTrackSketchDisplay.UNAVAILABLE -> Text(presentation.message.orEmpty())
                        SavedTrackSketchDisplay.AVAILABLE -> {
                            val available = checkNotNull(visible)
                            val outline = available.outline
                            if (previewContent == null) {
                            Text(if (previous != null) "更新中，暂显示${available.savedPointCount}个已保存点"
                                else "预览已更新到${available.savedPointCount}个已保存点",
                                minLines = 2, style = MaterialTheme.typography.bodySmall)
                            available.fieldTrialSelection?.let { trial ->
                                Text("候选保留 ${trial.selectedSequences.size} 点 · 等待 ${trial.pendingPointCount} 点 · 未展示 ${trial.omittedPointCount} 点")
                            }
                            Text("已安全保存 ${available.savedPointCount} 个点 · ${available.segmentCount ?: 0} 段")
                            Text("${if (FieldTrialConfiguration.active) "原始距离" else "距离"}：${savedTrackMetricText(available.distance)}")
                            recordedDistanceAuditLines(outline?.recordedDistanceAudit).forEach {
                                Text(it, style = MaterialTheme.typography.bodySmall)
                            }
                            Text(SAVED_TRACK_CONNECTION_COPY, style = MaterialTheme.typography.bodySmall)
                            Text("记录时长：${savedTrackMetricText(available.totalTime)}")
                            } else if (previous != null) {
                                Text("更新中 · 暂显示上次保存轨迹", style = MaterialTheme.typography.bodySmall)
                            }
                            when {
                                outline == null -> Text("草图暂不可用；已安全保存的点数和可靠指标仍保留。")
                                outline.sourcePointCount == 0 -> Text(savedTrackSketchCaption(outline))
                                else -> {
                                    if (previewContent != null) previewContent(available) else outlineContent(outline)
                                    if (previewContent == null) Text(savedTrackSketchCaption(outline), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Only a previously matched, same-session snapshot at or before this checkpoint can stay visible. */
internal fun confirmedPreviewForRefresh(previous: SavedTrackSketch?, sessionId: String,
    sequence: Long, pointCount: Long): SavedTrackSketch? = previous?.takeIf {
    it.status == SavedTrackSketchStatus.AVAILABLE && it.sessionId == sessionId &&
        it.savedPointCount > 0 && it.savedPointCount <= pointCount && it.durableSequence <= sequence
}

internal fun savedTrackSketchCaption(outline: TrackOutline): String = when {
    outline.sourcePointCount == 0 -> "当前没有可绘制的已保存轨迹点。"
    outline.sourcePointCount == 1 -> "目前只有 1 个已安全保存的点，暂时不能连成路线。" + recoveryDisplayCaption(outline.recoveryUnconfirmedPointCount)
    else -> trackOutlineCaption(outline)
}

internal fun savedTrackMetricText(metric: Metric?): String = metric?.let(::metricText) ?: "未知（暂无可靠数值）"

/** Used by the two actual controls; their operation never changes with list position. */
internal fun dispatchNormalRecordControl(
    operation: RecordAction,
    actions: List<RecordActionPresentation>,
    onAction: ((RecordAction) -> Unit)?,
) {
    if (operation in setOf(RecordAction.PAUSE, RecordAction.RESUME) && actions.any { it.action == operation }) {
        onAction?.invoke(operation)
    }
}

internal fun canConfirmRecordAction(state: RecordUiState, action: RecordAction): Boolean =
    presentRecordState(state).actions.any { it.action == action }

internal fun handleAction(
    action: RecordAction,
    onAction: ((RecordAction) -> Unit)?,
    pending: (RecordAction) -> Unit,
) {
    if (action in setOf(
            RecordAction.FINISH_RECOVERED,
            RecordAction.RESUME_RECOVERED,
            RecordAction.ABANDON_EMPTY_RECOVERED,
            RecordAction.REPAIR_RECOVERED_TAIL,
        ) ||
        action == RecordAction.FINISH) pending(action)
    else onAction?.invoke(action)
}
