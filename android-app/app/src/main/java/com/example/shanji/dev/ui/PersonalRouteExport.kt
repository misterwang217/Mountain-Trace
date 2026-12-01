package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class PersonalRouteExportState(val busy: Boolean = false, val message: String? = null)

/** Page-memory ticket. Leaving the detail cancels work not yet writing; started writes may finish. */
internal class VerifiedGpxExportController<T : Any>(
    private val read: (T) -> ByteArray,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PersonalRouteExportState) -> Unit,
    private val displayName: (T) -> String,
) {
    private var ticket = AtomicBoolean(false)
    private var pending: T? = null
    private var busy = false

    fun prepare(target: T, ready: (String) -> Unit) {
        if (busy || pending != null) return
        val token = AtomicBoolean(true)
        ticket = token; busy = true
        changed(PersonalRouteExportState(true))
        worker.execute {
            val result = runCatching { read(target) }
            post {
                if (!token.get()) return@post
                busy = false
                if (result.isSuccess) {
                    pending = target
                    changed(PersonalRouteExportState(true))
                    ready(displayName(target))
                } else changed(PersonalRouteExportState(message = "路线已变化或无法读取，请返回刷新后重试。"))
            }
        }
    }

    fun destination(write: ((ByteArray) -> Unit)?) {
        val target = pending ?: return
        pending = null
        val token = ticket
        if (!token.get()) return
        if (write == null) { busy = false; changed(PersonalRouteExportState()); return }
        busy = true
        worker.execute {
            val result = runCatching {
                check(token.get())
                val bytes = read(target) // Check again after the system picker, before opening destination.
                check(token.get())
                write(bytes)
            }
            post {
                if (!token.get()) return@post
                busy = false
                changed(PersonalRouteExportState(message = if (result.isSuccess)
                    "GPX 已导出；本机路线未更改。" else
                    "导出失败，目标文件可能不完整，请勿作为备份；本机路线未更改。"))
            }
        }
    }

    fun close() { ticket.set(false); busy = false; changed(PersonalRouteExportState()) }
}

/** Keeps the route-detail API while sharing the same safe export flow with historical references. */
internal class PersonalRouteExportController(
    read: (PersonalRouteRow) -> ByteArray,
    worker: Executor,
    post: (() -> Unit) -> Unit,
    changed: (PersonalRouteExportState) -> Unit,
) {
    private val delegate = VerifiedGpxExportController(read, worker, post, changed) {
        originalGpxDisplayName(it.title, null, "")
    }

    fun prepare(route: PersonalRouteRow, ready: (String) -> Unit) = delegate.prepare(route, ready)
    fun destination(write: ((ByteArray) -> Unit)?) = delegate.destination(write)
    fun close() = delegate.close()
}
