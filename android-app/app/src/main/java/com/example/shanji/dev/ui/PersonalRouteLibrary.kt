package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.IconButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.PersonalRouteRow

internal class PersonalRouteDeletion(route: PersonalRouteRow) {
    val expected = route.copy(gpxBytes = route.gpxBytes.copyOf())
    fun isPresent(rows: List<PersonalRouteRow>): Boolean = rows.any {
        it.copy(gpxBytes = expected.gpxBytes) == expected && it.gpxBytes.contentEquals(expected.gpxBytes)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PersonalRouteLibrary(model: PersonalRouteViewModel, onOpenRecording: () -> Unit, onManageArchives: (() -> Unit)? = null, community: CommunityViewModel? = null, archiveExportEnabled: Boolean = true,
    onExportRoutes: ((List<PersonalRouteRow>) -> Boolean)? = null, onClose: () -> Unit) {
    val state = model.state
    if (state.detail != null) {
        PersonalRouteDetail(model, onOpenRecording, community)
        return
    }
    DisposableEffect(model) { onDispose { model.cancelRouteImport() } }
    var deletion by remember { mutableStateOf<PersonalRouteDeletion?>(null) }
    var backupRequest by remember { mutableStateOf<PersonalRouteBackupRequest?>(null) }
    var backupError by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = deletion == null && backupRequest == null) {
        if (model.importState.locked) model.cancelRouteImport() else onClose()
    }
    var importExpanded by rememberSaveable { mutableStateOf(false) }
    var backupMode by rememberSaveable { mutableStateOf(false) }
    val canEditRoutes = !state.busy && !state.loading && !model.importState.locked
    var confirmedWgs84 by remember { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    var sourceExpanded by remember { mutableStateOf(false) }
    var shownRouteCount by remember(state.searchQuery, state.sourceFilter, state.sort, state.onlyDuplicateFiles) {
        mutableStateOf(20)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), model::importGpx)
    val batchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model::importGpxFiles)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LibraryHeader("个人路线库", "返回首页", {
            if (model.importState.locked) model.cancelRouteImport() else onClose()
        })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { importExpanded = !importExpanded }, enabled = canEditRoutes,
                shape = MaterialTheme.shapes.small) {
                Text(if (importExpanded) "收起导入" else "导入 GPX")
            }
            if (onExportRoutes != null) OutlinedButton(onClick = { backupMode = !backupMode },
                enabled = canEditRoutes, shape = MaterialTheme.shapes.small) {
                Text(if (backupMode) "退出备份选择" else if (state.backupSelectedIds.isEmpty())
                    "备份路线" else "备份路线 · ${state.backupSelectedIds.size}")
            }
        }
        if (importExpanded || model.importState.locked) ShanjiPanel {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("仅支持 WGS84 GPX，单份不超过 1 MiB。路线用于计划和参考。", style = MaterialTheme.typography.bodySmall)
                Row {
                    Checkbox(checked = confirmedWgs84, onCheckedChange = { confirmedWgs84 = it }, enabled = !state.busy && !model.importState.locked)
                    Text("我确认 GPX 使用 WGS84 坐标，并有权使用此文件。", style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = confirmedWgs84 && !state.busy && !model.importState.locked && !state.loading, onClick = {
                        model.prepareRouteImport {
                            picker.launch(arrayOf("application/gpx+xml", "application/gpx", "application/xml", "text/xml", "application/octet-stream"))
                        }
                    }) { Text("导入 GPX 路线") }
                    OutlinedButton(enabled = confirmedWgs84 && !state.busy && !model.importState.locked && !state.loading,
                    onClick = { model.prepareRouteBatchImport {
                        batchPicker.launch(arrayOf("application/gpx+xml", "application/gpx", "application/xml", "text/xml", "application/octet-stream"))
                    } }) { Text("批量导入（最多 20 份）") }
                }
            }
        }
        val batch = model.batchImportState
        if (batch.active || batch.finished || batch.message != null) {
            ShanjiPanel {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (batch.finished) "本批导入结束" else if (batch.index == 0) "等待选择批量文件" else "批量导入：第 ${batch.index} / ${batch.total} 份")
                    Text("已保存 ${batch.savedCount} 份 · 已跳过 ${batch.skippedCount} 份。每份预览后需明确确认；取消剩余队列不会撤销已保存路线。",
                        style = MaterialTheme.typography.bodySmall)
                    batch.message?.let { Text(it) }
                    if (batch.results.isNotEmpty()) {
                        ShanjiDisclosure("逐份处理结果（${batch.results.size}）") {
                            Text("仅保留本页明细；本批完成后可查看已保存路线，进入详情或离页会清除明细。",
                                style = MaterialTheme.typography.bodySmall)
                            batch.results.forEach { result ->
                                val savedItem = result.outcome == PersonalRouteBatchOutcome.SAVED
                                Text("第 ${result.index} 份 · ${result.title ?: "名称不可读取"} · ${if (savedItem) "已保存" else "已跳过"}",
                                    style = MaterialTheme.typography.bodySmall)
                                if (savedItem) {
                                    val target = state.routes.firstOrNull { it.id == result.routeId && it.revision == result.revision }
                                    TextButton(enabled = batch.finished && !state.busy && !state.loading &&
                                        !model.importState.locked && target != null,
                                        onClick = { target?.let { model.openDetail(it.id, it.revision) } }) {
                                        Text("查看已保存路线")
                                    }
                                    if (!state.busy && !state.loading && target == null) {
                                        Text("此路线已变化或不在列表，请刷新后从路线库查看。", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                    if (batch.active && batch.awaitingNext) {
                        Button(enabled = !state.busy, onClick = model::nextBatchImport) { Text("读取下一份") }
                    } else if (batch.active && batch.index > 0 && !batch.current.busy) {
                        TextButton(enabled = !state.busy, onClick = model::skipBatchImport) { Text("跳过当前文件") }
                    }
                    if (batch.active) TextButton(onClick = model::cancelRouteImport) { Text("取消本批剩余导入") }
                }
            }
        }
        if (state.loading || state.busy) Text("正在处理路线…")
        if (model.importState.busy) Text("正在准备或保存导入…")
        model.importState.message?.let { Text(it) }
        model.importState.preview?.let { preview ->
            ShanjiPanel {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("导入预览（尚未加入路线库）", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(value = model.importState.name, onValueChange = model::editImportName,
                        label = { Text("路线名称") }, enabled = !model.importState.busy, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    Text("原始 GPX：${preview.sourcePointCount} 个点\nSHA-256：${preview.sha256}")
                    Text("预览使用这份 GPX 的坐标和海拔；确认后创建独立本机路线，不增加活动次数。",
                        style = MaterialTheme.typography.bodySmall)
                    val copies = model.importMatchingCopies()
                    if (copies.isNotEmpty()) {
                        Text("路线库已有 ${copies.size} 份完全相同的 GPX 文件。仍可确认创建独立副本，不会覆盖已有路线。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    key(preview.identity) { RouteElevationAnalysisCard(preview.analysis, preview.identity) }
                    Button(enabled = !model.importState.busy && !state.busy,
                        onClick = model::confirmRouteImport) { Text("确认加入路线库") }
                    TextButton(enabled = !model.importState.busy,
                        onClick = model::cancelRouteImport) { Text(if (model.batchImportState.active) "取消本批剩余导入" else "取消导入") }
                }
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        state.selected?.let { selected ->
            ShanjiPanel {
                Column(Modifier.padding(12.dp)) {
                    Text("下次记录参考", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    Text(selected.title, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(enabled = canEditRoutes, onClick = { model.openDetail(selected.id, selected.revision) }) { Text("查看路线") }
                        TextButton(enabled = !model.importState.locked, onClick = model::clearSelection) { Text("取消参考") }
                        TextButton(enabled = !model.importState.locked, onClick = onOpenRecording) { Text("前往记录") }
                    }
                }
            }
        }
        OutlinedTextField(value = state.searchQuery, onValueChange = model::setSearchQuery,
            label = { Text("搜索路线名称") }, singleLine = true,
            shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
            trailingIcon = if (state.searchQuery.isNotEmpty()) { {
                TextButton(onClick = { model.setSearchQuery("") }) { Text("清除") }
            } } else null)
        ShanjiPanel {
            Column(Modifier.padding(horizontal = 12.dp)) {
                ShanjiDisclosure("筛选与排序") {
                    Box {
                        OutlinedButton(onClick = { sourceExpanded = true }) { Text("来源：${state.sourceFilter.label}") }
                        DropdownMenu(expanded = sourceExpanded, onDismissRequest = { sourceExpanded = false }) {
                            PersonalRouteSourceFilter.entries.forEach { filter ->
                                DropdownMenuItem(text = { Text(filter.label) }, onClick = {
                                    model.setSourceFilter(filter)
                                    sourceExpanded = false
                                })
                            }
                        }
                    }
                    Row {
                        Checkbox(checked = state.onlyDuplicateFiles, onCheckedChange = model::setOnlyDuplicateFiles)
                        Text("仅看相同文件副本", style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.onlyDuplicateFiles) {
                        Text("按原始 GPX 字节相同识别；名称或来源可不同。搜索和来源筛选仍生效，不自动合并或删除。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.sourceFilter != PersonalRouteSourceFilter.ALL || state.onlyDuplicateFiles) {
                        TextButton(onClick = model::clearRouteFilters) { Text("清除全部筛选") }
                    }
                    Box {
                        OutlinedButton(onClick = { sortExpanded = true }) { Text("排序：${state.sort.label}") }
                        DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                            PersonalRouteSort.entries.forEach { sort ->
                                DropdownMenuItem(text = { Text(sort.label) }, onClick = {
                                    model.setSort(sort)
                                    sortExpanded = false
                                })
                            }
                        }
                    }
                }
            }
        }
        ShanjiPanel {
            Column(Modifier.padding(horizontal = 12.dp)) {
                ShanjiDisclosure("路线库管理") {
                    onManageArchives?.let { open ->
                        TextButton(onClick = open, enabled = canEditRoutes) { Text("备份／恢复个人档案") }
                    }
                    TextButton(onClick = model::refresh, enabled = canEditRoutes) { Text("刷新路线库") }
                    Text("个人档案包可备份路线库和活动参考。请保留 GPX 原件，卸载会清除本机资料。",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        // These derived values depend on route data and filters, not menu or card-window state.
        val duplicateIds = remember(state.routes) { duplicatePersonalRouteIds(state.routes) }
        val visibleRoutes = remember(state.routes, state.searchQuery, state.sourceFilter, state.sort, state.onlyDuplicateFiles) {
            state.matchingRoutes(duplicateIds)
        }
        if (!state.loading) {
            Text(if (visibleRoutes.size == state.routes.size) "已保存路线 · ${state.routes.size} 条"
                else "匹配 ${visibleRoutes.size} / ${state.routes.size} 条",
                style = MaterialTheme.typography.titleSmall)
            if (state.routes.isEmpty()) Text("还没有路线，可以导入 GPX。", style = MaterialTheme.typography.bodySmall)
            else if (visibleRoutes.isEmpty()) Text("没有匹配的路线，请调整搜索或筛选。", style = MaterialTheme.typography.bodySmall)
        }
        if (backupMode && onExportRoutes != null) ShanjiPanel {
            Column(Modifier.padding(12.dp)) {
                Text("已选 ${state.backupSelectedIds.size} 条 · 包含筛选后隐藏的选择",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = visibleRoutes.isNotEmpty() && !state.busy && !state.loading && !model.importState.locked,
                    onClick = model::selectVisibleForBackup) { Text("选择全部匹配路线备份（${visibleRoutes.size}条）") }
                if (state.backupSelectedIds.isNotEmpty()) {
                    TextButton(enabled = !state.busy && !state.loading && !model.importState.locked,
                        onClick = model::clearBackupSelection) { Text("取消全部备份选择") }
                    Button(enabled = archiveExportEnabled && !state.busy && !state.loading && !model.importState.locked,
                        onClick = {
                            val chosen = state.routes.filter { it.id in state.backupSelectedIds }
                            if (chosen.isNotEmpty()) {
                                backupError = null
                                backupRequest = PersonalRouteBackupRequest(chosen)
                            }
                        }) { Text("导出所选路线包") }
                }
                backupError?.let { message -> Text(message, color = MaterialTheme.colorScheme.error) }
            }
        }
        visibleRoutes.take(shownRouteCount).forEach { route ->
            key(route.id) {
                var menuExpanded by remember { mutableStateOf(false) }
                val isReference = state.selected?.id == route.id
                val isDuplicate = route.id in duplicateIds
                val subtitle = when {
                    isReference && isDuplicate -> "记录参考 · 相同文件副本"
                    isReference -> "已选作记录参考"
                    isDuplicate -> "相同文件副本"
                    route.sourceRouteId != null -> "社区路线"
                    else -> "本机路线"
                }
                ShanjiPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (backupMode && onExportRoutes != null) {
                            Checkbox(checked = route.id in state.backupSelectedIds,
                                enabled = canEditRoutes,
                                modifier = Modifier.semantics { contentDescription = "加入备份选择" },
                                onCheckedChange = { model.toggleBackupSelection(route.id) })
                        }
                        Box(Modifier.weight(1f)) {
                            ShanjiEntry(route.title, { model.openDetail(route.id, route.revision) },
                                icon = { ShanjiTabIcon(AppTab.MAP) }, subtitle = subtitle, enabled = canEditRoutes)
                        }
                        Box {
                            IconButton(onClick = { menuExpanded = true }, enabled = canEditRoutes,
                                modifier = Modifier.semantics { contentDescription = "路线更多操作" }) {
                                Text("⋮", style = MaterialTheme.typography.titleLarge)
                            }
                            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                DropdownMenuItem(text = { Text("选作记录参考") }, enabled = !isReference && canEditRoutes,
                                    onClick = { menuExpanded = false; model.select(route.id, route.revision) })
                                DropdownMenuItem(text = { Text("删除路线", color = MaterialTheme.colorScheme.error) },
                                    enabled = canEditRoutes,
                                    onClick = { menuExpanded = false; deletion = PersonalRouteDeletion(route) })
                            }
                        }
                    }
                }
            }
        }
        if (shownRouteCount < visibleRoutes.size) {
            TextButton(onClick = { shownRouteCount += 20 }) {
                Text("继续显示${minOf(20, visibleRoutes.size - shownRouteCount)}条路线")
            }
        }
    }
    backupRequest?.let { request ->
        val current = remember(request, state.routes) { request.isCurrent(state.routes) }
        var shown by remember(request) { mutableStateOf(20) }
        AlertDialog(onDismissRequest = { backupRequest = null }, title = { Text("备份所选 ${request.count} 条路线？") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅导出下列路线及原始GPX，不含未选路线、活动、照片、备注或活动参考快照。原GPX可能含位置和时间，请妥善保管。")
                    request.routes.take(shown).forEach { row ->
                        Text("${row.title} · 本地修订 ${row.revision}\n路线标识：${row.id}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (shown < request.count) TextButton(onClick = { shown += 20 }) { Text("继续显示20条") }
                    if (!current) Text("所选路线已变化或删除，请取消并刷新后重新确认。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton(enabled = current && archiveExportEnabled && !state.busy && !state.loading && !model.importState.locked,
                onClick = {
                    val accepted = onExportRoutes?.invoke(request.routes) == true
                    if (!accepted) backupError = "暂时无法开始备份，请等待当前任务完成后重试。"
                    backupRequest = null
                }) { Text("确认并选择保存位置") } },
            dismissButton = { TextButton(onClick = { backupRequest = null }) { Text("取消") } })
    }
    deletion?.let { target ->
        val present = remember(target, state.routes) { target.isPresent(state.routes) }
        AlertDialog(onDismissRequest = { deletion = null }, title = { Text("删除个人路线？") },
            text = { Text(if (present) "将删除“${target.expected.title}”的路线副本。已有活动和活动参考快照保留；若它是下次记录的参考，选择将取消。"
                else "路线已变化或已删除，请取消并刷新后重新确认。") },
            confirmButton = { TextButton(enabled = present && !state.busy && !model.importState.locked && !state.loading, onClick = {
                model.delete(target.expected)
                deletion = null
            }) { Text("确认删除") } },
            dismissButton = { TextButton(onClick = { deletion = null }) { Text("取消") } })
    }
}

@Composable
internal fun PersonalRouteIdentity(route: PersonalRouteRow) {
    Text("本地修订 ${route.revision}", style = MaterialTheme.typography.bodySmall)
    Text(when {
        !route.sourceRouteId.isNullOrBlank() && !route.sourceVersionId.isNullOrBlank() ->
            "社区来源：${route.sourceRouteId} · 版本 ${route.sourceVersionId}"
        route.sourceRouteId == null && route.sourceVersionId == null && route.sourceSha256 == null -> "来源：本机 GPX 导入"
        else -> "来源信息不完整"
    },
        style = MaterialTheme.typography.bodySmall)
    routeSourceContentLabel(route.sourceRouteId, route.sourceVersionId, route.sourceSha256, route.sha256)?.let {
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    Text("内容 SHA-256：${route.sha256}", style = MaterialTheme.typography.bodySmall)
}
