package com.example.shanji.dev.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.terrain.*
import kotlinx.coroutines.*
import java.io.File
import java.net.URI
import java.util.Locale

@Composable
internal fun TerrainRegionDownloadRow(busy: Boolean, onBusy: (Boolean) -> Unit, onChanged: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val changeBusy by rememberUpdatedState(onBusy)
    val changed by rememberUpdatedState(onChanged)
    var regions by remember { mutableStateOf<List<TerrainDownloadRegion>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) job = scope.launch {
            changeBusy(true)
            try {
                regions = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { TerrainDownloadCatalog.parse(TerrainDownloadCatalog.read(it)) }
                        ?: error("catalog_unavailable")
                }
                message = "已读取区域目录，请选择需要下载的区域。"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { regions = emptyList(); message = "区域目录不可用，请检查文件格式和下载地址。" }
            finally { changeBusy(false); job = null }
        }
    }
    TextButton(enabled = !busy, onClick = { picker.launch(arrayOf("application/json", "application/octet-stream")) }) {
        Text("打开区域地形下载目录")
    }
    if (regions.isNotEmpty()) {
        Text("来源：${URI(regions.first().packages.first().url).host}。下载需要网络，完成后校验并导入；当前地形选择保持。", style = MaterialTheme.typography.bodySmall)
        Text("下载期间请停留本页；取消后已完成的缓存可复用，系统可能清理缓存。", style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.heightIn(max = 300.dp)) {
            items(regions, key = { it.id }) { region ->
                TextButton(enabled = !busy, onClick = {
                    job = scope.launch {
                        changeBusy(true); message = "正在下载并校验：${region.name}…"
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val work = currentCoroutineContext()
                                val downloader = TerrainRegionDownloader(File(context.cacheDir.canonicalFile, "terrain_downloads"))
                                val files = downloader.download(region, { !work.isActive })
                                files.zip(region.packages).forEach { (file, item) -> work.ensureActive(); downloader.verifyIdentity(file, item) }
                                TerrainPackageStore(context).importPackages(files.map { file -> { file.inputStream() } }) { !work.isActive }
                            }
                            message = "${region.name}已导入：处理${result.processed}包，新增${result.added}版本。当前选择保持，可在管理中选用。"
                            changed()
                        } catch (cancelled: CancellationException) { message = "已取消；当前地形选择保持。"; throw cancelled }
                        catch (_: Exception) { message = "下载或导入未完成，当前选择保持；请检查网络、文件完整性或地形版本名额。" }
                        finally { changeBusy(false); job = null }
                    }
                }) { Text("下载并导入：${region.name}（${String.format(Locale.ROOT, "%.1f", region.bytes / 1_000_000.0)} MB / ${region.packages.size}包）") }
            }
        }
    }
    if (job != null) TextButton(onClick = { job?.cancel() }) { Text("取消区域下载") }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
