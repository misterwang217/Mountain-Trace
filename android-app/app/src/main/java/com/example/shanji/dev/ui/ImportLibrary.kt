package com.example.shanji.dev.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.result.PickVisualMediaRequest
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.data.PersonalArchiveRestorePreview
import com.example.shanji.dev.domain.track.Metric
import com.example.shanji.dev.domain.track.MetricStatus
import com.example.shanji.dev.domain.track.BAROMETRIC_ELEVATION_FLAG
import com.example.shanji.dev.domain.track.PRESSURE_FALLBACK_FLAG
import java.util.Locale
import java.time.YearMonth
import com.example.shanji.dev.data.activityMonth

@Composable
fun ImportLibrary(
    model: ImportViewModel,
    recentOnly: Boolean = false,
    onChangeHistory: (() -> Unit)? = null,
    onSaveRoute: (() -> Unit)? = null,
    canSaveRoute: Boolean = false,
    routeFeedback: String? = null,
    onOpenRoutes: (() -> Unit)? = null,
) {
    val state = model.state
    var coverActivityId by rememberSaveable { mutableStateOf<String?>(null) }
    coverActivityId?.let { id ->
        if (state.selectedId == null && state.activities.any { it.activity.id == id }) {
            key(id) { ActivityCoverEditor(id, model, onClose = { coverActivityId = null }) }
        }
    }
    var deletion by remember { mutableStateOf<ActivityDeletionTarget?>(null) }
    deletion?.let { target ->
        ActivityDeletionDialog(target, state.busy || state.loading,
            deletionTargetMatches(target, state.selectedId, state.activities),
            onConfirm = { model.deleteActivity(target, model.state.selectedId); deletion = null },
            onCancel = { deletion = null })
    }
    var confirmed by rememberSaveable { mutableStateOf(false) }
    var importExpanded by rememberSaveable { mutableStateOf(false) }
    var visibleCount by rememberSaveable { mutableIntStateOf(20) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sourceFilterName by rememberSaveable { mutableStateOf(ActivitySourceFilter.ALL.name) }
    var selectedMonthText by rememberSaveable { mutableStateOf("") }
    var selectedYearText by rememberSaveable { mutableStateOf("") }
    var rangeStartText by rememberSaveable { mutableStateOf("") }
    var rangeEndText by rememberSaveable { mutableStateOf("") }
    var rangeDialogVisible by rememberSaveable { mutableStateOf(false) }
    val dateRange = runCatching { parseHistoryDateRange(rangeStartText, rangeEndText) }.getOrDefault(HistoryDateRange())
    fun clearDateRange() { rangeStartText = ""; rangeEndText = "" }
    var yearMenuExpanded by remember { mutableStateOf(false) }
    var monthMenuExpanded by remember { mutableStateOf(false) }
    var historySortName by rememberSaveable { mutableStateOf(ActivityHistorySort.DEFAULT.name) }
    var historySortExpanded by remember { mutableStateOf(false) }
    val currentMonth = YearMonth.now()
    val selectedMonth = runCatching { YearMonth.parse(selectedMonthText) }.getOrNull()
    val selectedYear = selectedYearText.toIntOrNull()
    var originalGpxActivityId by rememberSaveable { mutableStateOf<String?>(null) }
    val originalGpxSavePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri ->
        val id = originalGpxActivityId
        originalGpxActivityId = null
        model.saveOriginalGpx(id, uri)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) model.pickerCancelled() else model.import(uri, confirmed)
    }
    val archivePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        model.personalArchiveDestinationPicked(uri)
    }
    val archiveRestorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) model.personalArchiveRestorePickerCancelled() else model.preparePersonalArchiveRestore(uri)
    }
    var launchedArchiveRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.pendingArchiveRequestId, state.pendingArchiveDisplayName) {
        val requestId = state.pendingArchiveRequestId
        if (requestId != null && requestId != launchedArchiveRequestId) {
            launchedArchiveRequestId = requestId
            try {
                archivePicker.launch(state.pendingArchiveDisplayName ?: "shanji-personal.zip")
            } catch (_: Exception) {
                model.personalArchivePickerFailed()
            }
        }
    }
    val referencePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml"),
        model::referenceExportDestination)
    val selected = state.activities.firstOrNull { it.activity.id == state.selectedId }
    if (selected == null) {
        if (recentOnly) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("最近活动", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (onChangeHistory != null) TextButton(onClick = onChangeHistory) { Text("查看全部 ›") }
            }
        } else {
            if (onChangeHistory != null) LibraryHeader("活动与档案", "返回首页", onChangeHistory)
            else Text("活动与档案", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Button(onClick = { importExpanded = !importExpanded }, shape = MaterialTheme.shapes.small) {
                Text(if (importExpanded) "收起导入" else "导入 GPX")
            }
        }
        if (!recentOnly && importExpanded) ShanjiPanel(Modifier.padding(vertical = 6.dp)) {
        Column(Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("仅导入你有权使用的 GPX 1.1 文件；原件复制到本机，不上传。卸载应用会清除本机档案。个人档案包可在本机校验后追加恢复。")
    Row {
        Checkbox(checked = confirmed, onCheckedChange = { confirmed = it }, enabled = !state.busy)
        Text("我确认文件使用 WGS84 坐标（不是 GCJ-02 或来源不明的轨迹）", modifier = Modifier.padding(top = 10.dp))
    }
    Button(enabled = confirmed && !state.busy && !state.loading, onClick = {
        try { picker.launch(arrayOf("*/*")) } catch (_: Exception) { model.pickerFailed() }
    }) { Text("选择并导入 GPX") }
    Text("最多 20 MiB / 25 万点。缺少源日期时，按导入日期分组并明确标注。", style = MaterialTheme.typography.bodySmall)
        } }
    }
    if (state.busy || state.loading) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(state.progress)
        if (state.cancellable) TextButton(onClick = model::cancel) { Text("取消导入") }
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    state.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    state.recoveryWarning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (state.archiveExportCleanupPending) {
        TextButton(enabled = !state.busy && !state.loading, onClick = model::retryPersonalArchiveCleanup) {
            Text("重试清理导出临时文件")
        }
    }
    if (state.archiveRestoreCleanupPending) {
        TextButton(enabled = !state.busy && !state.loading, onClick = model::cancelPersonalArchiveRestore) {
            Text("重试清理恢复临时文件")
        }
    }

    if (selected != null) {
        var draft by rememberSaveable(selected.activity.id, stateSaver = activityEditDraftSaver(
            selected.activity.id, selected.activity.title.orEmpty(), selected.activity.notes.orEmpty(),
        )) { mutableStateOf(ActivityEditDraft(selected.activity.title.orEmpty(), selected.activity.notes.orEmpty(),
            selected.activity.title.orEmpty(), selected.activity.notes.orEmpty())) }
        var confirmLeave by rememberSaveable(selected.activity.id) { mutableStateOf(false) }
        LaunchedEffect(selected.activity.title, selected.activity.notes) {
            draft = draft.reconcile(selected.activity.title.orEmpty(), selected.activity.notes.orEmpty())
        }
        val requestReturn = {
            if (activityDetailCanReturn(state.busy, state.loading)) {
                if (draft.hasChanges) confirmLeave = true else model.select(null)
            }
        }
        BackHandler { requestReturn() }
        var menuExpanded by remember(selected.activity.id) { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth().height(48.dp)) {
            TextButton(enabled = activityDetailCanReturn(state.busy, state.loading), onClick = requestReturn,
                modifier = Modifier.align(Alignment.CenterStart).semantics { contentDescription = "返回活动列表" }) {
                Text("‹", style = MaterialTheme.typography.headlineSmall)
            }
            Text("活动详情", style = MaterialTheme.typography.titleMedium, modifier = Modifier.align(Alignment.Center))
            Box(Modifier.align(Alignment.CenterEnd)) {
                IconButton(onClick = { menuExpanded = true }, enabled = !state.busy && !state.loading,
                    modifier = Modifier.semantics { contentDescription = "活动更多操作" }) {
                    Text("⋮", style = MaterialTheme.typography.titleLarge)
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(text = { Text("删除活动", color = MaterialTheme.colorScheme.error) },
                        onClick = { menuExpanded = false; deletion = deletionTarget(selected) })
                }
            }
        }
        if (confirmLeave) AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("还有未保存的修改") },
            text = { Text("标题或备注尚未保存。返回列表会放弃这些修改，已保存的内容不会被删除。") },
            confirmButton = { TextButton(enabled = !state.busy && !state.loading, onClick = {
                confirmLeave = false
                model.select(null)
            }) { Text("放弃修改并返回") } },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("继续编辑") } },
        )
        ActivityDetail(
            item = selected,
            draft = draft,
            onTitleChanged = { draft = draft.copy(title = it) },
            onNotesChanged = { draft = draft.copy(notes = it) },
            onDiscardDraft = { draft = draft.discard() },
            onSaveRoute = onSaveRoute,
            canSaveRoute = canSaveRoute,
            routeFeedback = routeFeedback,
            onOpenRoutes = onOpenRoutes,
            referenceContent = {
                ShanjiDisclosure("出发参考信息") { ActivityReferenceSnapshot(state,
                    onRetryRead = { model.select(selected.activity.id) },
                    exportState = model.referenceExportState,
                    onExport = { model.prepareReferenceExport { name ->
                        try { referencePicker.launch(name) } catch (_: Exception) { model.referenceExportPickerFailed() }
                    } }, onCancelExport = model::cancelReferenceExport) }
            },
            editMessage = state.message,
            editError = state.error,
            busy = state.busy || state.loading,
            photos = state.photoPreviews,
            loadingPhotos = state.loadingPhotos,
            photoLoadFailed = state.photoLoadFailed,
            photoCaptionSavedId = state.photoCaptionSavedId,
            checkingGpxShare = state.checkingGpxShare,
            gpxShareIntent = state.gpxShareIntent,
            trackPreviewLoading = state.trackPreviewLoading,
            trackPreviewLoaded = state.trackPreviewLoaded,
            trackOutline = state.trackOutline,
            elevationAnalysis = state.routeElevationAnalysis,
            elevationAnalysisMessage = state.elevationAnalysisMessage,
            trackPreviewMessage = state.trackPreviewMessage,
            onSaveTitle = { title -> model.saveTitle(selected.activity.id, selected.activity.revision, title) },
            onSaveNotes = { notes -> model.saveNotes(selected.activity.id, selected.activity.revision, notes) },
            onAttachPhoto = { uri -> model.attachPhoto(selected.activity.id, uri) },
            onReloadPhotos = { model.select(selected.activity.id) },
            onSavePhotoCaption = { photoId, expected, caption -> model.savePhotoCaption(selected.activity.id, photoId, expected, caption) },
            onBeginPhotoCaptionEdit = model::beginPhotoCaptionEdit,
            onMovePhoto = { photoId, direction -> model.movePhoto(selected.activity.id, photoId, direction) },
            onDeletePhoto = model::deletePhoto,
            onReloadTrack = { model.select(selected.activity.id) },
            onSaveOriginalGpx = {
                originalGpxActivityId = selected.activity.id
                try { originalGpxSavePicker.launch(originalGpxDisplayName(selected.activity.title,
                    selected.asset.originalName, selected.activity.dateLocal)) } catch (_: Exception) {
                    originalGpxActivityId = null
                    model.originalGpxPickerFailed()
                }
            },
        )
    } else {
        val sourceFilter = ActivitySourceFilter.entries.firstOrNull { it.name == sourceFilterName } ?: ActivitySourceFilter.ALL
        val historySort = ActivityHistorySort.entries.firstOrNull { it.name == historySortName } ?: ActivityHistorySort.DEFAULT
        val matchedActivities = if (recentOnly) state.activities else filterActivities(state.activities, searchQuery, sourceFilter, selectedMonth, selectedYear, dateRange)
        val filteredActivities = if (recentOnly) matchedActivities else sortActivities(matchedActivities, historySort)
        val emptyMessage = historyEmptyMessage(state.activities.size, filteredActivities.size)
        if (!recentOnly) ShanjiPanel(Modifier.padding(vertical = 6.dp)) {
        Column(Modifier.padding(horizontal = 12.dp)) { ShanjiDisclosure("搜索与筛选") {
        if (state.activities.isNotEmpty()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it; visibleCount = 20 },
                label = { Text("搜索标题、原文件名或备注") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) TextButton(onClick = { searchQuery = ""; visibleCount = 20 }) { Text("清除") }
                },
            )
        }
        Text(activityCountSummary(filteredActivities.size, state.activities.size),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!state.loading && state.error == null && state.activities.isEmpty()) Text(emptyMessage.orEmpty())
        ShanjiDisclosure("筛选与排序") {
        Text("已保存 ${state.activities.size} 项活动", style = MaterialTheme.typography.titleMedium)
        if (state.activities.isNotEmpty()) {
            Box {
                OutlinedButton(onClick = { yearMenuExpanded = true }) {
                    Text(selectedYear?.let { "$it 年活动" } ?: "全部年份")
                }
                DropdownMenu(expanded = yearMenuExpanded, onDismissRequest = { yearMenuExpanded = false }) {
                    DropdownMenuItem(text = { Text("全部年份") }, onClick = {
                        selectedYearText = ""; selectedMonthText = ""; clearDateRange(); yearMenuExpanded = false; visibleCount = 20
                    })
                    (state.activities.mapNotNull { activityMonth(it.activity.dateLocal)?.year } + currentMonth.year)
                        .distinct().sortedDescending().forEach { year ->
                            DropdownMenuItem(text = { Text("$year 年") }, onClick = {
                                selectedYearText = year.toString(); selectedMonthText = ""; clearDateRange()
                                yearMenuExpanded = false; visibleCount = 20
                            })
                        }
                }
            }
            Box {
                OutlinedButton(onClick = { monthMenuExpanded = true }) {
                    Text(selectedMonth?.let { "$it 月份活动" } ?: "全部月份")
                }
                DropdownMenu(expanded = monthMenuExpanded, onDismissRequest = { monthMenuExpanded = false }) {
                    DropdownMenuItem(text = { Text("全部月份") }, onClick = {
                        selectedMonthText = ""; clearDateRange(); monthMenuExpanded = false; visibleCount = 20
                    })
                    (state.activities.mapNotNull { activityMonth(it.activity.dateLocal) } + currentMonth)
                        .filter { selectedYear == null || it.year == selectedYear }
                        .distinct().sortedDescending().forEach { month ->
                            DropdownMenuItem(text = { Text(if (month == currentMonth) "$month（本月）" else month.toString()) }, onClick = {
                                selectedMonthText = month.toString(); clearDateRange(); monthMenuExpanded = false; visibleCount = 20
                            })
                        }
                }
            }
            OutlinedButton(onClick = { rangeDialogVisible = true }) {
                Text(if (dateRange.active) "日期范围：${dateRange.start ?: "不限"} 至 ${dateRange.end ?: "不限"}" else "自选日期范围")
            }
            if (rangeDialogVisible) HistoryDateRangeDialog(rangeStartText, rangeEndText, onApply = { range ->
                rangeStartText = range.start?.toString().orEmpty(); rangeEndText = range.end?.toString().orEmpty()
                selectedYearText = ""; selectedMonthText = ""; visibleCount = 20; rangeDialogVisible = false
            }, onClose = { rangeDialogVisible = false })
            MonthlyOverviewCard(state)
        }
        if (state.activities.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActivitySourceFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = sourceFilter == filter,
                        onClick = { sourceFilterName = filter.name; visibleCount = 20 },
                        label = { Text(filter.label) },
                    )
                }
            }
            Text(activityCountSummary(filteredActivities.size, state.activities.size), style = MaterialTheme.typography.bodySmall)
            if (searchQuery.isNotBlank() || sourceFilter != ActivitySourceFilter.ALL || selectedMonth != null || selectedYear != null || dateRange.active) {
                val period = when {
                    dateRange.active -> "${dateRange.start ?: "不限"} 至 ${dateRange.end ?: "不限"}（含起止当天）"
                    selectedMonth != null -> selectedMonth.toString()
                    selectedYear != null -> "$selectedYear 年"
                    else -> "全部日期"
                }
                HistorySelectionOverviewCard(state, matchedActivities, period, sourceFilter.label, searchQuery.isNotBlank())
            }
            Box {
                OutlinedButton(onClick = { historySortExpanded = true }) { Text("排序：${historySort.label}") }
                DropdownMenu(expanded = historySortExpanded, onDismissRequest = { historySortExpanded = false }) {
                    ActivityHistorySort.entries.forEach { sort ->
                        DropdownMenuItem(text = { Text(sort.label) }, onClick = {
                            historySortName = sort.name; historySortExpanded = false; visibleCount = 20
                        })
                    }
                }
            }
            Text("排序仅使用已保存的日期或统计摘要；未知及不可用指标排后，默认顺序保持本机档案顺序。", style = MaterialTheme.typography.bodySmall)
            if (searchQuery.isNotEmpty() || sourceFilter != ActivitySourceFilter.ALL || selectedMonth != null || selectedYear != null || dateRange.active || historySort != ActivityHistorySort.DEFAULT) {
                TextButton(onClick = {
                    searchQuery = ""; sourceFilterName = ActivitySourceFilter.ALL.name; selectedMonthText = ""
                    selectedYearText = ""; clearDateRange()
                    historySortName = ActivityHistorySort.DEFAULT.name; visibleCount = 20
                }) { Text("重置浏览条件") }
            }
            if (filteredActivities.isNotEmpty()) Text("已显示 ${minOf(visibleCount, filteredActivities.size)} / ${filteredActivities.size} 项", style = MaterialTheme.typography.bodySmall)
        }
        }
        }
        } }
        if (!recentOnly) ShanjiPanel(Modifier.padding(vertical = 6.dp)) {
        Column(Modifier.padding(horizontal = 12.dp)) { ShanjiDisclosure("概览与档案备份") {
    TextButton(enabled = !state.busy && !state.loading, onClick = model::refresh) { Text("重新检查本地档案") }

        MonthlyOverviewCard(state, currentMonth)
        Text(PERSONAL_ARCHIVE_EXPORT_DISCLAIMER, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            enabled = !state.busy && !state.loading && !state.archiveRestoreCleanupPending,
            onClick = { try { archiveRestorePicker.launch(arrayOf("application/zip")) } catch (_: Exception) {
                model.archiveRestorePickerFailed()
            } },
        ) { Text("从档案包恢复") }
        OutlinedButton(
            enabled = !state.busy && !state.loading && !state.archiveExportCleanupPending,
            onClick = model::preparePersonalArchive,
        ) { Text("导出完整个人档案包") }
        Text("仅需备份个人路线时，可导出路线库档案包；不包含活动、活动参考快照、照片或备注。路线内保存的原始 GPX 仍可能含精确位置、时间等信息，并非隐私清理副本。两种档案包均可用上方恢复入口追加恢复。",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            enabled = !state.busy && !state.loading && !state.archiveExportCleanupPending,
            onClick = model::prepareRouteLibraryArchive,
        ) { Text("仅导出个人路线库") }
        }
        } }
        if (recentOnly && !state.loading && state.error == null && state.activities.isEmpty()) {
            Text(emptyMessage.orEmpty(), style = MaterialTheme.typography.bodySmall)
        }
        if (!recentOnly && state.activities.isNotEmpty() && filteredActivities.isEmpty()) {
            Text(emptyMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { searchQuery = ""; sourceFilterName = ActivitySourceFilter.ALL.name; selectedMonthText = ""; selectedYearText = ""; clearDateRange(); visibleCount = 20 }) {
                Text("清除搜索和筛选")
            }
        }
        filteredActivities.take(if (recentOnly) 2 else visibleCount).forEach { item -> key(item.activity.id) {
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                onClick = { model.select(item.activity.id) }) {
                Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val cover by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
                        null, item.activity.id, item.activity.revision, state.coverRevisions[item.activity.id],
                    ) {
                        value = model.recentActivityThumbnail(item.activity.id)
                    }
                    Box(Modifier.width(88.dp).aspectRatio(ACTIVITY_COVER_ASPECT).clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !state.busy && !state.loading, role = Role.Button) {
                            coverActivityId = item.activity.id
                        }.semantics { contentDescription = "编辑活动封面" }) {
                        ActivityCoverImage(cover, Modifier.matchParentSize())
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(activityDisplayName(item.activity.title, item.activity.origin, item.asset.originalName), fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${activityUiMetric(item.summary.metrics.getValue("distance"), "distance")} · ${activityUiMetric(item.summary.metrics.getValue("total_time"), "time")}",
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    var actionsExpanded by remember(item.activity.id) { mutableStateOf(false) }
                    Box {
                        IconButton(enabled = !state.busy && !state.loading, onClick = { actionsExpanded = true },
                            modifier = Modifier.semantics { contentDescription = "活动更多操作" }) { Text("⋮") }
                        DropdownMenu(expanded = actionsExpanded, onDismissRequest = { actionsExpanded = false }) {
                            DropdownMenuItem(text = { Text("删除轨迹", color = MaterialTheme.colorScheme.error) }, onClick = {
                                actionsExpanded = false
                                model.select(item.activity.id)
                                deletion = deletionTarget(item)
                            })
                        }
                    }
                }
            }
        } }
        if (!recentOnly && filteredActivities.size > visibleCount) TextButton(onClick = { visibleCount += 20 }) { Text("显示更多（剩余 ${filteredActivities.size - visibleCount} 项）") }

    }
    state.archiveRestorePreview?.let { preview ->
        PersonalArchiveRestoreConfirmation(
            preview = preview,
            enabled = canConfirmPersonalArchiveRestore(state, preview),
            onConfirm = { model.commitPersonalArchiveRestore(preview) },
            onCancel = model::cancelPersonalArchiveRestore,
        )
    }
    state.duplicateCandidate?.let { candidate ->
        val enabled = !state.busy && !state.loading
        AlertDialog(
            onDismissRequest = { if (enabled) {
                if (state.duplicateSaveConfirmed) model.returnToDuplicateChoices() else model.cancelDuplicateImport()
            } },
            title = { Text(if (state.duplicateSaveConfirmed) "确认另存为新活动？" else "这份 GPX 已存在") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(activityDisplayName(candidate.activity.title, candidate.activity.origin, candidate.asset.originalName))
                    Text(dateLabel(candidate))
                    Text("本机原件：${assetStateLabel(candidate.asset.state)}")
                    if (state.duplicateSaveConfirmed) {
                        Text("另存会新增一项独立活动，复用已校验的轨迹及摘要；两项活动都会计入活动次数、距离等统计。不会覆盖已有活动，也不会复制已有标题、备注或照片。")
                    } else {
                        Text("检测重复时没有新增活动。可打开已有活动、取消，或另存为另一项活动。另存前会再次校验本机原件。")
                        if (candidate.asset.state != "ready") Text("本机原件当前不可用，不能安全另存；已有活动历史仍保留。")
                    }
                    if (state.busy) Text(state.progress)
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                if (state.duplicateSaveConfirmed) {
                    TextButton(enabled = duplicateSaveCanStart(candidate.asset.state == "ready", state.busy,
                        state.loading, state.duplicateSaveConfirmed), onClick = model::saveDuplicateAsNew) { Text("确认另存新活动") }
                } else {
                    TextButton(enabled = enabled, onClick = model::openDuplicateActivity) { Text("打开已有活动") }
                }
            },
            dismissButton = {
                Column {
                    if (!state.duplicateSaveConfirmed) TextButton(enabled = enabled && candidate.asset.state == "ready",
                        onClick = model::requestDuplicateSaveConfirmation) { Text("另存为新活动…") }
                    TextButton(enabled = enabled, onClick = {
                        if (state.duplicateSaveConfirmed) model.returnToDuplicateChoices() else model.cancelDuplicateImport()
                    }) { Text(if (state.duplicateSaveConfirmed) "返回选择" else "取消导入") }
                }
            },
        )
    }
}

