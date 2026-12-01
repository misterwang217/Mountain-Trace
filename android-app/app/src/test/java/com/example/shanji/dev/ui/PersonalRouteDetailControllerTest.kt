package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteDetailControllerTest {
    private val content = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"><ele>100</ele></trkpt><trkpt lat="30.01" lon="118.01"><ele>120</ele></trkpt></trkseg></trk></gpx>""".toByteArray()
    private fun row(id: String, revision: Long = 1, bytes: ByteArray = content) = PersonalRouteRow(id,
        "Route $id", revision, bytes, sha256(bytes), 1, 1)
    private class QueuedWorker : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun runAt(index: Int = 0) = tasks.removeAt(index).run()
    }
    private class Fixture {
        val rows = mutableMapOf<String, PersonalRouteRow>()
        val worker = QueuedWorker()
        val callbacks = mutableListOf<() -> Unit>()
        var state: PersonalRouteDetailState? = null
        var beforeLoaded: ((PersonalRouteRow) -> Unit)? = null
        val controller = PersonalRouteDetailController({ rows[it] }, { row ->
            beforeLoaded?.invoke(row)
            VerifiedRoutePreviewLoader.personal(row)
        }, worker, { callbacks += it }, { state = it })
        fun publish() = callbacks.removeAt(0).invoke()
    }

    @Test fun outOfOrderCompletionCannotReplaceMostRecentRoute() {
        val fixture = Fixture()
        val a = row("A"); val b = row("B")
        fixture.rows[a.id] = a; fixture.rows[b.id] = b
        fixture.controller.open(a)
        fixture.controller.open(b)
        fixture.worker.runAt(1)
        fixture.publish()
        val bPreview = fixture.state?.preview
        assertNotNull(bPreview)
        assertEquals("B", fixture.state?.route?.id)
        fixture.worker.runAt()
        fixture.publish()
        assertSame(bPreview, fixture.state?.preview)
        assertEquals("B", fixture.state?.route?.id)
    }

    @Test fun closingBeforeIoCompletionCannotReopenDetail() {
        val fixture = Fixture()
        val a = row("A")
        fixture.rows[a.id] = a
        fixture.controller.open(a)
        fixture.controller.close()
        fixture.worker.runAt()
        fixture.publish()
        assertNull(fixture.state)
    }

    @Test fun deletingRouteAfterReadBeforeCompletionInvalidatesPendingPreview() {
        val fixture = Fixture()
        val a = row("A")
        fixture.rows[a.id] = a
        fixture.controller.open(a)
        fixture.worker.runAt()
        fixture.rows.clear()
        fixture.controller.updateRoutes(emptyList())
        fixture.publish()
        assertTrue(fixture.state?.invalidated == true)
        assertFalse(fixture.state?.loading == true)
        assertNull(fixture.state?.preview)
        assertNotNull(fixture.state?.error)
    }

    @Test fun updatingLibraryRevisionClearsLoadedOldPreviewAndRequiresExplicitReopen() {
        val fixture = Fixture()
        val a = row("A")
        fixture.rows[a.id] = a
        fixture.controller.open(a)
        fixture.worker.runAt(); fixture.publish()
        assertNotNull(fixture.state?.preview)
        val changed = row("A", 2, content + byteArrayOf(32))
        fixture.rows[a.id] = changed
        fixture.controller.updateRoutes(listOf(changed))
        assertTrue(fixture.state?.invalidated == true)
        assertNull(fixture.state?.preview)
        assertEquals(1L, fixture.state?.route?.revision)
        fixture.controller.open(changed)
        fixture.worker.runAt(); fixture.publish()
        assertEquals(2L, fixture.state?.route?.revision)
        assertEquals(changed.sha256, fixture.state?.preview?.sha256)
    }

    @Test fun routeChangedDuringParsingNeverProducesVerifiedDetail() {
        val fixture = Fixture()
        val a = row("A")
        fixture.rows[a.id] = a
        fixture.beforeLoaded = { fixture.rows[a.id] = row("A", 2) }
        fixture.controller.open(a)
        fixture.worker.runAt(); fixture.publish()
        assertNull(fixture.state?.preview)
        assertNotNull(fixture.state?.error)
        assertFalse(fixture.state?.loading == true)
    }

    @Test fun staleRevisionOrCorruptedBytesFailAndRetryReadsCurrentStoredContent() {
        val fixture = Fixture()
        val a = row("A")
        fixture.rows[a.id] = row("A", 2)
        fixture.controller.open(a)
        fixture.worker.runAt(); fixture.publish()
        assertNull(fixture.state?.preview)
        fixture.rows[a.id] = a.copy(gpxBytes = content + byteArrayOf(32))
        fixture.controller.open(a)
        fixture.worker.runAt(); fixture.publish()
        assertNull(fixture.state?.preview)
        fixture.rows[a.id] = a
        fixture.controller.open(a)
        fixture.worker.runAt(); fixture.publish()
        assertNotNull(fixture.state?.preview)
        assertNull(fixture.state?.error)
    }

    @Test fun renameSuccessFailureAndLateCompletion() {
        val worker = QueuedWorker()
        val callbacks = mutableListOf<() -> Unit>()
        var state: PersonalRouteDetailState? = null
        var failWrite = false
        var refreshes = 0
        val a = row("A"); val b = row("B")
        val controller = PersonalRouteDetailController({ if (it == "A") a else b },
            VerifiedRoutePreviewLoader::personal, worker, { callbacks += it }, { state = it },
            { old, name -> check(!failWrite); old.copy(title = name, updatedAtMs = 2) }, { refreshes++ })
        fun finish() { worker.runAt(); callbacks.removeAt(0)() }
        controller.open(a); finish()
        controller.editName(" "); controller.saveName()
        assertNotNull(state!!.renameError); assertTrue(worker.tasks.isEmpty())
        controller.editName("x".repeat(121)); controller.saveName()
        assertNotNull(state!!.renameError)
        controller.editName(" New "); failWrite = true; controller.saveName(); finish()
        assertEquals(" New ", state!!.renameDraft); assertNotNull(state!!.renameError)
        failWrite = false; controller.saveName(); finish()
        assertEquals("New", state!!.route.title); assertNull(state!!.renameDraft)
        assertNotNull(state!!.preview); assertEquals(1, refreshes)
        controller.editName("Late"); controller.saveName()
        controller.open(b)
        finish()
        assertEquals("B", state!!.route.id); assertEquals(2, refreshes)
        finish()
        controller.editName("Closed"); controller.saveName(); controller.close(); finish()
        assertNull(state); assertEquals(3, refreshes)
    }
}
