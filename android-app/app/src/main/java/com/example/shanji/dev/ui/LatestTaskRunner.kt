package com.example.shanji.dev.ui

import java.util.concurrent.ExecutorService

/** Serial display work: one running task, one replaceable pending task. Never used for persistence.
 * Tasks own their result/error presentation; an unexpected ordinary failure cannot strand newer work.
 */
internal class LatestTaskRunner(private val executor: ExecutorService) : AutoCloseable {
    private val lock = Any()
    private var pending: (() -> Unit)? = null
    private var scheduled = false
    private var closed = false

    fun submit(work: () -> Unit): Boolean = synchronized(lock) {
        if (closed) return false
        pending = work
        if (!scheduled) {
            scheduled = true
            try { executor.execute { drain() } }
            catch (_: Exception) {
                scheduled = false
                pending = null
                return false
            }
        }
        true
    }

    fun discardPending() = synchronized(lock) { pending = null }

    private fun drain() {
        while (true) {
            val work = synchronized(lock) {
                if (closed || pending == null) {
                    scheduled = false
                    return
                }
                pending.also { pending = null }
            }
            try { work?.invoke() } catch (_: Exception) { /* Newer work must still be drained. */ }
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        pending = null
    }
}