@Composable
private fun PersonalArchiveRestoreConfirmation(
    preview: PersonalArchiveRestorePreview,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    var visibleRoutes by remember(preview.restoreId) { mutableIntStateOf(20) }
    AlertDialog(
        onDismissRequest = { if (enabled) onCancel() },
        title = { Text("确认恢复个人档案") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(personalArchiveRestorePreviewMessage(preview))
                if (preview.routeDecisions.isNotEmpty()) {
                    Text("路线处理明细", style = MaterialTheme.typography.titleSmall)
                    Text("按已校验的档案包列出；冲突路线将跳过，保留本机资料。", style = MaterialTheme.typography.bodySmall)
                    preview.routeDecisions.take(visibleRoutes).forEach { decision ->
                        HorizontalDivider()
                        Text(archiveRouteRestoreDecisionText(decision), style = MaterialTheme.typography.bodySmall)
                    }
                    Text("已显示 ${minOf(visibleRoutes, preview.routeDecisions.size)} / ${preview.routeDecisions.size} 条")
                    if (visibleRoutes < preview.routeDecisions.size) {
                        TextButton(onClick = { visibleRoutes += 20 }) { Text("继续显示20条") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = enabled, onClick = onConfirm) { Text("确认添加") }
        },
        dismissButton = {
            TextButton(enabled = enabled, onClick = onCancel) { Text("取消") }
        },
    )
}

internal const val PERSONAL_ARCHIVE_EXPORT_DISCLAIMER =
    "档案包包含个人徒步轨迹与照片、个人路线库及已完成活动的参考快照，请妥善保管。未完成记录不包含在档案包内。恢复会追加档案包中的活动、照片与路线，不覆盖已有活动和路线；确认前会完整校验并显示新增、跳过和复用数量。"

internal fun activityDetailCanReturn(busy: Boolean, loading: Boolean): Boolean = !busy && !loading

internal fun personalArchiveRestorePreviewMessage(preview: PersonalArchiveRestorePreview): String = buildString {
    append("档案包共 ${preview.activityCount} 项活动。确认后将新增 ${preview.activitiesToAdd} 项活动和 ${preview.photosToAdd} 张照片；跳过已存在 ${preview.existingActivities} 项及冲突 ${preview.conflictingActivities} 项，复用 ${preview.reusedTracks} 条轨迹。现有活动不会被覆盖。")
    if (preview.routeCount > 0 || preview.referenceSnapshotsToAdd > 0) {
        append(" 路线共 ${preview.routeCount} 条：新增 ${preview.routesToAdd} 条，已存在 ${preview.existingRoutes} 条，冲突 ${preview.conflictingRoutes} 条；新增 ${preview.referenceSnapshotsToAdd} 份活动参考快照。已有路线不覆盖，已有活动不回填参考。")
    }
}

@Composable
private fun ActivityDetail(
    item: SavedActivity,
    draft: ActivityEditDraft,
    onTitleChanged: (String) -> Unit,
    onNotesChanged: (String) -> Unit,
    onDiscardDraft: () -> Unit,
    onSaveRoute: (() -> Unit)?,
    canSaveRoute: Boolean,
    routeFeedback: String?,
    onOpenRoutes: (() -> Unit)?,
    referenceContent: @Composable () -> Unit,
    editMessage: String?,
    editError: String?,
    busy: Boolean,
    photos: List<ActivityPhotoPreview>,
    loadingPhotos: Boolean,
    photoLoadFailed: Boolean,
    photoCaptionSavedId: String?,
    checkingGpxShare: Boolean,
    gpxShareIntent: Intent?,
    trackPreviewLoading: Boolean,
    trackPreviewLoaded: Boolean,
    trackOutline: com.example.shanji.dev.domain.track.TrackOutline?,
    elevationAnalysis: com.example.shanji.dev.domain.track.RouteElevationAnalysis?,
    elevationAnalysisMessage: String?,
    trackPreviewMessage: String?,
    onSaveTitle: (String) -> Unit,
    onSaveNotes: (String) -> Unit,
    onAttachPhoto: (android.net.Uri) -> Unit,
    onReloadPhotos: () -> Unit,
    onSavePhotoCaption: (String, String?, String) -> Unit,
    onBeginPhotoCaptionEdit: () -> Unit,
    onMovePhoto: (String, Int) -> Unit,
    onDeletePhoto: (PhotoDeletionTarget) -> Unit,
    onReloadTrack: () -> Unit,
    onSaveOriginalGpx: () -> Unit,
) {
    // Keep the same route's selection and viewports through temporary preview/photo reloads.
    val elevationStateHolder = rememberSaveableStateHolder()
    val title = draft.title
    val notes = draft.notes
    var shareFailed by rememberSaveable(item.activity.id) { mutableStateOf(false) }
    var deletingPhoto by remember(item.activity.id) { mutableStateOf<PhotoDeletionTarget?>(null) }
    var viewingPhotoId by rememberSaveable(item.activity.id) { mutableStateOf<String?>(null) }
    var editingPhotoId by rememberSaveable(item.activity.id) { mutableStateOf<String?>(null) }
    var editingPhotoCaption by rememberSaveable(item.activity.id) { mutableStateOf<String?>(null) }
    var showingSummary by rememberSaveable(item.activity.id) { mutableStateOf(false) }
    var titleInputRejected by rememberSaveable(item.activity.id) { mutableStateOf(false) }
    var notesInputRejected by rememberSaveable(item.activity.id) { mutableStateOf(false) }
    val context = LocalContext.current
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onAttachPhoto(uri)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(activityDisplayName(item.activity.title, item.activity.origin, item.asset.originalName), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            val displayDate = remember(item.activity.dateLocal) {
                runCatching { java.time.LocalDate.parse(item.activity.dateLocal) }.getOrNull()
                    ?.let { "${it.monthValue}月${it.dayOfMonth}日" } ?: item.activity.dateLocal
            }
            Text("$displayDate · 徒步", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.asset.state != "ready") Text(assetStateLabel(item.asset.state), color = MaterialTheme.colorScheme.error)
            when {
                item.asset.state != "ready" -> Text("原 GPX 当前不可用；活动与统计摘要仍保留。")
                trackPreviewLoading -> Text("正在校验本机原 GPX 并生成轮廓…", style = MaterialTheme.typography.bodySmall)
                trackPreviewLoaded && trackOutline != null -> {
                    if (elevationAnalysis != null) {
                        val elevationIdentity = item.activity.id + ":" + item.asset.sha256
                        elevationStateHolder.SaveableStateProvider(elevationIdentity) {
                            RouteElevationAnalysisCard(elevationAnalysis, elevationIdentity, compact = true,
                                summaryContent = { ActivityDetailMetrics(item, elevationAnalysis) })
                        }
                    } else {
                        if (trackOutline.sourcePointCount > 0) TrackOutlineCanvas(trackOutline)
                        ActivityDetailMetrics(item, null)
                        trackOutline.elevationProfile?.let { ElevationProfileCard(it) }
                        elevationAnalysisMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }

                }
                trackPreviewMessage != null -> {
                    Text(trackPreviewMessage, color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !busy, onClick = onReloadTrack) { Text("重新读取轨迹") }
                }
                else -> Text("轨迹轮廓尚未读取。", style = MaterialTheme.typography.bodySmall)
            }
            if (elevationAnalysis == null && trackOutline == null) ActivityDetailMetrics(item, null)
            ShanjiPanel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(modifier = Modifier.weight(1f),
                        enabled = originalGpxShareEnabled(item.asset.state, busy, checkingGpxShare, gpxShareIntent != null),
                        onClick = onSaveOriginalGpx) { Text("↑  导出 GPX") }
                    if (onSaveRoute != null) {
                        Box(Modifier.width(1.dp).height(22.dp).background(MaterialTheme.colorScheme.outlineVariant))
                        TextButton(modifier = Modifier.weight(1f), enabled = canSaveRoute && !busy,
                            onClick = onSaveRoute) { Text("存为路线") }
                    }
                }
            }
            routeFeedback?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            ShanjiPanel { Column(Modifier.padding(horizontal = 10.dp)) {
            ShanjiDisclosure("照片与笔记") {
            OutlinedTextField(
                value = title,
                onValueChange = {
                    titleInputRejected = it.length > 120
                    if (!titleInputRejected) onTitleChanged(it)
                },
                isError = titleInputRejected,
                supportingText = {
                    if (titleInputRejected) Text("输入超过 120 字，本次输入未采用，原草稿已保留。")
                },
                enabled = !busy,
                label = { Text("活动标题（最多 120 字）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Text("留空时继续显示原文件名或活动类型。", style = MaterialTheme.typography.bodySmall)
            Text("${title.length}/120 字 · ${if (draft.titleChanged) "标题未保存" else "标题与本机一致"}", style = MaterialTheme.typography.bodySmall)
            Button(enabled = !busy && !titleInputRejected && draft.titleChanged, onClick = { onSaveTitle(title) }) {
                Text("保存标题")
            }
            Text("活动照片", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("照片复制到本机活动档案，不会保留原选择器链接。单张不超过 20 MiB。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy, onClick = {
                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text("添加照片") }
            when {
                loadingPhotos -> Text("正在读取已关联照片…", style = MaterialTheme.typography.bodySmall)
                photoLoadFailed -> {
                    Text("暂时无法读取已关联照片。", color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !busy, onClick = onReloadPhotos) { Text("重新检查照片") }
                }
                photos.isEmpty() -> Text("还没有关联照片。", style = MaterialTheme.typography.bodySmall)
            }
            photos.forEachIndexed { index, photo ->
                if (photo.thumbnail != null) {
                    Image(
                        bitmap = photo.thumbnail,
                        contentDescription = "活动照片",
                        modifier = Modifier.size(144.dp),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Text("照片暂不可用，活动记录仍已保留。", color = MaterialTheme.colorScheme.error)
                }
                Text(photo.caption ?: "暂无照片说明", style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !busy && !loadingPhotos && !photoLoadFailed && photo.deletionIdentity != null,
                    onClick = { photo.deletionIdentity?.let { row ->
                        deletingPhoto = PhotoDeletionTarget(item.activity.id,
                            activityDisplayName(item.activity.title, item.activity.origin, item.asset.originalName), row)
                    } }) { Text("删除照片") }
                Row {
                    TextButton(enabled = !busy && !loadingPhotos, onClick = { viewingPhotoId = photo.photoId }) { Text("查看照片") }
                    TextButton(enabled = !busy && !loadingPhotos && !photoLoadFailed, onClick = {
                        onBeginPhotoCaptionEdit()
                        editingPhotoCaption = photo.caption
                        editingPhotoId = photo.photoId
                    }) { Text("编辑说明") }
                }
                Row {
                    TextButton(enabled = !busy && !loadingPhotos && !photoLoadFailed && index > 0,
                        onClick = { onMovePhoto(photo.photoId, -1) }) { Text("上移") }
                    TextButton(enabled = !busy && !loadingPhotos && !photoLoadFailed && index < photos.lastIndex,
                        onClick = { onMovePhoto(photo.photoId, 1) }) { Text("下移") }
                }
            }
            OutlinedTextField(value = notes, onValueChange = {
                notesInputRejected = it.length > 2000
                if (!notesInputRejected) onNotesChanged(it)
            }, enabled = !busy,
                isError = notesInputRejected,
                supportingText = {
                    if (notesInputRejected) Text("输入超过 2000 字，本次输入未采用，原草稿已保留。")
                },
                label = { Text("活动备注") }, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
            Text("${notes.length}/2000 字 · ${if (draft.notesChanged) "备注未保存" else "备注与本机一致"}", style = MaterialTheme.typography.bodySmall)
            Button(enabled = !busy && !notesInputRejected && draft.notesChanged, onClick = { onSaveNotes(notes) }) {
                Text("保存备注")
            }
            TextButton(enabled = !busy && draft.hasChanges, onClick = {
                titleInputRejected = false; notesInputRejected = false
                onDiscardDraft()
            }) { Text("撤销未保存修改") }
            editMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            editError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            if (item.activity.origin == "gps_recording") SavedRecordingMedia(item.activity.id)
            ShanjiDisclosure("更多详情") {
                if (onOpenRoutes != null) TextButton(onClick = onOpenRoutes) { Text("查看个人路线库") }
                referenceContent()

                trackOutline?.let { Text(trackOutlineCaption(it), style = MaterialTheme.typography.bodySmall) }
                elevationAnalysis?.let { analysis ->
                    RouteElevationAnalysisCard(analysis, item.activity.id + ":tools:" + item.asset.sha256)
                }
                    if (item.activity.origin == "gps_recording" && trackOutline != null) {
                        ShanjiDisclosure("距离连接检查") {
                            recordedDistanceAuditLines(trackOutline.recordedDistanceAudit).forEach {
                                Text(it, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                        ShanjiDisclosure("海拔数据来源") { Text(if (item.activity.origin == "gps_recording")
                            "海拔来源：手机已确认轨迹中的原始高程；未统一高程基准。" else
                            "海拔来源：导入 GPX 原始海拔；未验证来源精度或统一高程基准。",
                            style = MaterialTheme.typography.bodySmall) }

            ShanjiDisclosure("分享与原件") {
            OutlinedButton(enabled = !busy, onClick = { showingSummary = true }) { Text("分享文字复盘摘要") }
            Text(assetStateLabel(item.asset.state), color = if (item.asset.state == "ready") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            if (item.asset.state != "ready") Text("以下为已保存的历史摘要，不表示原件当前可用；自动修复尚未接入。")
            if (item.asset.state == "ready") {
                OutlinedButton(
                    enabled = originalGpxShareEnabled(item.asset.state, busy, checkingGpxShare, gpxShareIntent != null),
                    onClick = {
                        try {
                            val share = gpxShareIntent ?: return@OutlinedButton
                            context.startActivity(Intent.createChooser(share, "分享原 GPX"))
                            shareFailed = false
                        } catch (_: Exception) {
                            shareFailed = true
                        }
                    },
                ) { Text(if (checkingGpxShare) "正在检查原 GPX…" else "分享原 GPX") }
                OutlinedButton(
                    enabled = originalGpxShareEnabled(item.asset.state, busy, checkingGpxShare, gpxShareIntent != null),
                    onClick = onSaveOriginalGpx,
                ) { Text("保存原 GPX 到文件") }
                Text("只导出此活动的原 GPX，不包含标题、备注或照片；完整备份请使用个人档案包。", style = MaterialTheme.typography.bodySmall)
                if (shareFailed || (!checkingGpxShare && gpxShareIntent == null)) {
                    Text("GPX 不可用，请刷新记录后重试。", color = MaterialTheme.colorScheme.error)
                }
            }
            }
            ShanjiDisclosure("完整统计与覆盖率") {
            metricLabels.forEach { (key, label) -> Text("$label：${metricText(item.summary.metrics.getValue(key))}") }
            Text("${item.summary.pointCount} 个点 · ${item.summary.segmentCount} 段 · ${item.summary.sourceTrackCount} 条源轨迹")
            Text("时间覆盖率 ${(item.summary.timeCoverage * 100).toInt()}% · 海拔覆盖率 ${(item.summary.elevationCoverage * 100).toInt()}%")
            }
            ShanjiDisclosure("轨迹质量说明") { if (item.summary.qualityFlags.isNotEmpty()) Text("质量提示：${item.summary.qualityFlags.joinToString("、") { qualityLabel(it) }}") }

            Text("本机轨迹图与路线跟随入口在“地图”页；符合条件的路线可顺向或逆向跟随。活动指标来自轨迹分析，不依赖底图，真实路线精度尚未验收。", style = MaterialTheme.typography.bodySmall)
            Text("分析版本：${item.summary.analyzerVersion}\n参数版本：${item.summary.parameterSetVersion}", style = MaterialTheme.typography.bodySmall)
            }
            } }
        }
    }
    deletingPhoto?.let { target ->
        PhotoDeletionDialog(target, busy,
            !loadingPhotos && !photoLoadFailed && photoDeletionTargetMatches(target, item.activity.id, photos),
            onConfirm = { onDeletePhoto(target); deletingPhoto = null }, onCancel = { deletingPhoto = null })
    }
    LaunchedEffect(photos.map { it.photoId }, loadingPhotos, photoLoadFailed) {
        if (!loadingPhotos) {
            if (viewingPhotoId != null && photos.none { it.photoId == viewingPhotoId }) viewingPhotoId = null
            if (editingPhotoId != null && photos.none { it.photoId == editingPhotoId }) editingPhotoId = null
        }
    }
    viewingPhotoId?.takeIf { id -> photos.any { it.photoId == id } }?.let { photoId ->
        key(item.activity.id, photoId) {
            ActivityPhotoViewer(item.activity.id, photoId, photos,
                onSelectPhoto = { next -> if (photos.any { it.photoId == next }) viewingPhotoId = next },
                onClose = { viewingPhotoId = null })
        }
    }
    if (showingSummary) ActivitySummaryDialog(item, onClose = { showingSummary = false })
    editingPhotoId?.takeIf { id -> photos.any { it.photoId == id } }?.let { id ->
        val photo = ActivityPhotoPreview(id, null, editingPhotoCaption)
        PhotoCaptionDialog(photo, busy, !loadingPhotos && !photoLoadFailed, photoCaptionSavedId, editMessage, editError,
            onSave = { expected, caption -> onSavePhotoCaption(photo.photoId, expected, caption) },
            onClose = { editingPhotoId = null })
    }
}

@Composable
internal fun TrackOutlineCanvas(
    outline: com.example.shanji.dev.domain.track.TrackOutline,
    modifier: Modifier = Modifier.fillMaxWidth().aspectRatio(1.35f),
) {
    val lineColor = MaterialTheme.colorScheme.primary
    val dotColor = MaterialTheme.colorScheme.tertiary
    val description = "本机轨迹轮廓，${outline.sourcePointCount} 个原始点，${outline.sourceSegmentCount} 个原始轨迹段，${outline.segments.size} 个显示片段；非地图"
    Box(
        modifier
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .padding(12.dp)
            .semantics { contentDescription = description },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val extent = minOf(size.width, size.height)
            fun project(point: com.example.shanji.dev.domain.track.NormalizedTrackPoint) =
                Offset((size.width - extent) / 2 + point.x * extent, (size.height - extent) / 2 + point.y * extent)
            val stroke = 2.5.dp.toPx()
            val radius = 3.dp.toPx()
            outline.segments.forEach { segment ->
                val points = segment.points
                if (points.size == 1) {
                    val point = points.single()
                    drawCircle(dotColor, radius, project(point))
                } else {
                    points.zipWithNext().forEach { (from, to) ->
                        drawLine(
                            color = lineColor,
                            start = project(from),
                            end = project(to),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    }
                    val first = points.first()
                    val last = points.last()
                    drawCircle(dotColor, radius, project(first))
                    drawCircle(dotColor, radius, project(last))
                }
            }
        }
    }
}

internal val metricLabels = linkedMapOf("distance" to "距离", "total_time" to "总时长", "moving_time" to "移动时长",
    "average_moving_speed" to "移动均速", "average_elapsed_speed" to "经过均速", "minimum_altitude" to "最低海拔",
    "maximum_altitude" to "最高海拔", "elevation_gain" to "累计爬升")

internal data class KnownTotal(val value: Double?, val knownCount: Int, val activityCount: Int, val partial: Boolean,
    val estimatedCount: Int = 0)

internal fun sumKnown(metrics: List<Metric?>): KnownTotal {
    val known = metrics.filter { it?.status == MetricStatus.KNOWN && it.value != null }
    return KnownTotal(known.takeIf { it.isNotEmpty() }?.sumOf { checkNotNull(it?.value) },
        known.size, metrics.size, known.any { it?.quality == "partial" }, known.count { it?.quality == "estimated" })
}

internal fun totalText(total: KnownTotal, key: String): String {
    val value = total.value ?: return "未知（暂无可计算数值）"
    val amount = when (key) {
        "distance" -> String.format(Locale.ROOT, "%.1f km", value / 1000)
        "total_time" -> String.format(Locale.ROOT, "%.1f 小时", value / 3600)
        else -> String.format(Locale.ROOT, "%.1f m", value)
    }
    val caveat = when {
        total.knownCount < total.activityCount && total.partial -> "（仅 ${total.knownCount}/${total.activityCount} 项有数值，且含部分有效样本）"
        total.knownCount < total.activityCount -> "（仅 ${total.knownCount}/${total.activityCount} 项有数值）"
        total.partial -> "（含部分有效样本）"
        else -> ""
    }
    return amount + caveat + if (total.estimatedCount > 0) "（含 ${total.estimatedCount} 项估计值）" else ""
}

internal fun metricText(metric: Metric): String {
    if (metric.status == MetricStatus.MISSING) return "未知（${missingLabel(metric.missingReason)}）"
    val value = checkNotNull(metric.value)
    val result = when (metric.unit) {
        "s" -> String.format(Locale.ROOT, "%.1f 分钟", value / 60)
        "m/s" -> String.format(Locale.ROOT, "%.2f km/h", value * 3.6)
        else -> String.format(Locale.ROOT, "%.1f %s", value, metric.unit)
    }
    return result + when (metric.quality) {
        "partial" -> "（仅有效样本）"
        "estimated" -> "（估计）"
        else -> ""
    }
}

internal fun missingLabel(reason: String?): String = when (reason) {
    "source_missing", "incomplete_source" -> "源数据缺失"
    "source_invalid" -> "源数据无效"
    "non_monotonic_time" -> "时间倒序"
    "zero_denominator" -> "时长为零，无法计算"
    "insufficient_points" -> "有效点不足"
    else -> "暂不可计算"
}
internal fun activityName(origin: String, originalName: String?) = originalName ?: when (origin) {
    "gps_recording" -> "手机记录的徒步活动"
    else -> "导入的徒步活动"
}
internal fun activityDisplayName(userTitle: String?, origin: String, originalName: String?): String =
    userTitle?.trim()?.takeIf { it.isNotEmpty() } ?: activityName(origin, originalName)
internal fun originalGpxShareEnabled(assetState: String, busy: Boolean, checking: Boolean, helperApproved: Boolean) =
    assetState == "ready" && !busy && !checking && helperApproved
internal enum class ActivitySourceFilter(val label: String) { ALL("全部"), PHONE("手机记录"), GPX_IMPORT("GPX 导入") }
internal fun filterActivities(
    activities: List<SavedActivity>,
    query: String,
    source: ActivitySourceFilter,
    month: YearMonth? = null,
    year: Int? = null,
    dateRange: HistoryDateRange = HistoryDateRange(),
): List<SavedActivity> = activities.filter { item ->
    val savedMonth = if (month != null || year != null) activityMonth(item.activity.dateLocal) else null
    dateRange.contains(item.activity.dateLocal) &&
        (month == null || savedMonth == month) && (year == null || savedMonth?.year == year) &&
        activityMatchesFilter(item.activity.title, item.asset.originalName, item.activity.origin, query, source,
            item.activity.notes)
}
internal fun historyEmptyMessage(totalActivityCount: Int, filteredActivityCount: Int): String? = when {
    totalActivityCount == 0 -> "本机还没有活动记录。导入 GPX 或完成手机记录后会显示在这里。"
    filteredActivityCount == 0 -> "没有符合条件的活动。"
    else -> null
}
internal fun activityCountSummary(filteredActivityCount: Int, totalActivityCount: Int): String =
    "筛选结果 $filteredActivityCount / 共 $totalActivityCount 项活动"

internal fun activityMatchesFilter(
    title: String?,
    originalName: String?,
    origin: String,
    query: String,
    source: ActivitySourceFilter,
    notes: String? = null,
): Boolean {
    val sourceMatches = when (source) {
        ActivitySourceFilter.ALL -> true
        ActivitySourceFilter.PHONE -> origin == "gps_recording"
        ActivitySourceFilter.GPX_IMPORT -> origin == "gpx_import"
    }
    return sourceMatches && historySearchMatches(query, title, originalName, notes)
}
internal fun trackOutlineCaption(outline: com.example.shanji.dev.domain.track.TrackOutline): String = (when {
    outline.sourcePointCount == 0 -> "原轨迹没有可绘制的轨迹点。"
    outline.displayPointCount == 0 -> "原轨迹有 ${outline.sourcePointCount} 个已保存点，位置仍待确认，暂不绘图。"
    outline.sourcePointCount == 1 -> "原轨迹仅有 1 个轨迹点，已显示为独立点，无法形成路线轮廓。"
    outline.segments.none { it.points.size > 1 } ->
        "原轨迹共 ${outline.sourcePointCount} 个点，但没有连续轨迹段；仅显示独立点，不跨段连线。"
    else -> "${outline.sourcePointCount} 个原始点 · 显示 ${outline.displayPointCount} 个轮廓点 · 分段独立绘制。"
}) + (if (outline.discontinuityCount > 0) " 有 ${outline.discontinuityCount} 处采样间断，两端不连线；原轨迹和统计保持。" else "") + recoveryDisplayCaption(outline.recoveryUnconfirmedPointCount) + recoveryUnavailableCaption(outline.recoveryDisplayUnavailable)
internal fun dateLabel(item: SavedActivity) = dateLabel(item.activity.dateLocal, item.activity.dateSource,
    item.activity.timezoneId, item.activity.origin)
internal fun dateLabel(date: String, source: String, timezone: String?, origin: String) = date + when {
    origin == "gps_recording" && source == "recorded_on" -> "（记录日期；设备时间异常）"
    origin == "gps_recording" -> "（记录日期，$timezone）"
    source == "imported_on" -> "（导入日期；源日期未知）"
    else -> "（源轨迹日期，$timezone）"
}
internal fun assetStateLabel(state: String) = when (state) {
    "ready" -> "原件已保存并通过校验"
    "missing" -> "原件缺失，活动与摘要已保留"
    else -> "原件校验异常，活动与摘要已保留"
}
private fun qualityLabel(flag: String): String = when (flag) {
    BAROMETRIC_ELEVATION_FLAG -> "爬升使用气压相对变化估计，原GPS海拔保留"
    PRESSURE_FALLBACK_FLAG -> "气压观测不完整，爬升回退GPS估计"
    "TIME_MISSING" -> "部分时间缺失"
    "TIME_INVALID" -> "部分时间无效"
    "ELEVATION_MISSING" -> "部分海拔缺失"
    "ELEVATION_INVALID" -> "部分海拔无效"
    "MULTIPLE_SOURCE_TRACKS" -> "多条源轨迹"
    "EMPTY_SEGMENT_IGNORED" -> "已忽略空段"
    "SINGLE_POINT_SEGMENT" -> "存在单点段"
    "DUPLICATE_SAMPLE" -> "存在重复点"
    "NON_MONOTONIC_TIME" -> "时间倒序"
    "ZERO_DURATION_WITH_DISPLACEMENT" -> "相同时刻存在位移"
    "IMPLAUSIBLE_SPEED" -> "速度异常，需核对原件"
    "WAYPOINTS_IGNORED" -> "未导入航点"
    "ROUTES_IGNORED" -> "未导入路线规划点"
    else -> flag
}

internal fun recoveryDisplayCaption(count: Int): String = if (count > 0)
    " 有 $count 个起步、恢复或突跳位置尚未获得近邻观测确认，暂不用于绘图；原点已保存，原统计保持。" else ""

internal fun recoveryUnavailableCaption(unavailable: Boolean): String = if (unavailable)
    " 恢复确认预览暂不可用，当前显示原GPX轮廓；原件和统计保持。" else ""

@Composable
private fun ActivityDetailMetrics(item: SavedActivity, analysis: com.example.shanji.dev.domain.track.RouteElevationAnalysis?) {
    val descent = remember(analysis) { analysis?.metrics(analysis.window(0.0,
        com.example.shanji.dev.domain.track.ElevationRange.FULL))?.descentM }
    val values = listOf(
        "距离" to activityUiMetric(item.summary.metrics.getValue("distance"), "distance"),
        "用时" to activityUiMetric(item.summary.metrics.getValue("total_time"), "time"),
        "爬升" to activityUiMetric(item.summary.metrics.getValue("elevation_gain"), "height"),
        "下降" to (descent?.let { java.lang.String.format(java.util.Locale.ROOT, "%.0f 米（估计）", it) } ?: "暂无数据"))
    val divider = MaterialTheme.colorScheme.outlineVariant
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.5.dp, divider), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.drawBehind {
            val inset = 8.dp.toPx()
            drawLine(divider, Offset(size.width / 2, inset), Offset(size.width / 2, size.height - inset), 0.5.dp.toPx())
        }) {
            values.chunked(2).forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 8.dp), thickness = 0.5.dp, color = divider)
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { (label, value) ->
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

internal fun activityUiMetric(metric: Metric, kind: String): String {
    val value = metric.value ?: return metricText(metric)
    if (metric.status == MetricStatus.MISSING || !value.isFinite() || value < 0) return metricText(metric)
    val formatted = when {
        kind == "distance" && metric.unit == "m" -> String.format(Locale.ROOT, "%.2f 公里", value / 1000)
        kind == "height" && metric.unit == "m" -> String.format(Locale.ROOT, "%.0f 米", value)
        kind == "time" && metric.unit == "s" -> {
            val seconds = value.toLong()
            when {
                seconds >= 3600 -> "${seconds / 3600} 小时 ${seconds / 60 % 60} 分"
                seconds >= 60 -> "${seconds / 60} 分 ${seconds % 60} 秒"
                else -> "$seconds 秒"
            }
        }
        else -> return metricText(metric)
    }
    return formatted + when (metric.quality) {
        "partial" -> "（仅有效样本）"
        "estimated" -> "（估计）"
        else -> ""
    }
}
