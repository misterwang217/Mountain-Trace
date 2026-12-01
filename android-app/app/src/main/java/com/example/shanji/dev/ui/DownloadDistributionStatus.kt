package com.example.shanji.dev.ui

import androidx.compose.runtime.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.content.ContextWrapper
import com.example.shanji.dev.community.CommunityClient
import com.example.shanji.dev.data.PersonalRouteRow
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.text.DateFormat
import java.util.Date

internal data class DistributionReadback(val busy: Boolean = false, val state: String? = null, val at: Long? = null)

/** Memory only. Closing or a new request prevents late results from reaching a different detail. */
internal class DistributionStatusController(
    private val read: () -> String, private val current: () -> Boolean,
    private val worker: Executor, private val post: (() -> Unit) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val changed: (DistributionReadback) -> Unit,
) {
    @Volatile private var generation = 0L
    @Volatile private var closed = false
    fun refresh() {
        if (closed) return
        val request = ++generation
        changed(DistributionReadback(busy = true))
        worker.execute {
            if (closed || request != generation || !current()) return@execute
            val result = runCatching(read)
            post {
                if (!closed && request == generation) {
                    changed(if (current()) DistributionReadback(state = result.getOrNull(), at = clock()) else DistributionReadback())
                }
            }
        }
    }
    fun clear() { generation++; changed(DistributionReadback()) }
    fun close() { closed = true; clear() }
}

@Composable
internal fun DownloadDistributionStatus(route: PersonalRouteRow, client: CommunityClient?) {
    val routeId = route.sourceRouteId ?: return
    val versionId = route.sourceVersionId ?: return
    val hash = route.sourceSha256 ?: return
    var value by remember(route.id, route.revision) { mutableStateOf(DistributionReadback()) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    val main = remember { Handler(Looper.getMainLooper()) }
    val lifecycle = LocalContext.current.distributionLifecycleOwner()?.lifecycle
    val account = client?.account()
    val controller = remember(route.id, route.revision, routeId, versionId, hash, client, account) {
        DistributionStatusController(
            read = { checkNotNull(client).distributionStatus(routeId, versionId, hash) },
            current = { account != null && client?.account() == account },
            worker = worker, post = { action -> main.post { action() } }, changed = { value = it })
    }
    DisposableEffect(controller, lifecycle) {
        value = DistributionReadback()
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) controller.clear() }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer); controller.close() }
    }
    DisposableEffect(worker) { onDispose { worker.shutdownNow() } }
    Text("社区来源版本：$versionId")
    val label = when (value.state) {
        "published" -> "仍可分发（不代表最新版本或路线安全）"
        "withdrawn" -> "作者已撤回，请重新评估使用"
        "removed" -> "已下架，请重新评估使用"
        else -> "未知／尚未核对"
    }
    Text("远端分发状态：$label")
    value.at?.let { Text("核对尝试时间：${DateFormat.getDateTimeInstance().format(Date(it))}") }
    Text("仅手动查询来源版本状态；失败或未登录为未知。本机副本和活动参考保持不变，离线仍可使用。")
    TextButton(enabled = client != null && account != null && !value.busy,
        onClick = controller::refresh) { Text(if (value.busy) "正在核对…" else "联网核对来源版本") }
}

private tailrec fun Context.distributionLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.distributionLifecycleOwner()
    else -> null
}
