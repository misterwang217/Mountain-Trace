package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.util.concurrent.Executor

class CurrentInviteCode internal constructor(private val value: String) {
    val id: String get() = InviteCodes.hash(value)
    fun reveal(): String = value
    override fun toString() = "CurrentInviteCode(redacted)"
}
sealed class AccessAction {
    class Create(val code: String, val uses: Int, val ttl: Int) : AccessAction() {
        val id: String = InviteCodes.hash(code)
        override fun toString() = "CreateInvite(id=$id, code=redacted)"
    }
    data class Revoke(val invite: AdminInvite) : AccessAction()
    data class Restrict(val user: AdminUser, val reason: String) : AccessAction() {
        override fun toString() = "RestrictUser(id=${user.userId}, privateReason=redacted)"
    }
}
data class AccessUiState(
    val active: Boolean = false, val authorized: Boolean = false, val busy: Boolean = false,
    val invites: List<AdminInvite> = emptyList(), val audits: List<IdentityAuditEntry> = emptyList(),
    val invite: AdminInvite? = null, val currentCode: CurrentInviteCode? = null,
    val user: AdminUser? = null, val action: AccessAction? = null, val uncertain: Boolean = false,
    val inviteOffset: Int = 0, val auditOffset: Int = 0,
    val canLoadInvites: Boolean = false, val canLoadAudit: Boolean = false,
    val error: String? = null, val message: String? = null,
) {
    override fun toString() = "AccessUiState(active=$active, authorized=$authorized, busy=$busy, privateContent=redacted)"
}

