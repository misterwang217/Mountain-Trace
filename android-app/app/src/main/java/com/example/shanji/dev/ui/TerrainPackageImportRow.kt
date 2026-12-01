package com.example.shanji.dev.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.terrain.TerrainPackageEntry
import com.example.shanji.dev.data.terrain.TerrainPackageStore
import com.example.shanji.dev.data.terrain.TerrainRouteOption
import com.example.shanji.dev.data.terrain.TerrainRouteCoverage
import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import kotlinx.coroutines.*
import java.io.IOException

/** Explicit file selection copies only terrain resources; never asks for broad storage access. */
@Composable
internal fun TerrainPackageImportRow(analysis: RouteElevationAnalysis,onChanged: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val changed by rememberUpdatedState(onChanged)
    var busy by remember { mutableStateOf(false) }
    var managementExpanded by rememberSaveable(analysis) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<TerrainPackageEntry>>(emptyList()) }
    var listError by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<TerrainPackageEntry?>(null) }
    var groupVersions by remember { mutableStateOf<List<String>>(emptyList()) }
    var options by remember(analysis) { mutableStateOf<List<TerrainRouteOption>>(emptyList()) }
    var coverageError by remember(analysis) { mutableStateOf(false) }
    var selectedCoverage by remember(analysis) { mutableStateOf<TerrainRouteCoverage?>(null) }
    LaunchedEffect(analysis,expanded,revision) {
        options = emptyList(); selectedCoverage = null; coverageError = false
        try {
            val coverage = withContext(Dispatchers.IO) {
                val work = currentCoroutineContext()
                val store = TerrainPackageStore(context)
                store.routeOptions(analysis) { !work.isActive } to store.selectedRouteCoverage(analysis) { !work.isActive }
            }
            options = coverage.first; selectedCoverage = coverage.second
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { ensureActive(); coverageError = true }
        if (expanded) {
            listError = null
            try {
                entries = withContext(Dispatchers.IO) { TerrainPackageStore(context).packages() }
                groupVersions = groupVersions.filter { version -> entries.any { it.version == version && it.metadataValid } }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ensureActive(); entries = emptyList(); listError = "无法读取地形包列表，请重试；选择损坏时可切回内置地形。" }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            busy = true; message = "正在校验并导入地形包…"
            scope.launch {
                try {
                    val name = withContext(Dispatchers.IO) {
                        val work = currentCoroutineContext()
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            TerrainPackageStore(context).importPackage(input) { !work.isActive }
                        } ?: throw IOException("terrain_file_unavailable")
                    }
                    message = "已导入并选用：$name。打开地形图层可查看覆盖区域。"
                    changed()
                    revision++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    ensureActive()
                    message = if (error.message == "terrain_version_limit") "已达到地形包上限（8个版本），请在管理中删除未使用版本后重试。"
                        else "导入失败，当前地形包保持。请检查是否为完整、兼容的山迹地形包。"
                } finally { busy = false }
            }
        }
    }
    val batchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && !busy) {
            if (uris.size > 8) message = "一次最多选择8个地形ZIP，请减少选择。"
            else {
                busy = true; message = "正在逐包校验并导入，当前选择保持…"
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val work = currentCoroutineContext()
                            TerrainPackageStore(context).importPackages(uris.map { uri ->
                                { context.contentResolver.openInputStream(uri) ?: throw IOException("terrain_file_unavailable") }
                            }) { !work.isActive }
                        }
                        message = "已处理${result.processed}个文件，新增${result.added}个版本。当前选择保持，可在管理中选用。"
                        // Only refresh resource/coverage lists; do not reload the unchanged current map layer.
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        ensureActive()
                        message = if (error.message == "terrain_version_limit") "已达到8版本上限，批量导入未完成。当前选择保持，请在管理中核对资源。"
                            else "批量导入未完成，当前选择保持。请在管理中核对资源，并检查所选ZIP是否完整兼容。"
                    } finally { busy = false; revision++ }
                }
            }
        }
    }
    if (options.any { it.active }) Text("当前地形：${options.filter { it.active }.joinToString("；") { "${it.name} · ${it.coverage.label}" }}",style = MaterialTheme.typography.bodySmall)
    if (options.count { it.active } > 1) selectedCoverage?.let {
        Text("当前组合：${it.label}（按地形包范围判断）",style = MaterialTheme.typography.bodySmall)
    }
    if (coverageError) Text("暂无法判断地形覆盖范围，可展开管理后重试或切回内置地形。",style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { managementExpanded = !managementExpanded }, enabled = !busy && deleting == null) {
        Text(if (managementExpanded) "收起地形包管理" else "地形包管理与导入")
    }
    if (managementExpanded) {
        TerrainUsageNotice()
        TerrainRegionDownloadRow(busy, { busy = it }, { changed(); revision++ })
        TextButton(onClick = { picker.launch(arrayOf("application/zip","application/x-zip-compressed","application/octet-stream")) },enabled = !busy) {
            Text("导入并选用地形包")
        }
        TextButton(onClick = { batchPicker.launch(arrayOf("application/zip","application/x-zip-compressed","application/octet-stream")) },enabled = !busy) {
            Text("批量导入ZIP（保留当前选择）")
        }
        TextButton(onClick = {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { TerrainPackageStore(context).useBuiltin() }
                    message = "已选用内置地形，已导入包仍保留。"; changed(); revision++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { ensureActive(); message = "切换失败，当前选择保持。" }
                finally { busy = false }
            }
        },enabled = !busy) { Text("使用内置地形") }
        TextButton(enabled = !busy && analysis.samples.isNotEmpty(),onClick = {
            busy = true
            scope.launch {
                try {
                    val name = withContext(Dispatchers.IO) {
                        val work = currentCoroutineContext()
                        TerrainPackageStore(context).useForRoute(analysis) { !work.isActive }
                    }
                    if (name == null) message = "当前组合或单个地形包未覆盖整条路线，当前选择保持；可在管理中勾选相邻包组合。"
                    else { message = "已匹配：$name。打开地形图层可查看。"; changed() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { ensureActive(); message = "匹配失败，当前选择保持；请检查地形包完整性。" }
                finally { busy = false; revision++ }
            }
        }) { Text("按整条路线匹配地形包") }
        TextButton(onClick = { expanded = !expanded; revision++ },enabled = !busy) {
            Text(if (expanded) "收起地形包管理" else "管理已导入地形包")
        }
        if (expanded) {
            Text("已导入版本（最多8个）；内置地形不占名额。",style = MaterialTheme.typography.bodySmall)
            Text("勾选2—8个包组合显示；重叠像素按勾选顺序优先。组合有总量限制。",style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !busy && groupVersions.size in 2..8,onClick = {
                busy = true
                scope.launch {
                    try {
                        val count = withContext(Dispatchers.IO) {
                            val work = currentCoroutineContext()
                            TerrainPackageStore(context).useTogether(groupVersions) { !work.isActive }
                        }
                        message = "已选用${count}个地形包组合。打开地形图层可查看。"; changed()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        ensureActive()
                        message = if (error.message == "terrain_group_budget") "所选组合超过图像或等高线总量限制，请减少包数。当前选择保持。"
                            else "组合选用失败，当前选择保持，请检查地形包完整性。"
                    } finally { busy = false; revision++ }
                }
            }) { Text("组合选用（${groupVersions.size}个）") }
            options.firstOrNull { it.version == null }?.let { Text("内置地形：${it.coverage.label}",style = MaterialTheme.typography.bodySmall) }
            listError?.let { Text(it,style = MaterialTheme.typography.bodySmall) }
            if (listError == null && entries.isEmpty()) Text("暂无已导入地形包",style = MaterialTheme.typography.bodySmall)
            LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                items(entries,key = { it.version }) { entry ->
                    Row {
                        Checkbox(checked = entry.version in groupVersions,enabled = !busy && entry.metadataValid,onCheckedChange = { checked ->
                            groupVersions = if (checked) groupVersions + entry.version else groupVersions.filterNot { it == entry.version }
                        })
                        Text(entry.name,style = MaterialTheme.typography.bodyMedium)
                    }
                    options.firstOrNull { it.version == entry.version }?.let { Text(it.coverage.label,style = MaterialTheme.typography.bodySmall) }
                    Text("${if (entry.active) "正在使用 · " else ""}${entry.version.takeLast(12)} · ${if (entry.metadataValid) "${entry.bytes / 1024} KB" else "说明校验失败"}",style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy && (!entry.active || options.count { it.active } > 1) && entry.metadataValid,onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val name = withContext(Dispatchers.IO) {
                                    val work = currentCoroutineContext()
                                    TerrainPackageStore(context).useImported(entry.version) { !work.isActive }
                                }
                                message = "已选用：$name"; changed()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { ensureActive(); message = "切换失败，请检查地形包完整性。" }
                            finally { busy = false; revision++ }
                        }
                    }) { Text("选用此版本") }
                    TextButton(enabled = !busy && !entry.active,onClick = { deleting = entry }) { Text("删除此版本") }
                }
            }
        }
    }
    deleting?.let { entry ->
        AlertDialog(onDismissRequest = { if (!busy) deleting = null },title = { Text("删除地形包？") },
            text = { Text("${entry.name}\n版本：${entry.version.takeLast(12)}\n只删除此版本的地形资源，活动、轨迹和照片保留；需要时可重新导入。") },
            dismissButton = { TextButton(enabled = !busy,onClick = { deleting = null }) { Text("取消") } },
            confirmButton = { TextButton(enabled = !busy,onClick = {
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { TerrainPackageStore(context).deleteImported(entry.version) }
                        message = "已删除此地形版本。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { ensureActive(); message = "删除未完成：请确认该包未被使用且没有异常文件，再重试。" }
                    finally { busy = false; deleting = null; revision++ }
                }
            }) { Text("删除") } })
    }
    message?.let { Text(it,style = MaterialTheme.typography.bodySmall) }
}
