package com.example.shanji.dev.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import com.example.shanji.dev.domain.track.LocalRecordingViewport
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.domain.track.LocalNavigationProjection
import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.NavigationSnapshot
import com.example.shanji.dev.navigation.NavigationStatus

internal fun localNavigationCoordinate(snapshot: NavigationSnapshot, now: Long): Wgs84Coordinate? {
    if (snapshot.status != NavigationStatus.UNCERTAIN) return null
    val fresh = runCatching { snapshot.expireAt(now, MAP_LOCATION_MAX_AGE_NANOS) }.getOrNull() ?: return null
    if (fresh.status != NavigationStatus.UNCERTAIN) return null
    return fresh.fix?.takeIf { it.reportedAccuracyMeters?.let { accuracy -> accuracy.isFinite() && accuracy <= 20f } == true }
        ?.coordinateWgs84
}

@Composable
internal fun LocalNavigationCanvas(track: MapDisplayTrack, overlay: MapDisplayTrack?,
    snapshot: NavigationSnapshot, allowNavigation: Boolean, heightDp: Int,
    recordingViewport: LocalRecordingViewport? = null) {
    val viewport = recordingViewport
    var fitRevision by remember(viewport) { mutableStateOf(0) }
    val projection = remember(track, viewport, fitRevision) {
        if (viewport != null) viewport.update(track) else LocalNavigationProjection.from(track)
    }
    val outside = viewport != null && projection != null &&
        track.segments.any { segment -> segment.any { projection.project(it) == null } }
    val reference = remember(track, projection) { projection?.segments(track).orEmpty() }
    val navigable = allowNavigation && projection?.navigationSafe == true
    val coverage = remember(overlay, projection, navigable) {
        if (navigable && overlay != null) projection?.segments(overlay).orEmpty() else emptyList()
    }
    val coordinate = if (navigable) localNavigationCoordinate(snapshot, android.os.SystemClock.elapsedRealtimeNanos()) else null
    val position = coordinate?.let { projection?.project(it) }
    Box(Modifier.fillMaxWidth().height(heightDp.dp).background(MaterialTheme.colorScheme.surfaceVariant)
        .padding(12.dp).semantics { contentDescription = "本机轨迹图，没有道路底图；蓝色参考路线，绿色已确认经过路段" }) {
        Canvas(Modifier.fillMaxSize()) {
            val side = minOf(size.width, size.height)
            val left = (size.width - side) / 2f
            val top = (size.height - side) / 2f
            fun at(x: Double, y: Double) = Offset(left + (x * side).toFloat(), top + (y * side).toFloat())
            fun drawSegments(segments: List<List<com.example.shanji.dev.domain.track.LocalProjectedPoint>>, color: Color, width: Float) {
                segments.forEach { segment ->
                    if (segment.size == 1) drawCircle(color, 3.dp.toPx(), at(segment[0].x, segment[0].y))
                    segment.zipWithNext().forEach { (a, b) -> drawLine(color,
                        at(a.x, a.y),
                        at(b.x, b.y), width, StrokeCap.Round) }
                }
            }
            drawSegments(reference, Color(0xFF1565C0), 2.5.dp.toPx())
            drawSegments(coverage, Color(0xFF2E7D32), 5.dp.toPx())
            position?.let { point ->
                val center = at(point.x, point.y)
                drawCircle(Color.White, 8.dp.toPx(), center)
                drawCircle(Color(0xFFEF6C00), 5.dp.toPx(), center)
            }
        }
        if (viewport != null) {
            TextButton(onClick = { viewport.fit(track); fitRevision++ },
                modifier = Modifier.align(Alignment.BottomEnd)) { Text("查看全部轨迹") }
            if (outside) Text("部分已记录轨迹在图外，点“查看全部轨迹”可调整视野。")
        }
        when {
            projection == null -> Text("这条轨迹暂不能绘成本机图。")
            coordinate != null && position == null -> Text("当前位置在轨迹图范围之外。")
            allowNavigation && !navigable -> Text("这条轨迹仅供静态查看，暂不能显示定位与经过路段。")
        }
    }
}
