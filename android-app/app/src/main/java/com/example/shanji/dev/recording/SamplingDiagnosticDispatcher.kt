package com.example.shanji.dev.recording

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal data class SamplingDiagnosticDispatchStats(
    val queued: Int,
    val completed: Long,
    val writeFailures: Long,
    val dropped: Long,
)

/** One process-wide writer prevents different services racing on the same rotating files.
 * Offers never wait for file I/O or queue space. Overflow loses diagnostic evidence, not track data.
 * Counters are in-memory only; the v1 log must still be treated as incomplete evidence.
 */
internal class SamplingDiagnosticDispatcher(capacity: Int = 128) : AutoCloseable {
    init { require(capacity > 0) }

    private val completed = AtomicLong()
    private val failures = AtomicLong()
    private val dropped = AtomicLong()
    internal val executor = ThreadPoolExecutor(
        1, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(capacity),
        { task -> Thread(task, "shanji-sampling-diagnostics").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(), // Never CallerRunsPolicy: sampling must not perform diagnostic I/O.
    ).apply { allowCoreThreadTimeOut(true) }

    fun offer(write: () -> Boolean): Boolean = try {
        executor.execute {
            try {
                if (!write()) failures.incrementAndGet()
            } catch (_: Exception) {
                failures.incrementAndGet()
            } finally {
                completed.incrementAndGet()
            }
        }
        true // Queued, not necessarily written.
    } catch (_: Exception) {
        dropped.incrementAndGet()
        false
    }

    fun stats() = SamplingDiagnosticDispatchStats(executor.queue.size, completed.get(), failures.get(), dropped.get())

    /** For owned test instances. Services must never close the process-wide dispatcher. */
    override fun close() { executor.shutdown() }

    companion object {
        val shared: SamplingDiagnosticDispatcher by lazy { SamplingDiagnosticDispatcher() }
    }
}
