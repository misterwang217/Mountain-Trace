package com.example.shanji.dev.ui

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.BuildConfig
import com.example.shanji.dev.community.CommunityAccount
import com.example.shanji.dev.community.CommunityClient
import com.example.shanji.dev.community.CommunityException
import com.example.shanji.dev.community.CommunityPreview
import com.example.shanji.dev.community.VerifiedCommunityDownload
import com.example.shanji.dev.data.CommunityRouteDownloadRepository
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.PersonalRouteRepository
import java.util.concurrent.Executor
import java.util.concurrent.Executors

data class CommunityUiState(
    val configured: Boolean = false,
    val visible: Boolean = false,
    val account: CommunityAccount? = null,
    val busy: Boolean = false,
    val items: List<CommunityPreview> = emptyList(),
    val selectedPreview: CommunityPreview? = null,
    val error: String? = null,
    val message: String? = null,
    val canLoadMore: Boolean = false,
    val savedRoutesRevision: Long = 0,
)

/** Real UI requests and tests share this controller. No state contains a password, token, or raw response. */
internal class CommunityController(
    private val client: CommunityClient?,
    private val saveDownload: (VerifiedCommunityDownload) -> Unit,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (CommunityUiState) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var closed = false
    private var pendingLogin = false
    private var nextOffset = 0
    private var savedRevision = 0L
    private var current = CommunityUiState(configured = client != null)
    val state: CommunityUiState get() = synchronized(lock) { current }

    fun setVisible(visible: Boolean) {
        var resume = false
        var revoke: (() -> Unit)? = null
        synchronized(lock) {
            if (closed || current.visible == visible) return
            generation++
            if (!visible && pendingLogin) revoke = client?.beginLogout()
            pendingLogin = false
            nextOffset = 0
            update(current.copy(visible = visible, account = client?.account(), busy = false, items = emptyList(),
                selectedPreview = null, error = null, message = null, canLoadMore = false))
            resume = visible && current.account != null
        }
        revoke?.let { action -> worker.execute { runCatching(action) } }
        if (resume) refresh()
    }

    fun login(email: String, password: String) {
        val activeClient = client ?: return
        synchronized(lock) {
            if (!ready() || current.busy) return
            val action = try { activeClient.beginLogin(email, password) } catch (failure: Exception) {
                update(current.copy(error = error(failure), message = null)); return
            }
            val request = ++generation
            pendingLogin = true
            nextOffset = 0
            update(current.copy(account = null, busy = true, items = emptyList(), selectedPreview = null,
                error = null, message = null, canLoadMore = false))
            enqueue(request, {
                action()
                activeClient.discover(limit = PAGE_SIZE, offset = 0)
            }) { rows ->
                pendingLogin = false
                nextOffset = rows.size
                update(current.copy(account = activeClient.account(), busy = false, items = rows,
                    canLoadMore = rows.size == PAGE_SIZE, message = "已登录社区。"))
            }
        }
    }

    fun refresh() {
        val activeClient = client ?: return
        synchronized(lock) {
            if (!ready() || current.busy) return
            val request = ++generation
            nextOffset = 0
            update(current.copy(account = activeClient.account(), busy = true, items = emptyList(), selectedPreview = null,
                error = null, message = null, canLoadMore = false))
            enqueue(request, {
                activeClient.me()
                activeClient.discover(limit = PAGE_SIZE, offset = 0)
            }) { rows ->
                nextOffset = rows.size
                update(current.copy(account = activeClient.account(), busy = false, items = rows, canLoadMore = rows.size == PAGE_SIZE))
            }
        }
    }

    fun loadMore() {
        val activeClient = client ?: return
        synchronized(lock) {
            if (!ready() || current.busy || !current.canLoadMore || current.selectedPreview != null) return
            val request = ++generation
            val offset = nextOffset
            update(current.copy(busy = true, error = null, message = null))
            enqueue(request, { activeClient.discover(limit = PAGE_SIZE, offset = offset) }) { rows ->
                nextOffset = offset + rows.size
                update(current.copy(account = activeClient.account(), busy = false,
                    items = (current.items + rows).distinctBy { it.versionId }, canLoadMore = rows.size == PAGE_SIZE))
            }
        }
    }

    fun openPreview(versionId: String) {
        val activeClient = client ?: return
        synchronized(lock) {
            if (!ready() || current.busy || current.items.none { it.versionId == versionId }) return
            val request = ++generation
            update(current.copy(busy = true, selectedPreview = null, error = null, message = null))
            enqueue(request, { activeClient.preview(versionId) }) { preview ->
                update(current.copy(account = activeClient.account(), busy = false, selectedPreview = preview))
            }
        }
    }

    fun backToList() = synchronized(lock) {
        if (!ready()) return@synchronized
        generation++
        update(current.copy(busy = false, selectedPreview = null, error = null, message = null))
    }

    fun downloadSelected() {
        val activeClient = client ?: return
        synchronized(lock) {
            val selected = current.selectedPreview ?: return
            if (!ready() || current.busy) return
            val request = ++generation
            update(current.copy(busy = true, error = null, message = null))
            enqueue(request, {
                val downloaded = activeClient.download(selected)
                // Page close and local commit share this gate; neither can overtake the other silently.
                synchronized(lock) {
                    if (!live(request)) throw CommunityException("stale_request")
                    activeClient.withCurrentDownload(downloaded) { saveDownload(downloaded) }
                    savedRevision++
                }
            }) {
                update(current.copy(account = activeClient.account(), busy = false,
                    message = "已保存到个人路线库；退出社区后仍可离线使用。"))
            }
        }
    }

    fun logout() {
        val activeClient = client ?: return
        synchronized(lock) {
            if (closed) return
            val revoke = activeClient.beginLogout()
            val request = ++generation
            pendingLogin = false
            nextOffset = 0
            update(current.copy(account = null, busy = false, items = emptyList(), selectedPreview = null,
                error = null, canLoadMore = false, message = "已在本机退出社区。"))
            worker.execute {
                val result = runCatching(revoke)
                post { synchronized(lock) {
                    if (live(request)) update(current.copy(message = if (result.isSuccess) "已退出社区。"
                        else "已在本机退出；远端退出尚未确认。"))
                } }
            }
        }
    }

    fun close() {
        setVisible(false)
        synchronized(lock) { closed = true; generation++ }
    }

    fun syncSession() = synchronized(lock) {
        if (closed || pendingLogin) return@synchronized
        val account = client?.account()
        if (account == current.account) return@synchronized
        generation++
        pendingLogin = false
        update(current.copy(account = account, busy = false, items = emptyList(), selectedPreview = null,
            canLoadMore = false, error = if (account == null) "社区登录已失效，请重新登录。" else null, message = null))
    }

    private fun ready(): Boolean = !closed && current.configured && current.visible
    private fun live(request: Long): Boolean = ready() && generation == request
    private fun update(value: CommunityUiState) { current = value.copy(savedRoutesRevision = savedRevision); changed(current) }
    private fun <T> enqueue(request: Long, work: () -> T, success: (T) -> Unit) {
        worker.execute {
            if (!synchronized(lock) { live(request) }) return@execute
            val result = runCatching(work)
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                result.fold(success, { failure ->
                    pendingLogin = false
                    val account = client?.account()
                    update(current.copy(account = account, busy = false, error = error(failure), message = null,
                        items = if (account == null) emptyList() else current.items,
                        selectedPreview = if (account == null) null else current.selectedPreview,
                        canLoadMore = account != null && current.canLoadMore))
                })
            } }
        }
    }
    private fun error(failure: Throwable): String = when ((failure as? CommunityException)?.code) {
        "invalid_credentials" -> "请输入有效邮箱和 12–128 位密码。"
        "unauthorized", "stale_request" -> "社区登录已失效，请重新登录；个人资料仍可离线使用。"
        "forbidden" -> "此内容当前不可访问，请返回列表刷新。"
        "network_unavailable", "network_timeout", "service_unavailable" -> "暂时无法连接社区，请稍后重试。"
        "rate_limited" -> "请求过于频繁，请稍后重试。"
        else -> "社区操作未完成，请重试；已保存的个人资料未改动。"
    }
    private companion object { const val PAGE_SIZE = 1 }
}

