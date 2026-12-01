package com.example.shanji.dev.domain.archive

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

interface ArchivePayloadStore {
    /** Must create a new private staging entry; replacing an existing entry is not permitted. */
    fun createEntry(entryPath: String): OutputStream

    fun openEntry(entryPath: String): InputStream

    /** Removes all entries created for this one read operation. */
    fun discard()
}

data class ArchiveReadFile(
    val activityId: String,
    val kind: String,
    val id: String,
    val entryPath: String,
    val mimeType: String,
    val byteSize: Long,
    val sha256: String,
    val createdAtMs: Long?,
    val caption: String? = null,
    val sortOrder: Long = 0,
)

data class ArchiveReadLimits(
    val maxArchiveBytes: Long = 512L * 1024 * 1024,
    val maxManifestBytes: Long = 4L * 1024 * 1024,
    val maxEntryBytes: Long = 20L * 1024 * 1024,
    val maxTotalUncompressedBytes: Long = 512L * 1024 * 1024,
    val maxActivities: Int = 10_000,
    val maxEntries: Int = 20_001,
) {
    init {
        require(maxArchiveBytes > 0 && maxManifestBytes > 0 && maxEntryBytes > 0 && maxTotalUncompressedBytes > 0)
        require(maxActivities > 0 && maxEntries > 0)
    }

    companion object {
        val DEFAULT = ArchiveReadLimits()
    }
}

/** Opaque proof that the manifest and every staged file passed supported-version checks. Close to delete staging. */
class ValidatedPersonalArchive private constructor(
    manifest: PersonalArchiveManifest,
    files: List<ArchiveReadFile>,
    private val payloadStore: ArchivePayloadStore,
) : AutoCloseable {
    val manifest: PersonalArchiveManifest = manifest.copy(
        activities = Collections.unmodifiableList(ArrayList(manifest.activities)),
        routes = Collections.unmodifiableList(ArrayList(manifest.routes)),
        references = Collections.unmodifiableList(ArrayList(manifest.references)),
    )
    val files: List<ArchiveReadFile> = Collections.unmodifiableList(ArrayList(files))

    @Volatile
    private var closed = false

    /** Opens only a declared entry. The returned stream verifies its contents again as it is consumed. */
    @Synchronized
    fun openStream(entryPath: String): InputStream {
        if (closed) throw PersonalArchiveException("ARCHIVE_CLOSED")
        val file = files.firstOrNull { it.entryPath == entryPath }
            ?: throw PersonalArchiveException("UNKNOWN_ENTRY")
        val input = try {
            payloadStore.openEntry(entryPath)
        } catch (failure: Exception) {
            throw PersonalArchiveException("STAGING_READ_FAILED", failure)
        }
        return VerifyingInputStream(input, file)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        payloadStore.discard()
        closed = true
    }

    companion object {
        internal fun fromValidatedReader(
            manifest: PersonalArchiveManifest,
            files: List<ArchiveReadFile>,
            payloadStore: ArchivePayloadStore,
        ) = ValidatedPersonalArchive(manifest, files, payloadStore)
    }

    private class VerifyingInputStream(input: InputStream, private val expected: ArchiveReadFile) : FilterInputStream(input) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var byteCount = 0L
        private var verified = false

        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (verified) return -1
            val count = super.read(bytes, offset, length)
            if (count < 0) {
                verifyAtEnd()
                return -1
            }
            if (count == 0) return 0
            if (count.toLong() > expected.byteSize - byteCount) {
                throw PersonalArchiveException("STAGING_SIZE_MISMATCH")
            }
            byteCount += count
            digest.update(bytes, offset, count)
            return count
        }

        override fun close() {
            var failure: IOException? = null
            try {
                val buffer = ByteArray(8 * 1024)
                while (read(buffer) >= 0) Unit
            } catch (caught: IOException) {
                failure = caught
            }
            try {
                super.close()
            } catch (caught: IOException) {
                if (failure == null) failure = caught else failure.addSuppressed(caught)
            }
            failure?.let { throw it }
        }

        private fun verifyAtEnd() {
            if (verified) return
            if (byteCount != expected.byteSize) throw PersonalArchiveException("STAGING_SIZE_MISMATCH")
            if (digest.digest().toLowerHex() != expected.sha256) {
                throw PersonalArchiveException("STAGING_SHA256_MISMATCH")
            }
            verified = true
        }
    }
}

