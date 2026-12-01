package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.domain.track.sha256
import java.io.IOException
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class ReferenceSnapshotExportTest {
    private val bytes = "synthetic saved reference bytes".toByteArray()
    private fun snapshot(id: String, title: String = "Historical") = ActivityRouteSnapshotRow(
        id, "referenced", 1, "original-route", title, 2, bytes.copyOf(), sha256(bytes))
    private class Queue : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun run() = tasks.removeAt(0).run()
    }
    private inner class Fixture {
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteExportState()
        var available: ActivityRouteSnapshotRow? = null
        val reads = mutableListOf<String>()
        val names = mutableListOf<String>()
        val controller = VerifiedGpxExportController<ActivityRouteSnapshotRow>({ expected ->
            reads += expected.sessionId
            val actual = checkNotNull(available)
            check(actual.copy(gpxBytes = expected.gpxBytes) == expected &&
                checkNotNull(actual.gpxBytes).contentEquals(expected.gpxBytes))
            checkNotNull(actual.gpxBytes).copyOf()
        }, queue, { posts += it }, { state = it }, {
            "reference-" + originalGpxDisplayName(it.title, null, "")
        })
        fun publish() = posts.removeAt(0)()
        fun complete() { queue.run(); publish() }
        fun prepare(expected: ActivityRouteSnapshotRow) {
            controller.prepare(expected) { names += it }; complete()
        }
    }

    @Test fun preparationAndDestinationReadTheSameHistoricalTargetAndPreserveExactBytes() {
        val expected = snapshot("activity-a")
        val f = Fixture(); f.available = expected
        f.prepare(expected)
        assertEquals(listOf("reference-shanji-Historical.gpx"), f.names)
        assertEquals(listOf(expected.sessionId), f.reads)
        var output: ByteArray? = null
        f.controller.destination { output = it }
        f.complete()
        assertEquals(listOf(expected.sessionId, expected.sessionId), f.reads)
        assertArrayEquals(bytes, output)
        assertTrue(f.state.message.orEmpty().contains("已导出"))
        assertArrayEquals(bytes, expected.gpxBytes)
    }

    @Test fun changedOrDeletedSnapshotCannotOpenTheDestinationAndMissingPreparationCannotLaunch() {
        val expected = snapshot("activity-a")
        val missing = Fixture()
        missing.prepare(expected)
        assertTrue(missing.names.isEmpty())
        assertFalse(missing.state.busy)
        for (available in listOf(expected.copy(title = "Changed"), null)) {
            val f = Fixture(); f.available = expected; f.prepare(expected)
            f.available = available
            var opened = false
            f.controller.destination { opened = true }
            f.complete()
            assertFalse(opened)
            assertTrue(f.state.message.orEmpty().contains("可能不完整"))
        }
    }

    @Test fun oldPickerAndLatePreparationCannotReachAnotherActivityAndWriteFailuresNeverSucceed() {
        val a = snapshot("activity-a")
        val b = snapshot("activity-b", "Other")
        val f = Fixture(); f.available = a
        f.controller.prepare(a) { f.names += it }; f.queue.run()
        f.controller.close()
        f.available = b
        f.controller.prepare(b) { f.names += it }
        f.publish() // The closed activity's completed read must not launch its picker.
        assertTrue(f.names.isEmpty())
        f.complete()
        assertEquals(listOf("reference-shanji-Other.gpx"), f.names)
        f.controller.close()
        var launched = false
        f.controller.prepare(a) { launched = true }
        assertTrue(f.queue.tasks.isEmpty()) // The old picker retains its slot until its callback.
        var wrote = false
        f.controller.destination { wrote = true }
        assertFalse(wrote); assertFalse(launched)
        f.available = a; f.prepare(a)
        f.controller.destination(null)
        assertNull(f.state.message)
        f.prepare(a)
        f.controller.destination { throw IOException("partial synthetic target") }
        f.complete()
        assertTrue(f.state.message.orEmpty().contains("目标文件可能不完整"))
        assertFalse(f.state.message.orEmpty().contains("已导出"))
        f.prepare(a); f.controller.destination { wrote = true }; f.controller.close()
        f.complete()
        assertFalse(wrote); assertNull(f.state.message)
        f.prepare(a); f.controller.destination { wrote = true }; f.queue.run()
        f.controller.close(); f.publish()
        assertTrue(wrote) // An already completed write remains, but no result appears on the closed page.
        assertNull(f.state.message)
    }
}
