package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.community.CommunityClient
import com.example.shanji.dev.community.CommunityResponse
import com.example.shanji.dev.community.CommunityTransport
import com.example.shanji.dev.domain.track.sha256
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityRouteDownloadRepositoryTest {
    // Robolectric already isolates each test's directory. Keep SQLite's Windows path short.
    private val name = "dl.db"
    private lateinit var db: ImportDatabase
    private lateinit var routes: PersonalRouteRepository
    private lateinit var client: CommunityClient
    private val routeId = "a".repeat(32)
    private val versionId = "b".repeat(32)
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118"/></trkseg></trk></gpx>""".toByteArray()
    private var status = 200
    private var bytes = gpx
    private var beforeResponse: () -> Unit = {}

    private fun response(status: Int, text: String) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), text.toByteArray())

    @Before fun setup() {
        check(RuntimeEnvironment.getApplication().getDatabasePath(name).absolutePath.length < 240)
        db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java, name)
            .allowMainThreadQueries().build()
        routes = PersonalRouteRepository(db)
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            when (request.url.path) {
                "/v1/auth/login" -> response(200, """{"access_token":"${"t".repeat(43)}","token_type":"Bearer","expires_in":3600,"user_id":"${"c".repeat(32)}"}""")
                "/v1/auth/logout" -> CommunityResponse(204)
                "/v1/routes" -> response(200, """{"items":[{"route_id":"$routeId","version_id":"$versionId","title":"Published plan","sha256":"${sha256(gpx)}","state":"published","policy":"gpx-whitelist-v2","point_count":2,"segment_count":1,"bounds":[30,118,30.01,118],"profile":[[[30,118,null],[30.01,118,null]]]}]}""")
                "/v1/versions/$versionId/gpx" -> {
                    beforeResponse()
                    if (status != 200) response(status, """{"error":"unauthorized"}""")
                    else CommunityResponse(200, mapOf("Content-Type" to "application/gpx+xml",
                        "X-Content-SHA256" to sha256(gpx), "X-Route-Id" to routeId,
                        "X-Version-Id" to versionId), bytes)
                }
                else -> error("Unexpected synthetic request")
            }
        })
        client.login("member@example.test", "Synthetic-password-0123")
    }

    @After fun teardown() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(name)
    }

    private fun downloader() = CommunityRouteDownloadRepository(client, routes,
        Clock.fixed(Instant.ofEpochMilli(1234), ZoneOffset.UTC))
    private fun fails(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (failure: AssertionError) { throw failure }
        catch (_: Exception) { }
    }

    @Test fun downloadPersistsExactSourceWithoutCreatingActivityAndSurvivesLogout() {
        val saved = downloader().download(client.discover().single())
        assertArrayEquals(gpx, saved.gpxBytes)
        assertEquals(routeId, saved.sourceRouteId)
        assertEquals(versionId, saved.sourceVersionId)
        assertEquals(sha256(gpx), saved.sourceSha256)
        assertEquals(1234L, saved.downloadedAtMs)
        assertTrue(db.imports().activities().isEmpty())
        client.logout()
        assertNull(client.account())
        assertArrayEquals(gpx, routes.get(saved.id)!!.gpxBytes)
    }

    @Test fun sameVersionRedownloadKeepsLocalRevisionAndEditedBytes() {
        val preview = client.discover().single()
        val first = downloader().download(preview)
        val changed = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        routes.edit(first.id, 1, changed, "My edited plan")
        val second = downloader().download(preview)
        assertEquals(first.id, second.id)
        assertEquals(2L, second.revision)
        assertEquals("My edited plan", second.title)
        assertArrayEquals(changed, second.gpxBytes)
        assertEquals(1, routes.list().size)
    }

    @Test fun tamperedDownloadDoesNotWritePersonalData() {
        val preview = client.discover().single()
        bytes = gpx + byteArrayOf(32)
        fails { downloader().download(preview) }
        assertTrue(routes.list().isEmpty())
    }

    @Test fun logoutBeforeDownloadCompletionPreventsImport() {
        val preview = client.discover().single()
        beforeResponse = { client.logout() }
        fails { downloader().download(preview) }
        assertTrue(routes.list().isEmpty())
    }

    @Test fun restrictedAccountCannotSaveAndExistingRoutesRemain() {
        val existing = routes.importValidatedGpx(gpx, "Offline plan")
        val preview = client.discover().single()
        status = 401
        fails { downloader().download(preview) }
        assertNull(client.account())
        assertEquals(listOf(existing.id), routes.list().map { it.id })
    }

    @Test fun unavailableVersionLeavesSessionAndLocalLibraryIntact() {
        val preview = client.discover().single()
        status = 403
        fails { downloader().download(preview) }
        assertNotNull(client.account())
        assertTrue(routes.list().isEmpty())
    }

    @Test fun pythonHttpResponsePassesClientDecoderAndRealPersonalRepository() {
        val loader = checkNotNull(javaClass.classLoader)
        fun resource(name: String): ByteArray = checkNotNull(loader.getResourceAsStream("community/http/$name"))
            .use { it.readBytes() }
        val published = resource("published.gpx")
        val previewBytes = resource("preview.json")
        val metadata = JSONObject(previewBytes.toString(Charsets.UTF_8))
        val rawHeaders = JSONObject(resource("headers.json").toString(Charsets.UTF_8))
        val headers = rawHeaders.keys().asSequence().associateWith { rawHeaders.getString(it) }
        val actualVersion = metadata.getString("version_id")
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            when (request.url.path) {
                "/v1/auth/login" -> response(200, """{"access_token":"${"t".repeat(43)}","token_type":"Bearer","expires_in":3600,"user_id":"${"c".repeat(32)}"}""")
                "/v1/versions/$actualVersion/preview" -> CommunityResponse(200,
                    mapOf("Content-Type" to "application/json"), previewBytes)
                "/v1/versions/$actualVersion/gpx" -> CommunityResponse(200, headers, published)
                else -> error("Unexpected synthetic HTTP replay")
            }
        })
        client.login("member@example.test", "Synthetic-password-0123")
        val saved = downloader().download(client.preview(actualVersion))
        assertArrayEquals(published, saved.gpxBytes)
        assertEquals(metadata.getString("sha256"), saved.sourceSha256)
        assertEquals(metadata.getString("route_id"), saved.sourceRouteId)
        assertEquals(actualVersion, saved.sourceVersionId)
        assertTrue(db.imports().activities().isEmpty())
    }
}
