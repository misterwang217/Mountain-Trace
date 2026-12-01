package com.example.shanji.dev.recording.startup

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.CRC32

/** Explicit diagnostic budgets, not a recording retention policy. No rotation/deletion. */
data class StartupObservationStoreLimits(
    val maxFrameBytes: Int,
    val maxWindowBytes: Long,
    val maxGlobalBytes: Long,
    val maxWindowRows: Int,
    val maxWindows: Int,
    val maxReadBytes: Long
) {
    init {
        require(maxFrameBytes in 32..(16_384 + 25))
        require(maxWindowBytes in maxFrameBytes.toLong()..16_777_216L)
        require(maxGlobalBytes in maxWindowBytes..268_435_456L)
        require(maxWindowRows in 1..4096 && maxWindows in 1..256)
        require(maxReadBytes in 32..16_777_216L)
    }
}

enum class StartupStoreStatus { ACKNOWLEDGED, UNAVAILABLE }
enum class StartupStoreReadStatus { COMPLETE, DAMAGED_TAIL, UNAVAILABLE }
enum class StartupAckDeliveryKnowledge { UNKNOWN }

data class StartupObservationWriteAck(
    val window: StartupWindowToken,
    val identity: StartupObservationIdentity,
    /** Zero is the header; this index is independent of source callback ordinal. */
    val frameIndex: Long,
    val syncedFileBytes: Long,
    /** Process-local monotonic fact; not persisted or reconstructed from readback. */
    val syncedElapsedNanos: Long? = null
)
data class StartupStoreAppendResult(
    val status: StartupStoreStatus,
    val reason: String,
    val ack: StartupObservationWriteAck? = null
)
data class StartupObservationReadback(
    val status: StartupStoreReadStatus,
    val window: StartupWindowToken? = null,
    val observations: List<StartupObservation> = emptyList(),
    val validatedFrameCount: Long = 0,
    val validatedPrefixBytes: Long = 0,
    val fileBytes: Long? = null,
    val reason: String,
    /** Validation does not establish whether a previous process delivered its ACK. */
    val ackDeliveryKnowledge: StartupAckDeliveryKnowledge = StartupAckDeliveryKnowledge.UNKNOWN,
    /** Only subsequent gaps are known; first ordinal need not be zero. Never proves a full GPS stream. */
    val sourceOrdinalGapDetected: Boolean = false
)

