package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.util.concurrent.Executor

sealed class GovernanceAction {
    data class Review(val version: CommunityPreview, val approve: Boolean, val reason: String) : GovernanceAction() {
        override fun toString() = "GovernanceReview(version=${version.versionId}, privateReason=redacted)"
    }
    data class Resolve(val report: AdminRiskReport, val remove: Boolean, val reason: String) : GovernanceAction() {
        override fun toString() = "GovernanceResolve(report=${report.id}, privateReason=redacted)"
    }
}

data class GovernanceUiState(
    val active: Boolean = false,
    val authorized: Boolean = false,
    val busy: Boolean = false,
    val versions: List<CommunityPreview> = emptyList(),
    val reports: List<AdminRiskReport> = emptyList(),
    val version: CommunityPreview? = null,
    val canonicalCopy: PublicationCopy? = null,
    val report: AdminRiskReport? = null,
    val action: GovernanceAction? = null,
    val uncertain: Boolean = false,
    val canLoadNextVersion: Boolean = false,
    val canLoadNextReports: Boolean = false,
    val error: String? = null,
    val message: String? = null,
)

/** Private administrative data lives only in this page; no local database or public client state. */
internal class GovernanceController(
    private val client: CommunityClient?,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (GovernanceUiState) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var owner: String? = null
    private var reportOffset = 0
    private var moderationOffset = 0
    private var current = GovernanceUiState()
    val state: GovernanceUiState get() = synchronized(lock) { current }

    fun open() = synchronized(lock) {
        generation++
        owner = client?.account()?.userId
        moderationOffset = 0
        reportOffset = 0
        update(GovernanceUiState(active = true))
        if (owner == null) { update(current.copy(error = "请先登录社区。")); return@synchronized }
        refresh()
    }

    fun close() = synchronized(lock) {
        generation++
        owner = null
        moderationOffset = 0
        reportOffset = 0
        update(GovernanceUiState())
    }

    fun refresh() = synchronized(lock) {
        if (!current.active || current.busy || current.action != null || client == null || owner == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, {
            client.adminCheck()
            client.moderationQueue(limit = 1, offset = 0) to client.riskQueue(limit = 20, offset = 0)
        }) { (versions, reports) ->
            moderationOffset = 0
            reportOffset = reports.size
            update(current.copy(authorized = true, busy = false, versions = versions, reports = reports,
                canLoadNextVersion = versions.size == 1, canLoadNextReports = reports.size == 20, message = "已核对管理权限并读取当前队列；此处不是完整历史。"))
        }
    }

    fun nextReports() = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || !current.canLoadNextReports || client == null) return@synchronized
        val offset = reportOffset
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.riskQueue(limit = 20, offset = offset) }) { reports ->
            reportOffset = offset + reports.size
            update(current.copy(busy = false, reports = (current.reports + reports).distinctBy { it.id },
                canLoadNextReports = reports.size == 20,
                message = "已加载更多风险。队列会变化；处理后或查漏请从头刷新。"))
        }
    }

    fun nextVersion() = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || !current.canLoadNextVersion || client == null) return@synchronized
        val offset = moderationOffset + 1
        val request = ++generation
        update(current.copy(busy = true, version = null, canonicalCopy = null, error = null, message = null))
        enqueue(request, { client.moderationQueue(limit = 1, offset = offset) }) { versions ->
            moderationOffset = offset
            update(current.copy(busy = false, versions = versions, canLoadNextVersion = versions.size == 1))
        }
    }

    fun openVersion(versionId: String) = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || client == null) return@synchronized
        val expected = current.versions.firstOrNull { it.versionId == versionId } ?: return@synchronized
        val request = ++generation
        update(current.copy(busy = true, version = null, canonicalCopy = null, report = null, error = null, message = null))
        enqueue(request, {
            val actual = client.adminVersion(expected)
            actual to if (actual.state == "pending") client.moderationCopy(actual) else null
        }) { (version, copy) ->
            update(current.copy(busy = false, version = version, canonicalCopy = copy,
                message = "已读取所选版本及规范副本；审核仍需理由和再次确认。"))
        }
    }

    fun openReport(reportId: String) = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || client == null) return@synchronized
        val expected = current.reports.firstOrNull { it.id == reportId } ?: return@synchronized
        val request = ++generation
        update(current.copy(busy = true, report = null, version = null, canonicalCopy = null, error = null, message = null))
        enqueue(request, { client.riskDetail(expected) }) { report ->
            update(current.copy(busy = false, report = report, message = "已读取这条非公开风险报告；处理仍需理由和再次确认。"))
        }
    }

    fun selectReview(approve: Boolean, reason: String) = synchronized(lock) {
        val version = current.version ?: return@synchronized
        if (!ready() || current.busy || current.action != null || version.state != "pending" || current.canonicalCopy?.sha256 != version.sha256) return@synchronized
        val text = reason.trim().takeIf { it.isNotBlank() && it.length <= 1000 }
            ?: run { update(current.copy(error = "请填写 1–1000 字的处理理由。")); return@synchronized }
        update(current.copy(action = GovernanceAction.Review(version, approve, text), error = null, message = null))
    }

    fun selectResolution(remove: Boolean, reason: String) = synchronized(lock) {
        val report = current.report ?: return@synchronized
        if (!ready() || current.busy || current.action != null || report.state != "open") return@synchronized
        val text = reason.trim().takeIf { it.isNotBlank() && it.length <= 1000 }
            ?: run { update(current.copy(error = "请填写 1–1000 字的处理理由。")); return@synchronized }
        update(current.copy(action = GovernanceAction.Resolve(report, remove, text), error = null, message = null))
    }

    fun cancelConfirmation() = synchronized(lock) {
        if (current.busy || current.uncertain) return@synchronized
        update(current.copy(action = null))
    }

    fun confirmAction() = synchronized(lock) {
        val action = current.action ?: return@synchronized
        if (!ready() || current.busy || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        when (action) {
            is GovernanceAction.Review -> enqueue(request, {
                beforePost(request)
                client.reviewVersion(action.version, action.approve, action.reason)
            }, mutating = true) { actual -> versionRead(actual) }
            is GovernanceAction.Resolve -> enqueue(request, {
                beforePost(request)
                client.resolveRisk(action.report, action.remove, action.reason)
            }, mutating = true) { actual -> reportRead(actual) }
        }
    }

    fun queryAction() = synchronized(lock) {
        val action = current.action ?: return@synchronized
        if (!ready() || current.busy || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        when (action) {
            is GovernanceAction.Review -> enqueue(request, { client.adminVersion(action.version) }) { versionRead(it) }
            is GovernanceAction.Resolve -> enqueue(request, { client.riskDetail(action.report) }) { reportRead(it) }
        }
    }

    private fun versionRead(actual: CommunityPreview) {
        val terminal = actual.state != "pending"
        update(current.copy(busy = false, version = actual,
            canonicalCopy = if (terminal) null else current.canonicalCopy,
            versions = if (terminal) current.versions.filterNot { it.versionId == actual.versionId } else current.versions,
            action = if (terminal) null else current.action, uncertain = !terminal,
            message = "已读取该版本实际状态：${governanceVersionLabel(actual.state)}。这不表示当前发现版本，也不归因为本次操作。",
            error = if (terminal) null else "审核结果尚未确认，请查询原版本状态或明确重试原决定。"))
    }

    private fun reportRead(actual: AdminRiskReport) {
        val terminal = actual.state == "resolved"
        if (terminal && current.reports.any { it.id == actual.id }) reportOffset = (reportOffset - 1).coerceAtLeast(0)
        update(current.copy(busy = false, report = actual,
            reports = if (terminal) current.reports.filterNot { it.id == actual.id } else current.reports,
            action = if (terminal) null else current.action, uncertain = !terminal,
            message = if (terminal) "已读取风险报告实际状态：已处理（${governanceResolutionLabel(actual.resolution)}）。此状态不归因为本次操作。"
                else "已读取风险报告实际状态：未处理。",
            error = if (terminal) null else "处理结果尚未确认，请查询原报告或明确重试原决定。"))
    }

    private fun ready() = current.active && current.authorized && owner != null
    private fun live(request: Long) = current.active && generation == request
    private fun ensureOwner() {
        if (owner == null || client?.account()?.userId != owner) throw CommunityException("unauthorized")
    }
    private fun beforePost(request: Long) = synchronized(lock) {
        if (!live(request)) throw CommunityException("stale_request")
        ensureOwner()
    }
    private fun update(value: GovernanceUiState) { current = value; changed(value) }
    private fun <T> enqueue(request: Long, work: () -> T, mutating: Boolean = false, success: (T) -> Unit) {
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching { synchronized(lock) { ensureOwner() }; work() }
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (client?.account()?.userId != owner) {
                    owner = null
                    update(GovernanceUiState(active = true, error = "社区会话已变化，私有管理内容已清空。"))
                    return@synchronized
                }
                result.fold(success, { failure ->
                    val code = (failure as? CommunityException)?.code
                    if (code in setOf("unauthorized", "forbidden")) {
                        update(GovernanceUiState(active = true, error = "管理权限不可用，私有内容已清空。请重新核对权限。"))
                    } else update(current.copy(busy = false, uncertain = current.uncertain || mutating, message = null,
                        error = if (mutating || current.uncertain) "处理结果尚未确认。请查询精确目标，或明确重试同一决定与理由。"
                            else "管理数据读取未完成；保留的状态不是最新确认，请重试。"))
                })
            } }
        }
    }
}

internal fun governanceVersionLabel(state: String) = when (state) {
    "pending" -> "待审核"
    "published" -> "版本审核已通过"
    "rejected" -> "审核未通过"
    "withdrawn" -> "已撤回"
    "removed" -> "已下架"
    else -> "未知"
}
internal fun governanceResolutionLabel(value: String?) = when (value) {
    "remove" -> "下架处理"
    "dismiss" -> "关闭报告"
    else -> "处理方式待核实"
}
