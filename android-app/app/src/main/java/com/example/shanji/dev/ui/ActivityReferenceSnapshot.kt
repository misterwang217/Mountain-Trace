package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.data.PERSONAL_ROUTE_GPX_MAX_BYTES
import com.example.shanji.dev.domain.track.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Eligibility depends on the selected activity's independent bytes, never on its current route. */
internal fun referenceSnapshotPreviewIdentity(
    snapshot: ActivityRouteSnapshotRow?, selectedActivityId: String?, loaded: Boolean, failed: Boolean,
): String? {
    if (!loaded || failed || snapshot == null || snapshot.sessionId.isBlank() || snapshot.sessionId != selectedActivityId ||
        snapshot.referenceState != "referenced" || snapshot.routeId.isNullOrBlank() || snapshot.title.isNullOrBlank() ||
        snapshot.localRevision == null || snapshot.localRevision < 1 || snapshot.gpxBytes == null ||
        snapshot.gpxBytes.isEmpty() || snapshot.gpxBytes.size > PERSONAL_ROUTE_GPX_MAX_BYTES || snapshot.sha256 == null ||
        !snapshot.sha256.matches(Regex("[0-9a-f]{64}")) || sha256(snapshot.gpxBytes) != snapshot.sha256
    ) return null
    return "reference:${snapshot.sessionId}:${snapshot.localRevision}:${snapshot.sha256}"
}

internal fun referenceSnapshotLines(snapshot: ActivityRouteSnapshotRow?, loaded: Boolean, failed: Boolean): List<String> = when {
    !loaded -> listOf("正在读取参考路线…")
    failed -> listOf("参考路线读取失败，关联状态未知。")
    snapshot == null -> listOf("此活动未保存参考路线信息，关联状态未知。")
    snapshot.referenceState == "none" -> listOf("本次记录未选择参考路线。")
    snapshot.referenceState != "referenced" || snapshot.gpxBytes == null ||
        snapshot.sha256 == null || sha256(snapshot.gpxBytes) != snapshot.sha256 ->
        listOf("参考路线快照不完整或校验失败，暂不可用。")
    else -> buildList {
        add("参考路线：${snapshot.title ?: "未命名路线"}")
        add("本地修订：${snapshot.localRevision}")
        snapshot.sourceVersionId?.let { add("来源版本：$it") }
        routeSourceContentLabel(snapshot.sourceRouteId, snapshot.sourceVersionId, snapshot.sourceSha256, snapshot.sha256)
            ?.let(::add)
        add("内容 SHA-256：${snapshot.sha256}")
        add("保存的是出发时的独立副本；后续路线修改或删除不改变此记录。")
    }
}

@Composable
internal fun ActivityReferenceSnapshot(state: ImportScreenState, onRetryRead: (() -> Unit)? = null,
    exportState: PersonalRouteExportState = PersonalRouteExportState(), onExport: (() -> Unit)? = null,
    onCancelExport: (() -> Unit)? = null) {
    // Replacing a snapshot, clearing it for a new read, or switching activities unloads all old work.
    key(state.selectedId, state.referenceSnapshot, state.referenceSnapshotLoaded, state.referenceSnapshotError) {
        ActivityReferenceSnapshotContent(state, onRetryRead, exportState, onExport, onCancelExport)
    }
}

private data class ReferencePresentation(val lines: List<String>, val previewIdentity: String?)

@Composable
private fun ActivityReferenceSnapshotContent(state: ImportScreenState, onRetryRead: (() -> Unit)?,
    exportState: PersonalRouteExportState, onExport: (() -> Unit)?, onCancelExport: (() -> Unit)?) {
    val cancelExport by rememberUpdatedState(onCancelExport)
    DisposableEffect(Unit) { onDispose { cancelExport?.invoke() } }
    val snapshot = state.referenceSnapshot
    val presentation by produceState<ReferencePresentation?>(null) {
        value = withContext(Dispatchers.Default) {
            val matchesSelection = snapshot == null || snapshot.sessionId == state.selectedId
            ReferencePresentation(
                if (!matchesSelection) listOf("正在读取参考路线…") else referenceSnapshotLines(
                    snapshot, state.referenceSnapshotLoaded, state.referenceSnapshotError),
                referenceSnapshotPreviewIdentity(snapshot, state.selectedId,
                    state.referenceSnapshotLoaded, state.referenceSnapshotError),
            )
        }
    }
    Column {
        Text("出发参考路线", style = MaterialTheme.typography.titleSmall)
        (presentation?.lines ?: listOf("正在核对参考路线…")).forEach {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        if (state.referenceSnapshotLoaded && state.referenceSnapshotError && onRetryRead != null) {
            TextButton(onClick = onRetryRead) { Text("重新读取参考路线") }
        }
        val identity = presentation?.previewIdentity
        if (identity != null && snapshot != null) key(identity) {
            onExport?.let { export ->
                OutlinedButton(enabled = !state.busy && !state.loading && !exportState.busy, onClick = export) {
                    Text(if (exportState.busy) "正在准备或导出…" else "导出出发参考 GPX")
                }
                Text("导出当时保存的参考原始字节，不是本次实际记录，也不取当前路线库版本；GPX可能包含位置、时间等信息。",
                    style = MaterialTheme.typography.bodySmall)
            }
            ReferenceRoutePreview(snapshot, identity)
        }
        exportState.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private data class ReferencePreviewResult(val preview: VerifiedRoutePreview? = null, val failed: Boolean = false)

@Composable
private fun ReferenceRoutePreview(snapshot: ActivityRouteSnapshotRow, identity: String) {
    var expanded by rememberSaveable(identity) { mutableStateOf(false) }
    var retry by remember(identity) { mutableIntStateOf(0) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起参考路线" else "查看出发参考路线")
    }
    if (!expanded) return
    val result by produceState<ReferencePreviewResult?>(null, identity, retry) {
        value = null
        value = try {
            val preview = withContext(Dispatchers.Default) {
                VerifiedRoutePreviewLoader.reference(snapshot)
            }
            if (preview.identity != identity) ReferencePreviewResult(failed = true)
            else ReferencePreviewResult(preview)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReferencePreviewResult(failed = true)
        }
    }
    when {
        result == null -> Text("正在读取出发参考路线…", style = MaterialTheme.typography.bodySmall)
        result?.failed == true -> {
            Text("参考路线读取或解析失败，暂时无法预览。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { retry++ }) { Text("重试预览") }
        }
        else -> result?.preview?.let { preview ->
            Text("显示出发时保存的参考 GPX，不是本次实际记录。海拔来自该 GPX，精度未验证。",
                style = MaterialTheme.typography.bodySmall)
            key(preview.identity) { RouteElevationAnalysisCard(preview.analysis, preview.identity) }
        }
    }
}
