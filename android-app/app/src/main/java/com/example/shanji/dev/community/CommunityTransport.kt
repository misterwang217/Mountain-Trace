package com.example.shanji.dev.community

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

class CommunityException(val code: String) : IOException(code)

class CommunityRequest(val url: URI, val method: String, val headers: Map<String, String>,
    val body: ByteArray? = null, val maxResponseBytes: Int, val maxRequestBytes: Int = 4096,
    val readUnauthorizedBody: Boolean = false) {
    override fun toString(): String = "CommunityRequest($method ${url.path})"
}

class CommunityResponse(val status: Int, val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = byteArrayOf()) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    override fun toString(): String = "CommunityResponse(status=$status, bytes=${body.size})"
}

fun interface CommunityTransport {
    fun execute(request: CommunityRequest): CommunityResponse
}

/** Blocking HTTPS only. Default platform certificate/hostname validation remains enabled. */
class HttpsCommunityTransport(
    private val connectionFactory: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection },
    private val nanoTime: () -> Long = System::nanoTime,
) : CommunityTransport {
    override fun execute(request: CommunityRequest): CommunityResponse {
        if (request.url.scheme != "https" || request.url.host.isNullOrBlank() || request.url.rawUserInfo != null ||
            request.url.rawFragment != null || request.method !in setOf("GET", "POST") || request.maxResponseBytes <= 0
        ) throw CommunityException("invalid_request")
        if (request.readUnauthorizedBody && (request.method != "POST" ||
                request.url.path !in setOf("/v1/auth/register", "/v1/auth/verify", "/v1/auth/resend-verification"))) {
            throw CommunityException("invalid_request")
        }
        val publicationPost = request.method == "POST" && request.url.path in setOf("/v1/publications", "/v1/publications/preview")
        val moderationPost = request.method == "POST" && (
            request.url.path.matches(Regex("/v1/versions/[0-9a-f]{32}/reports")) ||
                request.url.path.matches(Regex("/v1/admin/versions/[0-9a-f]{32}/review")) ||
                request.url.path.matches(Regex("/v1/admin/reports/[0-9a-f]{32}/resolve")))
        val allowedRequestBytes = if (publicationPost) 1536 * 1024 else if (moderationPost) 16 * 1024 else 4096
        if (request.maxRequestBytes !in 1..allowedRequestBytes) {
            throw CommunityException("invalid_request")
        }
        var connection: HttpURLConnection? = null
        try {
            val started = nanoTime()
            val current = connectionFactory(request.url)
            connection = current
            current.instanceFollowRedirects = false
            current.useCaches = false
            current.connectTimeout = 15_000
            current.readTimeout = 15_000
            current.requestMethod = request.method
            current.setRequestProperty("Accept-Encoding", "identity")
            request.headers.forEach { (name, value) -> current.setRequestProperty(name, value) }
            request.body?.let { body ->
                if (body.size > request.maxRequestBytes) throw CommunityException("request_size_limit")
                current.doOutput = true
                current.setFixedLengthStreamingMode(body.size)
                current.outputStream.use { it.write(body) }
            }
            val status = current.responseCode
            if (status in 300..399) throw CommunityException("redirect_rejected")
            // Neither local invalidation nor an empty logout receipt depends on parsing server headers.
            if (status == 401 && !request.readUnauthorizedBody || status == 204) return CommunityResponse(status)
            val headers = linkedMapOf<String, String>()
            var headerSize = 0
            current.headerFields.filterKeys { it != null }.forEach { (name, values) ->
                if (headers.size >= 64 || name.length > 128 || values.size != 1) throw CommunityException("invalid_headers")
                val value = values.single()
                headerSize += name.length + value.length
                if (value.length > 4096 || headerSize > 16384) throw CommunityException("invalid_headers")
                if (headers.keys.any { it.equals(name, true) }) throw CommunityException("invalid_headers")
                headers[name] = value
            }
            val declared = headers.entries.firstOrNull { it.key.equals("Content-Length", true) }?.value?.let {
                it.toLongOrNull()?.takeIf { size -> size >= 0 } ?: throw CommunityException("invalid_headers")
            }
            if (declared != null && declared > request.maxResponseBytes) throw CommunityException("response_size_limit")
            val stream = if (status in 200..299) current.inputStream else current.errorStream
            val result = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    if (nanoTime() - started > 120_000_000_000L) throw CommunityException("network_timeout")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (count > request.maxResponseBytes - result.size()) throw CommunityException("response_size_limit")
                    result.write(buffer, 0, count)
                }
            }
            if (declared != null && declared != result.size().toLong()) throw CommunityException("response_size_mismatch")
            return CommunityResponse(status, headers, result.toByteArray())
        } catch (failure: CommunityException) {
            throw failure
        } catch (_: Exception) {
            // Platform exception messages may contain request internals; expose only a stable code.
            throw CommunityException("network_unavailable")
        } finally {
            connection?.disconnect()
        }
    }
}
