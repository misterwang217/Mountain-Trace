package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteExportTest {
    private val bytes = "synthetic exact bytes".toByteArray()
    private val row = PersonalRouteRow("id", " ../route.gpx.gpx ", 1, bytes, sha256(bytes), 1, 1)
    private class Queue : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun run() { tasks.removeAt(0).run() }
    }
    private class Fixture(val row: PersonalRouteRow) {
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteExportState()
        var fail = false
        var reads = 0
        var filename: String? = null
        val controller = PersonalRouteExportController({ reads++; check(!fail); row.gpxBytes.copyOf() },
            queue, { posts += it }, { state = it })
        fun publish() { posts.removeAt(0)() }
        fun prepare() { controller.prepare(row) { filename = it }; queue.run(); publish() }
    }
    @Test fun exactBytesFilenameAndCancellation() {
        val f = Fixture(row)
        f.prepare()
        assertEquals("shanji-_route.gpx", f.filename)
        f.controller.destination(null)
        assertNull(f.state.message)
        assertFalse(f.state.busy)
        f.prepare()
        var output: ByteArray? = null
        f.controller.destination { output = it }
        f.queue.run(); f.publish()
        assertArrayEquals(bytes, output)
        assertEquals(3, f.reads)
        assertTrue(f.state.message!!.contains("已导出"))
    }
    @Test fun sourceChangedAfterPickerNeverOpensDestination() {
        val f = Fixture(row); f.prepare(); f.fail = true
        var opened = false
        f.controller.destination { opened = true }
        f.queue.run(); f.publish()
        assertFalse(opened)
        assertTrue(f.state.message!!.contains("可能不完整"))
    }
    @Test fun leavingPageRejectsOldPickerAndQueuedWrites() {
        val f = Fixture(row); f.prepare(); f.controller.close()
        var launched = false
        f.controller.prepare(row) { launched = true }
        assertTrue(f.queue.tasks.isEmpty()) // Old system picker still owns its pending ticket.
        var wrote = false
        f.controller.destination { wrote = true }
        assertFalse(wrote); assertFalse(launched)
        f.prepare(); f.controller.destination { wrote = true }; f.controller.close()
        f.queue.run(); f.publish()
        assertFalse(wrote); assertNull(f.state.message)
    }
    @Test fun prepareAndWriteFailuresDoNotReportSuccess() {
        val f = Fixture(row); f.fail = true; f.prepare()
        assertNull(f.filename); assertFalse(f.state.busy)
        f.fail = false; f.prepare()
        f.controller.destination { throw java.io.IOException("synthetic partial write") }
        f.queue.run(); f.publish()
        assertTrue(f.state.message!!.contains("目标文件可能不完整"))
    }
}
