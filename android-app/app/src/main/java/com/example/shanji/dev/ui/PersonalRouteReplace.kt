package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class PersonalRouteReplacement(val original: PersonalRouteRow, val preview: VerifiedRoutePreview,
    val bytes: ByteArray, val originalPoints: Int)
internal data class PersonalRouteReplaceState(val busy: Boolean = false,
    val proposal: PersonalRouteReplacement? = null, val message: String? = null) {
    val locked: Boolean get() = busy || proposal != null
}

/** An outstanding system picker keeps its own slot even when the page is closed. */
internal class PersonalRouteReplaceController(
    private val read: (PersonalRouteRow) -> ByteArray,
    private val replace: (PersonalRouteRow, ByteArray) -> PersonalRouteRow,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PersonalRouteReplaceState) -> Unit,
    private val saved: (PersonalRouteRow) -> Unit,
) {
    private var token = AtomicBoolean(false)
    private var pending: Pair<PersonalRouteRow, AtomicBoolean>? = null
    private var state = PersonalRouteReplaceState()
    private fun update(value: PersonalRouteReplaceState) { state = value; changed(value) }

    fun begin(route: PersonalRouteRow, launch: () -> Unit) {
        if (pending != null || state.locked) return
        token = AtomicBoolean(true)
        pending = route to token
        update(PersonalRouteReplaceState(busy = true))
        try { launch() } catch (_: Exception) { destination(null) }
    }

    fun destination(load: (() -> ByteArray)?) {
        val (route, ticket) = pending ?: return
        pending = null
        if (!ticket.get()) return
        if (load == null) { update(PersonalRouteReplaceState()); return }
        worker.execute {
            val result = runCatching {
                check(ticket.get())
                val original = read(route)
                val bytes = load().copyOf()
                val originalPreview = VerifiedRoutePreviewLoader.personal(route.copy(gpxBytes = original))
                val preview = VerifiedRoutePreviewLoader.personal(route.copy(gpxBytes = bytes, sha256 = sha256(bytes)))
                read(route) // Do not offer confirmation for an obsolete target.
                PersonalRouteReplacement(route, preview, bytes, originalPreview.sourcePointCount)
            }
            post {
                if (!ticket.get()) return@post
                update(result.fold(onSuccess = {
                    if (it.original.gpxBytes.contentEquals(it.bytes))
                        PersonalRouteReplaceState(message = "文件内容相同，未生成新修订。")
                    else PersonalRouteReplaceState(proposal = it)
                }, onFailure = { PersonalRouteReplaceState(message = "无法准备替换，请检查 GPX 或返回刷新；原路线未更改。") }))
            }
        }
    }

    fun confirm() {
        val proposal = state.proposal ?: return
        if (state.busy) return
        val ticket = token
        update(state.copy(busy = true, message = null))
        worker.execute {
            val result = runCatching { check(ticket.get()); replace(proposal.original, proposal.bytes) }
            post {
                result.getOrNull()?.let(saved) // A write already started may finish after leaving.
                if (!ticket.get()) return@post
                update(result.fold(onSuccess = { PersonalRouteReplaceState(message = "已保存本地修订 ${it.revision}；如需参考，请重新选择路线。") },
                    onFailure = { PersonalRouteReplaceState(message = "替换失败，路线可能已变化；请返回刷新后重试。") }))
            }
        }
    }

    fun close() { token.set(false); update(PersonalRouteReplaceState()) }
}