/** Reads strict v1/v2 ZIP manifests and verifies every declared payload. */
object PersonalArchiveReader {
    private const val BUFFER_SIZE = 8 * 1024
    private const val JSON_MAX_DEPTH = 32
    private const val JSON_MAX_NODES = 200_000

    /** Checks writer metadata against the same parser and budgets used during restoration. */
    internal fun validateExportManifest(bytes: ByteArray, limits: ArchiveReadLimits) {
        if (bytes.size.toLong() > limits.maxManifestBytes) fail("MANIFEST_SIZE_LIMIT")
        val parsed = parseManifest(bytes, limits)
        var remaining = limits.maxTotalUncompressedBytes
        if (bytes.size.toLong() > remaining) fail("TOTAL_UNCOMPRESSED_SIZE_LIMIT")
        remaining -= bytes.size.toLong()
        parsed.files.forEach { file ->
            if (file.byteSize > limits.maxEntryBytes) fail("ENTRY_SIZE_LIMIT")
            if (file.byteSize > remaining) fail("TOTAL_UNCOMPRESSED_SIZE_LIMIT")
            remaining -= file.byteSize
        }
    }

    /** Leaves [input] open. [staging] must be a fresh, private store owned by this operation. */
    fun read(
        input: InputStream,
        staging: ArchivePayloadStore,
        limits: ArchiveReadLimits = ArchiveReadLimits.DEFAULT,
    ): ValidatedPersonalArchive {
        val limitedInput = LimitedInputStream(input, limits.maxArchiveBytes)
        val zip = ZipInputStream(NonClosingInputStream(limitedInput), Charsets.UTF_8)
        var zipClosed = false
        var transferred = false
        var stagingDiscardAttempted = false
        try {
            val manifestEntry = zip.nextEntry ?: fail("MANIFEST_MISSING")
            if (manifestEntry.name != PersonalArchiveWriter.MANIFEST_ENTRY || manifestEntry.isDirectory) {
                fail("MANIFEST_NOT_FIRST")
            }
            val totalBytes = UncompressedBudget(limits.maxTotalUncompressedBytes)
            val manifestBytes = readManifestEntry(zip, limits, totalBytes)
            zip.closeEntry()

            val parsed = parseManifest(manifestBytes, limits)
            val snapshots = parsed.files.map { file ->
                ArchiveFileSnapshot(
                    entryPath = file.entryPath,
                    mimeType = file.mimeType,
                    byteSize = file.byteSize,
                    sha256 = file.sha256,
                    openStream = { ByteArrayInputStream(byteArrayOf()) },
                    createdAtMs = file.createdAtMs,
                    caption = file.caption,
                    sortOrder = file.sortOrder,
                )
            }
            PersonalArchiveWriter.validateMetadata(parsed.manifest, snapshots)
            validateManifestFileIdentity(parsed.manifest, parsed.files)
            val paths = parsed.files.map { it.entryPath }
            if (paths != paths.sorted()) fail("NON_CANONICAL_ENTRY_ORDER")
            if (parsed.manifest.activities.map { it.activityId } != parsed.manifest.activities.map { it.activityId }.sorted()) {
                fail("NON_CANONICAL_ACTIVITY_ORDER")
            }
            if (parsed.manifest.routes.map { it.id } != parsed.manifest.routes.map { it.id }.sorted()) {
                fail("NON_CANONICAL_ROUTE_ORDER")
            }
            if (parsed.manifest.references.map { it.sessionId } != parsed.manifest.references.map { it.sessionId }.sorted()) {
                fail("NON_CANONICAL_REFERENCE_ORDER")
            }
            if (parsed.files.size + 1 > limits.maxEntries) fail("ENTRY_COUNT_LIMIT")

            parsed.files.forEach { expected ->
                if (expected.byteSize > limits.maxEntryBytes) fail("ENTRY_SIZE_LIMIT")
                val actual = zip.nextEntry ?: fail("ENTRY_MISSING")
                if (actual.isDirectory || actual.name != expected.entryPath) fail("ENTRY_ORDER_OR_NAME_MISMATCH")
                readAndStageEntry(zip, staging, expected, limits, totalBytes)
                zip.closeEntry()
                verifyStagedEntry(staging, expected)
            }
            if (zip.nextEntry != null) fail("UNLISTED_ENTRY")

            zip.close()
            zipClosed = true
            limitedInput.drain()
            val result = ValidatedPersonalArchive.fromValidatedReader(parsed.manifest, parsed.files, staging)
            transferred = true
            return result
        } catch (failure: PersonalArchiveException) {
            stagingDiscardAttempted = true
            discardAfterFailure(staging, failure)
            throw failure
        } catch (failure: Exception) {
            val invalidArchive = PersonalArchiveException("INVALID_OR_UNREADABLE_ARCHIVE", failure)
            stagingDiscardAttempted = true
            discardAfterFailure(staging, invalidArchive)
            throw invalidArchive
        } finally {
            if (!zipClosed) runCatching { zip.close() }
            if (!transferred && !stagingDiscardAttempted) runCatching { staging.discard() }
        }
    }

