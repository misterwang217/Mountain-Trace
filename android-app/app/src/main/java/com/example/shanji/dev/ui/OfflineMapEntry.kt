package com.example.shanji.dev.ui

import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.amap.api.maps.offlinemap.OfflineMapActivity
import com.amap.api.maps.offlinemap.OfflineMapManager
import com.amap.api.maps.offlinemap.OfflineMapStatus
import com.amap.api.maps.AMapException
import com.example.shanji.dev.ui.map.AMapConfiguration

/** Opens the SDK's city-package manager on an explicit user action. */
@Composable
internal fun OfflineMapEntry() {
    val context = LocalContext.current
    var failure by remember { mutableStateOf<String?>(null) }
    var diagnose by remember { mutableStateOf(false) }
    TextButton(onClick = {
        failure = try {
            AMapConfiguration.initializeAfterConsent(context)
            if (AMapConfiguration.canCreateMap(context)) {
                context.startActivity(Intent(context, OfflineMapActivity::class.java))
                null
            } else {
                "请先在地图页同意并启用高德地图。"
            }
        } catch (_: Exception) {
            "无法打开高德离线地图管理，请稍后重试。"
        }
    }) { Text("离线地图管理") }
    failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (com.example.shanji.dev.BuildConfig.DEBUG) {
        TextButton(onClick = { diagnose = true }) { Text("诊断萍乡包下载") }
        if (diagnose) OfflineDownloadDiagnostic(onDismiss = { diagnose = false })
    }
}

@Composable
private fun OfflineDownloadDiagnostic(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var result by remember { mutableStateOf("点击复测后，将尝试下载萍乡市离线包。") }
    var manager by remember { mutableStateOf<OfflineMapManager?>(null) }
    var attempted by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { manager?.destroy() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("离线地图下载诊断") },
        text = { Text(result) },
        confirmButton = {
            TextButton(enabled = !attempted, onClick = {
                attempted = true
                try {
                    AMapConfiguration.initializeAfterConsent(context)
                    check(AMapConfiguration.canCreateMap(context))
                    val listener = object : OfflineMapManager.OfflineMapDownloadListener {
                        override fun onDownload(state: Int, complete: Int, name: String?) {
                            if (name == DIAGNOSTIC_CITY) result = offlineDownloadStatus(state, complete)
                        }
                        override fun onCheckUpdate(hasNew: Boolean, name: String?) = Unit
                        override fun onRemove(success: Boolean, name: String?, info: String?) = Unit
                    }
                    val sdk = OfflineMapManager(context.applicationContext, listener)
                    manager = sdk
                    val city = sdk.getItemByCityName(DIAGNOSTIC_CITY)
                    if (city?.state == OfflineMapStatus.SUCCESS) {
                        result = "萍乡市包已下载完成（SDK 状态 4）。"
                    } else {
                        result = "正在等待高德返回下载状态…"
                        sdk.downloadByCityName(DIAGNOSTIC_CITY)
                    }
                } catch (error: AMapException) {
                    result = "高德未启动下载。${error.errorMessage.orEmpty()}"
                } catch (_: Exception) {
                    result = "未能初始化下载。请先确认高德地图已启用。"
                }
            }) { Text("复测下载") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private const val DIAGNOSTIC_CITY = "萍乡市"

private fun offlineDownloadStatus(state: Int, complete: Int): String {
    val detail = when (state) {
        OfflineMapStatus.SUCCESS -> "下载完成"
        OfflineMapStatus.WAITING -> "等待下载"
        OfflineMapStatus.LOADING -> "下载中 $complete%"
        OfflineMapStatus.UNZIP -> "正在解压"
        OfflineMapStatus.EXCEPTION_NETWORK_LOADING -> "下载网络异常"
        OfflineMapStatus.EXCEPTION_AMAP -> "高德鉴权或服务异常"
        OfflineMapStatus.EXCEPTION_SDCARD -> "存储访问异常"
        OfflineMapStatus.ERROR -> "解压或数据异常"
        OfflineMapStatus.START_DOWNLOAD_FAILED -> "高德未启动下载"
        else -> "下载状态更新"
    }
    return "$detail（SDK 状态 $state）"
}
