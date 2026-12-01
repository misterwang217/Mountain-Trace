package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.archive.ArchiveFileSnapshot
import com.example.shanji.dev.domain.archive.ArchivePersonalRoute
import com.example.shanji.dev.domain.archive.PersonalArchiveManifest
import com.example.shanji.dev.domain.archive.PersonalArchiveWriter
import com.example.shanji.dev.domain.track.sha256
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RestoreRouteDecisionTest {
    @get:Rule val temp = TemporaryFolder()
    private val stores = mutableListOf<Store>()
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118.01"/></trkseg></trk></gpx>""".toByteArray()
    private val hash = sha256(gpx)
    private inner class Store {
        val root = temp.newFolder("private")
        val cache = temp.newFolder("cache")
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java,
            File(temp.root, "target.db").absolutePath).allowMainThreadQueries().build()
        val repository = PersonalArchiveRestoreRepository(db, PrivateTrackFiles(root, syncDirectory = {}),
            ActivityPhotoFiles(root, syncDirectory = {}), cache)
    }
    private fun store() = Store().also { stores += it }
    @After fun close() { stores.forEach { it.db.close() } }
    private fun route(id: Long, title: String = "Archive $id", source: String? = null) = ArchivePersonalRoute(
        UUID(0, id).toString(), title, 1, hash, gpx.size.toLong(), 1, 1,
        source, source?.let { "version" }, source?.let { hash }, source?.let { 2L })
    private fun row(route: ArchivePersonalRoute) = PersonalRouteRow(route.id, route.title, route.revision,
        gpx.copyOf(), route.sha256, route.createdAtMs, route.updatedAtMs, route.sourceRouteId,
        route.sourceVersionId, route.sourceSha256, route.downloadedAtMs)
    private fun archive(routes: List<ArchivePersonalRoute>): ByteArray = ByteArrayOutputStream().also { output ->
        PersonalArchiveWriter.write(output, PersonalArchiveManifest(1, emptyList(), routes), routes.map {
            ArchiveFileSnapshot("routes/${it.id}/track.gpx", "application/gpx+xml", gpx.size.toLong(), hash,
                { gpx.inputStream() })
        })
    }.toByteArray()

    @Test fun namedAddExistingAndIdConflictDecisionsMatchCountsAndPreserveLocalRows() {
        val target = store()
        val added = route(1)
        val existing = route(2)
        val conflicting = route(3)
        target.db.personalRoutes().insert(row(existing))
        val localConflict = row(conflicting).copy(title = "Local renamed route")
        target.db.personalRoutes().insert(localConflict)
        val bytes = archive(listOf(conflicting, added, existing))
        val preview = target.repository.prepareRestore { bytes.inputStream() }
        assertEquals(3, preview.routeCount)
        assertEquals(1, preview.routesToAdd)
        assertEquals(1, preview.existingRoutes)
        assertEquals(1, preview.conflictingRoutes)
        val decisions = preview.routeDecisions.associateBy { it.id }
        assertEquals(ArchiveRouteRestoreOutcome.ADD, decisions.getValue(added.id).outcome)
        assertEquals(ArchiveRouteRestoreOutcome.EXISTING, decisions.getValue(existing.id).outcome)
        assertEquals(ArchiveRouteRestoreOutcome.ID_CONFLICT, decisions.getValue(conflicting.id).outcome)
        assertEquals(conflicting.title, decisions.getValue(conflicting.id).title)
        assertEquals(conflicting.revision, decisions.getValue(conflicting.id).revision)
        assertFalse(preview.routeDecisions.any { it.title == localConflict.title })
        val report = target.repository.commitRestore(preview)
        assertEquals(1, report.routesAdded)
        assertEquals(1, report.existingRoutesSkipped)
        assertEquals(1, report.conflictingRoutesSkipped)
        assertEquals(localConflict.title, target.db.personalRoutes().get(conflicting.id)!!.title)
        assertArrayEquals(gpx, target.db.personalRoutes().get(conflicting.id)!!.gpxBytes)
        assertEquals(3, target.db.personalRoutes().list().size)
    }

    @Test fun localSourceOccupancyAndRepeatedSourceInsideTheArchiveHaveDistinctDecisions() {
        val target = store()
        val occupied = route(1, source = "occupied")
        val firstClaim = route(2, source = "new-source")
        val repeatedClaim = route(3, source = "new-source")
        val localOwner = route(99, title = "Private existing owner", source = "occupied")
        target.db.personalRoutes().insert(row(localOwner))
        val bytes = archive(listOf(repeatedClaim, occupied, firstClaim))
        val preview = target.repository.prepareRestore { bytes.inputStream() }
        val outcomes = preview.routeDecisions.associate { it.id to it.outcome }
        assertEquals(ArchiveRouteRestoreOutcome.SOURCE_CONFLICT, outcomes[occupied.id])
        assertEquals(ArchiveRouteRestoreOutcome.ADD, outcomes[firstClaim.id])
        assertEquals(ArchiveRouteRestoreOutcome.DUPLICATE_SOURCE, outcomes[repeatedClaim.id])
        assertEquals(1, preview.routesToAdd)
        assertEquals(2, preview.conflictingRoutes)
        assertFalse(preview.routeDecisions.any { it.id == localOwner.id || it.title == localOwner.title })
        assertEquals(1, target.repository.commitRestore(preview).routesAdded)
        assertEquals(setOf(localOwner.id, firstClaim.id), target.db.personalRoutes().list().map { it.id }.toSet())
    }

    @Test fun decisionListCannotBeMutatedAndForgedPreviewCannotCommitOrRevokeOriginal() {
        val target = store()
        val bytes = archive(listOf(route(1)))
        val preview = target.repository.prepareRestore { bytes.inputStream() }
        assertThrows(UnsupportedOperationException::class.java) {
            (preview.routeDecisions as MutableList<ArchiveRouteRestoreDecision>).clear()
        }
        val forged = preview.copy(routeDecisions = listOf(preview.routeDecisions.single().copy(
            title = "Forged", outcome = ArchiveRouteRestoreOutcome.EXISTING)))
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) { target.repository.commitRestore(forged) }
        assertEquals("PREVIEW_NOT_FOUND", failure.reasonCode)
        assertFalse(target.repository.cancelRestore(forged))
        assertTrue(target.db.personalRoutes().list().isEmpty())
        assertEquals(ArchiveRouteRestoreOutcome.ADD, preview.routeDecisions.single().outcome)
        assertTrue(target.repository.cancelRestore(preview))
        assertTrue(target.db.personalRoutes().list().isEmpty())
    }
}
