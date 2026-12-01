package com.example.shanji.dev.ui

import com.example.shanji.dev.FieldTrialConfiguration

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.lifecycle.LifecycleOwner

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.example.shanji.dev.ui.map.LocalNavigationCanvas
import com.example.shanji.dev.ui.map.AMapSurface
import com.example.shanji.dev.navigation.RouteDirection
import com.example.shanji.dev.navigation.RouteFollowingStatus
import com.example.shanji.dev.navigation.BackgroundNavigation
import com.example.shanji.dev.navigation.BackgroundNavigationClient
import com.example.shanji.dev.navigation.navigationNotificationsAllowed
import com.example.shanji.dev.navigation.NAV_STOP
import com.example.shanji.dev.navigation.NAV_MUTE

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MapScreen(viewModel: MapViewModel, activityState: ImportScreenState, recordingState: RecordUiState = RecordUiState(),
    onDeleteActivity: (String, Long, String, String?) -> Unit = { _, _, _, _ -> }) {
    var useCurrentRecording by rememberSaveable { mutableStateOf(false) }
    // Survives the temporary removal of the canvas while each checkpoint is read.
    val recordingViewport = remember(recordingState.activeSessionId) {
        com.example.shanji.dev.domain.track.LocalRecordingViewport()
    }
    val background = BackgroundNavigation.state
    val showingBackground = !useCurrentRecording && background.active && background.activityId == viewModel.state.selectedActivityId
    val baseState = if (useCurrentRecording) mapStateForCurrentRecording(viewModel.state, recordingState) else viewModel.state
    val state = if (showingBackground) baseState.copy(routeFollowingEnabled = true,
        routeFollowingDirection = background.direction, routeFollowingSnapshot = background.result,
        routeTraversal = background.traversal, navigationSnapshot = background.navigation,
        displayOnlyLocationFix = null, locationApproximate = false, locationMessage = background.message,
        locationDiagnostics = null, locating = false, awaitingLocationPermission = false,
        publishedAtElapsedNanos = background.navigation.fix?.receivedElapsedRealtimeNanos) else baseState
    val activities = activityState.activities
    val latestActivityState by rememberUpdatedState(activityState)
    var deletion by remember { mutableStateOf<ActivityDeletionTarget?>(null) }
    deletion?.let { target ->
        ActivityDeletionDialog(target, activityState.busy || activityState.loading,
            !useCurrentRecording && deletionTargetMatches(target, state.selectedActivityId, activities),
            onConfirm = {
                onDeleteActivity(target.activityId, target.revision, target.title, viewModel.state.selectedActivityId)
                deletion = null
            }, onCancel = { deletion = null })
    }
    val mode = mapAccessMode(state)
    val uriHandler = LocalUriHandler.current
    var activityPickerOpen by rememberSaveable { mutableStateOf(false) }
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    var preferLocalOutline by rememberSaveable { mutableStateOf(false) }
    val showLocalOutline = shouldShowLocalMapOutline(state, preferLocalOutline)
    val useLocalNavigation = shouldUseLocalNavigationMode(state, preferLocalOutline)
    var terrainEnabled by rememberSaveable { mutableStateOf(true) }
    var terrainRetry by remember { mutableStateOf(0) }
    var terrainState by remember { mutableStateOf(com.example.shanji.dev.ui.map.LocalTerrainUiState("")) }
    var zoomRequest by remember { mutableStateOf<Pair<Long, Float>?>(null) }
    val online = mode == MapAccessMode.READY && !showLocalOutline
    val selectedActivity = activities.firstOrNull { it.activity.id == state.selectedActivityId }

    val assistActive = state.routeFollowingEnabled && !useCurrentRecording && !showLocalOutline
    var followHeading by remember(state.selectedActivityId, state.routeFollowingSessionId, assistActive) { mutableStateOf(true) }
    var northUp by rememberSaveable { mutableStateOf(false) }
    var aheadRequest by remember(state.selectedActivityId) { mutableStateOf(0L) }
    var assistNow by remember { mutableStateOf(android.os.SystemClock.elapsedRealtimeNanos()) }
    LaunchedEffect(assistActive) {
        if (assistActive) while (true) {
            assistNow = android.os.SystemClock.elapsedRealtimeNanos()
            kotlinx.coroutines.delay(1_000)
        }
    }
    val ahead = remember(state.routeFollowingSnapshot, state.routeFollowingDirection, assistNow, assistActive) {
        if (assistActive) viewModel.routeAhead(state.routeFollowingSnapshot, state.routeFollowingDirection, assistNow) else null
    }
    val phoneHeading = com.example.shanji.dev.ui.map.rememberPhoneHeading(
        assistActive && followHeading && !northUp, state.navigationSnapshot.fix?.coordinateWgs84)

    LaunchedEffect(useCurrentRecording) {
        if (useCurrentRecording) activityPickerOpen = false
    }
    if (activityPickerOpen && !useCurrentRecording) {
        MapActivityPicker(activities, state.selectedActivityId, activityState.busy || activityState.loading,
            onSelect = { activityId ->
                if (!useCurrentRecording && !latestActivityState.busy && !latestActivityState.loading) {
                    latestActivityState.activities.firstOrNull { it.activity.id == activityId }?.let { activity ->
                        activityPickerOpen = false
                        viewModel.selectActivity(activity)
                    }
                }
            }, onDismiss = { activityPickerOpen = false })
    }

    val context = LocalContext.current
    val owner = context.mapLifecycleOwner()
    var deviationAlertsEnabled by rememberSaveable { mutableStateOf(true) }
    var backgroundMode by rememberSaveable { mutableStateOf(false) }
    var backgroundMessage by remember { mutableStateOf<String?>(null) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        backgroundMessage = if (granted) "通知权限已允许，请再次点击跟随以开始后台导航。" else "未允许通知，后台导航未启动；可在应用设置中开启。"
    }
    fun startFollowing(direction: RouteDirection) {
        if (background.active) return
        if (!backgroundMode) { viewModel.startRouteFollowing(direction); return }
        if (owner?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) != true) return
        val activity = activities.firstOrNull { it.activity.id == state.selectedActivityId } ?: return
        if (!navigationNotificationsAllowed(context)) {
            if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else backgroundMessage = "请在系统应用设置中开启通知，再启动后台导航。"
            return
        }
        viewModel.stopRouteFollowing()
        backgroundMessage = BackgroundNavigationClient.start(context, activity, direction, deviationAlertsEnabled)
    }
    fun stopFollowing() {
        if (showingBackground) BackgroundNavigationClient.command(context, NAV_STOP) else viewModel.stopRouteFollowing()
    }
    RouteFollowingAlert(owner, state.selectedActivityId?.let { "$it:${state.routeFollowingSessionId}" },
        state.routeFollowingEnabled && !useCurrentRecording && !background.active &&
            (useLocalNavigation || mode == MapAccessMode.READY && !showLocalOutline),
        state.routeFollowingSnapshot, deviationAlertsEnabled)
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.onLocationPermissionResult()
    }
    DisposableEffect(viewModel, owner, useLocalNavigation) {
        viewModel.setLocalNavigationMode(useLocalNavigation)
        val binding = MapPageLifecycleBinding(viewModel, owner)
        onDispose { binding.close() }
    }
    LaunchedEffect(activities, state.selectedActivityId) {
        if (state.selectedActivityId != null && activities.none { it.activity.id == state.selectedActivityId }) {
            viewModel.selectActivity(null)
        }
    }

    // The child is measured without the remembered minimum; the outer Box reserves
    // vanished checkpoint content without showing data from an older checkpoint.
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    var contentHeightPx by remember(useCurrentRecording, recordingState.activeSessionId,
        state.routeFollowingSessionId, state.selectedActivityId, detailsExpanded, preferLocalOutline,
        mode, configuration.screenWidthDp, density.density, density.fontScale) { mutableStateOf(0) }
    val retainContentHeight = useCurrentRecording || state.routeFollowingEnabled
    Box(Modifier.fillMaxWidth().heightIn(min = if (retainContentHeight)
        with(density) { contentHeightPx.toDp() } else 0.dp)) {
    // Read the newly laid out child; onSizeChanged can replay the previous session's
    // cached size when its callback changes. Do not key/recreate the native map subtree.
    Column(Modifier.onGloballyPositioned { coordinates ->
        val height = coordinates.size.height
        if (retainContentHeight && height > contentHeightPx) contentHeightPx = height
    }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        backgroundMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (background.sessionId != null) {
            Text(background.message, style = MaterialTheme.typography.bodySmall)
            if (background.active) {
                Text("后台导航正在运行；查看其他页面或活动不会更换参考路线。")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { activities.firstOrNull { it.activity.id == background.activityId }?.let(viewModel::selectActivity); useCurrentRecording = false }) { Text("查看导航路线") }
                    TextButton(onClick = { BackgroundNavigationClient.command(context, NAV_STOP) }) { Text("停止后台导航") }
                }
            }
        }
        if (FieldTrialConfiguration.active) {
            Text(FieldTrialConfiguration.title, style = MaterialTheme.typography.titleMedium)
            if (detailsExpanded) Text(FieldTrialConfiguration.EXPLANATION, style = MaterialTheme.typography.bodySmall)
        }
        if (useCurrentRecording) {
            if (detailsExpanded) Text("当前记录仅显示已确认保存的点，随检查点更新；暂停期间保留已保存路线。")
            if (recordingState.phase == RecordPhase.PAUSED) Text("记录已暂停，当前路线保持在最后保存的检查点。")
            if (shouldShowSavedTrackSketch(recordingState) && (recordingState.checkpoint?.savedPointCount ?: 0) == 0L) {
                Text("等待首个安全保存的定位点。")
            }
        }
        if (state.trackOutline != null && state.displayTrack == null) {
            Text("轨迹分段较多，使用保留各段端点的本机轮廓。")
        }
        if (activityState.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(activityState.progress)
        }
        activityState.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        activityState.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!useCurrentRecording && activities.isEmpty()) {
            when {
                activityState.loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在读取本机活动…")
                }
                activityState.error != null -> Text(
                    "活动列表暂时无法读取，请返回首页重新检查本地档案。",
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Text("本机还没有活动。导入 GPX 或完成手机记录后，可以查看本机路线；这里不会显示当前位置。")
            }
        }
        val routeSelector: @Composable () -> Unit = {
            if (activities.isNotEmpty() && !useCurrentRecording) {
                ShanjiPanel {
                    ShanjiEntry(
                        selectedActivity?.let { activityDisplayName(it.activity.title, it.activity.origin, it.asset.originalName) }
                            ?: "选择活动",
                        onClick = { if (!activityState.busy && !activityState.loading) activityPickerOpen = true },
                        icon = { HikeIcon() },
                        subtitle = when {
                            state.routeFollowingEnabled && state.routeFollowingDirection == RouteDirection.REVERSE -> "逆向跟随"
                            state.routeFollowingEnabled -> "顺向跟随"
                            selectedActivity != null -> "查看路线"
                            else -> null
                        },
                    )
                }
            }
        }
        if (!online) routeSelector()

        if (useCurrentRecording) {
            // A fixed status slot keeps the map at the same vertical position for each read.
            Column(Modifier.fillMaxWidth().height(44.dp)) {
                if (state.loadingTrack) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在更新已保存轨迹…", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else if (state.loadingTrack) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在读取所选活动的本机轨迹…")
        }
        state.trackError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when (mode) {
            MapAccessMode.KEY_MISSING -> {
                Text("地图还不能启用：项目尚未配置高德地图 Key。当前不会启动地图 SDK。")
            }
            MapAccessMode.CONSENT_REQUIRED -> {
                if (state.sdkError) {
                    Text("地图隐私设置未能完整更新。地图已关闭；请稍后重试。", color = MaterialTheme.colorScheme.error)
                }
                if (state.consentDeferred) {
                    Text("地图尚未启用；未同意前不会启动地图 SDK。")
                    OutlinedButton(onClick = viewModel::reviewConsent) { Text("查看说明并启用地图") }
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("启用高德地图前，请先了解数据使用方式。", style = MaterialTheme.typography.titleMedium)
                            Text("为展示地图，高德地图 SDK 可能会处理位置信息、IP 地址、设备信息及网络信息。可以查看已保存活动或当前记录的轨迹；仅在点击定位按钮并允许位置权限后，获取一次当前位置并交给地图展示。选择已导入GPX并点击开始跟随后，会在当前页面更新位置和路线提示；离开页面或进入后台停止。不会开始记录或保存新轨迹。")
                            TextButton(onClick = {
                                runCatching { uriHandler.openUri(AMAP_PRIVACY_URL) }
                            }) { Text("阅读高德地图开放平台隐私政策") }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Button(onClick = viewModel::acceptConsent) { Text("同意并启用地图") }
                                OutlinedButton(onClick = viewModel::deferConsent) { Text("暂不启用") }
                            }
                        }
                    }
                }
            }
            MapAccessMode.INITIALIZING -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在启用地图…")
            }
            MapAccessMode.SDK_ERROR -> {
                Text("地图暂时无法显示。请检查网络或稍后重试。", color = MaterialTheme.colorScheme.error)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { preferLocalOutline = false; viewModel.retryOnlineMap() }) { Text("重试在线地图") }
                    OutlinedButton(onClick = viewModel::withdrawConsent) { Text("撤回同意并关闭地图") }
                }
            }
            MapAccessMode.READY -> Unit
        }
        if (mode == MapAccessMode.READY || mode == MapAccessMode.SDK_ERROR) {
            OfflineMapEntry()
        }
        if (showLocalOutline) {
            Text("本机轨迹图，没有道路底图。可主动获取系统定位，符合条件的导入或手机路线可跟随；位置质量仍以定位状态为准。",
                style = MaterialTheme.typography.bodySmall)
            val localTrack = state.displayTrack
            if (localTrack != null) {
                LocalNavigationCanvas(localTrack,
                    if (useCurrentRecording) null else state.routeTraversal.overlay,
                    state.navigationSnapshot, useLocalNavigation && !useCurrentRecording,
                    MAP_CONTAINER_HEIGHT_DP,
                    if (useCurrentRecording) recordingViewport else null)
            } else state.trackOutline?.let { outline ->
                Text(trackOutlineCaption(outline), style = MaterialTheme.typography.bodySmall)
                if (outline.sourcePointCount > 0) TrackOutlineCanvas(outline)
                Text("这条轮廓暂不能叠加当前位置，仅供静态查看。", style = MaterialTheme.typography.bodySmall)
            }
            if (!useCurrentRecording && state.selectedActivityId == null) Text("选择一条活动即可查看本机轮廓。")
        } else {
            Box(Modifier.fillMaxWidth().height(
                (configuration.screenHeightDp * if (state.routeFollowingEnabled) .49f else .56f)
                    .toInt().coerceIn(295, 570).dp
            )) {
                AMapSurface(
                    track = state.displayTrack,
                    traversalOverlay = if (useCurrentRecording) null else state.routeTraversal.overlay,
                    locationFix = state.locationFix,
                    locationRequestId = state.locationRequestId,
                    routeCameraRequestId = state.routeCameraRequestId,
                    onReady = viewModel::onSurfaceReady,
                    onHidden = viewModel::onSurfaceHidden,
                    onFailure = viewModel::onSurfaceFailure,
                    modifier = Modifier.fillMaxSize(),
                    ahead = ahead,
                    phoneHeading = if (assistActive && followHeading) { if (northUp) 0f else phoneHeading } else null,
                    aheadRequestId = aheadRequest,
                    onMapGesture = { followHeading = false },
                    hikingPresentation = !useCurrentRecording,
                    localTerrainEnabled = terrainEnabled,
                    localTerrainRetryId = terrainRetry,
                    onLocalTerrainState = { terrainState = it },
                    zoomRequest = zoomRequest,
                    showCustomZoom = true,
                )
                Box(Modifier.align(Alignment.TopCenter).padding(12.dp)) { routeSelector() }
                if (terrainEnabled && terrainState.visibleInViewport && terrainState.attribution != null) {
                    Text("地形来源见设置", Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 28.dp),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (assistActive) Box(Modifier.align(Alignment.TopEnd).padding(top = 76.dp, end = 12.dp)) {
                    HikingMapButton("↑ 北", if (northUp) "切换手机朝向" else "北向朝上") {
                        followHeading = true
                        northUp = !northUp
                    }
                }
                Column(Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 30.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HikingMapButton("+", "放大地图") {
                        followHeading = false
                        zoomRequest = (zoomRequest?.first?.plus(1) ?: 1L) to 1f
                    }
                    HikingMapButton("−", "缩小地图") {
                        followHeading = false
                        zoomRequest = (zoomRequest?.first?.plus(1) ?: 1L) to -1f
                    }
                }
            }
            state.displayTrack?.let { track ->
                if (track.recoveryDisplayUnavailable) {
                    Text(recoveryUnavailableCaption(true), style = MaterialTheme.typography.bodySmall)
                }
                if (track.recoveryUnconfirmedPointCount > 0) {
                    Text(recoveryDisplayCaption(track.recoveryUnconfirmedPointCount),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (track.discontinuityCount > 0) {
                    Text("地图路线有 ${track.discontinuityCount} 处采样间断，间断两端不连线；原轨迹和统计保持。",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val locationActionsAvailable = (useLocalNavigation && !useCurrentRecording) || online
        val canRequestPosition = !background.active && (useLocalNavigation || state.surfaceReady) &&
            !state.locating && !state.awaitingLocationPermission
        if (state.routeFollowingEnabled || locationActionsAvailable) ShanjiPanel {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.routeFollowingEnabled) {
                    Text(if (ahead != null) "沿路线前行" else "路线跟随",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (assistActive) Text(when {
                        ahead == null -> "方向暂不明确，请结合路标核对。"
                        !followHeading -> "视角跟随已暂停，点击查看前方恢复。"
                        !northUp && phoneHeading == null -> "朝向暂不可用，可切换北向查看路线。"
                        else -> "深绿线为前方约 ${ahead.distanceMeters.toInt()} 米"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (assistActive) Button(onClick = { followHeading = true; aheadRequest++ },
                            modifier = Modifier.weight(1f), enabled = ahead != null,
                            shape = MaterialTheme.shapes.small) { Text("查看前方") }
                        OutlinedButton(onClick = ::stopFollowing, modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.small) { Text("停止跟随") }
                    }
                } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!useCurrentRecording && state.routeAvailable) {
                        Button(onClick = { startFollowing(RouteDirection.FORWARD) }, enabled = canRequestPosition,
                            shape = MaterialTheme.shapes.small) { Text("顺向跟随") }
                        OutlinedButton(onClick = { startFollowing(RouteDirection.REVERSE) }, enabled = canRequestPosition,
                            shape = MaterialTheme.shapes.small) { Text("逆向跟随") }
                    }
                    TextButton(onClick = {
                        if (viewModel.requestCurrentLocation()) permissionLauncher.launch(arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }, enabled = canRequestPosition) { Text("定位当前位置") }
                    if (state.locating || state.awaitingLocationPermission) {
                        TextButton(onClick = viewModel::cancelCurrentLocation) { Text("取消定位") }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp)
                TextButton(onClick = { detailsExpanded = !detailsExpanded }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("路线与导航设置", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (detailsExpanded) "⌃" else "⌄")
                    }
                }
            }
        } else {
            TextButton(onClick = { detailsExpanded = !detailsExpanded }) { Text("路线与导航设置") }
        }
        if ((useLocalNavigation && !useCurrentRecording) || (mode == MapAccessMode.READY && !showLocalOutline)) {
            if (!useLocalNavigation && !state.surfaceReady) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在加载地图…也可以先查看离线轨迹轮廓。")
            }
            if (!useCurrentRecording && state.routeAvailable) {
                val followPresentation = presentRouteFollowing(state.routeFollowingSnapshot, state.routeFollowingDirection, state.routeFollowingEnabled)
                if (detailsExpanded) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = if (showingBackground) background.alerts else deviationAlertsEnabled, onCheckedChange = {
                        if (showingBackground) BackgroundNavigationClient.command(context, NAV_MUTE) else deviationAlertsEnabled = it
                    })
                    Text("偏离声音与短振动（尊重静音和勿扰）", style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = showingBackground || backgroundMode, enabled = !state.routeFollowingEnabled && !background.active,
                        onCheckedChange = { backgroundMode = it })
                    Text("允许后台/锁屏导航（持续定位，会增加耗电）", style = MaterialTheme.typography.bodySmall)
                }
                Text(if (showingBackground) "后台导航由常驻通知管理，可从通知停止；退出页面仍会继续。" else
                    "未启用后台导航时，锁屏或切后台会停止跟随；需要返回后重新开始。",
                    style = MaterialTheme.typography.bodySmall)
                Text("灰绿线为参考路线，深绿线为前方路段。", style = MaterialTheme.typography.bodySmall)
                Text(presentRouteTraversal(state.routeTraversal), style = MaterialTheme.typography.bodySmall)
                }
                if (detailsExpanded || state.routeFollowingSnapshot?.status != RouteFollowingStatus.MATCHED) {
                Text(followPresentation.title, style = MaterialTheme.typography.titleSmall)
                followPresentation.evidence?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                followPresentation.progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (detailsExpanded || followPresentation.title == "距参考路线较远，尚未确认偏离" || (state.routeFollowingSnapshot?.status != RouteFollowingStatus.MATCHED &&
                        (state.routeFollowingEnabled || state.routeFollowingSnapshot != null))) {
                    Text(followPresentation.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
            }
            val navigationPresentation = presentNavigationLocation(state, android.os.SystemClock.elapsedRealtimeNanos())
            if (detailsExpanded || !state.routeFollowingEnabled || navigationPresentation.title !in setOf("已收到GPS位置", "尚未取得位置", "正在等待位置")) {
                Text(navigationPresentation.title, style = MaterialTheme.typography.titleSmall)
            }
            if (detailsExpanded || navigationPresentation.title !in setOf("已收到GPS位置", "尚未取得位置", "正在等待位置")) {
                Text(navigationPresentation.detail, style = MaterialTheme.typography.bodySmall)
            }
            if (detailsExpanded) {
                navigationPresentation.requestSummary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            state.locationMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (!useCurrentRecording && state.selectedActivityId != null && !state.loadingTrack && !state.routeAvailable) {
                Text("这条活动暂不支持路线跟随；请选择包含有效路段的导入GPX，或已完成且记录核对可用的手机活动。", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (detailsExpanded) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { viewModel.onTrackSourceChanged(); useCurrentRecording = false }, enabled = useCurrentRecording) {
                Text("已保存活动")
            }
            OutlinedButton(onClick = { viewModel.onTrackSourceChanged(); useCurrentRecording = true },
                enabled = !useCurrentRecording && shouldShowSavedTrackSketch(recordingState)) {
                Text("当前记录")
            }
            if (!useCurrentRecording && state.selectedActivityId != null) {
                TextButton(enabled = !activityState.busy && !activityState.loading,
                    onClick = { viewModel.selectActivity(null) }) { Text("取消选择") }
                val selected = activities.firstOrNull { it.activity.id == state.selectedActivityId }
                TextButton(enabled = selected != null && !activityState.busy && !activityState.loading,
                    onClick = { selected?.let { deletion = deletionTarget(it) } }) { Text("删除路线及活动") }
            }
        }
            if (mode == MapAccessMode.READY && (state.trackOutline == null || state.displayTrack != null)) {
                TextButton(onClick = { zoomRequest = null; preferLocalOutline = !preferLocalOutline }) {
                    Text(if (preferLocalOutline) "查看地图底图" else "查看离线轨迹轮廓")
                }
            }
            if (online) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = terrainEnabled, onCheckedChange = { terrainEnabled = it })
                    Text("本地山影与等高线")
                }
                if (terrainEnabled) {
                    Text(terrainState.message, style = MaterialTheme.typography.bodySmall)
                    terrainState.attribution?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                }
                if (terrainEnabled && terrainState.canRetry) {
                    TextButton(onClick = { terrainRetry++ }) { Text("重试地形加载") }
                }
            }
            if (mode == MapAccessMode.READY) {
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")))
                }) { Text("位置权限设置") }
                Text(if (showingBackground) "后台导航不保存新轨迹；可从常驻通知停止。" else if (state.routeFollowingEnabled) "普通跟随仅在本页面前台更新位置，不保存为轨迹；离开页面即停止。" else "仅获取一次位置；不保存为轨迹。模拟、陈旧或无效位置会被忽略。", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = viewModel::withdrawConsent) { Text("撤回同意并关闭地图") }
            }
            val distanceAudit = state.trackOutline?.recordedDistanceAudit ?: state.displayTrack?.recordedDistanceAudit
            if (distanceAudit != null) {
                recordedDistanceAuditLines(distanceAudit).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            if ((state.trackOutline?.sourcePointCount ?: state.displayTrack?.sourcePointCount ?: 0) > 1) {
                Text(SAVED_TRACK_CONNECTION_COPY, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "地图页显示已保存轨迹；定位按钮获取一次位置，顺向或逆向跟随仅在当前页面提供参考路线提示，不保存新轨迹。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.displayTrack?.let { track ->
                Text("路线仅用于地图展示：${track.sourcePointCount} 个原始点，显示 ${track.displayPointCount} 个抽样点。" +
                    if (useCurrentRecording) "记录进度以记录页的安全检查点为准。" else "距离和爬升仍以活动摘要为准。",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    }
}

@Composable
private fun HikingMapButton(label: String, description: String, onClick: () -> Unit) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
        IconButton(onClick = onClick, modifier = Modifier.size(48.dp)
            .semantics { contentDescription = description }) {
            Text(label, style = if (label.length > 1) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}

internal fun shouldShowLocalMapOutline(state: MapScreenState, preferLocalOutline: Boolean): Boolean =
    preferLocalOutline || mapAccessMode(state) != MapAccessMode.READY ||
        (state.trackOutline != null && state.displayTrack == null)

/** INITIALIZING only temporarily shows an outline; it must still initialize the default map. */
internal fun shouldUseLocalNavigationMode(state: MapScreenState, preferLocalOutline: Boolean): Boolean =
    preferLocalOutline || mapAccessMode(state) in setOf(MapAccessMode.KEY_MISSING,
        MapAccessMode.CONSENT_REQUIRED, MapAccessMode.SDK_ERROR) ||
        (state.trackOutline != null && state.displayTrack == null)

private const val MAP_CONTAINER_HEIGHT_DP = 360
private const val AMAP_PRIVACY_URL = "https://lbs.amap.com/home/privacy/"

private fun Context.mapLifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is LifecycleOwner) return current
        current = current.baseContext
    }
    return current as? LifecycleOwner
}
