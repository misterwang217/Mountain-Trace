package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteBatchImportTest {
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118"/></trkseg></trk></gpx>""".toByteArray()
    private val other = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
    private class Queue : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun run() = tasks.removeAt(0).run()
    }
    private inner class Fixture {
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteBatchImportState()
        var refreshes = 0
        var failSave = false
        var loads = 0
        val writes = mutableListOf<Pair<String, ByteArray>>()
        val controller = PersonalRouteBatchImportController({ bytes, name ->
            check(!failSave)
            writes += name to bytes
            PersonalRouteRow("route-${writes.size}", name, 1, bytes, sha256(bytes), 1, 1)
        }, queue, { posts += it }, { state = it }, { refreshes++ })
        fun loader(name: String, bytes: ByteArray = gpx): () -> Pair<String?, ByteArray> = {
            loads++; name to bytes
        }
        fun start(vararg load: () -> Pair<String?, ByteArray>) {
            controller.begin {}; controller.destination(load.toList())
        }
        fun complete() { queue.run(); posts.removeAt(0)() }
    }

    @Test fun everyFileNeedsItsOwnConfirmationAndExplicitNextUsesFrozenBytes() {
        val f = Fixture()
        val input = gpx.copyOf()
        f.start(f.loader("a.gpx", input), f.loader("b.gpx", other))
        assertEquals(0, f.loads)
        f.complete()
        assertEquals(1, f.loads)
        assertTrue(f.writes.isEmpty())
        assertEquals(1, f.state.index)
        input.fill(0)
        f.controller.editName("  First  ")
        f.controller.confirm(); f.controller.confirm()
        assertEquals(1, f.queue.tasks.size)
        f.complete()
        assertEquals("First", f.writes.single().first)
        assertArrayEquals(gpx, f.writes.single().second)
        assertTrue(f.state.awaitingNext)
        assertTrue(f.state.locked)
        assertTrue(f.queue.tasks.isEmpty())
        f.controller.confirm()
        assertTrue(f.queue.tasks.isEmpty())
        f.controller.next(); f.controller.next()
        assertEquals(1, f.queue.tasks.size)
        f.complete()
        assertEquals("b", f.state.current.name)
        assertEquals(2, f.loads)
        assertEquals(1, f.writes.size)
        f.controller.confirm(); f.complete()
        assertArrayEquals(other, f.writes.last().second)
        assertEquals(2, f.state.savedCount)
        assertEquals(0, f.state.skippedCount)
        assertTrue(f.state.finished)
        assertFalse(f.state.active)
        assertFalse(f.state.locked)
    }

    @Test fun failedReadCanBeSkippedAndFailedSaveKeepsTheCurrentPreviewForExplicitRetry() {
        val f = Fixture()
        f.start({ error("provider unavailable") }, f.loader("valid.gpx"))
        f.complete()
        assertNull(f.state.current.preview)
        assertNotNull(f.state.current.message)
        assertEquals(0, f.writes.size)
        f.controller.next()
        assertTrue(f.queue.tasks.isEmpty())
        f.controller.skip()
        assertEquals(1, f.state.skippedCount)
        assertTrue(f.state.awaitingNext)
        f.controller.next(); f.complete()
        f.failSave = true
        f.controller.confirm(); f.complete()
        assertNotNull(f.state.current.preview)
        assertFalse(f.state.current.busy)
        assertEquals(0, f.state.savedCount)
        f.failSave = false
        f.controller.confirm(); f.complete()
        assertEquals(1, f.state.savedCount)
        assertEquals(1, f.state.skippedCount)
        assertTrue(f.state.finished)
    }

    @Test fun closedPickerAndLatePreviewCannotEnterAReopenedBatch() {
        val f = Fixture()
        f.controller.begin {}; f.controller.close()
        var launched = false
        f.controller.begin { launched = true }
        assertFalse(launched)
        f.controller.destination(listOf(f.loader("old.gpx")))
        assertEquals(0, f.loads)
        assertTrue(f.queue.tasks.isEmpty())
        f.start(f.loader("late.gpx")); f.queue.run()
        f.controller.close(); f.posts.removeAt(0)()
        assertFalse(f.state.active)
        assertNull(f.state.current.preview)
        f.start(f.loader("new.gpx")); f.complete()
        assertEquals("new", f.state.current.name)
        assertTrue(f.writes.isEmpty())
    }

    @Test fun cancellationStopsQueuedSaveButCommittedSaveStillRefreshesWithoutContinuingTheQueue() {
        val f = Fixture()
        f.start(f.loader("a.gpx"), f.loader("b.gpx")); f.complete()
        f.controller.confirm(); f.controller.close(); f.complete()
        assertTrue(f.writes.isEmpty())
        assertEquals(0, f.refreshes)
        f.start(f.loader("a.gpx"), f.loader("b.gpx")); f.complete()
        f.controller.confirm(); f.queue.run()
        f.controller.close(); f.posts.removeAt(0)()
        assertEquals(1, f.writes.size)
        assertEquals(1, f.refreshes)
        assertFalse(f.state.active)
        assertFalse(f.state.finished)
        assertTrue(f.queue.tasks.isEmpty())
        assertNull(f.state.message)
    }

    @Test fun emptyOverLimitAndLauncherFailureDoNotReadOrSaveAndReleaseThePickerSlot() {
        val f = Fixture()
        f.controller.begin {}; f.controller.destination(emptyList())
        assertFalse(f.state.locked)
        f.controller.begin {}; f.controller.destination(List(PERSONAL_ROUTE_BATCH_MAX_FILES + 1) { f.loader("too-many.gpx") })
        assertFalse(f.state.locked)
        assertNotNull(f.state.message)
        assertTrue(f.queue.tasks.isEmpty())
        assertEquals(0, f.loads)
        f.controller.begin { error("launcher failed") }
        assertFalse(f.state.active)
        assertNotNull(f.state.message)
        f.start(f.loader("okay.gpx")); f.complete()
        assertEquals("okay", f.state.current.name)
        assertTrue(f.writes.isEmpty())
        f.controller.skip()
        assertEquals(1, f.state.skippedCount)
        assertTrue(f.state.finished)
    }

    @Test fun duplicateFilesHaveIndependentPreviewKeysAndNamesAndOnlyExplicitSavesCreateRows() {
        val f = Fixture()
        val existing = PersonalRouteRow("existing", "Stored", 1, gpx.copyOf(), sha256(gpx), 1, 1)
        f.start(f.loader("first.gpx"), f.loader("second.gpx")); f.complete()
        val firstKey = f.state.current.preview!!.identity
        assertEquals(listOf(existing), f.controller.matchingCopies(listOf(existing)))
        f.controller.editName("First edited")
        f.controller.confirm(); f.complete()
        f.controller.next(); f.complete()
        assertNotEquals(firstKey, f.state.current.preview!!.identity)
        assertEquals("second", f.state.current.name)
        assertEquals(1, f.writes.size)
        f.controller.skip()
        assertEquals(1, f.state.savedCount)
        assertEquals(1, f.state.skippedCount)
        assertTrue(f.state.finished)
        assertTrue(f.controller.matchingCopies(listOf(existing)).isEmpty())
    }
    @Test fun itemResultsKeepCommittedIdentitySkipNamesAndCountsWithoutPublishingFailedSaves() {
        val f = Fixture()
        f.start(f.loader("first.gpx"), f.loader("second.gpx"), { error("unreadable") })
        f.complete()
        assertTrue(f.state.results.isEmpty())
        f.controller.editName("  Saved name  ")
        f.failSave = true; f.controller.confirm(); f.complete()
        assertTrue(f.state.results.isEmpty())
        f.failSave = false; f.controller.confirm(); f.complete()
        val committed = f.state.results.single()
        assertEquals(PersonalRouteBatchOutcome.SAVED, committed.outcome)
        assertEquals("Saved name", committed.title)
        assertEquals("route-1", committed.routeId)
        assertEquals(1L, committed.revision)
        assertEquals(1, committed.index)
        assertThrows(UnsupportedOperationException::class.java) {
            (f.state.results as MutableList<PersonalRouteBatchResult>).clear()
        }
        f.controller.next(); f.complete(); f.controller.skip()
        val skipped = f.state.results[1]
        assertEquals("second", skipped.title)
        assertEquals(PersonalRouteBatchOutcome.SKIPPED, skipped.outcome)
        assertNull(skipped.routeId); assertNull(skipped.revision)
        f.controller.next(); f.complete(); f.controller.skip()
        assertNull(f.state.results[2].title)
        assertEquals(listOf(1, 2, 3), f.state.results.map { it.index })
        assertEquals(1, f.state.savedCount)
        assertEquals(2, f.state.skippedCount)
        assertTrue(f.state.finished)
        f.controller.close()
        assertTrue(f.state.results.isEmpty())
    }

}
