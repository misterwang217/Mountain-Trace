package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.community.PublicationCopy
import com.example.shanji.dev.community.PublicationReceipt

@Composable
fun PublicationScreen(model: CommunityViewModel) {
    val state = model.publicationState
    var selectedId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var trimStart by remember { mutableStateOf("1") }
    var trimEnd by remember { mutableStateOf("1") }
    LaunchedEffect(state.updateTarget?.versionId) {
        selectedId = null
        title = ""
        trimStart = "1"
        trimEnd = "1"
    }
    val selected = state.choices.firstOrNull { it.id == selectedId }
    BackHandler(onBack = model::closePublication)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = model::closePublication) { Text("返回社区") }
        TextButton(onClick = model::logout) { Text("退出社区") }
        Text(if (state.updateTarget == null) "发布新路线副本" else "准备路线的新版本", style = MaterialTheme.typography.titleLarge)
        state.updateTarget?.let { target ->
            Text("更新目标路线：${target.routeId}\n参考回执版本：${target.versionId}", style = MaterialTheme.typography.bodySmall)
            Text("将创建独立的待审核版本；不会覆盖原版本、已下载副本或活动参考快照。该回执不代表当前发现版本。",
                style = MaterialTheme.typography.bodySmall)
            if (state.localCopy == null) TextButton(enabled = !state.busy && !state.uncertain,
                onClick = model::startNewPublication) { Text("改为准备一条新社区路线") }
        }
        Text("先在本机清理并复核，再发送清理副本核对。最后一次确认后才提交审核；本机原始 GPX、活动与照片不会上传或改写。")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        val receipt = state.receipt
        val local = state.localCopy
        val finalCopy = state.serverCopy
        when {
            receipt != null -> {
                PublicationReceiptCard(receipt, model)
                TextButton(enabled = !state.busy, onClick = model::startNewPublication) { Text("准备一条新的社区路线") }
            }
            local == null -> {
                Text("选择本机个人路线", style = MaterialTheme.typography.titleMedium)
                if (state.choices.isEmpty() && !state.busy) Text("个人路线库暂无路线，可先在个人路线库导入 GPX 或另存已有活动。")
                state.choices.forEach { choice ->
                    TextButton(enabled = !state.busy, onClick = {
                        selectedId = choice.id
                        title = ""
                    }) { Text((if (selectedId == choice.id) "已选 · " else "") + choice.title) }
                }
                if (selected != null) {
                    OutlinedTextField(title, { title = it.take(120) }, label = { Text("公开标题") },
                        singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth())
                    Text("请检查标题中是否含有住址、姓名等不希望公开的信息。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(trimStart, { trimStart = it.filter(Char::isDigit).take(5) },
                        label = { Text("每条轨迹开头裁去点数") }, singleLine = true, enabled = !state.busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(trimEnd, { trimEnd = it.filter(Char::isDigit).take(5) },
                        label = { Text("每条轨迹结尾裁去点数") }, singleLine = true, enabled = !state.busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Text("按点数裁剪，不是按距离隐藏位置，也不保证匿名。当前仅支持轨迹型 GPX；请逐段检查残留地点。",
                        style = MaterialTheme.typography.bodySmall)
                    val start = trimStart.toIntOrNull()
                    val end = trimEnd.toIntOrNull()
                    Button(enabled = !state.busy && title.isNotBlank() && start != null && end != null &&
                        start in 0..20_000 && end in 0..20_000, onClick = {
                        model.prepareLocal(selected.id, selected.revision, title.trim(), checkNotNull(start), checkNotNull(end))
                    }) { Text("仅在本机生成清理预览") }
                }
            }
            finalCopy == null -> {
                Text("本机清理预览 · $title", style = MaterialTheme.typography.titleMedium)
                PublicationCopyPreview(local, "publication-local:${state.selectedRoute?.id}:${state.selectedRoute?.revision}:${local.sha256}")
                Text("此副本只保留坐标和可用海拔；时间、轨迹名称与其他扩展信息已去除。仍需检查地点和公开标题。")
                Button(enabled = !state.busy, onClick = model::prepareServerPublication) { Text("将此清理副本发送到社区核对") }
                TextButton(enabled = !state.busy, onClick = model::invalidatePublicationDraft) { Text("返回调整标题和裁剪") }
            }
            else -> {
                Text("最终发布副本 · $title", style = MaterialTheme.typography.titleMedium)
                PublicationCopyPreview(finalCopy, "publication-final:${state.requestKey}:${finalCopy.sha256}")
                Text("图形从服务端返回的这份副本重新解析，文件摘要已核对。只有点击下方按钮才提交审核，审核通过前不会进入发现列表。")
                if (state.uncertain) {
                    Text("提交结果尚未确认，服务端可能已经收到。请先查询回执；重试仍使用同一请求，不会自动创建新提交。",
                        color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !state.busy, onClick = model::checkPublication) { Text("查询这次提交回执") }
                }
                Button(enabled = !state.busy, onClick = model::submitPublication) {
                    Text(if (state.uncertain) "用同一请求重试提交" else "确认提交审核")
                }
                if (!state.uncertain) TextButton(enabled = !state.busy, onClick = model::invalidatePublicationDraft) { Text("放弃此副本并重新准备") }
                Text("提交发出后，离开页面无法撤回远端请求。离页或重启后请先查看最近提交，避免另建重复请求。",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("本人提交回执", style = MaterialTheme.typography.titleMedium)
        TextButton(enabled = !state.busy && !state.uncertain && state.withdrawalTarget == null, onClick = model::refreshPublicationReceipts) { Text("从头刷新提交回执") }
        if (state.receiptsHasMore) TextButton(enabled = !state.busy && !state.uncertain && state.withdrawalTarget == null,
            onClick = model::loadMorePublicationReceipts) { Text("继续读取更早回执") }
        if (state.receipts.isEmpty() && !state.busy) Text("当前未读取到提交回执；读取失败时请重试，不代表远端没有提交。",
            style = MaterialTheme.typography.bodySmall)
        if (state.withdrawalUncertain) state.withdrawalTarget?.let { target ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("此版本撤回结果尚未确认", color = MaterialTheme.colorScheme.error)
                    Text("路线：${target.routeId}\n版本：${target.versionId}\n此前读取状态：${target.state}",
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !state.busy, onClick = { model.refreshPublicationVersion(target.versionId) }) { Text("查询这个版本的实际状态") }
                    TextButton(enabled = !state.busy && !state.uncertain && target.state in setOf("pending", "published"),
                        onClick = model::confirmPublicationWithdrawal) { Text("明确重试撤回这个版本") }
                    Text("网络失败不代表未撤回；离页不能收回已发送请求。请核对原版本，勿把重试当作撤回另一版本。",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        state.receipts.forEach { item -> key(item.versionId) { PublicationReceiptCard(item, model) } }
    }
    state.withdrawalTarget?.takeUnless { state.withdrawalUncertain }?.let { target ->
        AlertDialog(onDismissRequest = model::cancelPublicationWithdrawal,
            title = { Text("确认撤回这个版本？") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("路线：${target.routeId}\n版本：${target.versionId}\n此前读取状态：${target.state}")
                Text("仅撤回所选版本。其他版本、已经下载的个人副本和活动参考快照保持；服务端会重新核对权限和状态。")
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(enabled = !state.busy && !state.uncertain && target.state in setOf("pending", "published"),
                onClick = model::confirmPublicationWithdrawal) { Text("确认撤回这一版本") } },
            dismissButton = { TextButton(enabled = !state.busy, onClick = model::cancelPublicationWithdrawal) { Text("取消") } })
    }
}

@Composable
private fun PublicationCopyPreview(copy: PublicationCopy, identity: String) {
    Text("${copy.pointCount} 个点 · ${copy.segmentCount} 段\nSHA-256：${copy.sha256}", style = MaterialTheme.typography.bodySmall)
    key(identity) { RouteElevationAnalysisCard(copy.analysis, identity) }
}

@Composable
private fun PublicationReceiptCard(receipt: PublicationReceipt, model: CommunityViewModel) {
    val state = model.publicationState
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(receipt.title, style = MaterialTheme.typography.titleMedium)
            Text(when (receipt.state) {
                "pending" -> "已提交，等待审核"
                "published" -> "此版本审核已通过"
                "rejected" -> "审核未通过"
                "withdrawn" -> "已撤回"
                "removed" -> "已下架"
                else -> "状态待核实"
            })
            Text("路线：${receipt.routeId}\n请求：${receipt.requestKey}\n版本：${receipt.versionId}\nSHA-256：${receipt.sha256}",
                style = MaterialTheme.typography.bodySmall)
            Text("这里是此前读取的版本状态；审核通过不表示当前发现列表仍采用此版本。",
                style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !state.busy, onClick = { model.refreshPublicationVersion(receipt.versionId) }) { Text("刷新此版本状态") }
            TextButton(enabled = !state.busy && !state.uncertain,
                onClick = { model.startPublicationUpdate(receipt.versionId) }) { Text("为此路线准备新版本") }
            if (receipt.state in setOf("pending", "published")) {
                TextButton(enabled = !state.busy && !state.uncertain && !state.withdrawalUncertain,
                    onClick = { model.selectPublicationWithdrawal(receipt.versionId) }) { Text("选择撤回此版本…") }
            }
        }
    }
}
