package com.example.shanji.dev.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.shanji.dev.community.CommunityPreview
import com.example.shanji.dev.domain.track.RouteElevationAnalysis

@Composable
fun CommunityScreen(model: CommunityViewModel, onBack: () -> Unit, onOpenPersonalRoutes: () -> Unit) {
    val state = model.state
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val owner = LocalContext.current.communityLifecycleOwner()
    DisposableEffect(model, owner) {
        val binding = CommunityPageLifecycleBinding(owner) { visible ->
            if (!visible) password = ""
            model.setVisible(visible)
        }
        onDispose { binding.close(); password = "" }
    }
    fun back() {
        if (model.accessState.active) model.closeAccess()
        else if (model.enrollmentState.active) model.closeEnrollment()
        else if (model.governanceState.active) model.closeGovernance()
        else if (model.memberReportState.active) model.closeMemberReport()
        else if (model.publicationState.active) model.closePublication()
        else if (state.selectedPreview != null) model.backToList() else {
            password = ""
            model.setVisible(false)
            onBack()
        }
    }
    val openPersonalRoutes = {
        password = ""
        model.setVisible(false)
        onOpenPersonalRoutes()
    }
    BackHandler { back() }
    if (state.configured && state.visible && state.account != null && model.publicationState.active) {
        PublicationScreen(model)
        return
    }
    if (state.visible && state.account != null && model.accessState.active) { AccessScreen(model); return }
    if (state.visible && state.account != null && model.governanceState.active) { GovernanceScreen(model); return }
    if (state.visible && state.account != null && model.memberReportState.active) { MemberReportScreen(model); return }
    if (state.configured && state.visible && state.account == null && model.enrollmentState.active) {
        EnrollmentScreen(model)
        return
    }
    if (!state.configured) {
        Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
            TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterStart).size(72.dp, 56.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                Text("‹ 返回", style = MaterialTheme.typography.titleMedium)
            }
            Text("社区", style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.fillMaxWidth().padding(top = 100.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            MountainArtwork(Modifier.size(180.dp, 100.dp), landscape = true)
            Spacer(Modifier.height(16.dp))
            Text("发现更多山野路线", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("社区功能准备中", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("敬请期待更丰富的户外内容", color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(28.dp))
            OutlinedButton(onClick = openPersonalRoutes, modifier = Modifier.size(240.dp, 56.dp),
                shape = RoundedCornerShape(12.dp)) { Text("返回我的路线", style = MaterialTheme.typography.titleMedium) }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = { back() }) { Text(if (state.selectedPreview != null) "返回社区列表" else "返回我的") }
        Text("社区路线", style = MaterialTheme.typography.titleLarge)
        Text("这里展示社区发布副本。浏览和保存不会上传本机活动，也不会开始记录。",
            style = MaterialTheme.typography.bodySmall)
        if (!state.configured) {
            Column(Modifier.fillMaxWidth().padding(vertical = 64.dp),
                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("山野 · 相遇", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineMedium)
                Text("发现更多山野路线", style = MaterialTheme.typography.titleLarge)
                Text("社区功能准备中", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = openPersonalRoutes) { Text("打开个人路线库") }
            return@Column
        }
        if (!state.visible) return@Column
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (state.account == null) {
            OutlinedTextField(email, { email = it.take(254) }, label = { Text("邮箱") },
                singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
            OutlinedTextField(password, { password = it.take(128) }, label = { Text("密码") },
                singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Button(enabled = !state.busy && email.isNotBlank() && password.length >= 12, onClick = {
                val supplied = password
                password = ""
                model.login(email.trim(), supplied)
            }) { Text("登录社区") }
            TextButton(enabled = !state.busy, onClick = { password = ""; model.openEnrollment() }) { Text("受邀注册／验证邮箱／恢复验证邮件") }
            Text("使用已验证邮箱的受邀账号。登录凭据不保存在本机，离开页面会清空密码。",
                style = MaterialTheme.typography.bodySmall)
        } else {
            Text("已登录社区", style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = { password = ""; model.logout() }) { Text("退出社区") }
            TextButton(enabled = !state.busy, onClick = model::openPublication) { Text("准备发布路线／查看我的提交") }
            TextButton(enabled = !state.busy, onClick = model::openGovernance) { Text("核对管理权限／待审与风险") }
            TextButton(enabled = !state.busy, onClick = model::openAccess) { Text("邀请管理／账号限制／身份审计") }
            TextButton(enabled = !state.busy, onClick = model::openMemberHistory) { Text("我的风险报告／历史处理状态") }
            val preview = state.selectedPreview
            if (preview != null) {
                CommunityVersionPreview(preview)
                TextButton(enabled = !state.busy, onClick = model::openMemberReport) { Text("非公开报告此版本") }
                Button(enabled = !state.busy, onClick = model::downloadSelected) { Text("保存此版本到个人路线库") }
                Text("保存时重新检查发布权限与文件摘要；同一版本重复保存会保留你的本机编辑。",
                    style = MaterialTheme.typography.bodySmall)
            } else {
                TextButton(enabled = !state.busy, onClick = model::refresh) { Text("刷新路线") }
                if (state.items.isEmpty() && !state.busy && state.error == null) Text("暂时没有可浏览的路线。")
                state.items.forEach { item ->
                    key(item.versionId) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleMedium)
                                Text("${item.pointCount} 个点 · ${item.segmentCount} 段", style = MaterialTheme.typography.bodySmall)
                                TextButton(enabled = !state.busy, onClick = { model.openPreview(item.versionId) }) { Text("查看此版本") }
                            }
                        }
                    }
                }
                if (state.canLoadMore) TextButton(enabled = !state.busy, onClick = model::loadMore) { Text("加载更多") }
            }
            TextButton(onClick = openPersonalRoutes) { Text("打开个人路线库") }
        }
    }
}

@Composable
private fun CommunityVersionPreview(preview: CommunityPreview) {
    val identity = "community:${preview.routeId}:${preview.versionId}:${preview.sha256}"
    val prepared by produceState<Pair<String, RouteElevationAnalysis?>?>(null, identity, preview) {
        value = null
        value = try { identity to withContext(Dispatchers.Default) { communityPreviewAnalysis(preview) } }
        catch (failure: CancellationException) { throw failure }
        catch (_: Exception) { identity to null }
    }
    Text(preview.title, style = MaterialTheme.typography.titleLarge)
    Text("社区路线：${preview.routeId}\n版本：${preview.versionId}\nSHA-256：${preview.sha256}",
        style = MaterialTheme.typography.bodySmall)
    Text("${preview.pointCount} 个点 · ${preview.segmentCount} 段 · 清理规则 ${preview.policy}")
    Text("图形来自此版本公开剖面，尚未校验下载文件。海拔缺失会保留未知，不代表道路通行或实地安全。",
        style = MaterialTheme.typography.bodySmall)
    val result = prepared?.takeIf { it.first == identity }
    when {
        result == null -> Text("正在准备路线图…")
        result.second == null -> Text("暂时无法绘制此版本，可返回列表重试。", color = MaterialTheme.colorScheme.error)
        else -> key(identity) { RouteElevationAnalysisCard(checkNotNull(result.second), identity) }
    }
}

private tailrec fun Context.communityLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.communityLifecycleOwner()
    else -> null
}
