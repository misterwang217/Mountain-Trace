package com.example.shanji.dev.ui

import androidx.room.Room
import com.example.shanji.dev.data.CommunityRouteSource
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.PersonalRouteRepository
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PersonalRouteExportRoundTripTest {
    @Test fun renamedOriginalExportReimportsAsIndependentLocalRouteWithoutForgedProvenance() {
        val context = RuntimeEnvironment.getApplication()
        // Keep native SQLite sidecar paths short on Windows Robolectric workers.
        val name = "er.db"
        fun open() = Room.databaseBuilder(context, ImportDatabase::class.java, name)
            .addMigrations(ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
        var db = open()
        val file = File(context.cacheDir, "er.gpx")
        val raw = """<?xml version="1.0" encoding="UTF-8"?><gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>ORIGINAL SYNTHETIC NAME</name><trkseg><trkpt lat="30" lon="118"><ele>100</ele><time>2026-01-01T00:00:00Z</time></trkpt><trkpt lat="30.01" lon="118"><ele>110</ele><time>2026-01-01T00:01:00Z</time></trkpt></trkseg></trk></gpx>""".toByteArray()
        try {
            var repository = PersonalRouteRepository(db)
            val original = repository.importValidatedGpx(raw, "Before rename",
                CommunityRouteSource("synthetic-route", "synthetic-version", sha256(raw), 123))
            db.runInTransaction { repository.captureInTransaction("synthetic-reference", original.id, original.revision) }
            val renamed = repository.rename(original, "After rename")
            var state = PersonalRouteExportState()
            var suggestedName: String? = null
            val controller = PersonalRouteExportController(repository::exportBytes,
                Executor { it.run() }, { it() }, { state = it })
            controller.prepare(renamed) { suggestedName = it }
            assertEquals(originalGpxDisplayName("After rename", null, ""), suggestedName)
            controller.destination { verified ->
                saveVerifiedOriginalGpx({ verified.inputStream() }, { file.outputStream() },
                    verified.size.toLong(), renamed.sha256)
            }
            assertTrue(state.message!!.contains("已导出"))
            assertArrayEquals(raw, file.readBytes())
            assertEquals(renamed.sha256, sha256(file.readBytes()))
            // Display metadata must not rewrite the GPX's original name or timestamps.
            assertTrue(file.readText().contains("ORIGINAL SYNTHETIC NAME"))
            assertTrue(file.readText().contains("2026-01-01T00:01:00Z"))
            db.close(); db = open(); repository = PersonalRouteRepository(db)
            val imported = repository.importValidatedGpx(file.readBytes(), suggestedName!!)
            assertNotEquals(original.id, imported.id)
            assertEquals(1L, imported.revision)
            assertArrayEquals(raw, imported.gpxBytes)
            assertNull(imported.sourceRouteId)
            assertNull(imported.sourceVersionId)
            assertNull(imported.sourceSha256)
            assertNull(imported.downloadedAtMs)
            assertEquals(0, db.imports().activities().size)
            repository.delete(original.id, original.revision)
            val retained = repository.get(imported.id)!!
            assertArrayEquals(raw, retained.gpxBytes)
            val snapshot = repository.snapshot("synthetic-reference")!!
            assertEquals("Before rename", snapshot.title)
            assertEquals(original.id, snapshot.routeId)
            assertEquals("synthetic-version", snapshot.sourceVersionId)
            assertArrayEquals(raw, snapshot.gpxBytes)
            // Use the actual Room reader after picker return: stale metadata must never open a file.
            var opened = false
            val staleController = PersonalRouteExportController(repository::exportBytes,
                Executor { it.run() }, { it() }, { state = it })
            staleController.prepare(retained) { }
            repository.rename(retained, "Changed while picker open")
            staleController.destination { opened = true }
            assertFalse(opened)
            assertTrue(state.message!!.contains("可能不完整"))
            assertArrayEquals(raw, file.readBytes())
        } finally {
            db.close()
            context.deleteDatabase(name)
            file.delete()
        }
    }
}