/** Tests may inject faults. Production implementation below uses actual file and directory fsync. */
interface StartupObservationStoreIo {
    fun createNew(file: File)
    fun write(file: File, bytes: ByteArray)
    fun syncFile(file: File)
    fun syncDirectory(directory: File)
}
object StartupObservationFileIo : StartupObservationStoreIo {
    override fun createNew(file: File) {
        Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { }
    }
    override fun write(file: File, bytes: ByteArray) {
        FileOutputStream(file, true).use { it.write(bytes) }
    }
    override fun syncFile(file: File) { RandomAccessFile(file, "rw").use { it.fd.sync() } }
    override fun syncDirectory(directory: File) {
        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
}

/**
 * Experimental independent private-file writer; no Service/UI/DB/journal/GPX integration.
 * Caller supplies an app-private directory with an existing parent and an explicit current
 * authorization/window-lifecycle guard. Every append checks that guard under the I/O lock.
 * All instances in this process share one bounded writer lock. Cross-process writers and
 * hostile concurrent mutation of the trusted private directory are not supported.
 * Existing files are readback-only in a new instance: recovered frames are never new ACKs.
 * Failed writes/syncs preserve the original file and permanently close this writer to appends.
 */
class StartupObservationStore(
    root: File,
    private val limits: StartupObservationStoreLimits,
    private val canAppend: (StartupWindowToken) -> Boolean,
    private val io: StartupObservationStoreIo = StartupObservationFileIo,
    private val elapsedRealtimeNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() }
) {
    private val rootInput = root.absoluteFile.toPath()
    private val rootFile = rootInput.normalize().toFile()
    private var boundWindow: StartupWindowToken? = null
    private var writerFile: File? = null
    private var writerBytes = 0L
    private var writerRows = 0
    private var writerFingerprint: ByteArray? = null
    private var lastOrdinal: Long? = null
    private var failed: String? = null

    fun append(window: StartupWindowToken, observation: StartupObservation): StartupStoreAppendResult = synchronized(IO_LOCK) {
        failed?.let { return@synchronized unavailable(it) }
        try {
            if (!canAppend(window)) return@synchronized poison("APPEND_NOT_AUTHORIZED")
            if (!sameIdentity(window, observation)) return@synchronized unavailable("OBSERVATION_IDENTITY_OR_SEGMENT_MISMATCH")
            if (boundWindow != null && boundWindow != window) return@synchronized unavailable("WINDOW_MISMATCH")
            if (lastOrdinal != null && observation.identity.ordinal <= lastOrdinal!!) return@synchronized unavailable("DUPLICATE_OR_OUT_OF_ORDER_ORDINAL")
            val payload = StartupObservationCodec.encodeObservation(observation)
            val rowFrame = frame(ROW, writerRows.toLong() + 1, payload)
            ensureSafeRoot(true)
            val file = child(window)
            ensureSafeFile(file)
            val creating = writerFile == null
            if (creating && Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return@synchronized poison("EXISTING_FILE_READBACK_ONLY")
            }
            if (!creating) {
                val prior = scan(file, window)
                if (prior.status != StartupStoreReadStatus.COMPLETE || prior.fileBytes != writerBytes ||
                    prior.observations.size != writerRows || prior.observations.lastOrNull()?.identity?.ordinal != lastOrdinal ||
                    !fingerprint(file).contentEquals(writerFingerprint)) {
                    return@synchronized poison("EXISTING_FILE_CHANGED_OR_DAMAGED")
                }
            }
            val header = if (creating) frame(HEADER, 0, StartupObservationCodec.encodeWindow(window)) else byteArrayOf()
            val added = header.size.toLong() + rowFrame.size
            if (writerRows >= limits.maxWindowRows || added > limits.maxWindowBytes - writerBytes) {
                return@synchronized poison("WINDOW_BUDGET_EXCEEDED")
            }
            val usage = globalUsage()
            if ((creating && usage.first >= limits.maxWindows) || added > limits.maxGlobalBytes - usage.second) {
                return@synchronized poison("GLOBAL_BUDGET_EXCEEDED")
            }
            if (creating) {
                if (!canAppend(window)) return@synchronized poison("APPEND_NOT_AUTHORIZED")
                io.createNew(file)
                ensureSafeFile(file)
                if (file.length() != 0L) return@synchronized poison("NEW_FILE_NOT_EMPTY")
            }
            if (file.length() != writerBytes) return@synchronized poison("FILE_LENGTH_CHANGED")
            // Guard snapshots cannot provide an atomic lock with external system permissions.
            if (!canAppend(window)) return@synchronized poison("APPEND_NOT_AUTHORIZED")
            io.write(file, header + rowFrame)
            ensureSafeFile(file)
            val expectedLength = writerBytes + added
            if (file.length() != expectedLength) return@synchronized poison("INCOMPLETE_WRITE")
            io.syncFile(file)
            // Even a successful file sync is not an ACK until new directory entries are synced.
            if (creating) {
                io.syncDirectory(rootFile)
                // An existing root may be the residue of a failed earlier parent sync.
                io.syncDirectory(rootFile.parentFile!!)
            }
            if (!canAppend(window)) return@synchronized poison("APPEND_NOT_AUTHORIZED")
            writerFile = file; boundWindow = window
            writerFingerprint = fingerprint(file)
            writerBytes = expectedLength; writerRows++; lastOrdinal = observation.identity.ordinal
            StartupStoreAppendResult(StartupStoreStatus.ACKNOWLEDGED, "FILE_AND_REQUIRED_DIRECTORIES_SYNCED",
                StartupObservationWriteAck(window, observation.identity, writerRows.toLong(), writerBytes,
                    runCatching { elapsedRealtimeNanos() }.getOrNull()))
        } catch (_: Exception) {
            poison("IO_OR_ENCODING_FAILURE")
        }
    }

    /** Bounded read-only validation; never repairs/truncates or resumes a damaged prefix. */
    fun readback(window: StartupWindowToken): StartupObservationReadback = synchronized(IO_LOCK) {
        try {
            ensureSafeRoot(false)
            globalUsage() // bounded directory inventory and global byte cap, without reading other payloads
            val file = child(window); ensureSafeFile(file)
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return@synchronized unreadable("FILE_ABSENT")
            scan(file, window)
        } catch (_: Exception) { unreadable("UNSAFE_PATH_OR_READ_FAILURE") }
    }

    private fun scan(file: File, expectedWindow: StartupWindowToken): StartupObservationReadback {
        val size = file.length()
        if (size > limits.maxWindowBytes || size > limits.maxReadBytes) return unreadable("READ_BUDGET_EXCEEDED", size)
        val rows = ArrayList<StartupObservation>()
        var window: StartupWindowToken? = null
        var prefix = 0L
        var frames = 0L
        var gap = false
        var previousOrdinal: Long? = null
        fun result(status: StartupStoreReadStatus, why: String) = StartupObservationReadback(status, window,
            Collections.unmodifiableList(ArrayList(rows)), frames, prefix, size, why,
            sourceOrdinalGapDetected = gap)
        FileInputStream(file).use { raw ->
            val input = DataInputStream(raw)
            while (prefix < size) {
                if (size - prefix < FRAME_HEADER_BYTES) return result(StartupStoreReadStatus.DAMAGED_TAIL, "TRUNCATED_FRAME_HEADER")
                val magic = input.readInt(); val version = input.readInt(); val kind = input.readUnsignedByte()
                val index = input.readLong(); val length = input.readInt(); val checksum = input.readInt()
                if (magic != MAGIC || version != VERSION) return result(StartupStoreReadStatus.DAMAGED_TAIL, "BAD_FRAME_VERSION_OR_MAGIC")
                if (length < 0 || length > limits.maxFrameBytes - FRAME_HEADER_BYTES || length > StartupObservationCodec.MAX_PAYLOAD_BYTES) {
                    return result(StartupStoreReadStatus.DAMAGED_TAIL, "FRAME_LENGTH_BUDGET_EXCEEDED")
                }
                if (length.toLong() > size - prefix - FRAME_HEADER_BYTES) return result(StartupStoreReadStatus.DAMAGED_TAIL, "TRUNCATED_FRAME_PAYLOAD")
                if (index != frames || kind != if (frames == 0L) HEADER else ROW) return result(StartupStoreReadStatus.DAMAGED_TAIL, "FRAME_ORDER_MISMATCH")
                if (kind == ROW && rows.size >= limits.maxWindowRows) return result(StartupStoreReadStatus.DAMAGED_TAIL, "ROW_BUDGET_EXCEEDED")
                val payload = ByteArray(length); input.readFully(payload)
                if (checksum != crc(kind, index, payload)) return result(StartupStoreReadStatus.DAMAGED_TAIL, "FRAME_CHECKSUM_MISMATCH")
                try {
                    if (kind == HEADER) {
                        val decoded = StartupObservationCodec.decodeWindow(payload)
                        if (decoded != expectedWindow) return result(StartupStoreReadStatus.DAMAGED_TAIL, "WINDOW_MISMATCH")
                        window = decoded
                    } else {
                        val decoded = StartupObservationCodec.decodeObservation(payload)
                        if (!sameIdentity(window!!, decoded)) return result(StartupStoreReadStatus.DAMAGED_TAIL, "OBSERVATION_IDENTITY_OR_SEGMENT_MISMATCH")
                        if (previousOrdinal != null && decoded.identity.ordinal <= previousOrdinal!!) return result(StartupStoreReadStatus.DAMAGED_TAIL, "DUPLICATE_OR_OUT_OF_ORDER_ORDINAL")
                        if (previousOrdinal != null && decoded.identity.ordinal - previousOrdinal!! != 1L) gap = true
                        previousOrdinal = decoded.identity.ordinal
                        rows.add(decoded)
                    }
                } catch (_: Exception) { return result(StartupStoreReadStatus.DAMAGED_TAIL, "INVALID_PAYLOAD") }
                prefix += FRAME_HEADER_BYTES + length.toLong(); frames++
            }
        }
        if (window == null) return result(StartupStoreReadStatus.DAMAGED_TAIL, "MISSING_WINDOW_HEADER")
        if (file.length() != size) return result(StartupStoreReadStatus.UNAVAILABLE, "FILE_CHANGED_DURING_READ")
        return result(StartupStoreReadStatus.COMPLETE, "VALIDATED_FRAMES_NOT_SOURCE_STREAM_OR_ACK_DELIVERY")
    }

    private fun ensureSafeRoot(create: Boolean) {
        if (rootInput != rootInput.normalize()) throw IOException("root path traversal")
        var ancestor: File? = rootFile
        while (ancestor != null) {
            if (Files.isSymbolicLink(ancestor.toPath())) throw IOException("symbolic link")
            ancestor = ancestor.parentFile
        }
        if (rootFile.canonicalFile != rootFile) throw IOException("noncanonical root")
        if (!Files.exists(rootFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!create || rootFile.parentFile?.isDirectory != true || !rootFile.mkdir()) throw IOException("root unavailable")
            io.syncDirectory(rootFile.parentFile!!)
        }
        if (!Files.isDirectory(rootFile.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("not directory")
    }

    private fun ensureSafeFile(file: File) {
        ensureSafeRoot(false)
        if (file.parentFile != rootFile || file.canonicalFile.parentFile != rootFile || Files.isSymbolicLink(file.toPath())) throw IOException("unsafe child")
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("not regular file")
    }

    private fun globalUsage(): Pair<Int, Long> {
        var count = 0; var bytes = 0L
        Files.newDirectoryStream(rootFile.toPath()).use { entries ->
            for (path in entries) {
                if (count >= limits.maxWindows) throw IOException("directory entry budget")
                val file = path.toFile()
                if (!file.name.matches(Regex("window-[0-9a-f]{64}\\.sobs"))) throw IOException("unknown directory entry")
                ensureSafeFile(file)
                val length = file.length()
                if (length > limits.maxGlobalBytes - bytes) throw IOException("global bytes budget")
                bytes += length; count++
            }
        }
        return count to bytes
    }

    private fun fingerprint(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var read = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count.toLong() > limits.maxWindowBytes - read) throw IOException("fingerprint budget")
                digest.update(buffer, 0, count); read += count
            }
        }
        if (read != file.length()) throw IOException("file changed during fingerprint")
        return digest.digest()
    }

    private fun child(window: StartupWindowToken): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(StartupObservationCodec.encodeWindow(window))
        val name = digest.joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(rootFile, "window-$name.sobs")
    }
    private fun sameIdentity(window: StartupWindowToken, row: StartupObservation) = row.identity.sessionId == window.sessionId &&
        row.identity.registrationEpoch == window.registrationEpoch && row.segmentIndex == window.segmentIndex
    private fun unavailable(why: String) = StartupStoreAppendResult(StartupStoreStatus.UNAVAILABLE, why)
    private fun poison(why: String): StartupStoreAppendResult { failed = why; return unavailable(why) }
    private fun unreadable(why: String, size: Long? = null) = StartupObservationReadback(StartupStoreReadStatus.UNAVAILABLE, fileBytes = size, reason = why)

    private fun frame(kind: Int, index: Long, payload: ByteArray): ByteArray {
        if (payload.size > limits.maxFrameBytes - FRAME_HEADER_BYTES) throw IOException("frame budget")
        val bytes = ByteArrayOutputStream(FRAME_HEADER_BYTES + payload.size)
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC); output.writeInt(VERSION); output.writeByte(kind)
            output.writeLong(index); output.writeInt(payload.size); output.writeInt(crc(kind, index, payload)); output.write(payload)
        }
        return bytes.toByteArray()
    }
    private fun crc(kind: Int, index: Long, payload: ByteArray): Int {
        val header = ByteArrayOutputStream(21)
        DataOutputStream(header).use { it.writeInt(MAGIC); it.writeInt(VERSION); it.writeByte(kind); it.writeLong(index); it.writeInt(payload.size) }
        return CRC32().apply { update(header.toByteArray()); update(payload) }.value.toInt()
    }
    companion object {
        private val IO_LOCK = Any()
        private const val MAGIC = 0x534F4253
        private const val VERSION = 1
        private const val HEADER = 1
        private const val ROW = 2
        private const val FRAME_HEADER_BYTES = 25
    }
}
