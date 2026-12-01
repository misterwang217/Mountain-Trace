package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class PersonalRouteImportState(
    val busy: Boolean = false,
    val preview: VerifiedRoutePreview? = null,
    val name: String = "",
    val message: String? = null,
    val queuePending: Boolean = false,
) {
    val locked: Boolean get() = busy || preview != null || queuePending
}

internal fun personalRouteImportName(displayName: String?): String =
    displayName?.substringBeforeLast('.')?.trim()?.take(120)?.takeIf(String::isNotEmpty) ?: "导入路线"

/** The outstanding picker owns a slot until its callback, even after page disposal. */
internal class PersonalRouteImportController(
    private val save: (ByteArray, String) -> PersonalRouteRow,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PersonalRouteImportState) -> Unit,
    private val saved: (PersonalRouteRow) -> Unit,
) {
    private var token = AtomicBoolean(false)
    private var pending: AtomicBoolean? = null
    private var bytes: ByteArray? = null
    private var state = PersonalRouteImportState()
    private fun update(value: PersonalRouteImportState) { state = value; changed(value) }

    fun begin(launch: () -> Unit) {
        if (pending != null || state.locked) return
        token = AtomicBoolean(true)
        pending = token
        update(PersonalRouteImportState(busy = true))
        try { launch() } catch (_: Exception) {
            pending = null
            update(PersonalRouteImportState(message = "无法打开文件选择器，请稍后重试。"))
        }
    }

    fun destination(load: (() -> Pair<String?, ByteArray>)?) {
        val ticket = pending ?: return
        pending = null
        if (!ticket.get()) return
        if (load == null) { update(PersonalRouteImportState()); return }
        worker.execute {
            val result = runCatching {
                check(ticket.get())
                val (name, input) = load()
                val copy = input.copyOf()
                Triple(personalRouteImportName(name), copy, VerifiedRoutePreviewLoader.importCandidate(copy))
            }
            post {
                if (!ticket.get()) return@post
                result.fold(onSuccess = { (name, content, preview) ->
                    bytes = content
                    update(PersonalRouteImportState(preview = preview, name = name))
                }, onFailure = {
                    bytes = null
                    update(PersonalRouteImportState(message = "无法预览，请选择 1 MiB 以内的有效 WGS84 GPX；未创建路线。"))
                })
            }
        }
    }

    fun matchingCopies(rows: List<PersonalRouteRow>): List<PersonalRouteRow> =
        bytes?.let { matchingPersonalRouteCopies(rows, it) } ?: emptyList()

    fun editName(value: String) {
        if (!state.busy && state.preview != null) update(state.copy(name = value, message = null))
    }

    fun confirm() {
        if (state.busy || state.preview == null) return
        val name = state.name.trim()
        if (name.isEmpty() || name.length > 120) {
            update(state.copy(message = "名称须为 1 至 120 个字符。")); return
        }
        val content = bytes ?: return
        val ticket = token
        update(state.copy(busy = true, message = null))
        worker.execute {
            val result = runCatching { check(ticket.get()); save(content.copyOf(), name) }
            post {
                result.getOrNull()?.let(saved)
                if (!ticket.get()) return@post
                result.fold(onSuccess = {
                    bytes = null
                    update(PersonalRouteImportState(message = "路线已加入，未创建徒步活动；若列表未显示，请检查当前搜索、来源及相同文件筛选。"))
                }, onFailure = {
                    update(state.copy(busy = false, message = "保存失败，预览已保留，请重试。"))
                })
            }
        }
    }

    fun close() { token.set(false); bytes = null; update(PersonalRouteImportState()) }
}
