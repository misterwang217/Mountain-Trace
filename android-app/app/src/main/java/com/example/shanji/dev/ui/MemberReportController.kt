package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.util.UUID
import java.util.concurrent.Executor

data class MemberReportDraft(val reportId: String, val target: CommunityPreview, val category: String, val detail: String) {
    override fun toString() = "MemberReportDraft(reportId=$reportId, privateDetail=redacted)"
}
data class MemberReportUiState(
    val history: Boolean = false,
    val reports: List<MemberRiskReport> = emptyList(),
    val canLoadMore: Boolean = false,
    val active: Boolean = false,
    val busy: Boolean = false,
    val target: CommunityPreview? = null,
    val draft: MemberReportDraft? = null,
    val confirmation: Boolean = false,
    val uncertain: Boolean = false,
    val receipt: MemberRiskReport? = null,
    val error: String? = null,
    val message: String? = null,
)

/** Sends a private report for one explicitly selected public version, without local data writes. */
internal class MemberReportController(
    private val client: CommunityClient?, private val worker: Executor,
    private val post: (() -> Unit) -> Unit, private val changed: (MemberReportUiState) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var owner: String? = null
    private var current = MemberReportUiState()
    val state: MemberReportUiState get() = synchronized(lock) { current }

    fun open(target: CommunityPreview) = synchronized(lock) {
        generation++
        owner = client?.account()?.userId
        if (owner == null || target.state != "published") {
            update(MemberReportUiState(active = true, error = "请登录并明确选择可访问的社区版本。"))
        } else update(MemberReportUiState(active = true, target = target))
    }

    private var nextOffset = 0
    fun openHistory() = synchronized(lock) {
        generation++; owner = client?.account()?.userId; nextOffset = 0
        update(MemberReportUiState(active = true, history = true))
        loadHistory(true)
    }
    fun loadHistory(refresh: Boolean = false) = synchronized(lock) {
        if (!current.active || !current.history || current.busy || (!refresh && !current.canLoadMore) || client == null) return@synchronized
        val offset = if (refresh) 0 else nextOffset
        val request = ++generation
        update(current.copy(busy = true, error = null))
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching { synchronized(lock) { ensureOwner() }; checkNotNull(client).memberReports(20, offset) }
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (owner == null || client?.account()?.userId != owner) {
                    update(MemberReportUiState(active = true, history = true, error = "会话已变化，私有结果已清空。"))
                } else result.fold({ rows ->
                    nextOffset = offset + rows.size
                    update(current.copy(busy = false, reports = ((if (refresh) emptyList() else current.reports) + rows).distinctBy { it.id },
                        receipt = if (refresh) null else current.receipt, canLoadMore = rows.size == 20))
                }, { update(current.copy(busy = false, error = "历史读取未完成，请重试；当前列表保留。")) })
            } }
        }
    }
    fun queryHistory(id: String) = synchronized(lock) {
        val report = current.reports.find { it.id == id } ?: return@synchronized
        if (!current.active || !current.history || current.busy || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null))
        enqueue(request, { client.memberReport(report.id, report.versionId, report.category, report.detail) })
    }

    fun close() = synchronized(lock) { generation++; owner = null; update(MemberReportUiState()) }

    fun prepare(category: String, detail: String) = synchronized(lock) {
        val target = current.target ?: return@synchronized
        if (!current.active || current.busy || current.uncertain || current.receipt != null) return@synchronized
        val text = detail.trim()
        if (category !in setOf("privacy", "copyright", "danger", "misleading") || text.isBlank() || text.length > 2000) {
            update(current.copy(error = "请选择风险类别并填写 1–2000 字说明。")); return@synchronized
        }
        update(current.copy(draft = MemberReportDraft(UUID.randomUUID().toString().replace("-", ""), target, category, text),
            confirmation = true, error = null, message = null))
    }

    fun cancelConfirmation() = synchronized(lock) {
        if (!current.busy && !current.uncertain) update(current.copy(draft = null, confirmation = false))
    }

    fun submit() = synchronized(lock) {
        val draft = current.draft ?: return@synchronized
        if (!current.active || current.busy || current.receipt != null || (!current.confirmation && !current.uncertain) || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, confirmation = false, error = null, message = null))
        enqueue(request, {
            synchronized(lock) {
                if (!live(request)) throw CommunityException("stale_request")
                ensureOwner()
            }
            client.reportVersion(draft.target, draft.category, draft.detail, draft.reportId)
        }, submitting = true)
    }

    fun query() = synchronized(lock) {
        val draft = current.draft ?: return@synchronized
        if (!current.active || current.busy || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.memberReport(draft.reportId, draft.target.versionId, draft.category, draft.detail) })
    }

    private fun ensureOwner() {
        if (owner == null || client?.account()?.userId != owner) throw CommunityException("unauthorized")
    }
    private fun live(request: Long) = current.active && generation == request
    private fun update(value: MemberReportUiState) { current = value; changed(value) }
    private fun enqueue(request: Long, work: () -> MemberRiskReport, submitting: Boolean = false) {
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching { synchronized(lock) { ensureOwner() }; work() }
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (client?.account()?.userId != owner) {
                    owner = null
                    update(MemberReportUiState(active = true, error = "社区会话已变化，私有报告草稿已清空。"))
                    return@synchronized
                }
                result.fold({ receipt ->
                    update(current.copy(reports = current.reports.map { if (it.id == receipt.id) receipt else it }, busy = false, uncertain = false, confirmation = false, receipt = receipt,
                        error = null, message = if (receipt.state == "open") "已读取本人报告回执，等待非公开处理。"
                            else "已读取本人报告回执：已处理。具体管理说明不在成员接口公开。"))
                }, { failure ->
                    if ((failure as? CommunityException)?.code == "unauthorized") {
                        update(MemberReportUiState(active = true, error = "社区登录已失效，私有报告草稿已清空。"))
                    } else if (submitting && (failure as? CommunityException)?.code in setOf("invalid_report", "request_rejected", "forbidden")) {
                        update(current.copy(busy = false, confirmation = true, uncertain = false,
                            message = null, error = "服务拒绝此报告；可取消并修改，或核对后重试。"))
                    } else update(current.copy(busy = false, uncertain = current.uncertain || submitting, confirmation = false,
                        message = null, error = if (submitting || current.uncertain)
                            "报告结果尚未确认，可能已收到。请查询原报告编号，或明确重试同一内容；不要另建重复报告。"
                            else "报告状态读取未完成，请重试。"))
                })
            } }
        }
    }
}
