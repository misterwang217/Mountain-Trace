package com.example.shanji.dev.ui

import android.app.Activity
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import com.example.shanji.dev.data.RecordingMedia
import com.example.shanji.dev.data.RecordingMediaItem
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.ui.map.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal val recordingPanelColor = Color(0xFF202D27)
private val recordingMetricColor = Color(0xFF88DEAC)

internal fun showFullRecording(phase: RecordPhase) = when (phase) {
    RecordPhase.STARTING, RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECORDING,
    RecordPhase.PAUSED, RecordPhase.STOPPING -> true
    else -> false
}

@Composable
internal fun FullRecordingScreen(state: RecordUiState, onAction: (RecordAction) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(context, view) {
        val controller = (context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
        val previous = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightNavigationBars = false
        onDispose { if (previous != null) controller?.isAppearanceLightNavigationBars = previous }
    }
    val page = presentRecordState(state)
    val session = state.activeSessionId
    val store = remember(context, session) { session?.let { RecordingMedia(context.filesDir, it) } }
    var media by remember(store) { mutableStateOf(emptyList<RecordingMediaItem>()) }
    LaunchedEffect(store) { media = withContext(Dispatchers.IO) { store?.read().orEmpty() } }
    val coroutine = rememberCoroutineScope()
    var saving by remember(session) { mutableStateOf(false) }
    var message by remember(session) { mutableStateOf<String?>(null) }
    LaunchedEffect(message) { if (message != null) { delay(3_500); message = null } }
    var settings by rememberSaveable { mutableStateOf(false) }
    var gallery by rememberSaveable { mutableStateOf(false) }
    var finish by rememberSaveable { mutableStateOf(false) }
    var localOnly by rememberSaveable { mutableStateOf(false) }
    var mapFailed by remember { mutableStateOf(false) }
    var onlineReady by remember { mutableStateOf(false) }
    var showRecenter by remember { mutableStateOf(false) }
    var metersPerDp by remember { mutableFloatStateOf(0f) }
    var cameraClock by remember { mutableLongStateOf(0L) }
    var followRequest by remember { mutableLongStateOf(0L) }
    var overviewRequest by remember { mutableLongStateOf(0L) }
    var clock by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
    LaunchedEffect(state.phase) {
        while (state.phase == RecordPhase.RECORDING || state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) {
            clock = SystemClock.elapsedRealtimeNanos()
            delay(1_000)
        }
    }
    LaunchedEffect(context, mapFailed) {
        onlineReady = !mapFailed && runCatching {
            AMapConfiguration.initializeAfterConsent(context)
            AMapConfiguration.canCreateMap(context)
        }.getOrDefault(false)
    }

    var previousSketch by remember(session) { mutableStateOf<SavedTrackSketch?>(null) }
    val sequence = state.checkpoint?.durableSequence ?: 0L
    val count = state.checkpoint?.savedPointCount ?: 0L
    val confirmed = state.savedTrackSketch?.takeIf {
        session != null && it.status == SavedTrackSketchStatus.AVAILABLE &&
            savedSketchMatchesCheckpoint(it, session, sequence, count)
    }
    val sketch = confirmed ?: session?.let { confirmedPreviewForRefresh(previousSketch, it, sequence, count) }
        ?.takeUnless { state.savedTrackSketch?.status == SavedTrackSketchStatus.UNAVAILABLE }
    SideEffect { previousSketch = sketch }
    val track = sketch?.displayTrack
    val coordinate = remember(track) { recordingMapCoordinate(track) }
    val showMap = onlineReady && !localOnly && !mapFailed

    fun currentAttachmentPoint(): Wgs84Coordinate? {
        val age = state.lastAcceptedElapsedRealtimeNanos?.let { SystemClock.elapsedRealtimeNanos() - it }
        if (state.phase != RecordPhase.RECORDING || age == null || age !in 0L..30_000_000_000L) return null
        return recordingMapCoordinate(confirmed?.displayTrack)
    }

    fun save(title: String, point: Wgs84Coordinate, capture: File? = null) {
        val target = store ?: return
        saving = true
        coroutine.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    runCatching { target.add(title, point, capture); target.read() }
                } finally {
                    capture?.delete()
                }
            }
            result.onSuccess { media = it }
            message = if (result.isSuccess) "已保存：$title" else "保存失败，请重试。"
            saving = false
        }
    }

    var pendingCapture by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSession by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingLatitude by rememberSaveable { mutableDoubleStateOf(0.0) }
    var pendingLongitude by rememberSaveable { mutableDoubleStateOf(0.0) }
    val cameraFolder = remember(context) { File(context.cacheDir, "recording-camera") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = pendingCapture?.let { File(cameraFolder, it) }
        val sameSession = pendingSession != null && pendingSession == session
        pendingCapture = null
        pendingSession = null
        if (success && sameSession && file != null && store != null) {
            save("位置照片", Wgs84Coordinate(pendingLatitude, pendingLongitude), file)
        } else {
            file?.delete()
            if (success) message = "本次记录已结束，未添加照片。"
        }
    }
    fun takePhoto() {
        if (saving || pendingCapture != null) return
        val point = currentAttachmentPoint()
        if (point == null || session == null) {
            message = "请在记录中等到有效定位后再拍摄。"
            return
        }
        var destination: File? = null
        try {
            check(cameraFolder.isDirectory || cameraFolder.mkdirs())
            val file = File.createTempFile("hike-", ".jpg", cameraFolder)
            destination = file
            pendingCapture = file.name
            pendingSession = session
            pendingLatitude = point.latitudeDeg
            pendingLongitude = point.longitudeDeg
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.gpxshare", file))
        } catch (_: Exception) {
            destination?.delete()
            pendingCapture = null
            pendingSession = null
            message = "无法打开相机。"
        }
    }

    BackHandler { settings = true }
    Column(modifier.background(Color(0xFFD5E5D9))) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (showMap) {
                val heading = rememberPhoneHeading(coordinate != null, coordinate)
                AMapSurface(track = track, locationFix = coordinate?.let { MapLocationFix(it, 0f, false) },
                    locationRequestId = followRequest, routeCameraRequestId = overviewRequest,
                    recordingPosition = coordinate?.let { RecordingMapPosition(it, heading) },
                    fullRecordingMap = true, recordingMedia = media, modifier = Modifier.fillMaxSize(),
                    onRecordingMetersPerDp = { metersPerDp = it },
                    onMapGesture = { showRecenter = true }, onFailure = { mapFailed = true })
            } else {
                sketch?.outline?.let { TrackOutlineCanvas(it, Modifier.fillMaxSize()) }
                Text("本机轨迹 · 无道路底图", Modifier.align(Alignment.TopCenter).padding(12.dp))
            }
            val showFollow = showMap && showRecenter && coordinate != null
            Column(Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = if (showFollow) 82.dp else 32.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RecordingMapTool("标注点", photo = false, enabled = !saving && session != null, onClick = {
                    val point = currentAttachmentPoint()
                    if (point == null) message = "请在记录中等到有效定位后再添加标注。"
                    else save("标注点 ${media.count { it.photo == null } + 1}", point)
                })
                RecordingMapTool("位置照片", photo = true, onClick = { gallery = true })
            }
            if (showFollow) {
                FilledTonalButton(modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 30.dp),
                    onClick = { showRecenter = false; followRequest = ++cameraClock }) { Text("跟随位置") }
            }
            if (showMap && coordinate != null && metersPerDp > 0f) {
                RecordingScaleBar(metersPerDp, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
            }
        }
        Surface(color = recordingPanelColor, contentColor = Color.White,
            shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(page.statusLabel, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 4.dp),
                    style = MaterialTheme.typography.titleMedium)
                if (session != null) RecordMetricSummary(state, recordingMetricColor, Color(0xFFDCE6DF))
                val needsFix = state.phase == RecordPhase.WAITING_FOR_FIRST_FIX
                val paused = state.phase == RecordPhase.PAUSED
                val warning = page.failureMessage ?: when {
                    needsFix -> "请在开阔处稍候，定位稳定后再出发。"
                    state.phase == RecordPhase.STOPPING -> "正在保存轨迹…"
                    recordingValidFixAgeMessage(state, clock)?.contains("当前未确认新增有效点") == true ->
                        "暂未收到新的有效定位。"
                    else -> null
                }
                warning?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if ((paused || needsFix) && page.actions.any { it.action == RecordAction.FINISH }) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        page.actions.firstOrNull { it.action == RecordAction.RESUME }?.let { resume ->
                            Button(onClick = { dispatchNormalRecordControl(RecordAction.RESUME, page.actions, onAction) }) {
                                Text(resume.label)
                            }
                        }
                        TextButton(enabled = !saving && pendingCapture == null, onClick = { finish = true },
                            colors = ButtonDefaults.textButtonColors(contentColor = recordingMetricColor)) {
                            Text(if (needsFix) "停止等待" else "结束并保存")
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(modifier = Modifier.weight(1f), onClick = { settings = true },
                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) { Text("设置") }
                    Button(modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = recordingMetricColor,
                            contentColor = recordingPanelColor, disabledContainerColor = Color.White.copy(alpha = .12f),
                            disabledContentColor = Color.White.copy(alpha = .5f)),
                        enabled = page.actions.any { it.action == RecordAction.PAUSE } && !saving,
                        onClick = { dispatchNormalRecordControl(RecordAction.PAUSE, page.actions, onAction) }) {
                        Text("暂停")
                    }
                    TextButton(modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White,
                            disabledContentColor = Color.White.copy(alpha = .5f)),
                        enabled = !saving && pendingCapture == null && state.phase == RecordPhase.RECORDING,
                        onClick = ::takePhoto) { Text("拍摄") }
                }
            }
        }
    }
    if (settings) AlertDialog(onDismissRequest = { settings = false }, title = { Text("记录设置") }, text = {
        Column {
            TextButton(onClick = {
                if (mapFailed) { mapFailed = false; localOnly = false } else localOnly = !localOnly
                settings = false
            }) { Text(if (localOnly || mapFailed) "显示在线底图" else "仅看本机轨迹") }
            if (showMap && coordinate != null) TextButton(onClick = {
                showRecenter = true; overviewRequest = ++cameraClock; settings = false
            }) { Text("查看全程") }
            page.actions.filter { it.action !in setOf(RecordAction.PAUSE, RecordAction.RESUME, RecordAction.FINISH) }
                .forEach { action -> TextButton(onClick = { settings = false; onAction(action.action) }) { Text(action.label) } }
            Text("已保存 ${count} 个轨迹点 · ${media.count { it.photo == null }} 个标注",
                style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = { settings = false }) { Text("完成") } })
    if (gallery) AlertDialog(onDismissRequest = { gallery = false }, title = { Text("位置照片") }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
            if (media.none { it.photo != null }) Text("还没有位置照片。")
            RecordingMediaEntries(media.filter { it.photo != null })
        }
    }, confirmButton = {
        TextButton(enabled = !saving && pendingCapture == null && state.phase == RecordPhase.RECORDING,
            onClick = { gallery = false; takePhoto() }) { Text("拍摄位置照片") }
    }, dismissButton = { TextButton(onClick = { gallery = false }) { Text("关闭") } })
    if (finish) AlertDialog(onDismissRequest = { finish = false }, title = {
        Text(if (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) "停止等待定位？" else "结束并保存？")
    }, text = { Text("已保存的轨迹点、标注和位置照片会保留。没有有效定位点时不会生成空活动。") },
        confirmButton = {
            TextButton(enabled = !saving && canConfirmRecordAction(state, RecordAction.FINISH), onClick = {
                finish = false
                if (canConfirmRecordAction(state, RecordAction.FINISH)) onAction(RecordAction.FINISH)
            }) { Text(if (state.phase == RecordPhase.WAITING_FOR_FIRST_FIX) "停止等待" else "结束并保存") }
        }, dismissButton = { TextButton(onClick = { finish = false }) { Text("取消") } })
}

