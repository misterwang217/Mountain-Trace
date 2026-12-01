package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipFile
import org.json.JSONObject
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
class RouteLibraryArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-25T04:00:00Z"), ZoneOffset.UTC)
    private val stores = mutableListOf<Store>()
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>Original private name</name><trkseg><trkpt lat="30" lon="118"><ele>100</ele></trkpt><trkpt lat="30.01" lon="118.01"><ele>110</ele></trkpt></trkseg></trk></gpx>""".toByteArray()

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
        fun archives() = PersonalArchiveRepository(db, tracks, photos, cache, clock)
        fun restorer() = PersonalArchiveRestoreRepository(db, tracks, photos, cache, clock)
        fun activity(): SavedActivity {
            val id = history().importGpx(UUID.randomUUID().toString(), { gpx.inputStream() },
                "Private activity.gpx", CoordinateSystem.WGS84).activityId
            return history().history().single { it.activity.id == id }
        }
    }
    private fun store(name: String) = Store(name).also { stores += it }
    @After fun close() { stores.forEach { it.db.close() } }

    @Test fun routesOnlySkipsBrokenActivityFilesAndContainsOnlyRoutePayloadsWhileFullExportStillRejects() {
        val source = store("source")
        val route = source.routes().importValidatedGpx(gpx, "Plan")
        val activity = source.activity()
        val photo = ActivityPhotoRepository(source.db, source.photos, clock).attachPhoto(activity.activity.id, "image/jpeg") {
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 5, 6).inputStream()
        }
        val photoBytes = checkNotNull(source.photos.resolveVerified(photo)).readBytes()
        assertTrue(source.tracks.finalFile(activity.asset.id).delete())
        val repository = source.archives()
        val fullFailure = assertThrows(PersonalArchiveExportException::class.java) { repository.createPersonalArchive() }
        assertEquals("TRACK_MISSING", fullFailure.reasonCode)
        val artifact = repository.createRouteLibraryArchive()
        assertEquals("shanji-routes-20261025T040000Z.zip", artifact.displayName)
        ZipFile(artifact.file).use { zip ->
            assertEquals(setOf("manifest.json", "routes/${route.id}/track.gpx"), zip.entries().asSequence().map { it.name }.toSet())
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
            assertEquals(2, manifest.getInt("version"))
            assertEquals(0, manifest.getJSONArray("activities").length())
            assertEquals(0, manifest.getJSONArray("references").length())
            assertEquals(1, manifest.getJSONArray("routes").length())
            assertArrayEquals(gpx, zip.getInputStream(zip.getEntry("routes/${route.id}/track.gpx")).use { it.readBytes() })
        }
        assertEquals(activity.activity, source.db.imports().activityOrNull(activity.activity.id))
        assertEquals(listOf(photo), source.db.imports().activityPhotos(activity.activity.id))
        assertArrayEquals(photoBytes, checkNotNull(source.photos.resolveVerified(photo)).readBytes())
        assertTrue(repository.deleteTemporaryArchive(artifact))
        assertFalse(artifact.file.exists())
    }

    @Test fun existingRestoreKeepsTwoIdenticalIndependentRoutesWithMetadataAndPreservesTargetActivities() {
        val source = store("source")
        val original = source.routes().importValidatedGpx(gpx, "Community plan",
            CommunityRouteSource("remote-route", "remote-v1", sha256(gpx), 123))
        val edited = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val community = source.routes().edit(original.id, original.revision, edited, "Edited community")
        val local = source.routes().importValidatedGpx(edited, "Initial local")
        val renamed = source.routes().rename(local, "Renamed local")
        val sourceActivity = source.activity()
        val repository = source.archives()
        val artifact = repository.createRouteLibraryArchive()
        val bytes = artifact.file.readBytes()
        val target = store("target")
        val existing = target.activity()
        val existingBytes = target.tracks.finalFile(existing.asset.id).readBytes()
        val restorer = target.restorer()
        val preview = restorer.prepareRestore { bytes.inputStream() }
        assertEquals(0, preview.activityCount)
        assertEquals(0, preview.referenceSnapshotsToAdd)
        assertEquals(2, preview.routesToAdd)
        assertEquals(2, restorer.commitRestore(preview).routesAdded)
        target.reopen()
        for (expected in listOf(community, renamed)) {
            val actual = checkNotNull(target.routes().get(expected.id))
            assertEquals(expected.copy(gpxBytes = actual.gpxBytes), actual)
            assertArrayEquals(edited, actual.gpxBytes)
        }
        assertNotEquals(community.id, renamed.id)
        assertEquals(2L, community.revision)
        assertEquals(sha256(gpx), checkNotNull(target.routes().get(community.id)).sourceSha256)
        assertEquals(listOf(existing), target.history().history())
        assertArrayEquals(existingBytes, target.tracks.finalFile(existing.asset.id).readBytes())
        assertEquals(listOf(sourceActivity), source.history().history())
        val repeatedRestorer = target.restorer()
        val repeated = repeatedRestorer.prepareRestore { bytes.inputStream() }
        assertEquals(0, repeated.routesToAdd)
        assertEquals(2, repeated.existingRoutes)
        assertEquals(2, repeatedRestorer.commitRestore(repeated).existingRoutesSkipped)
        assertEquals(2, target.routes().list().size)
        assertTrue(repository.deleteTemporaryArchive(artifact))
    }

    @Test fun emptyRouteLibraryRejectsWithoutCreatingArchiveEvenWhenActivitiesExist() {
        val source = store("empty")
        val existing = source.activity()
        val before = source.cache.walkTopDown().filter(File::isFile).map { it.relativeTo(source.cache).path }.toList()
        val failure = assertThrows(PersonalArchiveExportException::class.java) { source.archives().createRouteLibraryArchive() }
        assertEquals("NO_PERSONAL_ROUTES", failure.reasonCode)
        assertEquals(before, source.cache.walkTopDown().filter(File::isFile).map { it.relativeTo(source.cache).path }.toList())
        assertEquals(listOf(existing), source.history().history())
    }
}
