package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun GovernanceScreen(model: CommunityViewModel) {
    val state = model.governanceState
    BackHandler { model.closeGovernance() }
    var reason by remember(state.version?.versionId, state.report?.id) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = model::closeGovernance) { Text("关闭管理页面") }
        Text("待审与非公开风险", style = MaterialTheme.typography.titleLarge)
        Text("管理内容仅在本页内存中保留。离页清空；已发送的操作仍可能在服务端完成。")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it) }
        TextButton(enabled = !state.busy && state.action == null, onClick = model::refreshGovernance) { Text("核对权限并刷新队列") }
        if (!state.authorized) return@Column
        Text("待审版本（每页一项）")
        state.versions.forEach { item ->
            TextButton(enabled = !state.busy && state.action == null, onClick = { model.openModerationVersion(item.versionId) }) {
                Text("审核 ${item.title} · ${item.versionId}")
            }
        }
        if (state.canLoadNextVersion) TextButton(enabled = !state.busy && state.action == null, onClick = model::nextModerationVersion) { Text("下一项待审") }
        Text("未处理风险（每批20项；队列变化时请从头刷新）")
        state.reports.forEach { report ->
            TextButton(enabled = !state.busy && state.action == null, onClick = { model.openRiskReport(report.id) }) { Text("${report.category} · ${report.id}") }
        }
        if (state.canLoadNextReports) TextButton(enabled = !state.busy && state.action == null, onClick = model::nextRiskReports) { Text("加载更多风险") }
        state.version?.let { version ->
            Text("${version.title}\n路线 ${version.routeId}\n版本 ${version.versionId}\nSHA-256 ${version.sha256}\n已读取状态：${governanceVersionLabel(version.state)}")
            Text("审核通过只表示此版本状态，不表示它仍是当前发现版本；图形不证明实地安全。")
            state.canonicalCopy?.let { copy ->
                val identity = "moderation:${version.versionId}:${copy.sha256}"
                key(identity) { RouteElevationAnalysisCard(copy.analysis, identity) }
            }
            if (version.state == "pending" && state.canonicalCopy != null && state.action == null) {
                OutlinedTextField(reason, { reason = it.take(1000) }, label = { Text("审核理由") }, enabled = !state.busy)
                TextButton(enabled = !state.busy && reason.isNotBlank(), onClick = { model.selectReview(true, reason) }) { Text("选择通过审核") }
                TextButton(enabled = !state.busy && reason.isNotBlank(), onClick = { model.selectReview(false, reason) }) { Text("选择拒绝审核") }
            }
        }
        state.report?.let { report ->
            Text("私有报告 ${report.id}\n报告人 ${report.reporter}\n版本 ${report.versionId}\n类别 ${report.category}\n${report.detail}\n已读取状态：${report.state}")
            report.reason?.let { Text("处理理由：$it") }
            report.resolution?.let { Text("处理决定：${governanceResolutionLabel(it)}") }
            if (report.state == "open" && state.action == null) {
                OutlinedTextField(reason, { reason = it.take(1000) }, label = { Text("处理理由") }, enabled = !state.busy)
                TextButton(enabled = !state.busy && reason.isNotBlank(), onClick = { model.selectRiskResolution(true, reason) }) { Text("选择移除报告涉及版本") }
                TextButton(enabled = !state.busy && reason.isNotBlank(), onClick = { model.selectRiskResolution(false, reason) }) { Text("选择关闭报告（不移除）") }
            }
        }
        state.action?.let { action ->
            val description = when (action) {
                is GovernanceAction.Review -> "版本 ${action.version.versionId}\n${if (action.approve) "通过审核" else "拒绝审核"}\n理由：${action.reason}"
                is GovernanceAction.Resolve -> "报告 ${action.report.id}\n版本 ${action.report.versionId}\n${if (action.remove) "移除涉及版本" else "关闭报告，不移除"}\n理由：${action.reason}"
            }
            if (state.uncertain) {
                Text("操作结果未知；保留原目标和决定。\n$description")
                TextButton(enabled = !state.busy, onClick = model::queryGovernanceAction) { Text("查询原目标实际状态") }
                TextButton(enabled = !state.busy, onClick = model::confirmGovernanceAction) { Text("明确重试同一决定") }
            } else AlertDialog(onDismissRequest = model::cancelGovernanceAction,
                title = { Text("确认发送管理决定？") }, text = { Text(description) },
                confirmButton = { TextButton(enabled = !state.busy, onClick = model::confirmGovernanceAction) { Text("确认发送") } },
                dismissButton = { TextButton(enabled = !state.busy, onClick = model::cancelGovernanceAction) { Text("取消") } })
        }
    }
}

