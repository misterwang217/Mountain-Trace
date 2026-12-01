package com.example.shanji.dev.community

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class CommunityTransportTest {
    private class Connection(val status: Int = 200, val payload: ByteArray = "ok".toByteArray(),
        val responseHeaders: Map<String, List<String>> = emptyMap()) : HttpURLConnection(URI("https://community.example.test/v1/auth/me").toURL()) {
        val sent = ByteArrayOutputStream()
        var disconnected = false
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderFields() = responseHeaders
        override fun getInputStream() = ByteArrayInputStream(payload)
        override fun getErrorStream() = ByteArrayInputStream(payload)
        override fun getOutputStream() = sent
    }
    private fun request(max: Int = 64) = CommunityRequest(URI("https://community.example.test/v1/auth/me"),
        "GET", mapOf("Authorization" to "Bearer synthetic-secret", "Accept" to "application/json"), maxResponseBytes = max)

    @Test fun actualTransportSetsAuthorizationTimeoutsAndDisablesRedirectsAndCaching() {
        val connection = Connection(responseHeaders = mapOf("Content-Type" to listOf("application/json"), "Content-Length" to listOf("2")))
        val response = HttpsCommunityTransport({ connection }).execute(request())
        assertArrayEquals("ok".toByteArray(), response.body)
        assertEquals("application/json", response.header("content-type"))
        assertEquals("Bearer synthetic-secret", connection.getRequestProperty("Authorization"))
        assertEquals("identity", connection.getRequestProperty("Accept-Encoding"))
        assertEquals(15_000, connection.connectTimeout)
        assertEquals(15_000, connection.readTimeout)
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.useCaches)
        assertTrue(connection.disconnected)
    }

    @Test fun redirectIsRejectedWithoutFollowingOrReadingPayload() {
        val connection = Connection(302)
        val error = assertThrows(CommunityException::class.java) { HttpsCommunityTransport({ connection }).execute(request()) }
        assertEquals("redirect_rejected", error.code)
        assertTrue(connection.disconnected)
    }

    @Test fun declaredOversizeStreamingOversizeAndTruncationAreRejected() {
        for ((connection, code) in listOf(
            Connection(responseHeaders = mapOf("Content-Length" to listOf("100"))) to "response_size_limit",
            Connection(payload = ByteArray(65)) to "response_size_limit",
            Connection(responseHeaders = mapOf("Content-Length" to listOf("3"))) to "response_size_mismatch",
        )) {
            val error = assertThrows(CommunityException::class.java) { HttpsCommunityTransport({ connection }).execute(request()) }
            assertEquals(code, error.code)
            assertTrue(connection.disconnected)
        }
    }

    @Test fun unauthorizedAndEmptyLogoutDoNotDependOnMalformedBodyOrDuplicateHeaders() {
        for (status in listOf(401, 204)) {
            val connection = Connection(status, ByteArray(100), mapOf("Set-Cookie" to listOf("one", "two")))
            val response = HttpsCommunityTransport({ connection }).execute(request(1))
            assertEquals(status, response.status)
            assertTrue(response.body.isEmpty())
            assertTrue(connection.disconnected)
        }
    }

    @Test fun postWritesOnlyTheSuppliedBodyAndPlainHttpNeverOpensConnection() {
        var opened = false
        val connection = Connection(204)
        val transport = HttpsCommunityTransport({ opened = true; connection })
        val body = "{}".toByteArray()
        transport.execute(CommunityRequest(URI("https://community.example.test/v1/auth/login"), "POST",
            mapOf("Content-Type" to "application/json"), body, 64))
        assertArrayEquals(body, connection.sent.toByteArray())
        assertEquals("application/json", connection.getRequestProperty("Content-Type"))
        opened = false
        assertThrows(CommunityException::class.java) {
            transport.execute(CommunityRequest(URI("http://community.example.test"), "GET", emptyMap(), maxResponseBytes = 64))
        }
        assertFalse(opened)
    }

    @Test fun publicationRequestAllowsExplicitLargerBodyWithoutRelaxingDefaultLimit() {
        val body = ByteArray(5000)
        val limited = Connection(204)
        assertEquals("request_size_limit", assertThrows(CommunityException::class.java) {
            HttpsCommunityTransport({ limited }).execute(CommunityRequest(URI("https://community.example.test/v1/auth/login"),
                "POST", emptyMap(), body, 64))
        }.code)
        val publication = Connection(204)
        HttpsCommunityTransport({ publication }).execute(CommunityRequest(URI("https://community.example.test/v1/publications"),
            "POST", mapOf("Content-Type" to "application/json"), body, 64, PublicationWire.MAX_REQUEST_BYTES))
        assertEquals(body.size, publication.sent.size())
        assertEquals("invalid_request", assertThrows(CommunityException::class.java) {
            HttpsCommunityTransport({ Connection(204) }).execute(CommunityRequest(URI("https://community.example.test/v1/auth/login"),
                "POST", emptyMap(), body, 64, PublicationWire.MAX_REQUEST_BYTES))
        }.code)
    }

    @Test fun twoThousandChineseReportCharactersUseOnlyTheExplicitTextEndpointBudget() {
        val version = "b".repeat(32)
        val body = ("{\"detail\":\"" + "隐".repeat(2000) + "\"}").toByteArray(Charsets.UTF_8)
        assertTrue(body.size > 4096)
        val connection = Connection(204)
        HttpsCommunityTransport({ connection }).execute(CommunityRequest(URI("https://community.example.test/v1/versions/$version/reports"),
            "POST", mapOf("Content-Type" to "application/json"), body, 64, 16 * 1024))
        assertEquals(body.size, connection.sent.size())
        for (path in listOf("/v1/auth/login", "/v1/versions/invalid/reports", "/v1/reports")) {
            assertEquals("invalid_request", assertThrows(CommunityException::class.java) {
                HttpsCommunityTransport({ Connection(204) }).execute(CommunityRequest(URI("https://community.example.test$path"),
                    "POST", emptyMap(), body, 64, 16 * 1024))
            }.code)
        }
    }

    @Test fun publicResendCanReadSafe401BodyWithoutRelaxingAuthorized401Handling() {
        val body = "{\"error\":\"unauthorized\",\"verification_committed\":false}".toByteArray()
        val connection = Connection(401, body, mapOf("Content-Type" to listOf("application/json")))
        val response = HttpsCommunityTransport({ connection }).execute(CommunityRequest(
            URI("https://community.example.test/v1/auth/resend-verification"), "POST", emptyMap(), byteArrayOf(), 4096,
            readUnauthorizedBody = true))
        assertArrayEquals(body, response.body)
        val protected = HttpsCommunityTransport({ Connection(401, body) }).execute(request())
        assertTrue(protected.body.isEmpty())
        assertThrows(CommunityException::class.java) {
            HttpsCommunityTransport({ Connection(401, body) }).execute(CommunityRequest(
                URI("https://community.example.test/v1/auth/me"), "POST", emptyMap(), maxResponseBytes = 4096,
                readUnauthorizedBody = true))
        }
    }
}
