package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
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
class SelectedRouteArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-25T04:00:00Z"), ZoneOffset.UTC)
    private val stores = mutableListOf<Store>()
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>Original</name><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118.01"/></trkseg></trk></gpx>""".toByteArray()
    private inner class Store(name: String) {
        val root = temp.newFolder("$name-private")
        val cache = temp.newFolder("$name-cache")
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java,
            File(temp.root, "$name.db").absolutePath).allowMainThreadQueries().build()
        val tracks = PrivateTrackFiles(root, syncDirectory = {})
        val photos = ActivityPhotoFiles(root, syncDirectory = {})
        val routes = PersonalRouteRepository(db, clock)
        fun archives(exportClock: Clock = clock) = PersonalArchiveRepository(db, tracks, photos, cache, exportClock)
        fun restorer() = PersonalArchiveRestoreRepository(db, tracks, photos, cache, clock)
        fun activity(): SavedActivity {
            val repository = GpxRepository(db, tracks, clock, ZoneOffset.UTC)
            val id = repository.importGpx(UUID.randomUUID().toString(), { gpx.inputStream() },
                "Synthetic activity.gpx", CoordinateSystem.WGS84).activityId
            return repository.history().single { it.activity.id == id }
        }
        fun cachedFiles() = cache.walkTopDown().filter(File::isFile).map { it.relativeTo(cache).path }.toList()
    }
    private fun store(name: String) = Store(name).also { stores += it }
    @After fun close() { stores.forEach { it.db.close() } }

    @Test fun onlyChosenIndependentRoutesAreExportedAndRestoredDespiteUnselectedBadData() {
        val source = store("source")
        val first = source.routes.importValidatedGpx(gpx, "Community choice",
            CommunityRouteSource("remote", "v1", sha256(gpx), 1))
        val second = source.routes.importValidatedGpx(gpx, "Local choice")
        val ignored = second.copy(id = UUID.randomUUID().toString(), title = "Unselected invalid GPX",
            gpxBytes = byteArrayOf(1), sha256 = sha256(byteArrayOf(1)))
        source.db.personalRoutes().insert(ignored)
        val activity = source.activity()
        assertTrue(source.tracks.finalFile(activity.asset.id).delete())
        val repository = source.archives()
        val artifact = repository.createSelectedRouteArchive(listOf(second, first))
        assertEquals("shanji-selected-routes-20261025T040000Z.zip", artifact.displayName)
        ZipFile(artifact.file).use { zip ->
            assertEquals(setOf("manifest.json", "routes/${first.id}/track.gpx", "routes/${second.id}/track.gpx"),
                zip.entries().asSequence().map { it.name }.toSet())
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
            assertEquals(0, manifest.getJSONArray("activities").length())
            assertEquals(0, manifest.getJSONArray("references").length())
            assertEquals(2, manifest.getJSONArray("routes").length())
        }
        val target = store("target")
        val existingActivity = target.activity()
        val originalActivityBytes = target.tracks.finalFile(existingActivity.asset.id).readBytes()
        val bytes = artifact.file.readBytes()
        val restore = target.restorer()
        val preview = restore.prepareRestore { bytes.inputStream() }
        assertEquals(0, preview.activityCount)
        assertEquals(2, preview.routesToAdd)
        assertEquals(2, restore.commitRestore(preview).routesAdded)
        for (expected in listOf(first, second)) {
            val actual = checkNotNull(target.routes.get(expected.id))
            assertEquals(expected.copy(gpxBytes = actual.gpxBytes), actual)
            assertArrayEquals(gpx, actual.gpxBytes)
        }
        assertNull(target.routes.get(ignored.id))
        assertEquals(existingActivity.activity, target.db.imports().activityOrNull(existingActivity.activity.id))
        assertArrayEquals(originalActivityBytes, target.tracks.finalFile(existingActivity.asset.id).readBytes())
        assertEquals(activity.activity, source.db.imports().activityOrNull(activity.activity.id))
        assertTrue(repository.deleteTemporaryArchive(artifact))
    }

    @Test fun staleSelectedRowsRejectWhileUnselectedChangesAndCallerMutationDoNotAlterTheSelection() {
        val source = store("changes")
        val original = source.routes.importValidatedGpx(gpx, "Chosen")
        val unselected = source.routes.importValidatedGpx(gpx, "Other")
        val repository = source.archives()
        fun reject(expected: PersonalRouteRow) {
            val before = source.cachedFiles()
            val error = assertThrows(PersonalArchiveExportException::class.java) {
                repository.createSelectedRouteArchive(listOf(expected))
            }
            assertEquals("ROUTE_SELECTION_CHANGED", error.reasonCode)
            assertEquals(before, source.cachedFiles())
        }
        val renamed = source.routes.rename(original, "New chosen name")
        reject(original)
        val different = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val replaced = source.routes.replace(renamed, different)
        reject(renamed)
        source.routes.delete(replaced)
        reject(replaced)
        val reincarnated = replaced.copy(title = "Recreated different row", updatedAtMs = replaced.updatedAtMs + 1)
        source.db.personalRoutes().insert(reincarnated)
        reject(replaced)
        source.routes.rename(unselected, "Only the unselected row changed")
        val callerRow = checkNotNull(source.routes.get(reincarnated.id))
        val freezingClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = clock.instant()
            override fun millis(): Long { callerRow.gpxBytes.fill(0); return clock.millis() }
        }
        val freezingRepository = source.archives(freezingClock)
        val artifact = freezingRepository.createSelectedRouteArchive(listOf(callerRow))
        ZipFile(artifact.file).use { zip ->
            assertArrayEquals(different, zip.getInputStream(zip.getEntry("routes/${reincarnated.id}/track.gpx")).use { it.readBytes() })
        }
        assertTrue(freezingRepository.deleteTemporaryArchive(artifact))
        assertEquals("Recreated different row", source.routes.get(reincarnated.id)!!.title)
    }

    @Test fun emptyAndRepeatedIdsRejectBeforeProducingAnyArchive() {
        val source = store("invalid")
        val route = source.routes.importValidatedGpx(gpx, "Only")
        val repository = source.archives()
        for (selection in listOf(emptyList(), listOf(route, route.copy(gpxBytes = route.gpxBytes.copyOf())))) {
            val before = source.cachedFiles()
            val error = assertThrows(PersonalArchiveExportException::class.java) {
                repository.createSelectedRouteArchive(selection)
            }
            assertEquals("INVALID_ROUTE_SELECTION", error.reasonCode)
            assertEquals(before, source.cachedFiles())
        }
        assertEquals(1, source.routes.list().size)
    }
}
