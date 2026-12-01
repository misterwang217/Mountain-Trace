package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone

@Composable
fun PersonalRouteDetail(model: PersonalRouteViewModel, onOpenRecording: () -> Unit, community: CommunityViewModel? = null) {
    val state = model.state
    val detail = state.detail ?: return
    val route = detail.route
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml"),
        model::routeExportDestination)
    val replacement = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), model::routeReplacementSource)
    DisposableEffect(route.id) { onDispose { model.cancelRouteExport(); model.cancelRouteReplacement() } }
    BackHandler(onBack = model::closeDetail)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LibraryHeader("路线详情", "返回路线库", model::closeDetail)
        Text(route.title, style = MaterialTheme.typography.headlineSmall,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        if (detail.loading) Text("正在读取路线…", style = MaterialTheme.typography.bodySmall)
        detail.error?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error)
            if (!detail.invalidated) TextButton(enabled = !state.busy && !detail.loading &&
                !model.replaceState.locked && !model.exportState.busy, onClick = model::retryDetail) {
                Text("重试读取")
            }
        }
        detail.preview?.let { preview ->
            key(preview.identity) {
                RouteElevationAnalysisCard(preview.analysis, preview.identity, compact = true, initialOnline = false)
            }
            Button(
                enabled = !state.busy && !state.loading && !model.replaceState.locked,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                onClick = {
                    model.select(route.id, route.revision)
                    val selected = model.state.selected
                    if (selected?.id == route.id && selected.revision == route.revision && selected.sha256 == route.sha256) {
                        onOpenRecording()
                    }
                },
            ) { Text("选作参考并前往记录") }
        }
        ShanjiPanel {
            Column(Modifier.padding(horizontal = 12.dp)) {
                ShanjiDisclosure("编辑路线名称") {
                    if (!detail.invalidated && !detail.loading) {
                        OutlinedTextField(value = detail.renameDraft ?: route.title,
                            onValueChange = model::editRouteName, label = { Text("路线名称") },
                            enabled = !detail.renaming && !state.busy && !model.replaceState.locked, singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = model::saveRouteName,
                                enabled = detail.renameDraft != null && !detail.renaming && !state.busy && !model.replaceState.locked) {
                                Text(if (detail.renaming) "正在保存…" else "保存名称")
                            }
                            if (detail.renameDraft != null) {
                                TextButton(onClick = model::cancelRouteName,
                                    enabled = !detail.renaming && !state.busy && !model.replaceState.locked && !model.exportState.busy) {
                                    Text("取消改名")
                                }
                            }
                        }
                        detail.renameError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp)
                ShanjiDisclosure("GPX 文件管理") {
                    Button(enabled = !detail.loading && !detail.invalidated && !detail.renaming &&
                        !state.busy && !model.exportState.busy && !model.replaceState.locked, onClick = {
                        model.prepareRouteExport { name ->
                            try { exporter.launch(name) } catch (_: Exception) { model.routeExportPickerFailed() }
                        }
                    }) { Text(if (model.exportState.busy) "正在导出…" else "导出原始 GPX") }
                    Text("导出保存的原始字节，可能包含原 GPX 的时间、名称和其他信息；不是隐私清理副本。",
                        style = MaterialTheme.typography.bodySmall)
                    Button(enabled = !detail.loading && !detail.invalidated && !detail.renaming && !state.busy &&
                        !model.exportState.busy && !model.replaceState.locked, onClick = {
                        model.prepareRouteReplacement { replacement.launch(arrayOf("application/gpx+xml", "application/gpx",
                            "application/xml", "text/xml", "application/octet-stream")) }
                    }) { Text("替换 GPX 文件") }
                    Text("仅选择有权使用的 WGS84 GPX（不超过 1 MiB）。确认后替换路线库副本，原选文件不改；保留名称与来源，已有活动参考快照不变。路线库不保留可恢复的旧修订，需要旧内容请先导出。",
                        style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider(thickness = 0.5.dp)
                ShanjiDisclosure("路线信息") {
                    PersonalRouteIdentity(route)
                    val savedTimeFormat = DateFormat.getDateTimeInstance()
                    Text("保存信息（${TimeZone.getDefault().id}）", style = MaterialTheme.typography.titleSmall)
                    Text("创建时间：${savedTimeFormat.format(Date(route.createdAtMs))}", style = MaterialTheme.typography.bodySmall)
                    Text("最近修改：${savedTimeFormat.format(Date(route.updatedAtMs))}", style = MaterialTheme.typography.bodySmall)
                    Text("GPX 文件大小：${route.gpxBytes.size} 字节", style = MaterialTheme.typography.bodySmall)
                    detail.preview?.let { Text("原始轨迹点：${it.sourcePointCount}", style = MaterialTheme.typography.bodySmall) }
                    if (!detail.loading && !detail.invalidated) {
                        val copies = matchingPersonalRouteCopies(state.routes, route.gpxBytes, route.id)
                        if (copies.isNotEmpty()) {
                            Text("相同文件的其他副本（${copies.size}）", style = MaterialTheme.typography.titleSmall)
                            Text("原始 GPX 字节完全相同，名称、来源与修订可不同；各副本独立保存。",
                                style = MaterialTheme.typography.bodySmall)
                            copies.forEach { copy ->
                                TextButton(enabled = !state.busy && !state.loading && !detail.renaming &&
                                    detail.renameDraft == null && !model.exportState.busy && !model.replaceState.locked,
                                    onClick = { model.openDetail(copy.id, copy.revision) }) {
                                    Text("查看：${copy.title} · 本地修订 ${copy.revision}")
                                }
                            }
                        }
                    }
                    DownloadDistributionStatus(route, community?.client)
                }
                detail.preview?.let { preview ->
                    HorizontalDivider(thickness = 0.5.dp)
                    ShanjiDisclosure("地图与海拔工具") {
                        Text("预览使用 GPX 坐标和海拔。请在实地核对位置和道路状况。",
                            style = MaterialTheme.typography.bodySmall)
                        key("tools:${preview.identity}") {
                            RouteElevationAnalysisCard(preview.analysis, "tools:${preview.identity}")
                        }
                    }
                }
            }
        }
        model.exportState.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (model.replaceState.busy) Text("正在准备或保存替换…")
        model.replaceState.message?.let { Text(it) }
        model.replaceState.proposal?.let { proposal ->
            ShanjiPanel {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("确认替换“${proposal.original.title}”？", style = MaterialTheme.typography.titleMedium)
                    Text("原修订 ${proposal.original.revision}：${proposal.originalPoints} 点\nSHA-256：${proposal.original.sha256}")
                    Text("新文件：${proposal.preview.sourcePointCount} 点\nSHA-256：${proposal.preview.sha256}")
                    val copies = matchingPersonalRouteCopies(state.routes, proposal.bytes, proposal.original.id)
                    if (copies.isNotEmpty()) {
                        Text("路线库另有 ${copies.size} 份与新文件完全相同的 GPX。确认只替换当前副本，不合并其他路线。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    key("replace:${proposal.preview.identity}") {
                        RouteElevationAnalysisCard(proposal.preview.analysis, proposal.preview.identity)
                    }
                    Button(enabled = !model.replaceState.busy, onClick = model::confirmRouteReplacement) { Text("确认保存新修订") }
                    TextButton(enabled = !model.replaceState.busy, onClick = model::cancelRouteReplacement) { Text("取消替换") }
                }
            }
        }
    }
}