/** Administrative page state is memory only. Closing cannot recall requests already sent. */
internal class AccessController(
    private val client: CommunityClient?, private val worker: Executor,
    private val post: (() -> Unit) -> Unit, private val changed: (AccessUiState) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var owner: String? = null
    private var current = AccessUiState()
    val state: AccessUiState get() = synchronized(lock) { current }
    fun open() = synchronized(lock) {
        generation++; owner = client?.account()?.userId
        update(AccessUiState(active = true))
        if (owner == null) update(current.copy(error = "请先登录社区。")) else refresh()
    }
    fun close() = synchronized(lock) { generation++; owner = null; update(AccessUiState()) }
    fun refresh() = synchronized(lock) {
        if (!current.active || current.busy || current.action != null || client == null || owner == null) return@synchronized
        val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, {
            client.adminCheck()
            client.adminInvites(20, 0) to client.identityAudit(20, 0)
        }) { (invites, audits) -> update(current.copy(authorized = true, busy = false, invites = invites,
            audits = audits, inviteOffset = 0, auditOffset = 0, canLoadInvites = invites.size == 20,
            canLoadAudit = audits.size == 20, message = "已核对管理权限并读取邀请及身份审计；每页最多20项。")) }
    }
    fun nextInvites() = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || !current.canLoadInvites || client == null) return@synchronized
        val offset = current.inviteOffset + 20; val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.adminInvites(20, offset) }) { items -> update(current.copy(busy = false,
            invites = items, inviteOffset = offset, canLoadInvites = items.size == 20)) }
    }
    fun nextAudit() = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || !current.canLoadAudit || client == null) return@synchronized
        val offset = current.auditOffset + 20; val request = ++generation
        update(current.copy(busy = true, error = null, message = null))
        enqueue(request, { client.identityAudit(20, offset) }) { items -> update(current.copy(busy = false,
            audits = items, auditOffset = offset, canLoadAudit = items.size == 20)) }
    }
    fun prepareInvite(uses: Int, ttl: Int) = synchronized(lock) {
        if (!ready() || current.busy || current.action != null) return@synchronized
        if (uses !in 1..100 || ttl !in 1..604800) {
            update(current.copy(error = "使用次数应为1–100，有效秒数应为1–604800。")); return@synchronized
        }
        update(current.copy(action = AccessAction.Create(InviteCodes.create(), uses, ttl), currentCode = null,
            error = null, message = null))
    }
    fun openInvite(id: String) = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || client == null) return@synchronized
        if (!validInviteId(id)) { update(current.copy(error = "邀请标识无效。")); return@synchronized }
        val request = ++generation; update(current.copy(busy = true, currentCode = current.currentCode?.takeIf { it.id == id }, error = null, message = null))
        enqueue(request, { client.adminInvite(id) }) { actual -> rememberInvite(actual, "已读取该邀请实际状态，旧邀请码明文不可从服务器找回。") }
    }
    fun selectRevoke() = synchronized(lock) {
        val invite = current.invite ?: return@synchronized
        if (!ready() || current.busy || current.action != null || invite.revoked) return@synchronized
        update(current.copy(action = AccessAction.Revoke(invite), error = null, message = null))
    }
    fun lookupUser(id: String) = synchronized(lock) {
        if (!ready() || current.busy || current.action != null || client == null) return@synchronized
        if (!id.matches(Regex("[0-9a-f]{32}"))) { update(current.copy(error = "请输入已知的32位账号标识。")); return@synchronized }
        val request = ++generation; update(current.copy(busy = true, user = null, error = null, message = null))
        enqueue(request, { client.adminUser(id) }) { actual -> update(current.copy(busy = false, user = actual,
            message = "已读取此账号实际状态；未查询或显示邮箱。")) }
    }
    fun selectRestriction(reason: String) = synchronized(lock) {
        val user = current.user ?: return@synchronized
        if (!ready() || current.busy || current.action != null || !user.active) return@synchronized
        if (user.userId == owner) { update(current.copy(error = "不能限制当前管理账号。")); return@synchronized }
        val text = reason.trim()
        if (text.isBlank() || text.length > 500) { update(current.copy(error = "请填写1–500字限制理由。")); return@synchronized }
        update(current.copy(action = AccessAction.Restrict(user, text), error = null, message = null))
    }
    fun cancel() = synchronized(lock) {
        if (!current.busy && !current.uncertain) update(current.copy(action = null))
    }
    fun confirm() = synchronized(lock) {
        val action = current.action ?: return@synchronized
        if (!ready() || current.busy || client == null) return@synchronized
        val request = ++generation; update(current.copy(busy = true, error = null, message = null))
        when (action) {
            is AccessAction.Create -> enqueue(request, { beforePost(request); client.createInvite(action.code, action.uses, action.ttl) }, true) { invite ->
                update(current.copy(currentCode = CurrentInviteCode(action.code)))
                rememberInvite(invite, "已读取新邀请实际状态。邀请码仅在本页短暂显示，离页无法找回。")
            }
            is AccessAction.Revoke -> enqueue(request, { beforePost(request); client.revokeInvite(action.invite) }, true) { invite -> revokeRead(invite) }
            is AccessAction.Restrict -> enqueue(request, { beforePost(request); client.restrictUser(action.user, action.reason) }, true) { user -> userRead(user) }
        }
    }
    fun queryAction() = synchronized(lock) {
        val action = current.action ?: return@synchronized
        if (!ready() || current.busy || client == null) return@synchronized
        val request = ++generation; update(current.copy(busy = true, error = null, message = null))
        when (action) {
            is AccessAction.Create -> enqueue(request, { client.adminInvite(action.id) }) { invite ->
                update(current.copy(currentCode = CurrentInviteCode(action.code)))
                rememberInvite(invite, "已读取该邀请实际状态；不再创建另一邀请码。明文只保留在本页。")
            }
            is AccessAction.Revoke -> enqueue(request, { client.adminInvite(action.invite.id) }) { revokeRead(it) }
            is AccessAction.Restrict -> enqueue(request, { client.adminUser(action.user.userId) }) { userRead(it) }
        }
    }
    private fun rememberInvite(invite: AdminInvite, message: String) {
        update(current.copy(busy = false, invite = invite, action = null, uncertain = false,
            invites = (listOf(invite) + current.invites.filterNot { it.id == invite.id }).take(20), error = null, message = message))
    }
    private fun revokeRead(invite: AdminInvite) {
        val settled = invite.revoked
        update(current.copy(busy = false, invite = invite,
            invites = current.invites.map { if (it.id == invite.id) invite else it },
            action = if (settled) null else current.action, uncertain = !settled,
            message = if (settled) "已读取邀请实际状态：已撤销。此状态不归因为本次操作。" else "已读取邀请实际状态：尚未撤销。",
            error = if (settled) null else "撤销结果仍未确认，请查询原邀请或明确重试原操作。"))
    }
    private fun userRead(user: AdminUser) {
        val settled = !user.active
        update(current.copy(busy = false, user = user, action = if (settled) null else current.action,
            uncertain = !settled, message = if (settled) "已读取账号实际状态：已限制。既有本机副本和活动不会删除，此状态不归因为本次操作。"
                else "已读取账号实际状态：仍可用。",
            error = if (settled) null else "限制结果仍未确认，请查询原账号或明确重试同一理由。"))
    }
    private fun ready() = current.active && current.authorized && owner != null
    private fun live(request: Long) = current.active && generation == request
    private fun beforePost(request: Long) = synchronized(lock) {
        if (!live(request)) throw CommunityException("stale_request")
        ensureOwner()
    }
    private fun ensureOwner() { if (owner == null || client?.account()?.userId != owner) throw CommunityException("unauthorized") }
    private fun validInviteId(id: String) = id.matches(Regex("[0-9a-f]{64}"))
    private fun update(value: AccessUiState) { current = value; changed(value) }
    private fun <T> enqueue(request: Long, work: () -> T, mutating: Boolean = false, success: (T) -> Unit) {
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching { synchronized(lock) { ensureOwner() }; work() }
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (client?.account()?.userId != owner) {
                    owner = null; update(AccessUiState(active = true, error = "社区会话已变化，私有管理内容已清空。")); return@synchronized
                }
                result.fold(success, { failure ->
                    val code = (failure as? CommunityException)?.code
                    if (code in setOf("unauthorized", "forbidden")) {
                        update(AccessUiState(active = true, error = "管理对象或权限不可用，私有内容已清空，请重新核对权限或账号标识。"))
                    } else {
                        val unknown = current.uncertain || mutating && code !in setOf("invalid_access_request", "request_rejected", "not_found")
                        update(current.copy(busy = false, uncertain = unknown, message = null,
                            error = if (unknown) "操作结果未知，请查询原目标或明确重试相同请求；不会自动发送。"
                                else "操作未完成，保留的状态不是最新确认。请核对后重试。"))
                    }
                })
            } }
        }
    }
}
