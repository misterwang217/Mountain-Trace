package com.example.shanji.dev.recording

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SamplingDiagnosticDispatcherTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 10000) fun blockedSinkBoundsWaitingTasksAndNeverRunsOverflowOnCaller() {
        val dispatcher = SamplingDiagnosticDispatcher(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val overflowRan = AtomicInteger()
        try {
            assertTrue(dispatcher.offer { entered.countDown(); release.await(); true })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(dispatcher.offer { true })
            assertTrue(dispatcher.offer { true })
            assertFalse(dispatcher.offer { overflowRan.incrementAndGet(); true })
            assertEquals(2, dispatcher.stats().queued)
            assertEquals(1L, dispatcher.stats().dropped)
            assertEquals(0, overflowRan.get())
        } finally {
            release.countDown(); dispatcher.close()
            assertTrue(dispatcher.executor.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(3L, dispatcher.stats().completed)
        assertEquals(0, overflowRan.get())
    }

    @Test fun failedWritesAndExceptionsDoNotKillFollowingTasks() {
        val dispatcher = SamplingDiagnosticDispatcher()
        val normalRan = AtomicInteger()
        dispatcher.offer { false }
        dispatcher.offer { throw IllegalStateException("synthetic failure") }
        dispatcher.offer { normalRan.incrementAndGet(); true }
        dispatcher.close()
        assertTrue(dispatcher.executor.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, normalRan.get())
        assertEquals(2L, dispatcher.stats().writeFailures)
        assertEquals(3L, dispatcher.stats().completed)
        assertFalse(dispatcher.offer { true })
        assertEquals(1L, dispatcher.stats().dropped)
    }

    @Test fun threadCreationFailureDoesNotEscapeToSamplingCaller() {
        val dispatcher = SamplingDiagnosticDispatcher()
        try {
            dispatcher.executor.threadFactory = java.util.concurrent.ThreadFactory {
                throw SecurityException("synthetic thread creation denial")
            }
            assertFalse(dispatcher.offer { true })
            assertEquals(1L, dispatcher.stats().dropped)
        } finally { dispatcher.close() }
    }

    @Test(timeout = 20000) fun independentLoggersSharingFilesRotateOnOneWorkerWithoutPartialLines() {
        val file = File(temp.root, "shared.jsonl")
        val first = SamplingDiagnosticLog(file, 0, 512)
        val second = SamplingDiagnosticLog(file, 0, 512)
        val dispatcher = SamplingDiagnosticDispatcher(256)
        val callers = Executors.newFixedThreadPool(2)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        try {
            val submissions = listOf(first, second).map { log -> callers.submit {
                repeat(50) { n ->
                    assertTrue(dispatcher.offer {
                        val count = active.incrementAndGet()
                        maximum.updateAndGet { maxOf(it, count) }
                        try { log.append(SamplingDiagnosticEvent.CHECKPOINT_ACCEPTED, n * 1_000_000L, 1, n.toLong()) }
                        finally { active.decrementAndGet() }
                    })
                }
            } }
            submissions.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            callers.shutdown(); dispatcher.close()
            assertTrue(dispatcher.executor.awaitTermination(10, TimeUnit.SECONDS))
        }
        assertEquals(1, maximum.get())
        assertEquals(100L, dispatcher.stats().completed)
        assertEquals(0L, dispatcher.stats().dropped)
        assertEquals(0L, dispatcher.stats().writeFailures)
        for (part in listOf(file, File(temp.root, "shared.jsonl.previous"))) {
            assertTrue(part.length() <= 512)
            assertTrue(part.readText().endsWith("\n"))
            for (line in part.readLines()) {
                assertTrue(line.startsWith("{\"version\":2,"))
                assertTrue(line.endsWith("\"reason\":\"none\"}"))
                assertEquals(1, line.count { it == '{' })
                assertEquals(1, line.count { it == '}' })
            }
        }
    }
}