@Composable
private fun RecordingScaleBar(metersPerDp: Float, modifier: Modifier = Modifier) {
    val span = metersPerDp * 100f
    val distance = listOf(1, 2, 5, 10, 20, 50, 100, 200, 500, 1_000, 2_000, 5_000, 10_000, 20_000)
        .lastOrNull { it <= span + .1f } ?: return
    Surface(modifier, shape = RoundedCornerShape(6.dp), color = Color.White.copy(alpha = .92f),
        contentColor = recordingPanelColor) {
        Column(Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (distance < 1_000) "$distance 米" else "${distance / 1_000} 公里",
                style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.width((distance / metersPerDp).coerceAtMost(100f).dp).height(2.dp)
                .background(recordingPanelColor))
        }
    }
}

@Composable
private fun RecordingMapTool(label: String, photo: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val ink = (if (photo) Color(0xFF243C33) else Color(0xFF167552)).copy(alpha = if (enabled) 1f else .42f)
    Surface(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(12.dp),
        color = Color.White, contentColor = ink, shadowElevation = 2.dp) {
        Column(Modifier.widthIn(min = 58.dp).heightIn(min = 55.dp).padding(horizontal = 5.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(24.dp)) {
                val u = size.width / 24f
                val stroke = Stroke(1.8f * u, cap = StrokeCap.Round)
                if (photo) {
                    drawRoundRect(ink, Offset(3*u, 7*u), Size(18*u, 13*u), CornerRadius(2*u), style = stroke)
                    drawLine(ink, Offset(8*u, 4*u), Offset(16*u, 4*u), stroke.width, StrokeCap.Round)
                    drawCircle(ink, 3.3f*u, Offset(12*u, 13.5f*u), style = stroke)
                } else {
                    drawLine(ink, Offset(11*u, 3*u), Offset(11*u, 21*u), stroke.width, StrokeCap.Round)
                    drawPath(Path().apply {
                        moveTo(4*u, 6*u); lineTo(17*u, 6*u); lineTo(21*u, 10*u)
                        lineTo(17*u, 14*u); lineTo(4*u, 14*u); close()
                    }, ink, style = stroke)
                    drawLine(ink, Offset(7*u, 21*u), Offset(15*u, 21*u), stroke.width, StrokeCap.Round)
                }
            }
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
internal fun RecordingMediaEntries(items: List<RecordingMediaItem>) {
    items.forEach { entry ->
        key(entry.id) {
            Text(entry.title, style = MaterialTheme.typography.titleSmall)
            Text(java.lang.String.format(java.util.Locale.ROOT, "%.5f°, %.5f°",
                entry.coordinate.latitudeDeg, entry.coordinate.longitudeDeg), style = MaterialTheme.typography.bodySmall)
            entry.photo?.let { file ->
                val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, file) {
                    value = withContext(Dispatchers.IO) { decodePhotoForViewing(file, maxDimension = 1024) }
                }
                bitmap?.let { Image(it, "徒步位置照片", Modifier.fillMaxWidth().heightIn(max = 220.dp),
                    contentScale = ContentScale.Fit) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun SavedRecordingMedia(activityId: String) {
    val context = LocalContext.current
    val items by produceState(emptyList<RecordingMediaItem>(), activityId) {
        value = withContext(Dispatchers.IO) { runCatching { RecordingMedia(context.filesDir, activityId).read() }.getOrDefault(emptyList()) }
    }
    if (items.isNotEmpty()) ShanjiDisclosure("徒步标注与位置照片") {
        RecordingMediaEntries(items)
    }
}
