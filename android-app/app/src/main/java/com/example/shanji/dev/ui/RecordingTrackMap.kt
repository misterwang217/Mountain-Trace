package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.ui.map.AMapConfiguration
import com.example.shanji.dev.ui.map.AMapSurface
import com.example.shanji.dev.ui.map.MapLocationFix
import com.example.shanji.dev.ui.map.RecordingMapPosition
import com.example.shanji.dev.ui.map.recordingMapCoordinate
import com.example.shanji.dev.ui.map.rememberPhoneHeading

/** Uses the same checkpoint snapshot as the sketch; never starts a location request. */
@Composable
internal fun RecordingTrackMap(sketch: SavedTrackSketch) {
    val context = LocalContext.current
    var onlineReady by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var localOnly by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(true) }
    var requestClock by remember { mutableStateOf(0L) }
    var positionRequest by remember { mutableStateOf(0L) }
    var routeRequest by remember { mutableStateOf(0L) }
    val coordinate = remember(sketch.displayTrack) { recordingMapCoordinate(sketch.displayTrack) }
    LaunchedEffect(sketch.durableSequence, following, onlineReady && !localOnly && !failed) {
        if (following && coordinate != null) { requestClock++; positionRequest = requestClock }
    }
    LaunchedEffect(context, failed) {
        onlineReady = false
        if (!failed) {
            onlineReady = runCatching {
                AMapConfiguration.initializeAfterConsent(context)
                AMapConfiguration.canCreateMap(context)
            }.getOrDefault(false)
        }
    }
    val showOnline = onlineReady && !failed && !localOnly && sketch.displayTrack != null
    Column {
        if (showOnline) {
            val heading = rememberPhoneHeading(coordinate != null, coordinate)
            AMapSurface(track = sketch.displayTrack,
                locationFix = coordinate?.let { MapLocationFix(it, 0f, false) },
                locationRequestId = positionRequest,
                routeCameraRequestId = routeRequest,
                recordingPosition = coordinate?.let { RecordingMapPosition(it, heading) },
                onMapGesture = { following = false },
                onFailure = { failed = true },
                modifier = Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(10.dp)))
            Row {
                TextButton(onClick = {
                    following = true; requestClock++; positionRequest = requestClock
                }) { Text(if (following) "跟随中" else "跟随位置") }
                TextButton(onClick = {
                    following = false; requestClock++; routeRequest = requestClock
                }) { Text("查看全程") }
            }
        } else {
            sketch.outline?.let { TrackOutlineCanvas(it) }
            Text(when {
                failed -> "在线地图暂不可用，当前显示本机轨迹。"
                localOnly -> "本机轨迹 · 无道路底图"
                !onlineReady -> "本机轨迹 · 可在地图页启用在线底图"
                else -> "当前分段使用本机轨迹图。"
            }, style = MaterialTheme.typography.bodySmall)
        }
        if (failed) TextButton(onClick = { failed = false; localOnly = false }) { Text("重试在线底图") }
        else if (onlineReady && sketch.displayTrack != null) {
            TextButton(onClick = { localOnly = !localOnly }) {
                Text(if (localOnly) "显示在线底图" else "仅看本机轨迹")
            }
        }
    }
}

