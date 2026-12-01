package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
fun AccessScreen(model: CommunityViewModel) {
    val state = model.accessState
    var uses by remember { mutableStateOf("1") }
    var ttl by remember { mutableStateOf("3600") }
    var userId by remember { mutableStateOf("") }
    var reason by remember(state.user?.userId) { mutableStateOf("") }
    var reveal by remember(state.currentCode?.id) { mutableStateOf(false) }
    val usesValue = uses.toIntOrNull()
    val ttlValue = ttl.toIntOrNull()
    BackHandler { model.closeAccess() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = model::closeAccess) { Text("关闭邀请与账号管理") }
        Text("邀请、账号限制与身份审计", style = MaterialTheme.typography.titleLarge)
        Text("私有内容只保留在本页内存，离页或后台清空。已发出的请求可能仍在服务器完成。")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it) }
        TextButton(enabled = !state.busy && state.action == null, onClick = model::refreshAccess) { Text("核对权限并刷新第一页") }
        if (!state.authorized) return@Column
        Text("创建邀请", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(uses, { uses = it.filter(Char::isDigit).take(3) }, label = { Text("可使用次数（1–100）") }, enabled = !state.busy && state.action == null)
        OutlinedTextField(ttl, { ttl = it.filter(Char::isDigit).take(6) }, label = { Text("有效秒数（1–604800）") }, enabled = !state.busy && state.action == null)
        Button(enabled = !state.busy && state.action == null && usesValue != null && usesValue in 1..100 && ttlValue != null && ttlValue in 1..604800,
            onClick = { model.prepareAccessInvite(checkNotNull(uses.toIntOrNull()), checkNotNull(ttl.toIntOrNull())) }) { Text("准备邀请并核对参数") }
        state.currentCode?.let { code ->
            Text("本页创建的邀请标识：${code.id}")
            Text("明文只在此页临时保留；关闭或后台后无法找回。不会自动复制、保存或发给其他人。")
            if (reveal) Text(code.reveal(), style = MaterialTheme.typography.bodyLarge)
            else TextButton(onClick = { reveal = true }) { Text("显示本次邀请码") }
        }
        Text("邀请状态（每页最多20项）", style = MaterialTheme.typography.titleMedium)
        state.invites.forEach { invite ->
            TextButton(enabled = !state.busy && state.action == null, onClick = { model.openAccessInvite(invite.id) }) {
                Text("${invite.id}\n剩余 ${invite.remaining} 次 · ${if (invite.revoked) "已撤销" else "未撤销"} · 到期 ${accessTime(invite.expiresAt)}")
            }
        }
        if (state.canLoadInvites) TextButton(enabled = !state.busy && state.action == null, onClick = model::nextAccessInvites) { Text("下一页邀请") }
        state.invite?.let { invite ->
            Text("所选邀请：${invite.id}\n此前读取：剩余 ${invite.remaining} 次，${if (invite.revoked) "已撤销" else "未撤销"}，到期 ${accessTime(invite.expiresAt)}")
            Text("到期显示为本地时区。服务器仍会检查时间、剩余次数和撤销状态，未撤销不等于保证当前可用。")
            TextButton(enabled = !state.busy && state.action == null, onClick = { model.openAccessInvite(invite.id) }) { Text("刷新此邀请状态") }
            TextButton(enabled = !state.busy && state.action == null && !invite.revoked, onClick = model::selectAccessRevoke) { Text("选择撤销这个邀请") }
        }
        Text("查询已知账号", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(userId, { userId = it.take(32) }, label = { Text("已知账号标识（32位）") }, enabled = !state.busy && state.action == null)
        TextButton(enabled = !state.busy && state.action == null && userId.matches(Regex("[0-9a-f]{32}")), onClick = { model.lookupAccessUser(userId) }) { Text("读取此账号状态") }
        state.user?.let { user ->
            Text("账号 ${user.userId}\n此前读取：${if (user.active) "可用" else "已限制"}，${if (user.verified) "邮箱已验证" else "邮箱未验证"}，${if (user.isAdmin) "管理员" else "普通成员"}")
            TextButton(enabled = !state.busy && state.action == null, onClick = { model.lookupAccessUser(user.userId) }) { Text("刷新这个账号状态") }
            if (user.active) {
                OutlinedTextField(reason, { reason = it.take(500) }, label = { Text("限制理由（1–500字）") }, enabled = !state.busy && state.action == null)
                TextButton(enabled = !state.busy && state.action == null && reason.isNotBlank(), onClick = { model.selectAccessRestriction(reason) }) { Text("选择限制这个账号") }
            }
            Text("限制使社区会话失效；不删除本机资料，也不会自动下架其既有发布版本。内容风险应单独处理。")
        }
        Text("身份操作审计（每页最多20项）", style = MaterialTheme.typography.titleMedium)
        state.audits.forEach { item ->
            Text("#${item.id} · ${item.action}\n操作账号 ${item.actor}\n对象 ${item.subject}\n理由 ${item.reason.ifBlank { "无附加理由" }}\n${accessTime(item.at)}", style = MaterialTheme.typography.bodySmall)
        }
        if (state.canLoadAudit) TextButton(enabled = !state.busy && state.action == null, onClick = model::nextAccessAudit) { Text("下一页身份审计") }
        state.action?.let { action ->
            val description = when (action) {
                is AccessAction.Create -> "创建邀请标识 ${action.id}\n可用 ${action.uses} 次，有效 ${action.ttl} 秒。\n返回后才可明确显示本次明文；无法从旧记录找回明文。"
                is AccessAction.Revoke -> "撤销邀请 ${action.invite.id}。"
                is AccessAction.Restrict -> "限制账号 ${action.user.userId}\n理由：${action.reason}"
            }
            if (state.uncertain) {
                Text("结果未知；保留原目标和请求。\n$description")
                TextButton(enabled = !state.busy, onClick = model::queryAccessAction) { Text("查询原目标实际状态") }
                TextButton(enabled = !state.busy, onClick = model::confirmAccessAction) { Text("明确重试相同请求") }
            } else AlertDialog(onDismissRequest = model::cancelAccessAction,
                title = { Text("确认发送管理操作？") }, text = { Text(description) },
                confirmButton = { TextButton(enabled = !state.busy, onClick = model::confirmAccessAction) { Text("确认发送") } },
                dismissButton = { TextButton(enabled = !state.busy, onClick = model::cancelAccessAction) { Text("取消") } })
        }
    }
}

private fun accessTime(seconds: Double): String = DateFormat.getDateTimeInstance().format(Date((seconds * 1000).toLong()))