    private fun readManifestEntry(
        zip: ZipInputStream,
        limits: ArchiveReadLimits,
        totalBytes: UncompressedBudget,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var count = 0L
        while (true) {
            val size = zip.read(buffer)
            if (size < 0) break
            if (size == 0) continue
            if (size.toLong() > limits.maxManifestBytes - count) fail("MANIFEST_SIZE_LIMIT")
            totalBytes.add(size)
            count += size
            output.write(buffer, 0, size)
        }
        return output.toByteArray()
    }

    private fun readAndStageEntry(
        zip: ZipInputStream,
        staging: ArchivePayloadStore,
        expected: ArchiveReadFile,
        limits: ArchiveReadLimits,
        totalBytes: UncompressedBudget,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val output = try {
            staging.createEntry(expected.entryPath)
        } catch (failure: Exception) {
            throw PersonalArchiveException("STAGING_WRITE_FAILED", failure)
        }
        output.use { staged ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val size = zip.read(buffer)
                if (size < 0) break
                if (size == 0) continue
                if (size.toLong() > limits.maxEntryBytes - count) fail("ENTRY_SIZE_LIMIT")
                if (size.toLong() > expected.byteSize - count) fail("ENTRY_SIZE_MISMATCH")
                totalBytes.add(size)
                count += size
                digest.update(buffer, 0, size)
                staged.write(buffer, 0, size)
            }
        }
        if (count != expected.byteSize) fail("ENTRY_SIZE_MISMATCH")
        if (digest.digest().toLowerHex() != expected.sha256) fail("ENTRY_SHA256_MISMATCH")
    }

    private fun verifyStagedEntry(staging: ArchivePayloadStore, expected: ArchiveReadFile) {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val input = try {
            staging.openEntry(expected.entryPath)
        } catch (failure: Exception) {
            throw PersonalArchiveException("STAGING_READ_FAILED", failure)
        }
        input.use {
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val size = it.read(buffer)
                if (size < 0) break
                if (size == 0) continue
                if (size.toLong() > expected.byteSize - count) fail("STAGING_SIZE_MISMATCH")
                count += size
                digest.update(buffer, 0, size)
            }
        }
        if (count != expected.byteSize) fail("STAGING_SIZE_MISMATCH")
        if (digest.digest().toLowerHex() != expected.sha256) fail("STAGING_SHA256_MISMATCH")
    }

    private fun parseManifest(bytes: ByteArray, limits: ArchiveReadLimits): ParsedManifest {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (failure: Exception) {
            throw PersonalArchiveException("MANIFEST_INVALID_UTF8", failure)
        }
        val root = JsonParser(text).parse() as? JsonObject ?: fail("MANIFEST_NOT_OBJECT")
        if (root.string("schema") != PersonalArchiveWriter.SCHEMA) fail("SCHEMA_UNSUPPORTED")
        val version = root.long("version")
        val baseKeys = setOf("schema", "version", "exportedAtEpochMillis", "activities", "files")
        when (version) {
            PersonalArchiveWriter.VERSION.toLong() -> root.requireKeys(baseKeys)
            PersonalArchiveWriter.VERSION_WITH_ROUTES.toLong() -> root.requireKeys(baseKeys + setOf("routes", "references"))
            else -> fail("VERSION_UNSUPPORTED")
        }
        val exportedAt = root.long("exportedAtEpochMillis")
        val rawActivities = root.array("activities")
        val rawFiles = root.array("files")
        if (rawActivities.size > limits.maxActivities) fail("ACTIVITY_COUNT_LIMIT")
        if (rawFiles.size + 1 > limits.maxEntries) fail("ENTRY_COUNT_LIMIT")
        val activities = rawActivities.map { it.asObject().toActivity() }
        val files = rawFiles.map { it.asObject().toFile() }
        val routes = if (version == PersonalArchiveWriter.VERSION_WITH_ROUTES.toLong()) root.array("routes") else emptyList()
        val references = if (version == PersonalArchiveWriter.VERSION_WITH_ROUTES.toLong()) root.array("references") else emptyList()
        if (routes.size > limits.maxActivities) fail("ROUTE_COUNT_LIMIT")
        if (references.size > limits.maxActivities) fail("REFERENCE_COUNT_LIMIT")
        return ParsedManifest(PersonalArchiveManifest(exportedAt, activities,
            routes.map { it.asObject().toRoute() }, references.map { it.asObject().toReference() }), files)
    }

    private fun validateManifestFileIdentity(manifest: PersonalArchiveManifest, files: List<ArchiveReadFile>) {
        val activities = manifest.activities.associateBy { it.activityId }
        val routes = manifest.routes.associateBy { it.id }
        val references = manifest.references.associateBy { it.sessionId }
        files.forEach { file ->
            val parts = file.entryPath.split('/')
            val activityId = parts.getOrNull(1) ?: fail("INVALID_ENTRY_PATH")
            if (file.activityId != activityId) fail("FILE_ACTIVITY_MISMATCH")
            when (file.kind) {
                "track" -> {
                    val activity = activities[activityId] ?: fail("UNKNOWN_ACTIVITY")
                    if (file.entryPath != "activities/$activityId/track.gpx") fail("FILE_KIND_PATH_MISMATCH")
                    if (file.id != activity.assetId) fail("TRACK_ASSET_ID_MISMATCH")
                }
                "photo" -> {
                    if (activityId !in activities) fail("UNKNOWN_ACTIVITY")
                    if (parts.size != 4 || parts[0] != "activities" || parts[2] != "photos") fail("FILE_KIND_PATH_MISMATCH")
                    val filename = parts.lastOrNull() ?: fail("INVALID_ENTRY_PATH")
                    val photoId = filename.substringBeforeLast('.', missingDelimiterValue = "")
                    if (file.id != photoId) fail("PHOTO_ID_MISMATCH")
                }
                "route" -> {
                    if (activityId !in routes) fail("UNKNOWN_ROUTE")
                    if (file.id != activityId || file.entryPath != "routes/$activityId/track.gpx") fail("FILE_KIND_PATH_MISMATCH")
                }
                "reference" -> {
                    if (activityId !in references) fail("UNKNOWN_REFERENCE")
                    if (file.id != activityId || file.entryPath != "references/$activityId/track.gpx") fail("FILE_KIND_PATH_MISMATCH")
                }
                else -> fail("UNKNOWN_FILE_KIND")
            }
        }
    }

    private fun JsonObject.toActivity(): ArchiveActivitySnapshot {
        requireKeys(setOf(
            "activityId", "activityRevision", "title", "notes", "dateLocal", "dateSource", "timePrecision",
            "timezoneId", "startedAtMs", "endedAtMs", "createdAtMs", "updatedAtMs", "archivedAtMs", "origin",
            "assetId", "assetKind", "assetSourceKind", "coordinateSystem", "mediaType", "originalName",
            "assetByteSize", "assetSha256", "summaryId", "summaryComputedAtMs", "summaryPayloadJson",
        ))
        return ArchiveActivitySnapshot(
            activityId = string("activityId"),
            activityRevision = long("activityRevision"),
            title = nullableString("title"),
            notes = nullableString("notes"),
            dateLocal = string("dateLocal"),
            dateSource = string("dateSource"),
            timePrecision = string("timePrecision"),
            timezoneId = nullableString("timezoneId"),
            startedAtMs = nullableLong("startedAtMs"),
            endedAtMs = nullableLong("endedAtMs"),
            createdAtMs = long("createdAtMs"),
            updatedAtMs = long("updatedAtMs"),
            archivedAtMs = nullableLong("archivedAtMs"),
            origin = string("origin"),
            assetId = string("assetId"),
            assetKind = string("assetKind"),
            assetSourceKind = string("assetSourceKind"),
            coordinateSystem = string("coordinateSystem"),
            mediaType = string("mediaType"),
            originalName = nullableString("originalName"),
            assetByteSize = long("assetByteSize"),
            assetSha256 = string("assetSha256"),
            summaryId = string("summaryId"),
            summaryComputedAtMs = long("summaryComputedAtMs"),
            summaryPayloadJson = string("summaryPayloadJson"),
        )
    }

    private fun JsonObject.toRoute(): ArchivePersonalRoute {
        requireKeys(setOf("id", "title", "revision", "sha256", "byteSize", "createdAtMs", "updatedAtMs",
            "sourceRouteId", "sourceVersionId", "sourceSha256", "downloadedAtMs"))
        return ArchivePersonalRoute(string("id"), string("title"), long("revision"), string("sha256"),
            long("byteSize"), long("createdAtMs"), long("updatedAtMs"), nullableString("sourceRouteId"),
            nullableString("sourceVersionId"), nullableString("sourceSha256"), nullableLong("downloadedAtMs"))
    }

    private fun JsonObject.toReference(): ArchiveRouteReference {
        requireKeys(setOf("sessionId", "referenceState", "capturedAtMs", "routeId", "title", "localRevision",
            "sha256", "byteSize", "sourceRouteId", "sourceVersionId", "sourceSha256"))
        return ArchiveRouteReference(string("sessionId"), string("referenceState"), long("capturedAtMs"),
            nullableString("routeId"), nullableString("title"), nullableLong("localRevision"), nullableString("sha256"),
            nullableLong("byteSize"), nullableString("sourceRouteId"), nullableString("sourceVersionId"), nullableString("sourceSha256"))
    }

    private fun JsonObject.toFile(): ArchiveReadFile {
        val required = setOf("activityId", "kind", "id", "entryPath", "mimeType", "byteSize", "sha256", "createdAtMs")
        if (!values.keys.containsAll(required) || (values.keys - required - setOf("caption", "sortOrder")).isNotEmpty()) {
            fail("MANIFEST_FIELDS_INVALID")
        }
        if (string("kind") != "photo" && ("caption" in values || "sortOrder" in values)) {
            fail("INVALID_TRACK_METADATA")
        }
        return ArchiveReadFile(
            activityId = string("activityId"),
            kind = string("kind"),
            id = string("id"),
            entryPath = string("entryPath"),
            mimeType = string("mimeType"),
            byteSize = long("byteSize"),
            sha256 = string("sha256"),
            createdAtMs = nullableLong("createdAtMs"),
            caption = if ("caption" in values) nullableString("caption") else null,
            sortOrder = if ("sortOrder" in values) long("sortOrder") else 0,
        )
    }

    private fun JsonObject.requireKeys(expected: Set<String>) {
        if (values.keys != expected) fail("MANIFEST_FIELDS_INVALID")
    }

    private fun JsonObject.string(key: String): String = (values[key] as? JsonString)?.value
        ?: fail("MANIFEST_FIELD_INVALID")

    private fun JsonObject.nullableString(key: String): String? = when (val value = values[key]) {
        JsonNull -> null
        is JsonString -> value.value
        else -> fail("MANIFEST_FIELD_INVALID")
    }

    private fun JsonObject.long(key: String): Long = (values[key] as? JsonNumber)?.raw?.toLongOrNull()
        ?: fail("MANIFEST_FIELD_INVALID")

    private fun JsonObject.nullableLong(key: String): Long? = when (val value = values[key]) {
        JsonNull -> null
        is JsonNumber -> value.raw.toLongOrNull() ?: fail("MANIFEST_FIELD_INVALID")
        else -> fail("MANIFEST_FIELD_INVALID")
    }

    private fun JsonObject.array(key: String): List<JsonValue> = (values[key] as? JsonArray)?.values
        ?: fail("MANIFEST_FIELD_INVALID")

    private fun JsonValue.asObject(): JsonObject = this as? JsonObject ?: fail("MANIFEST_FIELD_INVALID")

    private fun discardAfterFailure(staging: ArchivePayloadStore, failure: Throwable) {
        try {
            staging.discard()
        } catch (cleanupFailure: Exception) {
            failure.addSuppressed(cleanupFailure)
        }
    }

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class UncompressedBudget(private val limit: Long) {
        private var consumed = 0L
        fun add(count: Int) {
            if (count.toLong() > limit - consumed) fail("TOTAL_UNCOMPRESSED_SIZE_LIMIT")
            consumed += count
        }
    }

    private class LimitedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var consumed = 0L

        override fun read(): Int {
            if (consumed == limit) {
                if (super.read() < 0) return -1
                consumed++
                fail("ARCHIVE_SIZE_LIMIT")
            }
            val value = super.read()
            if (value >= 0) consumed++
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val remaining = limit - consumed
            if (remaining == 0L) return read().let { if (it < 0) -1 else it }
            val size = super.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
            if (size > 0) consumed += size
            return size
        }

        fun drain() {
            val buffer = ByteArray(BUFFER_SIZE)
            while (read(buffer) >= 0) Unit
        }
    }

    private class NonClosingInputStream(input: InputStream) : FilterInputStream(input) {
        override fun close() = Unit
    }

    private class JsonParser(private val text: String) {
        private var index = 0
        private var nodes = 0

        fun parse(): JsonValue {
            val value = readValue(0)
            skipWhitespace()
            if (index != text.length) fail("MANIFEST_JSON_TRAILING_DATA")
            return value
        }

        private fun readValue(depth: Int): JsonValue {
            if (depth > JSON_MAX_DEPTH || ++nodes > JSON_MAX_NODES) fail("MANIFEST_JSON_COMPLEXITY_LIMIT")
            skipWhitespace()
            if (index >= text.length) fail("MANIFEST_JSON_TRUNCATED")
            return when (text[index]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> JsonString(readString())
                't' -> readLiteral("true", JsonBoolean(true))
                'f' -> readLiteral("false", JsonBoolean(false))
                'n' -> readLiteral("null", JsonNull)
                '-', in '0'..'9' -> readNumber()
                else -> fail("MANIFEST_JSON_INVALID")
            }
        }

        private fun readObject(depth: Int): JsonObject {
            index++
            skipWhitespace()
            val values = LinkedHashMap<String, JsonValue>()
            if (take('}')) return JsonObject(values)
            while (true) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') fail("MANIFEST_JSON_INVALID")
                val key = readString()
                skipWhitespace()
                requireChar(':')
                if (values.containsKey(key)) fail("MANIFEST_JSON_DUPLICATE_KEY")
                values[key] = readValue(depth)
                skipWhitespace()
                if (take('}')) return JsonObject(values)
                requireChar(',')
            }
        }

        private fun readArray(depth: Int): JsonArray {
            index++
            skipWhitespace()
            val values = ArrayList<JsonValue>()
            if (take(']')) return JsonArray(values)
            while (true) {
                values += readValue(depth)
                skipWhitespace()
                if (take(']')) return JsonArray(values)
                requireChar(',')
            }
        }

        private fun readString(): String {
            requireChar('"')
            val result = StringBuilder()
            while (index < text.length) {
                val character = text[index++]
                when {
                    character == '"' -> {
                        ensureValidSurrogates(result)
                        return result.toString()
                    }
                    character == '\\' -> {
                        if (index >= text.length) fail("MANIFEST_JSON_TRUNCATED")
                        when (val escaped = text[index++]) {
                            '"', '\\', '/' -> result.append(escaped)
                            'b' -> result.append('\b')
                            'f' -> result.append('\u000C')
                            'n' -> result.append('\n')
                            'r' -> result.append('\r')
                            't' -> result.append('\t')
                            'u' -> result.append(readHexChar())
                            else -> fail("MANIFEST_JSON_INVALID_ESCAPE")
                        }
                    }
                    character.code < 0x20 -> fail("MANIFEST_JSON_CONTROL_CHARACTER")
                    else -> result.append(character)
                }
            }
            fail("MANIFEST_JSON_TRUNCATED")
        }

        private fun readHexChar(): Char {
            if (index + 4 > text.length) fail("MANIFEST_JSON_TRUNCATED")
            val code = text.substring(index, index + 4).toIntOrNull(16) ?: fail("MANIFEST_JSON_INVALID_ESCAPE")
            index += 4
            return code.toChar()
        }

        private fun ensureValidSurrogates(value: StringBuilder) {
            var position = 0
            while (position < value.length) {
                val char = value[position]
                when {
                    char in '\uD800'..'\uDBFF' -> {
                        if (position + 1 >= value.length || value[position + 1] !in '\uDC00'..'\uDFFF') {
                            fail("MANIFEST_JSON_INVALID_UNICODE")
                        }
                        position += 2
                    }
                    char in '\uDC00'..'\uDFFF' -> fail("MANIFEST_JSON_INVALID_UNICODE")
                    else -> position++
                }
            }
        }

        private fun readNumber(): JsonNumber {
            val start = index
            if (take('-') && index >= text.length) fail("MANIFEST_JSON_INVALID_NUMBER")
            if (take('0')) {
                if (index < text.length && text[index] in '0'..'9') fail("MANIFEST_JSON_INVALID_NUMBER")
            } else {
                readDigits(required = true)
            }
            if (take('.')) readDigits(required = true)
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                readDigits(required = true)
            }
            return JsonNumber(text.substring(start, index))
        }

        private fun readDigits(required: Boolean) {
            val start = index
            while (index < text.length && text[index] in '0'..'9') index++
            if (required && start == index) fail("MANIFEST_JSON_INVALID_NUMBER")
        }

        private fun readLiteral(literal: String, value: JsonValue): JsonValue {
            if (!text.startsWith(literal, index)) fail("MANIFEST_JSON_INVALID")
            index += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (index < text.length && text[index] in charArrayOf(' ', '\t', '\r', '\n')) index++
        }

        private fun take(expected: Char): Boolean {
            if (index < text.length && text[index] == expected) {
                index++
                return true
            }
            return false
        }

        private fun requireChar(expected: Char) {
            if (!take(expected)) fail("MANIFEST_JSON_INVALID")
        }
    }

    private fun fail(reasonCode: String): Nothing = throw PersonalArchiveException(reasonCode)

    private data class ParsedManifest(val manifest: PersonalArchiveManifest, val files: List<ArchiveReadFile>)

    private sealed interface JsonValue
    private data class JsonObject(val values: Map<String, JsonValue>) : JsonValue
    private data class JsonArray(val values: List<JsonValue>) : JsonValue
    private data class JsonString(val value: String) : JsonValue
    private data class JsonNumber(val raw: String) : JsonValue
    private data class JsonBoolean(val value: Boolean) : JsonValue
    private data object JsonNull : JsonValue
}

private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
