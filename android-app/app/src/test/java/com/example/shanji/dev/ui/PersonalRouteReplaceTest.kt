package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteReplaceTest {
    private val bytes = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118"/></trkseg></trk></gpx>""".toByteArray()
    private val replacement = bytes.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
    private val row = PersonalRouteRow("a", "Plan", 1, bytes, sha256(bytes), 1, 1)
    private class Queue : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun run() { tasks.removeAt(0).run() }
    }
    private inner class Fixture {
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteReplaceState()
        var fail = false
        var writes = 0
        var saved = 0
        val controller = PersonalRouteReplaceController({ check(!fail); it.gpxBytes }, { old, data ->
            check(!fail); writes++; old.copy(revision = 2, gpxBytes = data, sha256 = sha256(data))
        }, queue, { posts += it }, { state = it }, { saved++ })
        fun publish() = posts.removeAt(0)()
        fun proposal() { controller.begin(row) {}; controller.destination { replacement }; queue.run(); publish() }
    }
    @Test fun previewRequiresExplicitConfirmationAndCancelDoesNotWrite() {
        val f = Fixture(); f.proposal()
        assertEquals(0, f.writes)
        assertEquals(2, f.state.proposal!!.preview.sourcePointCount)
        assertEquals(row.sha256, f.state.proposal!!.original.sha256)
        f.controller.close(); assertNull(f.state.proposal); assertEquals(0, f.writes)
        f.proposal(); f.controller.confirm(); f.controller.confirm()
        assertEquals(1, f.queue.tasks.size)
        f.queue.run(); f.publish()
        assertEquals(1, f.writes); assertEquals(1, f.saved)
        assertTrue(f.state.message!!.contains("修订 2"))
    }
    @Test fun pickerCancelSameBytesInvalidBytesAndChangedSourceNeverWrite() {
        val f = Fixture()
        f.controller.begin(row) {}; f.controller.destination(null)
        assertFalse(f.state.locked); assertNull(f.state.message)
        f.controller.begin(row) {}; f.controller.destination { bytes }; f.queue.run(); f.publish()
        assertTrue(f.state.message!!.contains("内容相同")); assertNull(f.state.proposal)
        f.controller.begin(row) {}; f.controller.destination { byteArrayOf(1) }; f.queue.run(); f.publish()
        assertNull(f.state.proposal)
        f.proposal(); f.fail = true; f.controller.confirm(); f.queue.run(); f.publish()
        assertEquals(0, f.writes); assertTrue(f.state.message!!.contains("失败"))
    }
    @Test fun oldPickerAndQueuedPreviewCannotAffectReopenedPage() {
        val f = Fixture(); f.controller.begin(row) {}; f.controller.close()
        var launched = false
        f.controller.begin(row) { launched = true }
        assertFalse(launched)
        var read = false
        f.controller.destination { read = true; replacement }
        assertFalse(read)
        f.controller.begin(row) {}; f.controller.destination { replacement }; f.controller.close()
        f.queue.run(); f.publish(); assertNull(f.state.proposal)
        f.proposal(); f.controller.confirm(); f.controller.close(); f.queue.run(); f.publish()
        assertEquals(0, f.writes); assertEquals(0, f.saved)
    }
    @Test fun committedWriteRefreshesEvenWhenPageLeftBeforeResult() {
        val f = Fixture(); f.proposal(); f.controller.confirm(); f.queue.run()
        f.controller.close(); f.publish()
        assertEquals(1, f.writes); assertEquals(1, f.saved); assertNull(f.state.message)
    }
}