class CommunityViewModel(application: Application) : AndroidViewModel(application) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val database = lazy { ImportDatabase.open(getApplication()) }
    internal val client = BuildConfig.COMMUNITY_BASE_URL.takeIf { it.isNotBlank() }
        ?.let { runCatching { CommunityClient(it) }.getOrNull() }
    private val bridge by lazy { CommunityRouteDownloadRepository(checkNotNull(client), PersonalRouteRepository(database.value)) }
    var state by mutableStateOf(CommunityUiState(configured = client != null))
        private set
    private val controller = CommunityController(client, { bridge.save(it) }, worker,
        { action -> main.post { action() } }, { state = it })
    var publicationState by mutableStateOf(PublicationUiState())
        private set
    private val publications = PublicationController(client, { PersonalRouteRepository(database.value).list() },
        { PersonalRouteRepository(database.value).get(it) }, worker, { action -> main.post { action() } }, {
            publicationState = it
            controller.syncSession()
        })

    var governanceState by mutableStateOf(GovernanceUiState())
        private set
    private val governance = GovernanceController(client, worker, { action -> main.post { action() } }, {
        governanceState = it; controller.syncSession()
    })
    var memberReportState by mutableStateOf(MemberReportUiState())
        private set
    private val memberReports = MemberReportController(client, worker, { action -> main.post { action() } }, {
        memberReportState = it; controller.syncSession()
    })
    var accessState by mutableStateOf(AccessUiState())
        private set
    private val access = AccessController(client, worker, { action -> main.post { action() } }, {
        accessState = it; controller.syncSession()
    })
    fun openAccess() { if (state.visible && state.account != null && !state.busy) {
        publications.close(); governance.close(); memberReports.close(); enrollment.close(); access.open()
    } }
    fun closeAccess() = access.close()
    fun refreshAccess() = access.refresh()
    fun nextAccessInvites() = access.nextInvites()
    fun nextAccessAudit() = access.nextAudit()
    fun prepareAccessInvite(uses: Int, ttl: Int) = access.prepareInvite(uses, ttl)
    fun openAccessInvite(id: String) = access.openInvite(id)
    fun selectAccessRevoke() = access.selectRevoke()
    fun lookupAccessUser(id: String) = access.lookupUser(id)
    fun selectAccessRestriction(reason: String) = access.selectRestriction(reason)
    fun cancelAccessAction() = access.cancel()
    fun confirmAccessAction() = access.confirm()
    fun queryAccessAction() = access.queryAction()
    var enrollmentState by mutableStateOf(EnrollmentUiState())
        private set
    private val enrollment = EnrollmentController(client, worker, { action -> main.post { action() } }, {
        enrollmentState = it
    })
    fun openEnrollment() {
        if (state.configured && state.visible && state.account == null && !state.busy) {
            access.close(); publications.close(); governance.close(); memberReports.close(); enrollment.open()
        }
    }
    fun closeEnrollment() = enrollment.close()
    fun chooseEnrollment(step: EnrollmentStep) = enrollment.choose(step)
    fun registerEnrollment(email: String, password: String, invitation: String) = enrollment.register(email, password, invitation)
    fun verifyEnrollment(token: String) = enrollment.verify(token)
    fun resendEnrollment(email: String, password: String) = enrollment.resend(email, password)

    fun openGovernance() { if (state.visible && state.account != null && !state.busy) {
        access.close(); publications.close(); memberReports.close(); governance.open()
    } }
    fun closeGovernance() = governance.close()
    fun refreshGovernance() = governance.refresh()
    fun nextRiskReports() = governance.nextReports()
    fun nextModerationVersion() = governance.nextVersion()
    fun openModerationVersion(id: String) = governance.openVersion(id)
    fun openRiskReport(id: String) = governance.openReport(id)
    fun selectReview(approve: Boolean, reason: String) = governance.selectReview(approve, reason)
    fun selectRiskResolution(remove: Boolean, reason: String) = governance.selectResolution(remove, reason)
    fun cancelGovernanceAction() = governance.cancelConfirmation()
    fun confirmGovernanceAction() = governance.confirmAction()
    fun queryGovernanceAction() = governance.queryAction()
    fun openMemberReport() { val preview = state.selectedPreview ?: return
        if (state.visible && state.account != null && !state.busy) {
            access.close(); publications.close(); governance.close(); memberReports.open(preview)
        }
    }
    fun openMemberHistory() { if (state.visible && state.account != null && !state.busy) {
        access.close(); publications.close(); governance.close(); memberReports.openHistory()
    } }
    fun refreshMemberHistory() = memberReports.loadHistory(true)
    fun nextMemberHistory() = memberReports.loadHistory()
    fun queryMemberHistory(id: String) = memberReports.queryHistory(id)
    fun closeMemberReport() = memberReports.close()
    fun prepareMemberReport(category: String, detail: String) = memberReports.prepare(category, detail)
    fun cancelMemberReport() = memberReports.cancelConfirmation()
    fun submitMemberReport() = memberReports.submit()
    fun queryMemberReport() = memberReports.query()

    fun setVisible(visible: Boolean) {
        controller.setVisible(visible)
        if (!visible) { access.close(); publications.close(); governance.close(); memberReports.close(); enrollment.close() }
    }
    fun login(email: String, password: String) { access.close(); enrollment.close(); publications.close(); governance.close(); memberReports.close(); controller.login(email, password) }
    fun refresh() = controller.refresh()
    fun loadMore() = controller.loadMore()
    fun openPreview(versionId: String) = controller.openPreview(versionId)
    fun backToList() = controller.backToList()
    fun downloadSelected() = controller.downloadSelected()
    fun logout() { controller.logout(); access.close(); enrollment.close(); publications.close(); governance.close(); memberReports.close() }
    fun openPublication() { if (state.visible && state.account != null && !state.busy) { access.close(); governance.close(); memberReports.close(); publications.open() } }
    fun closePublication() = publications.close()
    fun invalidatePublicationDraft() = publications.invalidateDraft()
    fun prepareLocal(routeId: String, expectedRevision: Long, title: String, trimStart: Int, trimEnd: Int) =
        publications.prepareLocal(routeId, expectedRevision, title, trimStart, trimEnd)
    fun prepareServerPublication() = publications.prepareServer()
    fun submitPublication() = publications.submit()
    fun checkPublication() = publications.check()
    fun loadMorePublicationReceipts() = publications.loadMoreReceipts()
    fun refreshPublicationReceipts() = publications.refreshReceipts()
    fun startNewPublication() = publications.startNew()
    fun startPublicationUpdate(versionId: String) = publications.startUpdate(versionId)
    fun refreshPublicationVersion(versionId: String) = publications.refreshVersion(versionId)
    fun selectPublicationWithdrawal(versionId: String) = publications.selectWithdrawal(versionId)
    fun cancelPublicationWithdrawal() = publications.cancelWithdrawal()
    fun confirmPublicationWithdrawal() = publications.confirmWithdrawal()
    override fun onCleared() {
        controller.close()
        access.close()
        enrollment.close()
        governance.close(); memberReports.close()
        publications.close()
        worker.execute { if (database.isInitialized()) database.value.close() }
        worker.shutdown()
        super.onCleared()
    }
}
