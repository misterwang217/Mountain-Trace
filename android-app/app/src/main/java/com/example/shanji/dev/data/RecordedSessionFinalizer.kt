package com.example.shanji.dev.data

import android.system.Os
import android.system.OsConstants
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.json.JSONObject

const val RECORDED_GPX_MATERIALIZER_VERSION = "recorded-gpx/kotlin-0.1-draft"
enum class FinalizationBoundary { FINALIZING_SAVED, MANIFEST_SAVED, FILE_PUBLISHED, ROWS_INSERTED }
data class FinalizationRecoveryReport(val recovered: Int, val pending: Int)

/** Called off the main thread only after the session's sample writer has stopped. */
class RecordedSessionFinalizer(
    private val db: ImportDatabase,
    private val root: File,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val syncDirectory: (File) -> Unit = { directory ->
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    },
    private val boundary: (FinalizationBoundary) -> Unit = {},
    private val analyze: (Track) -> TrackSummary = ::analyzeRecordedTrack,
) {
    private val sessions get() = db.sessions()
    private val imports get() = db.imports()

    /** The session UUID is the durable operation, asset, summary, and activity identity. */
    @Synchronized fun complete(sessionId: String, expectedRevision: Long): ActivityRow {
        if (runCatching { UUID.fromString(sessionId).toString() }.getOrNull() != sessionId) throw IntegrityException()
        val row = sessions.session(sessionId) ?: throw ActiveSessionConflictException()
        if (row.state == "completed") return imports.activity(sessionId)
        val finalizing = when (row.state) {
            "finalizing" -> row.also { verifyIdentity(it) }
            "recording", "paused", "recoverable" -> {
                if (row.revision != expectedRevision || row.activeSlot != "primary") throw CheckpointConflictException()
                readConfirmed(row) // An empty, ahead, or damaged journal cannot become an Activity.
                if (sessions.beginFinalization(sessionId, row.state, sessionId, recordedPath(sessionId),
                        clock.millis(), row.revision) != 1) throw CheckpointConflictException()
                boundary(FinalizationBoundary.FINALIZING_SAVED)
                sessions.session(sessionId) ?: throw ActiveSessionConflictException()
            }
            else -> throw ActiveSessionConflictException()
        }
        verifyIdentity(finalizing)
        val manifest = prepare(finalizing)
        val now = clock.millis()
        val asset = AssetRow(sessionId, "personal_local:recorded:$sessionId:${manifest.sha256}:${manifest.byteSize}",
            recordedPath(sessionId), manifest.sha256, manifest.byteSize, null, manifest.createdAtMs, now,
            kind = "recorded_final_gpx", sourceKind = "device_gps")
        val activity = ActivityRow(sessionId, sessionId, sessionId, manifest.dateLocal, manifest.dateSource,
            manifest.timePrecision, manifest.timezoneId, manifest.startedAtMs, manifest.endedAtMs,
            manifest.createdAtMs, now, origin = "gps_recording")
        db.runInTransaction {
            imports.insertAsset(asset)
            imports.insertSummary(SummaryRow(sessionId, sessionId, manifest.summaryJson, manifest.createdAtMs))
            imports.insertActivity(activity)
            boundary(FinalizationBoundary.ROWS_INSERTED)
            if (sessions.completeFinalization(sessionId, now, finalizing.revision) != 1) {
                throw CheckpointConflictException()
            }
        }
        return activity
    }

    /** Retry only durable finalizing rows; failures retain the row, manifest, and original journal. */
    @Synchronized fun recoverFinalizations(): FinalizationRecoveryReport {
        var recovered = 0
        for (row in sessions.finalizing()) {
            try { complete(row.id, row.revision); recovered++ }
            catch (_: Exception) { /* Leave the exact durable intent for inspection or a later retry. */ }
        }
        return FinalizationRecoveryReport(recovered, sessions.finalizing().size)
    }

    private fun prepare(row: ActiveSessionRow): FinalizeManifest {
        val manifestFile = File(root, "sessions/${row.id}/finalize.manifest")
        val finalFile = File(root, recordedPath(row.id))
        if (manifestFile.isFile) {
            val manifest = readManifest(manifestFile, row)
            syncDirectory(manifestFile.parentFile!!)
            if (!finalFile.exists()) {
                val staged = materialize(row)
                try {
                    if (staged.sha256 != manifest.sha256 || staged.byteSize != manifest.byteSize) throw IntegrityException()
                    publish(staged.file, finalFile, manifest)
                } finally { staged.file.delete() }
            } else {
                if (!verify(finalFile, manifest.sha256, manifest.byteSize)) throw IntegrityException()
                syncDirectory(finalFile.parentFile!!)
            }
            return manifest
        }
        if (finalFile.exists()) throw IntegrityException() // Never adopt an unexplained final file.
        val staged = materialize(row)
        try {
            val track = trackFrom(staged.entries, staged.sha256)
            val summary = try { analyze(track) } catch (_: Exception) { unavailableSummary(track) }
            if (!validSummary(summary, staged.sha256, row.durablePointCount, track.segments.size)) {
                throw IntegrityException()
            }
            val times = staged.entries.map { it.sample.capturedAtMsUtc }
            val monotonic = times.zipWithNext().all { (a, b) -> b >= a }
            val start = if (monotonic) times.first() else null
            val end = if (monotonic) times.last() else null
            val manifest = FinalizeManifest(row.id, row.id, row.durableSequence, row.durablePointCount,
                staged.sha256, staged.byteSize, SummaryCodec.encode(summary),
                Instant.ofEpochMilli(start ?: row.startedAtMs).atZone(zone).toLocalDate().toString(),
                if (start == null) "recorded_on" else "source_time",
                if (start == null) "unknown" else "exact", if (start == null) null else zone.id,
                start, end, row.updatedAtMs)
            writeManifest(manifestFile, manifest)
            boundary(FinalizationBoundary.MANIFEST_SAVED)
            publish(staged.file, finalFile, manifest)
            return manifest
        } finally { staged.file.delete() }
    }

    private fun materialize(row: ActiveSessionRow): StagedGpx {
        val entries = readConfirmed(row)
        val directory = File(root, "tracks/recorded")
        if (!directory.isDirectory && !directory.mkdirs()) throw java.io.IOException("RECORDED_DIRECTORY_UNAVAILABLE")
        syncDirectory(root)
        syncDirectory(File(root, "tracks"))
        syncDirectory(directory)
        val staged = File.createTempFile("${row.id}-", ".gpx.part", directory)
        try {
            FileOutputStream(staged).use { output ->
                output.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                    writer.append("<gpx version=\"1.1\" creator=\"ShanJi\" xmlns=\"http://www.topografix.com/GPX/1/1\"")
                    if (entries.any { it.sample.pressure != null }) writer.append(" xmlns:sj=\"").append(PRESSURE_GPX_NAMESPACE).append("\"")
                    writer.append("><trk>\n")
                    var segment: Int? = null
                    for (entry in entries) {
                        val point = entry.sample
                        if (segment != point.segmentIndex) {
                            if (segment != null) writer.append("</trkseg>\n")
                            writer.append("<trkseg>\n")
                            segment = point.segmentIndex
                        }
                        writer.append("<trkpt lat=\"").append(point.latitudeDeg.toString())
                            .append("\" lon=\"").append(point.longitudeDeg.toString()).append("\">")
                        point.altitudeM?.let { writer.append("<ele>").append(it.toString()).append("</ele>") }
                        writer.append("<time>").append(Instant.ofEpochMilli(point.capturedAtMsUtc).toString())
                            .append("</time>")
                        point.pressure?.let {
                            writer.append("<extensions><sj:pressure_hpa>").append(it.hpa.toString())
                                .append("</sj:pressure_hpa><sj:pressure_elapsed_ns>").append(it.elapsedRealtimeNanos.toString())
                                .append("</sj:pressure_elapsed_ns></extensions>")
                        }
                        writer.append("</trkpt>\n")
                    }
                    writer.append("</trkseg></trk></gpx>\n")
                    writer.flush()
                    output.fd.sync()
                }
            }
            return StagedGpx(staged, entries, hash(staged), staged.length())
        } catch (failure: Exception) {
            staged.delete() // Only this attempt's uncommitted scratch file.
            throw failure
        }
    }

    private fun readConfirmed(row: ActiveSessionRow): List<JournalEntry> {
        if (row.journalRelativePath != "sessions/${row.id}/track.journal" ||
            row.journalFormatVersion != SESSION_JOURNAL_VERSION) throw IntegrityException()
        if (row.durablePointCount <= 0 || row.durablePointCount > 250_000) throw JournalNeedsRecoveryException()
        val found = SessionJournal(root, row.id, createIfMissing = false).read()
        if (found.tail != JournalTail.CLEAN || found.entries.size.toLong() != row.durablePointCount ||
            found.entries.lastOrNull()?.sample?.sequence != row.durableSequence) throw JournalNeedsRecoveryException()
        return found.entries
    }

    private fun trackFrom(entries: List<JournalEntry>, sourceHash: String): Track {
        val groups = ArrayList<TrackSegment>()
        var currentSegment: Int? = null
        var points = ArrayList<TrackPoint>()
        for ((index, entry) in entries.withIndex()) {
            val sample = entry.sample
            if (currentSegment != sample.segmentIndex) {
                if (currentSegment != null) groups.add(TrackSegment(0, groups.size, index - points.size, points))
                currentSegment = sample.segmentIndex
                points = ArrayList()
            }
            points.add(TrackPoint(index, 0, groups.size, points.size,
                Wgs84Coordinate(sample.latitudeDeg, sample.longitudeDeg), sample.altitudeM,
                if (sample.altitudeM == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                Instant.ofEpochMilli(sample.capturedAtMsUtc), null, SourceStatus.KNOWN,
                pressureHpa = sample.pressure?.hpa))
        }
        groups.add(TrackSegment(0, groups.size, entries.size - points.size, points))
        return Track(sourceHash, null, groups, 1, emptySet(), parserVersion = RECORDED_GPX_MATERIALIZER_VERSION)
    }

    private fun unavailableSummary(track: Track): TrackSummary {
        val parameters = AnalyzerParameters().canonicalJson()
        val metrics = linkedMapOf("distance" to "m", "total_time" to "s", "moving_time" to "s",
            "average_moving_speed" to "m/s", "average_elapsed_speed" to "m/s", "minimum_altitude" to "m",
            "maximum_altitude" to "m", "elevation_gain" to "m").mapValues { (_, unit) ->
                Metric.missing(unit, "calculation_failed", "recorded_analysis_unavailable")
            }
        return TrackSummary(track.sourceSha256, track.parserVersion, track.contractVersion, parameters,
            sha256(parameters.toByteArray(Charsets.UTF_8)), SummaryStatus.CALCULATION_FAILED, metrics,
            track.pointCount, track.segments.size, 1, 1.0,
            track.segments.sumOf { segment -> segment.points.count { it.elevationM != null } }.toDouble() / track.pointCount,
            setOf("ANALYSIS_UNAVAILABLE"))
    }

    private fun publish(staged: File, finalFile: File, manifest: FinalizeManifest) {
        if (!verify(staged, manifest.sha256, manifest.byteSize) || finalFile.exists()) throw IntegrityException()
        Files.move(staged.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        if (!verify(finalFile, manifest.sha256, manifest.byteSize)) throw IntegrityException()
        syncDirectory(finalFile.parentFile!!)
        boundary(FinalizationBoundary.FILE_PUBLISHED)
    }

    private fun writeManifest(file: File, value: FinalizeManifest) {
        val part = File.createTempFile("finalize-", ".manifest.part", file.parentFile)
        try {
            FileOutputStream(part).use { output ->
                val body = value.toJson().toString().toByteArray(Charsets.UTF_8)
                output.write("sha256:${sha256(body)}\n".toByteArray(Charsets.US_ASCII))
                output.write(body)
                output.fd.sync()
            }
            if (file.exists()) throw IntegrityException()
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(file.parentFile!!)
        } finally { part.delete() }
    }

    private fun readManifest(file: File, row: ActiveSessionRow): FinalizeManifest {
        if (file.length() !in 1..1_000_000) throw IntegrityException()
        val bytes = file.readText(Charsets.UTF_8)
        val newline = bytes.indexOf('\n')
        if (newline != 71 || !bytes.startsWith("sha256:")) throw IntegrityException()
        val expected = bytes.substring(7, newline)
        val body = bytes.substring(newline + 1)
        if (!expected.matches(Regex("[0-9a-f]{64}")) || sha256(body.toByteArray(Charsets.UTF_8)) != expected) {
            throw IntegrityException()
        }
        val value = try { FinalizeManifest.fromJson(JSONObject(body)) }
            catch (_: Exception) { throw IntegrityException() }
        val summary = try { SummaryCodec.decode(value.summaryJson) }
            catch (_: Exception) { throw IntegrityException() }
        if (value.sessionId != row.id || value.assetId != row.id ||
            value.sequence != row.durableSequence || value.pointCount != row.durablePointCount ||
            !value.sha256.matches(Regex("[0-9a-f]{64}")) || value.byteSize <= 0 ||
            value.createdAtMs != row.updatedAtMs ||
            (value.dateSource == "source_time") != (value.timePrecision == "exact") ||
            value.dateSource !in setOf("source_time", "recorded_on") ||
            (value.startedAtMs == null) != (value.endedAtMs == null) ||
            (value.timePrecision == "exact") != (value.startedAtMs != null) ||
            !validSummary(summary, value.sha256, value.pointCount, summary.segmentCount)) throw IntegrityException()
        return value
    }

    private fun verifyIdentity(row: ActiveSessionRow) {
        if (row.activeSlot != "primary" || row.finalAssetId != row.id ||
            row.finalRelativePath != recordedPath(row.id) ||
            row.journalRelativePath != "sessions/${row.id}/track.journal" ||
            row.journalFormatVersion != SESSION_JOURNAL_VERSION || row.durablePointCount <= 0) throw IntegrityException()
    }

    private fun validSummary(summary: TrackSummary, hash: String, points: Long, segments: Int): Boolean =
        summary.inputSha256 == hash && summary.parserVersion == RECORDED_GPX_MATERIALIZER_VERSION &&
            summary.trackContractVersion == TRACK_CONTRACT_VERSION && summary.pointCount.toLong() == points &&
            summary.segmentCount == segments && segments in 1..summary.pointCount && summary.sourceTrackCount == 1 &&
            summary.parametersHash == sha256(summary.parametersJson.toByteArray(Charsets.UTF_8))

    private fun recordedPath(id: String) = "tracks/recorded/$id.gpx"

    private fun verify(file: File, expectedHash: String, expectedSize: Long): Boolean =
        file.isFile && file.length() == expectedSize && hash(file) == expectedHash

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private data class StagedGpx(val file: File, val entries: List<JournalEntry>, val sha256: String, val byteSize: Long)

    private data class FinalizeManifest(val sessionId: String, val assetId: String, val sequence: Long,
        val pointCount: Long, val sha256: String, val byteSize: Long, val summaryJson: String,
        val dateLocal: String, val dateSource: String, val timePrecision: String, val timezoneId: String?,
        val startedAtMs: Long?, val endedAtMs: Long?, val createdAtMs: Long) {
        fun toJson() = JSONObject().apply {
            put("format", 1); put("sessionId", sessionId); put("assetId", assetId)
            put("sequence", sequence); put("pointCount", pointCount); put("sha256", sha256)
            put("byteSize", byteSize); put("summaryJson", summaryJson); put("dateLocal", dateLocal)
            put("dateSource", dateSource); put("timePrecision", timePrecision)
            put("timezoneId", timezoneId ?: JSONObject.NULL)
            put("startedAtMs", startedAtMs ?: JSONObject.NULL); put("endedAtMs", endedAtMs ?: JSONObject.NULL)
            put("createdAtMs", createdAtMs)
        }
        companion object {
            fun fromJson(obj: JSONObject): FinalizeManifest {
                require(obj.getInt("format") == 1)
                fun nullableString(key: String) = if (obj.isNull(key)) null else obj.getString(key)
                fun nullableLong(key: String) = if (obj.isNull(key)) null else obj.getLong(key)
                return FinalizeManifest(obj.getString("sessionId"), obj.getString("assetId"),
                    obj.getLong("sequence"), obj.getLong("pointCount"), obj.getString("sha256"),
                    obj.getLong("byteSize"), obj.getString("summaryJson"), obj.getString("dateLocal"),
                    obj.getString("dateSource"), obj.getString("timePrecision"), nullableString("timezoneId"),
                    nullableLong("startedAtMs"), nullableLong("endedAtMs"), obj.getLong("createdAtMs"))
            }
        }
    }
}