@Composable
fun MemberReportScreen(model: CommunityViewModel) {
    val state = model.memberReportState
    BackHandler { model.closeMemberReport() }
    var category by remember { mutableStateOf("privacy") }
    var detail by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = model::closeMemberReport) { Text("关闭报告页面") }
        Text("非公开报告具体版本", style = MaterialTheme.typography.titleLarge)
        state.target?.let { Text("${it.title}\n路线 ${it.routeId}\n版本 ${it.versionId}\nSHA-256 ${it.sha256}") }
        Text("报告进入私有处理队列，不会成为公开评论。离页清空本机草稿；已发送请求可能仍会完成，关闭不会自动重发。")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it) }
        if (state.history) {
            Text("我的风险报告（每批20项）")
            Text("重新登录后可查回本人已提交的报告。列表为读取时状态；新增报告时请从头刷新。")
            TextButton(enabled = !state.busy, onClick = model::refreshMemberHistory) { Text("从头刷新") }
            state.reports.forEach { report ->
                Text("报告 ${report.id}\n版本 ${report.versionId}\n类别 ${report.category}\n${report.detail}\n状态 ${report.state}")
                TextButton(enabled = !state.busy, onClick = { model.queryMemberHistory(report.id) }) { Text("刷新此报告状态") }
            }
            if (state.canLoadMore) TextButton(enabled = !state.busy, onClick = model::nextMemberHistory) { Text("加载更多本人报告") }
            if (!state.busy && state.error == null && state.reports.isEmpty()) Text("暂无本人报告。")
            return@Column
        }
        if (state.draft == null && state.receipt == null) {
            listOf("privacy" to "隐私", "copyright" to "版权", "danger" to "危险", "misleading" to "误导").forEach { (value, label) ->
                TextButton(enabled = !state.busy, onClick = { category = value }) { Text("${if (category == value) "● " else "○ "}$label") }
            }
            OutlinedTextField(detail, { detail = it.take(2000) }, label = { Text("具体说明（最多2000字）") }, enabled = !state.busy)
            Button(enabled = !state.busy && detail.isNotBlank(), onClick = { model.prepareMemberReport(category, detail) }) { Text("核对报告内容") }
        }
        state.receipt?.let {
            Text("本人报告编号 ${it.id}\n具体版本 ${it.versionId}\n已读取状态 ${it.state}")
            TextButton(enabled = !state.busy, onClick = model::queryMemberReport) { Text("刷新本人报告状态") }
        }
        state.draft?.let { draft ->
            val description = "版本 ${draft.target.versionId}\n类别 ${draft.category}\n${draft.detail}\n报告编号 ${draft.reportId}"
            if (state.confirmation) AlertDialog(onDismissRequest = model::cancelMemberReport,
                title = { Text("确认发送非公开报告？") }, text = { Text(description) },
                confirmButton = { TextButton(enabled = !state.busy, onClick = { detail = ""; model.submitMemberReport() }) { Text("确认发送") } },
                dismissButton = { TextButton(enabled = !state.busy, onClick = model::cancelMemberReport) { Text("取消") } })
            if (state.uncertain) {
                Text("结果未知，请查询原报告或重试相同内容。\n$description")
                TextButton(enabled = !state.busy, onClick = model::queryMemberReport) { Text("查询本人原报告") }
                TextButton(enabled = !state.busy, onClick = model::submitMemberReport) { Text("明确重试同一报告") }
            }
        }
    }
}
