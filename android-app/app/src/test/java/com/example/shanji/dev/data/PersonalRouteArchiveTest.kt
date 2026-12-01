package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipFile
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
class PersonalRouteArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-21T04:00:00Z"), ZoneOffset.UTC)
    private val stores = mutableListOf<Store>()
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"><ele>100</ele></trkpt><trkpt lat="30.01" lon="118.01"><ele>110</ele></trkpt></trkseg></trk></gpx>""".toByteArray()

    private inner class Store(name: String) {
        val root = temp.newFolder("$name-private")
        val cache = temp.newFolder("$name-cache")
        val databaseFile = File(temp.root, "$name.db")
        var db = open()
        val tracks = PrivateTrackFiles(root, syncDirectory = {})
        val photos = ActivityPhotoFiles(root, syncDirectory = {})
        fun open() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java,
            databaseFile.absolutePath).allowMainThreadQueries().build()
        fun reopen() { db.close(); db = open() }
        fun routes() = PersonalRouteRepository(db, clock)
        fun history() = GpxRepository(db, tracks, clock, ZoneOffset.UTC)
        fun restorer() = PersonalArchiveRestoreRepository(db, tracks, photos, cache, clock)
        fun archive(): ByteArray = PersonalArchiveRepository(db, tracks, photos, cache, clock).createPersonalArchive().file.readBytes()
        fun recorded(route: PersonalRouteRow? = null): String {
            val sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
            val started = sessions.start(UUID.randomUUID().toString(), route?.id, route?.revision)
            val recording = sessions.beginRecording(started.id, started.revision)
            val sample = RecordedSample(started.id, 1, 0, 30.0, 118.0, clock.millis(),
                1_000_000_000, "gps", 5.0, 100.0, null, clock.millis() + 50)
            sessions.appendCheckpoint(started.id, recording.revision, sample, SampleQualityPolicy())
            val row = checkNotNull(db.sessions().session(started.id))
            RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)
            check(db.imports().activityOrNull(started.id) != null)
            return started.id
        }
    }

    private fun store(name: String) = Store(name).also { stores += it }
    @After fun close() { stores.forEach { it.db.close() } }

    @Test fun routeOnlyArchiveRestoresLocalEditAndRemoteIdentityAfterReopenAndRepeat() {
        val source = store("source")
        val original = source.routes().importValidatedGpx(gpx, "Community plan",
            CommunityRouteSource("remote-route", "remote-v1", sha256(gpx), 123))
        val edited = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val route = source.routes().edit(original.id, original.revision, edited, "Local edit")
        assertTrue(source.db.imports().activities().isEmpty())
        val bytes = source.archive()
        val target = store("target")
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(0, preview.activityCount)
        assertEquals(1, preview.routeCount)
        assertEquals(1, preview.routesToAdd)
        assertEquals(1, restorer.commitRestore(preview).routesAdded)
        target.reopen()
        val actual = checkNotNull(target.routes().get(route.id))
        assertEquals(route.copy(gpxBytes = actual.gpxBytes), actual)
        assertArrayEquals(edited, actual.gpxBytes)
        assertEquals(sha256(gpx), actual.sourceSha256)
        assertNotEquals(actual.sourceSha256, actual.sha256)
        assertTrue(target.db.imports().activities().isEmpty())
        val repeatRestorer = target.restorer()
        val repeat = repeatRestorer.prepareRestore { bytes.inputStream() }
        assertEquals(0, repeat.routesToAdd)
        assertEquals(1, repeat.existingRoutes)
        assertEquals(1, repeatRestorer.commitRestore(repeat).existingRoutesSkipped)
        assertEquals(1, target.routes().list().size)
    }

    @Test fun completedReferenceRestoresEvenAfterItsPersonalRouteWasDeleted() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Reference",
            CommunityRouteSource("remote", "version", sha256(gpx), 1))
        val activityId = source.recorded(route)
        val before = checkNotNull(source.routes().snapshot(activityId))
        source.routes().delete(route.id, route.revision)
        val artifact = PersonalArchiveRepository(source.db, source.tracks, source.photos, source.cache, clock).createPersonalArchive()
        ZipFile(artifact.file).use { zip ->
            assertNull(zip.getEntry("routes/${route.id}/track.gpx"))
            assertNotNull(zip.getEntry("references/$activityId/track.gpx"))
            assertTrue(zip.entries().asSequence().none { it.name.endsWith(".journal") })
        }
        val bytes = artifact.file.readBytes()
        val target = store("target")
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, preview.referenceSnapshotsToAdd)
        assertEquals(1, restorer.commitRestore(preview).referenceSnapshotsAdded)
        target.reopen()
        val after = checkNotNull(target.routes().snapshot(activityId))
        assertEquals(before.copy(gpxBytes = after.gpxBytes), after)
        assertArrayEquals(before.gpxBytes, after.gpxBytes)
        assertEquals("referenced", after.referenceState)
        assertTrue(target.routes().list().isEmpty())
        assertNotNull(target.db.imports().activityOrNull(activityId))
        // Simulate a retained historical activity lacking reference evidence. Repeat restore
        // must preserve that absence, rather than attach evidence to an existing activity.
        assertEquals(1, target.db.personalRoutes().deleteSnapshot(activityId))
        val repeatRestorer = target.restorer()
        val repeatPreview = repeatRestorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, repeatPreview.existingActivities)
        assertEquals(0, repeatPreview.referenceSnapshotsToAdd)
        assertEquals(0, repeatRestorer.commitRestore(repeatPreview).referenceSnapshotsAdded)
        assertNull(target.routes().snapshot(activityId))
    }

    @Test fun renamedRouteArchiveKeepsNewNameAndHistoricalReferenceWithoutOverwritingLaterNames() {
        val source = store("rename-source")
        val original = source.routes().importValidatedGpx(gpx, "Original reference",
            CommunityRouteSource("rename-remote", "rename-v1", sha256(gpx), 123))
        val activityId = source.recorded(original)
        val historical = checkNotNull(source.routes().snapshot(activityId))
        val renamed = source.routes().rename(original, "  Renamed plan  ")
        assertEquals(original.revision, renamed.revision)
        assertEquals(original.sha256, renamed.sha256)
        assertArrayEquals(gpx, renamed.gpxBytes)
        val bytes = source.archive()

        val target = store("rename-target")
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, preview.routesToAdd)
        assertEquals(1, preview.referenceSnapshotsToAdd)
        val result = restorer.commitRestore(preview)
        assertEquals(1, result.routesAdded)
        assertEquals(1, result.referenceSnapshotsAdded)
        target.reopen()
        val restored = checkNotNull(target.routes().get(original.id))
        assertEquals(renamed.copy(gpxBytes = restored.gpxBytes), restored)
        assertArrayEquals(gpx, restored.gpxBytes)
        val reference = checkNotNull(target.routes().snapshot(activityId))
        assertEquals("Original reference", reference.title)
        assertEquals(historical.copy(gpxBytes = reference.gpxBytes), reference)
        assertArrayEquals(historical.gpxBytes, reference.gpxBytes)

        // Rename does not advance content revision: restore must still see changed metadata.
        val repeatRestorer = target.restorer()
        val beforeRename = repeatRestorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, beforeRename.existingRoutes)
        val retained = target.routes().rename(restored, "Keep this newer local name")
        val stale = assertThrows(PersonalArchiveRestoreException::class.java) {
            repeatRestorer.commitRestore(beforeRename)
        }
        assertEquals("PREVIEW_STALE", stale.reasonCode)
        assertTrue(repeatRestorer.cancelRestore(beforeRename))
        val conflictRestorer = target.restorer()
        val conflict = conflictRestorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, conflict.conflictingRoutes)
        assertEquals(0, conflict.routesToAdd)
        assertEquals(1, conflictRestorer.commitRestore(conflict).conflictingRoutesSkipped)
        target.reopen()
        val after = checkNotNull(target.routes().get(original.id))
        assertEquals(retained.copy(gpxBytes = after.gpxBytes), after)
        assertArrayEquals(gpx, after.gpxBytes)
        assertEquals("Original reference", target.routes().snapshot(activityId)?.title)
        assertEquals(1, target.db.imports().activities().size)
        assertEquals(1, target.routes().list().size)
    }

    @Test fun explicitNoReferenceAndHistoricalUnknownRemainDistinctAfterArchiveRestore() {
        val source = store("source")
        val legacyId = source.history().importGpx(UUID.randomUUID().toString(), { gpx.inputStream() },
            "legacy.gpx", CoordinateSystem.WGS84).activityId
        assertNull(source.routes().snapshot(legacyId))
        val independentId = source.recorded()
        assertEquals("none", source.routes().snapshot(independentId)?.referenceState)
        val bytes = source.archive()
        val target = store("target")
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(2, preview.activitiesToAdd)
        assertEquals(1, preview.referenceSnapshotsToAdd)
        restorer.commitRestore(preview)
        target.reopen()
        assertNull(target.routes().snapshot(legacyId))
        val none = checkNotNull(target.routes().snapshot(independentId))
        assertEquals("none", none.referenceState)
        assertNull(none.gpxBytes)
        assertEquals(2, target.db.imports().activities().size)
    }

    @Test fun conflictingRouteIdIsSkippedWithoutOverwritingItsExistingBytes() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Plan")
        val bytes = source.archive()
        val target = store("target")
        val changed = gpx + byteArrayOf(32)
        val retained = route.copy(title = "Retained", revision = 2, gpxBytes = changed, sha256 = sha256(changed))
        target.db.personalRoutes().insert(retained)
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(0, preview.routesToAdd)
        assertEquals(1, preview.conflictingRoutes)
        assertEquals(1, restorer.commitRestore(preview).conflictingRoutesSkipped)
        val after = checkNotNull(target.routes().get(route.id))
        assertEquals(retained.copy(gpxBytes = after.gpxBytes), after)
        assertArrayEquals(changed, after.gpxBytes)
    }

    @Test fun routeAppearingAfterPreviewMakesCommitStale() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Plan")
        val bytes = source.archive()
        val target = store("target")
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        val existing = route.copy(title = "Created meanwhile")
        target.db.personalRoutes().insert(existing)
        val failure = assertThrows(PersonalArchiveRestoreException::class.java) { restorer.commitRestore(preview) }
        assertEquals("PREVIEW_STALE", failure.reasonCode)
        assertEquals("Created meanwhile", target.routes().get(route.id)?.title)
        assertTrue(target.db.imports().activities().isEmpty())
        assertTrue(restorer.cancelRestore(preview))
    }

    @Test fun routeOrReferenceInsertFailureRollsBackAllNewRowsAndPreservesOldOriginals() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Plan")
        val addedActivityId = source.recorded(route)
        val bytes = source.archive()
        for (table in listOf("personal_routes", "activity_route_snapshots")) {
            val target = store(table)
            val retainedId = target.history().importGpx(UUID.randomUUID().toString(), { gpx.inputStream() },
                "retained.gpx", CoordinateSystem.WGS84).activityId
            val retainedActivity = target.db.imports().activity(retainedId)
            val retainedAsset = target.db.imports().asset(retainedActivity.assetId)
            val retainedFile = checkNotNull(target.tracks.storedFile(retainedAsset))
            val retainedBytes = retainedFile.readBytes()
            val assetsBefore = target.db.imports().assets()
            target.db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_new BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT, 'synthetic transaction failure'); END")
            val restorer = target.restorer()
            val preview = restorer.prepareRestore { bytes.inputStream() }
            assertThrows(PersonalArchiveRestoreException::class.java) { restorer.commitRestore(preview) }
            assertNull(target.db.imports().activityOrNull(addedActivityId))
            assertNull(target.routes().get(route.id))
            assertNull(target.routes().snapshot(addedActivityId))
            assertEquals(retainedActivity, target.db.imports().activity(retainedId))
            assertEquals(assetsBefore, target.db.imports().assets())
            assertArrayEquals(retainedBytes, retainedFile.readBytes())
            assertFalse(File(target.root, "tracks/recorded/$addedActivityId.gpx").exists())
            assertTrue(restorer.cancelRestore(preview))
        }
    }

    @Test fun sourceVersionAlreadyOwnedByDifferentLocalIdIsSkipped() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Remote plan", CommunityRouteSource("remote", "v1", sha256(gpx), 1))
        val bytes = source.archive()
        val target = store("target")
        val local = target.routes().importValidatedGpx(gpx, "Existing download", CommunityRouteSource("remote", "v1", sha256(gpx), 2))
        assertNotEquals(route.id, local.id)
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(1, preview.conflictingRoutes)
        assertEquals(0, restorer.commitRestore(preview).routesAdded)
        assertEquals(local.id, target.routes().list().single().id)
        assertArrayEquals(gpx, target.routes().list().single().gpxBytes)
    }

    @Test fun invalidRouteGpxWithMatchingArchiveHashNeverCreatesRows() {
        val malformed = "not a GPX document".toByteArray()
        val id = UUID.randomUUID().toString()
        val manifest = com.example.shanji.dev.domain.archive.PersonalArchiveManifest(10, emptyList(), listOf(
            com.example.shanji.dev.domain.archive.ArchivePersonalRoute(id, "Bad route", 1,
                sha256(malformed), malformed.size.toLong(), 1, 1)))
        val file = com.example.shanji.dev.domain.archive.ArchiveFileSnapshot("routes/$id/track.gpx", "application/gpx+xml",
            malformed.size.toLong(), sha256(malformed), { malformed.inputStream() })
        val output = java.io.ByteArrayOutputStream()
        com.example.shanji.dev.domain.archive.PersonalArchiveWriter.write(output, manifest, listOf(file))
        val target = store("target")
        assertThrows(PersonalArchiveRestoreException::class.java) {
            target.restorer().prepareRestore { output.toByteArray().inputStream() }
        }
        assertTrue(target.routes().list().isEmpty())
        assertTrue(target.db.imports().activities().isEmpty())
        assertTrue(target.db.imports().assets().isEmpty())
    }

    @Test fun routeMutationDuringExportRejectsTheSnapshotAndDoesNotReturnSuccessfulZip() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Original")
        var injected = false
        val racingClock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId): Clock = this
            override fun instant(): Instant = clock.instant()
            override fun millis(): Long {
                if (!injected) {
                    injected = true
                    source.routes().edit(route.id, route.revision, gpx + byteArrayOf(32), "Changed during export")
                }
                return clock.millis()
            }
        }
        val failure = assertThrows(PersonalArchiveExportException::class.java) {
            PersonalArchiveRepository(source.db, source.tracks, source.photos, source.cache, racingClock).createPersonalArchive()
        }
        assertTrue(injected)
        assertEquals("DATA_CHANGED", failure.reasonCode)
        assertEquals("Changed during export", source.routes().get(route.id)?.title)
        assertTrue(File(source.cache, "personal-archives").listFiles().orEmpty().none { it.extension == "zip" })
    }
}
