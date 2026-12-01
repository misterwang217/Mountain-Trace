package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteImportPreviewTest {
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118"/></trkseg></trk></gpx>""".toByteArray()
    private class Queue : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun run() = tasks.removeAt(0).run()
    }
    private inner class Fixture {
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteImportState()
        var saved = 0
        var fail = false
        val writes = mutableListOf<Pair<String, ByteArray>>()
        val controller = PersonalRouteImportController({ content, name ->
            check(!fail)
            writes += name to content
            PersonalRouteRow("new", name, 1, content, sha256(content), 1, 1)
        }, queue, { posts += it }, { state = it }, { saved++ })
        fun publish() = posts.removeAt(0)()
        fun preview(bytes: ByteArray = gpx) {
            controller.begin {}; controller.destination { "  file.GPX" to bytes }; queue.run(); publish()
        }
    }
    @Test fun previewDoesNotSaveAndConfirmationUsesSnapshotAndEditedTrimmedNameOnce() {
        val f = Fixture(); val source = gpx.copyOf(); f.preview(source)
        assertTrue(f.writes.isEmpty()); assertEquals("file", f.state.name)
        assertEquals(2, f.state.preview!!.sourcePointCount)
        assertTrue(f.state.preview!!.identity.startsWith("import:"))
        source.fill(0)
        f.controller.editName("  新路线  "); f.controller.confirm(); f.controller.confirm()
        assertEquals(1, f.queue.tasks.size)
        f.queue.run(); f.publish()
        assertEquals("新路线", f.writes.single().first)
        assertArrayEquals(gpx, f.writes.single().second)
        assertEquals(1, f.saved); assertNull(f.state.preview)
    }
    @Test fun cancelAndInvalidInputDoNotCreateRoute() {
        val f = Fixture()
        f.controller.begin {}; f.controller.destination(null)
        assertFalse(f.state.locked); assertNull(f.state.message)
        f.preview(); f.controller.close(); f.controller.confirm()
        assertTrue(f.queue.tasks.isEmpty()); assertTrue(f.writes.isEmpty())
        for (input in listOf(byteArrayOf(1), ByteArray(PERSONAL_ROUTE_MAX_BYTES + 1))) {
            f.preview(input); assertNull(f.state.preview); assertNotNull(f.state.message)
        }
        assertTrue(f.writes.isEmpty())
    }
    @Test fun invalidNameAndSaveFailureRetainPreviewForExplicitRetry() {
        val f = Fixture(); f.preview()
        for (name in listOf(" ", "x".repeat(121))) {
            f.controller.editName(name); f.controller.confirm()
            assertTrue(f.queue.tasks.isEmpty()); assertNotNull(f.state.preview)
        }
        f.controller.editName("Name"); f.fail = true; f.controller.confirm(); f.queue.run(); f.publish()
        assertNotNull(f.state.preview); assertFalse(f.state.busy); assertTrue(f.writes.isEmpty())
        f.fail = false; f.controller.confirm(); f.queue.run(); f.publish()
        assertEquals(1, f.writes.size)
    }
    @Test fun oldPickerAndLatePreviewCannotReachReopenedPage() {
        val f = Fixture(); f.controller.begin {}; f.controller.close()
        var launched = false
        f.controller.begin { launched = true }; assertFalse(launched)
        var loaded = false
        f.controller.destination { loaded = true; "old.gpx" to gpx }; assertFalse(loaded)
        f.controller.begin {}; f.controller.destination { "old.gpx" to gpx }; f.queue.run()
        f.controller.close(); f.publish(); assertNull(f.state.preview)
        f.preview(); assertNotNull(f.state.preview)
    }
    @Test fun cancelledQueuedSaveDoesNotWriteButFinishedSaveStillRefreshesAfterLeaving() {
        val f = Fixture(); f.preview(); f.controller.confirm(); f.controller.close()
        f.queue.run(); f.publish(); assertTrue(f.writes.isEmpty()); assertEquals(0, f.saved)
        f.preview(); f.controller.confirm(); f.queue.run(); f.controller.close(); f.publish()
        assertEquals(1, f.writes.size); assertEquals(1, f.saved); assertNull(f.state.message)
    }
    @Test fun providerAndLauncherFailuresDoNotLeavePartialDraftOrPendingSlot() {
        val f = Fixture(); f.controller.begin { error("no picker") }
        assertFalse(f.state.locked); assertNotNull(f.state.message)
        f.controller.begin {}; f.controller.destination { error("read failed") }; f.queue.run(); f.publish()
        assertNull(f.state.preview); assertTrue(f.writes.isEmpty())
        f.preview(); assertNotNull(f.state.preview)
        assertEquals("导入路线", personalRouteImportName(null))
        assertEquals("导入路线", personalRouteImportName(".gpx"))
        assertEquals(120, personalRouteImportName("x".repeat(140) + ".gpx").length)
    }
}
