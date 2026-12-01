package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.*
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32

const val SESSION_JOURNAL_VERSION = "session-journal/1-draft"
private const val JOURNAL_MAGIC = 0x534A524E // SJRN
private const val MAX_FRAME_BYTES = 4096
private const val MAX_SAMPLES = 250_000
private const val PRESSURE_SAMPLE_VERSION = "recorded-sample/1.1-pressure"

enum class JournalTail { CLEAN, PARTIAL, CORRUPT }
data class JournalEntry(val sample: RecordedSample, val parameterVersion: String)
data class JournalReadResult(val entries: List<JournalEntry>, val headerOffset: Long,
    val frameEndOffsets: List<Long>, val tail: JournalTail) {
    val lastValidOffset: Long get() = frameEndOffsets.lastOrNull() ?: headerOffset
}
data class JournalRepairResult(val preservedRelativePath: String?, val discardedFrames: Int,
    val previousTail: JournalTail)
class JournalFormatException : IOException("UNSUPPORTED_OR_DAMAGED_JOURNAL_HEADER")

/** Private, append-only accepted-sample log. A damaged tail is reported, never silently discarded. */
class SessionJournal(root: File, val sessionId: String, createIfMissing: Boolean = true,
    syncDirectory: (File) -> Unit = {}) {
    val file: File
    private val validator = RecordedSampleValidator()
    private val entries = ArrayList<JournalEntry>()
    private var validOffset: Long
    private var tail: JournalTail
    private val constructorScan: JournalReadResult

    init {
        require(runCatching { UUID.fromString(sessionId).toString() }.getOrNull() == sessionId)
        val sessionsRoot = File(root, "sessions")
        val directory = File(root, "sessions/$sessionId")
        if (createIfMissing) {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("SESSION_DIRECTORY_UNAVAILABLE")
            syncDirectory(root)
            syncDirectory(sessionsRoot)
        } else if (!directory.isDirectory) throw FileNotFoundException("SESSION_DIRECTORY_MISSING")
        file = File(directory, "track.journal")
        if (createIfMissing && file.createNewFile()) {
            FileOutputStream(file).use { output ->
                DataOutputStream(output).use { data ->
                    data.writeInt(JOURNAL_MAGIC)
                    data.writeUTF(SESSION_JOURNAL_VERSION)
                    data.writeUTF(sessionId)
                    data.flush()
                    output.fd.sync()
                }
            }
            syncDirectory(directory)
        }
        if (!file.isFile) throw FileNotFoundException("SESSION_JOURNAL_MISSING")
        val recovered = scan()
        constructorScan = recovered
        entries.addAll(recovered.entries)
        validOffset = recovered.lastValidOffset
        tail = recovered.tail
    }

    @Synchronized fun read(): JournalReadResult = scan().also { recovered ->
        entries.clear()
        entries.addAll(recovered.entries)
        validOffset = recovered.lastValidOffset
        tail = recovered.tail
    }

    /** Returns the complete, verified scan made while constructing this read-only journal handle. */
    @Synchronized internal fun loadedSnapshot(): JournalReadResult = constructorScan.copy(
        entries = constructorScan.entries.toList(), frameEndOffsets = constructorScan.frameEndOffsets.toList())

    /** Each accepted frame is synced before returning; rejected/deferred observations never enter the log. */
    @Synchronized fun append(sample: RecordedSample, policy: SampleQualityPolicy): SampleDecision {
        check(tail == JournalTail.CLEAN) { "JOURNAL_TAIL_REQUIRES_RECOVERY" }
        check(file.length() == validOffset) { "JOURNAL_CHANGED_EXTERNALLY" }
        val decision = validator.decide(sample, entries.lastOrNull()?.sample, policy)
        if (decision.status != SampleDecisionStatus.ACCEPTED) return decision
        check(entries.size < MAX_SAMPLES) { "JOURNAL_POINT_LIMIT" }
        val payload = encode(JournalEntry(sample, decision.parameterVersion))
        check(payload.size <= MAX_FRAME_BYTES) { "JOURNAL_FRAME_TOO_LARGE" }
        val crc = CRC32().apply { update(payload) }.value.toInt()
        try {
            FileOutputStream(file, true).use { output ->
                DataOutputStream(output).use { data ->
                    data.writeInt(payload.size)
                    data.write(payload)
                    data.writeInt(crc)
                    data.flush()
                    output.fd.sync()
                }
            }
            entries.add(JournalEntry(sample, decision.parameterVersion))
            validOffset = file.length()
        } catch (failure: IOException) {
            read()
            throw failure
        }
        return decision
    }

    /** Preserve the entire original first; only a verified Room-confirmed prefix may replace it. */
    @Synchronized fun repairToConfirmedPrefix(sequence: Long, pointCount: Long,
        syncDirectory: (File) -> Unit = {}): JournalRepairResult {
        val found = read()
        require(sequence >= 0 && pointCount >= 0)
        if (pointCount > found.entries.size) throw IntegrityException()
        val count = pointCount.toInt()
        val confirmedSequence = found.entries.take(count).lastOrNull()?.sample?.sequence ?: 0
        if (confirmedSequence != sequence) throw IntegrityException()
        val targetOffset = if (count == 0) found.headerOffset else found.frameEndOffsets[count - 1]
        if (found.tail == JournalTail.CLEAN && file.length() == targetOffset) {
            return JournalRepairResult(null, 0, JournalTail.CLEAN)
        }
        val originalLength = file.length()
        val originalHash = file.sha256()
        val backup = File(file.parentFile, "track.journal.recovery-${UUID.randomUUID()}")
        check(backup.createNewFile()) { "JOURNAL_BACKUP_EXISTS" }
        try {
            FileInputStream(file).use { input -> FileOutputStream(backup).use { output ->
                input.copyTo(output)
                output.fd.sync()
            } }
            if (backup.length() != originalLength || backup.sha256() != originalHash) throw IntegrityException()
            syncDirectory(file.parentFile!!)
        } catch (failure: Exception) {
            backup.delete() // Only this operation's newly created, uncommitted backup.
            throw failure
        }
        RandomAccessFile(file, "rw").use { original ->
            if (original.length() != originalLength || file.sha256() != originalHash) throw IntegrityException()
            original.setLength(targetOffset)
            original.fd.sync()
        }
        val repaired = read()
        if (repaired.tail != JournalTail.CLEAN || repaired.entries.size != count ||
            repaired.lastValidOffset != targetOffset) throw IntegrityException()
        return JournalRepairResult("sessions/$sessionId/${backup.name}", found.entries.size - count, found.tail)
    }

    private fun scan(): JournalReadResult {
        RandomAccessFile(file, "r").use { input ->
            try {
                if (input.readInt() != JOURNAL_MAGIC || input.readUTF() != SESSION_JOURNAL_VERSION ||
                    input.readUTF() != sessionId) throw JournalFormatException()
            } catch (_: EOFException) { throw JournalFormatException() }
            val headerOffset = input.filePointer
            val entries = ArrayList<JournalEntry>()
            val offsets = ArrayList<Long>()
            while (input.filePointer < input.length()) {
                if (input.length() - input.filePointer < 4) return JournalReadResult(entries, headerOffset, offsets, JournalTail.PARTIAL)
                val size = input.readInt()
                if (size !in 1..MAX_FRAME_BYTES || entries.size >= MAX_SAMPLES) {
                    return JournalReadResult(entries, headerOffset, offsets, JournalTail.CORRUPT)
                }
                if (input.length() - input.filePointer < size.toLong() + 4) {
                    return JournalReadResult(entries, headerOffset, offsets, JournalTail.PARTIAL)
                }
                val payload = ByteArray(size)
                input.readFully(payload)
                val storedCrc = input.readInt()
                if (CRC32().apply { update(payload) }.value.toInt() != storedCrc) {
                    return JournalReadResult(entries, headerOffset, offsets, JournalTail.CORRUPT)
                }
                val entry = runCatching { decode(payload) }.getOrNull()
                    ?: return JournalReadResult(entries, headerOffset, offsets, JournalTail.CORRUPT)
                if (entry.sample.sessionId != sessionId || validator.decide(entry.sample, entries.lastOrNull()?.sample,
                        SampleQualityPolicy(parameterVersion = entry.parameterVersion)).status != SampleDecisionStatus.ACCEPTED) {
                    return JournalReadResult(entries, headerOffset, offsets, JournalTail.CORRUPT)
                }
                entries.add(entry)
                offsets.add(input.filePointer)
            }
            return JournalReadResult(entries, headerOffset, offsets, JournalTail.CLEAN)
        }
    }

    private fun encode(entry: JournalEntry): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            val sample = entry.sample
            output.writeUTF(SESSION_JOURNAL_VERSION)
            output.writeUTF(if (sample.pressure == null) RECORDED_SAMPLE_CONTRACT_VERSION else PRESSURE_SAMPLE_VERSION)
            output.writeUTF(sample.sessionId)
            output.writeUTF(entry.parameterVersion)
            output.writeLong(sample.sequence)
            output.writeInt(sample.segmentIndex)
            output.writeDouble(sample.latitudeDeg)
            output.writeDouble(sample.longitudeDeg)
            output.writeLong(sample.capturedAtMsUtc)
            output.writeLong(sample.elapsedRealtimeNanos)
            output.writeUTF(sample.provider)
            output.writeOptionalDouble(sample.horizontalAccuracyM)
            output.writeOptionalDouble(sample.altitudeM)
            output.writeOptionalDouble(sample.verticalAccuracyM)
            output.writeLong(sample.receivedAtMsUtc)
            sample.pressure?.let {
                output.writeDouble(it.hpa)
                output.writeLong(it.elapsedRealtimeNanos)
            }
        }
        bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): JournalEntry = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        if (input.readUTF() != SESSION_JOURNAL_VERSION) throw JournalFormatException()
        val sampleVersion = input.readUTF()
        if (sampleVersion !in setOf(RECORDED_SAMPLE_CONTRACT_VERSION, PRESSURE_SAMPLE_VERSION)) throw JournalFormatException()
        val session = input.readUTF()
        val parameterVersion = input.readUTF()
        if (parameterVersion.isBlank()) throw JournalFormatException()
        var sample = RecordedSample(session, input.readLong(), input.readInt(), input.readDouble(), input.readDouble(),
            input.readLong(), input.readLong(), input.readUTF(), input.readOptionalDouble(), input.readOptionalDouble(),
            input.readOptionalDouble(), input.readLong())
        if (sampleVersion == PRESSURE_SAMPLE_VERSION) {
            sample = sample.copy(pressure = PressureObservation(input.readDouble(), input.readLong()))
            val age = sample.elapsedRealtimeNanos - sample.pressure!!.elapsedRealtimeNanos
            if (age !in 0..PressureObservationBuffer.MAX_AGE_NANOS) throw JournalFormatException()
        }
        if (input.available() != 0) throw IOException("JOURNAL_FRAME_TRAILING_BYTES")
        JournalEntry(sample, parameterVersion)
    }
}

private fun DataOutputStream.writeOptionalDouble(value: Double?) {
    writeBoolean(value != null)
    if (value != null) writeDouble(value)
}

private fun DataInputStream.readOptionalDouble(): Double? = if (readBoolean()) readDouble() else null

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
