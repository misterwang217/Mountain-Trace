package com.example.shanji.dev.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.domain.track.MetricStatus
import java.util.Locale

/** Decorative icons; the existing navigation label supplies the accessible name. */
@Composable
internal fun ShanjiTabIcon(tab: AppTab, selected: Boolean = false) {
    val color = androidx.compose.material3.LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val w = size.width; val h = size.height; val stroke = 1.8.dp.toPx()
        when (tab) {
            AppTab.HOME -> {
                val path = Path().apply {
                    moveTo(w*.12f,h*.44f); lineTo(w*.5f,h*.12f); lineTo(w*.88f,h*.44f)
                    lineTo(w*.88f,h*.88f); lineTo(w*.61f,h*.88f); lineTo(w*.61f,h*.62f)
                    lineTo(w*.39f,h*.62f); lineTo(w*.39f,h*.88f); lineTo(w*.12f,h*.88f); close()
                }
                if (selected) drawPath(path, color)
                drawPath(path,color,style=Stroke(stroke))
            }
            AppTab.MAP -> {
                val path = Path().apply {
                    moveTo(w*.12f,h*.23f); lineTo(w*.37f,h*.12f); lineTo(w*.64f,h*.23f)
                    lineTo(w*.88f,h*.12f); lineTo(w*.88f,h*.77f); lineTo(w*.64f,h*.88f)
                    lineTo(w*.37f,h*.77f); lineTo(w*.12f,h*.88f); close()
                }
                drawPath(path,color,style=Stroke(stroke))
                drawLine(color,Offset(w*.37f,h*.12f),Offset(w*.37f,h*.77f),stroke)
                drawLine(color,Offset(w*.64f,h*.23f),Offset(w*.64f,h*.88f),stroke)
            }
            AppTab.RECORD -> {
                drawCircle(color,w*.39f,style=Stroke(stroke))
                drawCircle(color,w*.22f)
            }
            AppTab.PROFILE -> {
                drawCircle(color,w*.19f,Offset(w*.5f,h*.29f),style=Stroke(stroke))
                drawPath(Path().apply {
                    moveTo(w*.12f,h*.88f); cubicTo(w*.12f,h*.48f,w*.88f,h*.48f,w*.88f,h*.88f); close()
                },color,style=Stroke(stroke))
            }
        }
    }
}

/** Visual disclosure only: original actions and their enabled/error states remain inside. */
@Composable
internal fun ShanjiDisclosure(title: String, openRequest: Int = 0, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    var handledRequest by rememberSaveable(title) { mutableIntStateOf(0) }
    LaunchedEffect(openRequest) {
        if (openRequest != handledRequest) {
            expanded = !expanded
            handledRequest = openRequest
        }
    }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(if (expanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (expanded) Column(Modifier.fillMaxWidth().padding(bottom=12.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp), content=content)
    }
}

internal fun recordDistanceHeadline(metric: Metric?): String =
    if (metric == null || metric.status == MetricStatus.MISSING) "—"
    else if (metric.unit == "m") String.format(Locale.ROOT, "%.2f km", checkNotNull(metric.value) / 1000)
    else metricText(metric)

internal fun recordTimeHeadline(metric: Metric?): String {
    if (metric == null || metric.status == MetricStatus.MISSING) return "—"
    if (metric.unit != "s") return metricText(metric)
    val seconds = checkNotNull(metric.value).toLong()
    if (seconds < 0) return metricText(metric)
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds % 3600 / 60, seconds % 60)
}

@Composable
internal fun RecordMetricSummary(
    state: RecordUiState,
    valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    labelColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val session = state.activeSessionId ?: return
    var previous by remember(session) { mutableStateOf<SavedTrackSketch?>(null) }
    val sequence = state.checkpoint?.durableSequence ?: 0L
    val count = state.checkpoint?.savedPointCount ?: 0L
    val incoming = state.savedTrackSketch
    val confirmed = incoming?.takeIf {
        savedSketchMatchesCheckpoint(it, session, sequence, count) && it.status == SavedTrackSketchStatus.AVAILABLE
    }
    val reusable = confirmedPreviewForRefresh(previous, session, sequence, count)
    val loading = presentSavedTrackSketch(incoming,
        savedSketchMatchesCheckpoint(incoming, session, sequence, count), count).display == SavedTrackSketchDisplay.LOADING
    val visible = confirmed ?: reusable?.takeIf { loading && incoming?.status != SavedTrackSketchStatus.UNAVAILABLE }
    SideEffect { previous = visible }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RecordMetricColumn(
            if (visible?.distance?.quality == "partial") "距离 · 仅有效样本" else "距离 · 估算",
            recordDistanceHeadline(visible?.distance), Modifier.weight(1f), valueColor, labelColor,
        )
        VerticalDivider(color = labelColor.copy(alpha = .28f))
        RecordMetricColumn(
            if (visible?.totalTime?.quality == "partial") "用时 · 仅有效样本" else "用时",
            recordTimeHeadline(visible?.totalTime), Modifier.weight(1f), valueColor, labelColor,
        )
    }
}

@Composable
private fun RecordMetricColumn(label: String, value: String, modifier: Modifier,
    valueColor: androidx.compose.ui.graphics.Color, labelColor: androidx.compose.ui.graphics.Color) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold, color = valueColor)
        Text(label, style = MaterialTheme.typography.bodySmall, color = labelColor)
    }
}

@Composable
internal fun ShanjiPanel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        content = content,
    )
}

@Composable
internal fun ShanjiEntry(label: String, onClick: () -> Unit, icon: @Composable () -> Unit, badge: String? = null, subtitle: String? = null, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.primary,
            content = icon,
        )
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (badge != null) ShanjiBadge(badge)
        Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
internal fun ShanjiBadge(label: String) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
        Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onTertiaryContainer)
    }
}

@Composable
internal fun HikeIcon(modifier: Modifier = Modifier.size(22.dp)) {
    val color = androidx.compose.material3.LocalContentColor.current
    Canvas(modifier) {
        fun p(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        val width = 1.8.dp.toPx()
        fun line(x: Float, y: Float, a: Float, b: Float) =
            drawLine(color, p(x, y), p(a, b), width, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawCircle(color, size.minDimension * .09f, p(.59f, .15f))
        line(.54f, .33f, .43f, .60f)
        line(.43f, .60f, .29f, .92f)
        line(.43f, .60f, .64f, .72f)
        line(.64f, .72f, .72f, .94f)
        line(.54f, .33f, .32f, .42f)
        line(.32f, .42f, .25f, .56f)
        line(.54f, .33f, .72f, .49f)
        line(.72f, .49f, .84f, .45f)
    }
}

@Composable
internal fun LibraryHeader(title: String, backLabel: String, onBack: () -> Unit, backEnabled: Boolean = true) {
    Box(Modifier.fillMaxWidth().height(48.dp)) {
        androidx.compose.material3.IconButton(
            onClick = onBack,
            enabled = backEnabled,
            modifier = Modifier.align(Alignment.CenterStart).semantics { contentDescription = backLabel },
        ) {
            Text("‹", style = MaterialTheme.typography.headlineSmall)
        }
        Text(title, Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold)
    }
}
