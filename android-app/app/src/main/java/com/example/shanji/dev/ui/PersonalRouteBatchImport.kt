package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import java.util.Collections
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal const val PERSONAL_ROUTE_BATCH_MAX_FILES = 20

internal enum class PersonalRouteBatchOutcome { SAVED, SKIPPED }

internal data class PersonalRouteBatchResult(
    val index: Int,
    val title: String?,
    val outcome: PersonalRouteBatchOutcome,
    val routeId: String? = null,
    val revision: Long? = null,
)

internal data class PersonalRouteBatchImportState(
    val current: PersonalRouteImportState = PersonalRouteImportState(),
    val active: Boolean = false,
    val index: Int = 0,
    val total: Int = 0,
    val results: List<PersonalRouteBatchResult> = emptyList(),
    val awaitingNext: Boolean = false,
    val finished: Boolean = false,
    val message: String? = null,
) {
    val locked: Boolean get() = active
    val savedCount: Int get() = results.count { it.outcome == PersonalRouteBatchOutcome.SAVED }
    val skippedCount: Int get() = results.count { it.outcome == PersonalRouteBatchOutcome.SKIPPED }
}

/** Each item reuses single-file validation and explicit confirmation; the queue never saves itself. */
internal class PersonalRouteBatchImportController(
    private val save: (ByteArray, String) -> PersonalRouteRow,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PersonalRouteBatchImportState) -> Unit,
    private val saved: (PersonalRouteRow) -> Unit,
) {
    private var state = PersonalRouteBatchImportState()
    private var token = AtomicBoolean(false)
    private var pending: AtomicBoolean? = null
    private var loaders: List<() -> Pair<String?, ByteArray>> = emptyList()
    private var item: PersonalRouteImportController? = null
    private var itemGeneration = 0L
    private var batchSequence = 0L

    private fun update(value: PersonalRouteBatchImportState) { state = value; changed(value) }

    fun begin(launch: () -> Unit) {
        if (pending != null || state.locked) return
        token = AtomicBoolean(true)
        pending = token
        batchSequence++
        update(PersonalRouteBatchImportState(active = true, current = PersonalRouteImportState(busy = true)))
        try { launch() } catch (_: Exception) {
            pending = null
            update(PersonalRouteBatchImportState(message = "无法打开文件选择器，请稍后重试。"))
        }
    }

    fun destination(load: List<() -> Pair<String?, ByteArray>>?) {
        val ticket = pending ?: return
        pending = null
        if (!ticket.get()) return
        if (load.isNullOrEmpty()) {
            update(PersonalRouteBatchImportState())
            return
        }
        if (load.size > PERSONAL_ROUTE_BATCH_MAX_FILES) {
            update(PersonalRouteBatchImportState(message = "每批最多选择 20 份 GPX，未读取或保存文件，请重新选择。"))
            return
        }
        loaders = load.toList()
        update(PersonalRouteBatchImportState(active = true, total = loaders.size))
        loadItem(0)
    }

    private fun loadItem(position: Int) {
        val batchTicket = token
        val generation = ++itemGeneration
        var savedRow: PersonalRouteRow? = null
        update(state.copy(index = position + 1, current = PersonalRouteImportState(busy = true),
            awaitingNext = false, message = null))
        val controller = PersonalRouteImportController(save, worker, post, { current ->
            if (!batchTicket.get() || generation != itemGeneration) return@PersonalRouteImportController
            if (savedRow != null) {
                finishItem(savedRow)
            } else {
                val preview = current.preview?.let { it.copy(identity = "${it.identity}:batch:$batchSequence:${position + 1}") }
                update(state.copy(current = current.copy(preview = preview)))
            }
        }, { row ->
            // A save already committed before leaving still refreshes the shared route library.
            saved(row)
            if (batchTicket.get() && generation == itemGeneration) savedRow = row
        })
        item = controller
        controller.begin {}
        controller.destination(loaders[position])
    }

    private fun finishItem(savedRow: PersonalRouteRow?) {
        val savedItem = savedRow != null
        val result = PersonalRouteBatchResult(state.index,
            savedRow?.title ?: state.current.name.takeIf { it.isNotBlank() },
            if (savedItem) PersonalRouteBatchOutcome.SAVED else PersonalRouteBatchOutcome.SKIPPED,
            savedRow?.id, savedRow?.revision)
        val done = state.index == state.total
        itemGeneration++
        item = null
        val next = state.copy(current = PersonalRouteImportState(),
            results = Collections.unmodifiableList(state.results + result),
            active = !done, awaitingNext = !done, finished = done,
            message = if (done) "本批已处理完成；仅明确确认的文件已保存，未创建徒步活动。"
                else if (savedItem) "此份已保存；点击“下一份”继续预览。" else "此份已跳过；点击“下一份”继续预览。")
        if (done) loaders = emptyList()
        update(next)
    }

    fun editName(value: String) { if (state.active && !state.awaitingNext) item?.editName(value) }
    fun confirm() { if (state.active && !state.awaitingNext) item?.confirm() }
    fun matchingCopies(rows: List<PersonalRouteRow>): List<PersonalRouteRow> = item?.matchingCopies(rows).orEmpty()

    fun next() {
        if (!state.active || !state.awaitingNext || state.current.busy) return
        loadItem(state.index)
    }

    fun skip() {
        if (!state.active || state.awaitingNext || state.current.busy || state.index == 0) return
        val previous = item
        itemGeneration++
        item = null
        previous?.close()
        finishItem(savedRow = null)
    }

    fun close() {
        token.set(false)
        itemGeneration++
        item?.close()
        item = null
        loaders = emptyList()
        update(PersonalRouteBatchImportState())
        // Keep the picker slot until its callback, so an old result cannot enter a new batch.
    }
}
