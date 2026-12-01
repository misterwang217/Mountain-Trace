package com.example.shanji.dev.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LatestTaskRunnerTest {
    @Test(timeout = 10000) fun blockedExecutorRetainsOnlyLatestOfOneHundredRequests() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val actual = mutableListOf<Int>()
        val runner = LatestTaskRunner(executor)
        try {
            executor.execute { entered.countDown(); release.await() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(100) { n -> assertTrue(runner.submit { actual += n }) }
            release.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(99), actual)
        } finally {
            release.countDown(); runner.close(); executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 10000) fun runningWorkFinishesThenOnlyNewestPendingWorkRuns() {
        val executor = Executors.newSingleThreadExecutor(); val runner = LatestTaskRunner(executor)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val actual = mutableListOf<Int>()
        try {
            runner.submit { actual += 3; entered.countDown(); release.await() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            runner.submit { actual += 4 }; runner.submit { actual += 5 }
            release.countDown(); executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(3, 5), actual)
        } finally { release.countDown(); runner.close(); executor.shutdown(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    @Test(timeout = 10000) fun discardPendingDoesNotRunAnObsoleteQueuedRead() {
        val executor = Executors.newSingleThreadExecutor(); val runner = LatestTaskRunner(executor)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val actual = mutableListOf<Int>()
        try {
            executor.execute { entered.countDown(); release.await() }; assertTrue(entered.await(5, TimeUnit.SECONDS))
            runner.submit { actual += 1 }; runner.discardPending()
            release.countDown(); executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(actual.isEmpty())
            runner.submit { actual += 2 }; executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(2), actual)
        } finally { release.countDown(); runner.close(); executor.shutdown(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    @Test(timeout = 10000) fun closeDiscardsPendingAndRejectsFurtherWork() {
        val executor = Executors.newSingleThreadExecutor(); val runner = LatestTaskRunner(executor)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val actual = mutableListOf<Int>()
        try {
            executor.execute { entered.countDown(); release.await() }; assertTrue(entered.await(5, TimeUnit.SECONDS))
            runner.submit { actual += 1 }; runner.close()
            assertFalse(runner.submit { actual += 2 })
            release.countDown(); executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(actual.isEmpty())
        } finally { release.countDown(); runner.close(); executor.shutdown(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    @Test(timeout = 10000) fun unexpectedOldWorkExceptionDoesNotStrandLatestTask() {
        val executor = Executors.newSingleThreadExecutor(); val runner = LatestTaskRunner(executor)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val actual = mutableListOf<Int>()
        try {
            runner.submit { entered.countDown(); release.await(); throw IllegalStateException("synthetic") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            runner.submit { actual += 2 }
            release.countDown(); executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(2), actual)
        } finally { release.countDown(); runner.close(); executor.shutdown(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    @Test fun rejectedExecutorReturnsFailureWithoutRunningWork() {
        val executor = Executors.newSingleThreadExecutor(); executor.shutdown()
        val runner = LatestTaskRunner(executor)
        assertFalse(runner.submit { fail("Rejected work must not run") })
        assertFalse(runner.submit { fail("Rejected work must not run") })
        runner.close()
    }
}
