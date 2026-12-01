package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.UUID
import java.util.concurrent.Executor

data class PublicationRouteChoice(val id: String, val title: String, val revision: Long, val sha256: String)
data class PublicationUiState(
    val active: Boolean = false,
    val busy: Boolean = false,
    val choices: List<PublicationRouteChoice> = emptyList(),
    val selectedRoute: PublicationRouteChoice? = null,
    val localCopy: PublicationCopy? = null,
    val serverCopy: PublicationCopy? = null,
    val receipt: PublicationReceipt? = null,
    val requestKey: String? = null,
    val uncertain: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val receipts: List<PublicationReceipt> = emptyList(),
    val receiptsHasMore: Boolean = false,
    val updateTarget: PublicationReceipt? = null,
    val withdrawalTarget: PublicationReceipt? = null,
    val withdrawalUncertain: Boolean = false,
)

/** Publication drafts and action targets are memory only; closing cannot recall an already sent POST. */
internal class PublicationController(
    private val client: CommunityClient?,
    private val listRoutes: () -> List<PersonalRouteRow>,
    private val readRoute: (String) -> PersonalRouteRow?,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PublicationUiState) -> Unit,
) {
    private data class Draft(val route: PublicationRouteChoice, val title: String, val trimStart: Int,
        val trimEnd: Int, val requestKey: String, val targetRouteId: String?)
    private val lock = Any()
    private var generation = 0L
    private var owner: String? = null
    private var draft: Draft? = null
    private var receiptsOffset = 0
    private var withdrawalReason: String? = null
    private var current = PublicationUiState()
    val state: PublicationUiState get() = synchronized(lock) { current }

    fun open() = synchronized(lock) {
        generation++
        draft = null
        receiptsOffset = 0
        withdrawalReason = null
        owner = client?.account()?.userId
        if (owner == null) {
            update(PublicationUiState(active = true, error = "请先登录社区后再发布。"))
            return@synchronized
        }
        update(PublicationUiState(active = true, busy = true))
        enqueue(generation, {
            val choices = listRoutes().map { PublicationRouteChoice(it.id, it.title, it.revision, it.sha256) }
            choices to checkNotNull(client).publications()
        }) { (choices, receipts) ->
            receiptsOffset = receipts.size
            update(current.copy(busy = false, choices = choices, receipts = receipts, receiptsHasMore = receipts.size == 20))
        }
    }

    fun close() = synchronized(lock) {
        generation++
        owner = null
        draft = null
        withdrawalReason = null
        update(PublicationUiState())
    }

    fun invalidateDraft() = synchronized(lock) {
        if (!current.active) return@synchronized
        if (current.uncertain) {
            update(current.copy(error = "此前提交结果仍未确认，请先查询原请求回执。"))
            return@synchronized
        }
        generation++
        draft = null
        update(current.copy(busy = false, selectedRoute = null, localCopy = null, serverCopy = null,
            receipt = null, requestKey = null, uncertain = false, error = null, message = null))
    }

    fun startNew() = synchronized(lock) {
        if (!current.active || current.busy || current.uncertain) return@synchronized
        invalidateDraft()
        update(current.copy(updateTarget = null, message = "将创建一条新的社区路线。"))
    }

    fun startUpdate(versionId: String) = synchronized(lock) {
        if (!current.active || current.busy || current.uncertain) return@synchronized
        val target = current.receipts.firstOrNull { it.versionId == versionId } ?: return@synchronized
        invalidateDraft()
        update(current.copy(updateTarget = target,
            message = "将为所选社区路线创建新的待审核版本；已有版本和个人原件不会被覆盖。"))
    }

    fun prepareLocal(routeId: String, expectedRevision: Long, title: String, trimStart: Int, trimEnd: Int) = synchronized(lock) {
        if (!current.active || current.busy || current.uncertain || client == null) return@synchronized
        val route = current.choices.firstOrNull { it.id == routeId && it.revision == expectedRevision }
        val name = title.trim()
        if (route == null || name.isBlank() || name.length > 120 || trimStart !in 0..20_000 || trimEnd !in 0..20_000) {
            invalidateDraft()
            update(current.copy(error = "请选择当前路线，并填写标题和有效的裁剪点数。"))
            return@synchronized
        }
        val prepared = Draft(route, name, trimStart, trimEnd, UUID.randomUUID().toString().replace("-", ""), current.updateTarget?.routeId)
        draft = prepared
        val request = ++generation
        update(current.copy(busy = true, selectedRoute = route, localCopy = null, serverCopy = null, receipt = null,
            requestKey = prepared.requestKey, uncertain = false, error = null, message = null))
        enqueue(request, {
            val source = checkedRoute(prepared)
            val copy = PublicationCopies.clean(source.gpxBytes, prepared.trimStart, prepared.trimEnd)
            checkedRoute(prepared)
            copy
        }) { copy -> update(current.copy(busy = false, localCopy = copy, message = "本机发布副本已生成；尚未上传。")) }
    }

    fun prepareServer() = synchronized(lock) {
        val selected = draft ?: return@synchronized
        val local = current.localCopy ?: return@synchronized
        if (!current.active || current.busy || current.receipt != null || current.uncertain || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, serverCopy = null, error = null, message = null))
        enqueue(request, {
            checkedRoute(selected)
            beforePost(request)
            val copy = client.preparePublication(local)
            checkedRoute(selected)
            copy
        }) { copy -> update(current.copy(busy = false, serverCopy = copy,
            message = "服务端发布副本已核对；请查看最终内容后明确提交。此步骤未创建发布版本。")) }
    }

    fun submit() = synchronized(lock) {
        val selected = draft ?: return@synchronized
        val copy = current.serverCopy ?: return@synchronized
        if (!current.active || current.busy || current.receipt != null || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, {
            checkedRoute(selected)
            beforePost(request)
            client.submitPublication(selected.requestKey, selected.title, copy, selected.targetRouteId)
        }, submitting = true) { receipt -> received(receipt) }
    }

    fun check() = synchronized(lock) {
        val selected = draft ?: return@synchronized
        val copy = current.serverCopy ?: return@synchronized
        if (!current.active || current.busy || client == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, {
            // A receipt query never submits again and remains useful if the selected source has since changed.
            client.publicationReceipt(selected.requestKey, selected.title, copy.sha256, selected.targetRouteId)
        }, checking = true) { receipt -> received(receipt) }
    }

    fun refreshReceipts() = readReceipts(false)
    fun loadMoreReceipts() = readReceipts(true)

    private fun readReceipts(append: Boolean) = synchronized(lock) {
        if (!current.active || current.busy || current.uncertain || current.withdrawalTarget != null || client == null ||
            append && !current.receiptsHasMore) return@synchronized
        val offset = if (append) receiptsOffset else 0
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.publications(limit = 20, offset = offset) }) { receipts ->
            receiptsOffset = offset + receipts.size
            update(current.copy(busy = false,
                receipts = ((if (append) current.receipts else emptyList()) + receipts).distinctBy { it.versionId },
                receiptsHasMore = receipts.size == 20,
                message = "已读取本人提交回执；列表可能随新提交变化，遗漏时请从头刷新。"))
        }
    }

    fun refreshVersion(versionId: String) = synchronized(lock) {
        if (!current.active || current.busy || client == null) return@synchronized
        val expected = current.receipts.firstOrNull { it.versionId == versionId }
            ?: current.withdrawalTarget?.takeIf { it.versionId == versionId } ?: return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.publicationVersion(expected) }, readingVersion = true) { actual ->
            rememberReceipt(actual)
            val withdrawal = current.withdrawalTarget?.takeIf { it.versionId == actual.versionId }
            val confirmed = withdrawal != null && actual.state == "withdrawn"
            val settled = withdrawal != null && actual.state in setOf("withdrawn", "removed", "rejected")
            if (settled) withdrawalReason = null
            update(current.copy(busy = false,
                withdrawalTarget = if (settled) null else if (withdrawal != null) actual else current.withdrawalTarget,
                withdrawalUncertain = if (settled) false else current.withdrawalUncertain,
                message = if (confirmed) "已读取该版本实际状态：已撤回。"
                    else if (settled) "已读取该版本实际状态：${stateText(actual.state)}。此终态无需再撤回，请以回读状态为准。"
                    else if (withdrawal != null && current.withdrawalUncertain)
                        "已读取该版本当前状态：${stateText(actual.state)}；此前撤回结果仍未确认，请继续查询或明确重试。"
                    else "已读取该版本实际状态：${stateText(actual.state)}。此状态不代表它是当前发现版本。"))
        }
    }

    fun selectWithdrawal(versionId: String) = synchronized(lock) {
        if (!current.active || current.busy || current.uncertain || current.withdrawalUncertain) return@synchronized
        val target = current.receipts.firstOrNull { it.versionId == versionId } ?: return@synchronized
        if (target.state !in setOf("pending", "published")) {
            update(current.copy(error = "该版本当前不可撤回，请先刷新实际状态。"))
            return@synchronized
        }
        withdrawalReason = null
        update(current.copy(withdrawalTarget = target, error = null, message = null))
    }

    fun cancelWithdrawal() = synchronized(lock) {
        if (current.busy || current.withdrawalUncertain) return@synchronized
        withdrawalReason = null
        update(current.copy(withdrawalTarget = null))
    }

    fun confirmWithdrawal(reason: String = "作者明确撤回此版本") = synchronized(lock) {
        val expected = current.withdrawalTarget ?: return@synchronized
        if (!current.active || current.busy || current.uncertain || client == null || expected.state !in setOf("pending", "published")) return@synchronized
        val message = withdrawalReason ?: reason.trim().takeIf { it.isNotBlank() && it.length <= 1000 } ?: return@synchronized
        withdrawalReason = message
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, {
            beforePost(request)
            client.withdrawPublication(expected, message)
        }, withdrawing = true) { actual ->
            rememberReceipt(actual)
            val confirmed = actual.state == "withdrawn"
            val settled = actual.state in setOf("withdrawn", "removed", "rejected")
            if (settled) withdrawalReason = null
            update(current.copy(busy = false, withdrawalTarget = if (settled) null else actual,
                withdrawalUncertain = !settled,
                message = if (confirmed) "已收到该版本撤回回执；其他版本及已保存的个人副本不会因此删除。"
                    else if (settled) "已读取该版本实际状态：${stateText(actual.state)}。此终态无需再撤回，请以回读状态为准。" else null,
                error = if (settled) null else "撤回结果尚未确认为已撤回。请查询该版本实际状态或明确重试。"))
        }
    }

    private fun rememberReceipt(receipt: PublicationReceipt) {
        update(current.copy(receipts = listOf(receipt) + current.receipts.filterNot { it.versionId == receipt.versionId },
            receipt = if (current.receipt?.versionId == receipt.versionId) receipt else current.receipt,
            updateTarget = if (current.updateTarget?.versionId == receipt.versionId) receipt else current.updateTarget))
    }

    private fun received(receipt: PublicationReceipt) {
        update(current.copy(busy = false, receipt = receipt, uncertain = false, error = null,
            receipts = listOf(receipt) + current.receipts.filterNot { it.requestKey == receipt.requestKey },
            message = "已收到提交回执，当前状态：${receipt.state}。提交不代表已进入发现列表。"))
    }
    private fun stateText(state: String) = when (state) {
        "pending" -> "待审核"
        "published" -> "审核已通过"
        "withdrawn" -> "已撤回"
        "rejected" -> "审核未通过"
        "removed" -> "已下架"
        else -> "未知"
    }
    private fun checkedRoute(value: Draft): PersonalRouteRow {
        val row = readRoute(value.route.id) ?: throw CommunityException("publication_source_changed")
        if (row.revision != value.route.revision || row.sha256 != value.route.sha256 || sha256(row.gpxBytes) != row.sha256) {
            throw CommunityException("publication_source_changed")
        }
        return row
    }
    private fun live(request: Long) = current.active && request == generation
    private fun ensureOwner() {
        if (owner == null || client?.account()?.userId != owner) throw CommunityException("unauthorized")
    }
    private fun beforePost(request: Long) = synchronized(lock) {
        if (!live(request)) throw CommunityException("stale_request")
        ensureOwner()
    }
    private fun update(value: PublicationUiState) { current = value; changed(value) }
    private fun <T> enqueue(request: Long, work: () -> T, submitting: Boolean = false, checking: Boolean = false,
        withdrawing: Boolean = false, readingVersion: Boolean = false,
        success: (T) -> Unit) {
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching { synchronized(lock) { ensureOwner() }; work() }
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (client?.account()?.userId != owner) {
                    draft = null
                    owner = null
                    update(PublicationUiState(active = true, error = "社区会话已变化，请重新登录后打开发布。"))
                    return@synchronized
                }
                result.fold(success, { failure ->
                    val code = (failure as? CommunityException)?.code
                    if (withdrawing) {
                        val uncertain = current.withdrawalUncertain || code !in setOf("unauthorized", "forbidden",
                            "request_rejected", "not_found", "stale_request")
                        update(current.copy(busy = false, withdrawalUncertain = uncertain, message = null,
                            error = if (uncertain) "撤回结果尚未确认，服务端可能已经收到。请查询此版本状态，或明确重试同一版本。"
                                else "此次撤回未得到确认；保留此前状态，请刷新该版本实际状态后再操作。"))
                        return@fold
                    }
                    if (readingVersion) {
                        update(current.copy(busy = false, message = null,
                            error = "读取该版本状态失败，当前显示的是此前回执，不能当作最新状态。请重试。"))
                        return@fold
                    }
                    val uncertain = current.uncertain || submitting && code !in setOf("unauthorized", "forbidden",
                        "request_rejected", "invalid_publication", "request_size_limit", "publication_source_changed", "stale_request")
                    val message = when {
                        checking && code == "not_found" -> "尚未查到该请求回执；可使用同一内容和请求重试。"
                        code == "publication_source_changed" && current.uncertain -> "原路线已变化，但此前提交结果仍未确认。请先查询原请求回执；不要当作未提交。"
                        uncertain -> "提交结果尚未确认。请查询回执，或使用当前相同内容和请求重试；不要当作未提交。"
                        code == "publication_source_changed" -> "原路线已修改、删除或校验失败，请重新选择并生成发布副本。"
                        code == "forbidden" -> "当前账号无权执行此发布操作。"
                        else -> "发布操作未完成，请重试；个人原件未改动。"
                    }
                    if (code == "publication_source_changed" && !current.uncertain) {
                        draft = null
                        update(current.copy(busy = false, localCopy = null, serverCopy = null, requestKey = null,
                            receipt = null, uncertain = false, error = message, message = null))
                    } else update(current.copy(busy = false, uncertain = uncertain, error = message, message = null))
                })
            } }
        }
    }
}
