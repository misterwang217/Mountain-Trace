package com.example.shanji.dev.recording.startup

import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic private temporary files; injected directory sync is not device durability evidence. */
class StartupObservationStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun limits(rows: Int = 8, windows: Int = 4, read: Long = 32768) =
        StartupObservationStoreLimits(8192, 32768, 65536, rows, windows, read)
    private fun window(epoch: Long = 1) = StartupWindowToken("session/../not-a-path", epoch, 0, 0, 1, 2, 20)
    private fun row(ordinal: Long = 0, token: StartupWindowToken = window()) = StartupObservation(
        StartupObservationIdentity(token.sessionId, token.registrationEpoch, ordinal), token.segmentIndex,
        3, 4, 31.0, 121.0, "gps", 5.0, false, observedAtUtcMillis = 123, receivedAtUtcMillis = 124)
    private fun root() = File(temporary.newFolder(), "independent")
    private class TestIo : StartupObservationStoreIo {
        var failCreate = false
        var failWrite = false
        var partialWrite = false
        var failFileSync = false
        var failDirectoryAt: Int? = null
        val events = ArrayList<String>()
        val directories = ArrayList<File>()
        override fun createNew(file: File) {
            events.add("create")
            if (failCreate) throw IOException("create")
            StartupObservationFileIo.createNew(file)
        }
        override fun write(file: File, bytes: ByteArray) {
            events.add("write")
            if (partialWrite) { FileOutputStream(file, true).use { it.write(bytes, 0, 7) }; throw IOException("partial") }
            if (failWrite) throw IOException("write")
            StartupObservationFileIo.write(file, bytes)
        }
        override fun syncFile(file: File) {
            events.add("fileSync")
            if (failFileSync) throw IOException("fileSync")
            StartupObservationFileIo.syncFile(file)
        }
        override fun syncDirectory(directory: File) {
            events.add("directorySync"); directories.add(directory)
            if (directories.size == failDirectoryAt) throw IOException("directorySync")
            // No-op only in these tests; default production implementation is Android Os.fsync.
        }
    }
    private fun store(root: File, budget: StartupObservationStoreLimits = limits(), io: TestIo = TestIo(),
        guard: (StartupWindowToken) -> Boolean = { true }) = StartupObservationStore(root, budget, guard, io)
    private fun file(root: File, token: StartupWindowToken = window()): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(StartupObservationCodec.encodeWindow(token))
        return File(root, "window-${digest.joinToString("") { "%02x".format(it.toInt() and 255) }}.sobs")
    }
    private fun frame(kind: Int, index: Long, payload: ByteArray, version: Int = 1): ByteArray {
        val header = ByteArrayOutputStream()
        DataOutputStream(header).use { it.writeInt(0x534F4253); it.writeInt(version); it.writeByte(kind); it.writeLong(index); it.writeInt(payload.size) }
        val crc = CRC32().apply { update(header.toByteArray()); update(payload) }.value.toInt()
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { it.write(header.toByteArray()); it.writeInt(crc); it.write(payload) }
        return out.toByteArray()
    }
    private fun assertUnavailable(result: StartupStoreAppendResult) {
        assertEquals(StartupStoreStatus.UNAVAILABLE, result.status); assertNull(result.ack)
    }

    @Test fun ackClockIsSampledAfterRequiredSyncsAndValidation() {
        val root = root(); val io = TestIo()
        val store = StartupObservationStore(root, limits(), { true }, io) {
            assertEquals(listOf(root.parentFile, root, root.parentFile), io.directories)
            assertEquals("directorySync", io.events.last())
            assertEquals(StartupStoreReadStatus.COMPLETE,
                StartupObservationStore(root, limits(), { true }, io).readback(window()).status)
            99L
        }
        assertEquals(99L, store.append(window(), row()).ack!!.syncedElapsedNanos)
    }

    @Test fun failedAckClockPreservesSuccessfulWriteAndAllowsNextAppend() {
        val root = root(); val io = TestIo()
        val store = StartupObservationStore(root, limits(), { true }, io) { throw IllegalStateException("clock") }
        repeat(2) {
            val result = store.append(window(), row(it.toLong()))
            assertEquals(StartupStoreStatus.ACKNOWLEDGED, result.status)
            assertNull(result.ack!!.syncedElapsedNanos)
        }
        assertEquals(2, store.readback(window()).observations.size)
    }

    @Test fun normalAckFollowsFileAndBothDirectorySyncsAndKeepsSourceOrdinalSeparate() {
        val root = root(); val io = TestIo(); val store = store(root, io = io)
        val result = store.append(window(), row(100))
        assertEquals(StartupStoreStatus.ACKNOWLEDGED, result.status)
        assertEquals(1L, result.ack!!.frameIndex); assertEquals(100L, result.ack!!.identity.ordinal)
        assertEquals(listOf(root.parentFile, root, root.parentFile), io.directories)
        assertTrue(io.events.indexOf("fileSync") > io.events.indexOf("write"))
        assertEquals(result.ack!!.syncedFileBytes, file(root).length())
        val read = store.readback(window())
        assertEquals(StartupStoreReadStatus.COMPLETE, read.status)
        assertEquals(2L, read.validatedFrameCount)
        assertEquals(StartupAckDeliveryKnowledge.UNKNOWN, read.ackDeliveryKnowledge)
        assertFalse(read.sourceOrdinalGapDetected)
    }

    @Test fun invalidFactsAndRawDoubleBitsRoundTripWithoutAdmissionOrCoordinateChanges() {
        val root = root(); val store = store(root)
        val nan = Double.fromBits(0x7ff8000000001234L)
        val original = row().copy(observedElapsedNanos = -1, receivedElapsedNanos = Long.MIN_VALUE,
            latitudeDeg = nan, longitudeDeg = Double.NEGATIVE_INFINITY, reportedAccuracyMeters = -0.0,
            provider = null, isMock = true, disposition = StartupInputDisposition.INVALID, sourceReason = "bad\u0000fact",
            observedAtUtcMillis = null, receivedAtUtcMillis = Long.MAX_VALUE)
        assertEquals(StartupStoreStatus.ACKNOWLEDGED, store.append(window(), original).status)
        val copy = store.readback(window()).observations.single()
        assertEquals(original, copy)
        assertEquals(nan.toRawBits(), copy.latitudeDeg!!.toRawBits())
        assertEquals((-0.0).toRawBits(), copy.reportedAccuracyMeters!!.toRawBits())
        assertEquals(Double.NEGATIVE_INFINITY.toRawBits(), copy.longitudeDeg!!.toRawBits())
    }

    @Test fun nullFieldsRemainUnknownRatherThanInventedZero() {
        val root = root(); val store = store(root)
        val input = row().copy(observedElapsedNanos = null, latitudeDeg = null, longitudeDeg = null,
            reportedAccuracyMeters = null, provider = null, sourceReason = null, observedAtUtcMillis = null, receivedAtUtcMillis = null)
        store.append(window(), input)
        assertEquals(input, store.readback(window()).observations.single())
    }

    @Test fun syncFailureReturnsNoAckAndExistingValidatedFramesAreNotKnownDeliveredAcks() {
        val root = root(); val io = TestIo().apply { failFileSync = true }; val store = store(root, io = io)
        assertUnavailable(store.append(window(), row()))
        assertUnavailable(store.append(window(), row(1)))
        val recovered = store(root).readback(window())
        assertEquals(StartupStoreReadStatus.COMPLETE, recovered.status)
        assertEquals(StartupAckDeliveryKnowledge.UNKNOWN, recovered.ackDeliveryKnowledge)
        assertEquals(1, recovered.observations.size)
    }

    @Test fun writeAndPartialWriteFailuresPoisonWriterWithoutRepairingBytes() {
        for (partial in listOf(false, true)) {
            val root = root(); val io = TestIo().apply { failWrite = !partial; partialWrite = partial }
            val store = store(root, io = io)
            assertUnavailable(store.append(window(), row()))
            val bytes = file(root).readBytes()
            io.failWrite = false; io.partialWrite = false
            assertUnavailable(store.append(window(), row(1)))
            assertArrayEquals(bytes, file(root).readBytes())
            assertEquals(StartupStoreReadStatus.DAMAGED_TAIL, store.readback(window()).status)
        }
    }

    @Test fun createFailureDoesNotInventAck() {
        val root = root(); val store = store(root, io = TestIo().apply { failCreate = true })
        assertUnavailable(store.append(window(), row()))
        assertFalse(file(root).exists())
    }

    @Test fun eachDirectorySyncFailurePreventsAckEvenAfterCompleteFileWrite() {
        for (failure in 1..3) {
            val root = root(); val store = store(root, io = TestIo().apply { failDirectoryAt = failure })
            assertUnavailable(store.append(window(), row()))
            assertUnavailable(store.append(window(), row(1)))
            if (failure > 1) assertEquals(1, store(root).readback(window()).observations.size)
        }
    }

    @Test fun retryAfterFailedRootPublicationMustSyncParentAgainBeforeAck() {
        val root = root()
        assertUnavailable(store(root, io = TestIo().apply { failDirectoryAt = 1 }).append(window(), row()))
        assertTrue(root.isDirectory)
        val retryIo = TestIo().apply { failDirectoryAt = 2 }
        assertUnavailable(store(root, io = retryIo).append(window(2), row(token = window(2))))
        assertEquals(listOf(root, root.parentFile), retryIo.directories)
    }

    @Test fun truncatedOrCorruptTailReturnsOnlyValidatedPrefixAndNeverMutatesFile() {
        for (truncate in listOf(false, true)) {
            val root = root(); val store = store(root)
            store.append(window(), row()); store.append(window(), row(1))
            val file = file(root); val bytes = file.readBytes()
            if (truncate) file.writeBytes(bytes.copyOf(bytes.size - 2))
            else { bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes) }
            val damaged = file.readBytes(); val read = store.readback(window())
            assertEquals(StartupStoreReadStatus.DAMAGED_TAIL, read.status)
            assertEquals(listOf(row()), read.observations)
            assertEquals(2L, read.validatedFrameCount)
            assertUnavailable(store.append(window(), row(2)))
            assertArrayEquals(damaged, file.readBytes())
        }
    }

    @Test fun badFrameVersionAndHugeOrNegativeLengthAreRejectedBeforePayloadAllocation() {
        for (mode in 0..2) {
            val root = root(); val store = store(root); store.append(window(), row())
            RandomAccessFile(file(root), "rw").use {
                if (mode == 0) { it.seek(4); it.writeInt(2) }
                else { it.seek(17); it.writeInt(if (mode == 1) Int.MAX_VALUE else -1) }
            }
            val before = file(root).readBytes(); val read = store.readback(window())
            assertEquals(StartupStoreReadStatus.DAMAGED_TAIL, read.status)
            assertEquals(0L, read.validatedFrameCount); assertTrue(read.observations.isEmpty())
            assertArrayEquals(before, file(root).readBytes())
        }
    }

    @Test fun recoveredCleanFileIsReadOnlyAndCannotBeAcknowledgedAgain() {
        val root = root(); store(root).append(window(), row())
        val before = file(root).readBytes(); val reopened = store(root)
        assertEquals(StartupStoreReadStatus.COMPLETE, reopened.readback(window()).status)
        assertEquals("EXISTING_FILE_READBACK_ONLY", reopened.append(window(), row(1)).reason)
        assertArrayEquals(before, file(root).readBytes())
    }

    @Test fun wrongTokenHeaderOrObservationIdentityCannotBeReturnedAsValidatedRows() {
        for (wrongHeader in listOf(false, true)) {
            val root = root(); root.mkdir()
            val header = frame(1, 0, StartupObservationCodec.encodeWindow(if (wrongHeader) window(2) else window()))
            val observation = row().copy(segmentIndex = 1)
            file(root).writeBytes(header + frame(2, 1, StartupObservationCodec.encodeObservation(observation)))
            val read = store(root).readback(window())
            assertEquals(StartupStoreReadStatus.DAMAGED_TAIL, read.status)
            assertTrue(read.observations.isEmpty())
            assertEquals(if (wrongHeader) 0L else 1L, read.validatedFrameCount)
        }
    }

    @Test fun writerRejectsWrongWindowDuplicateOrOutOfOrderWithoutMutatingData() {
        val root = root(); val store = store(root); store.append(window(), row(5))
        val before = file(root).readBytes()
        assertUnavailable(store.append(window(), row(5)))
        assertUnavailable(store.append(window(), row(4)))
        assertUnavailable(store.append(window(2), row(6, window(2))))
        assertUnavailable(store.append(window(), row(6).copy(segmentIndex = 1)))
        assertArrayEquals(before, file(root).readBytes())
        assertEquals(StartupStoreStatus.ACKNOWLEDGED, store.append(window(), row(6)).status)
    }

    @Test fun sourceGapsAreDisclosedAndLongMaxOrdinalDoesNotWrap() {
        val root = root(); val store = store(root)
        store.append(window(), row(100)); store.append(window(), row(Long.MAX_VALUE))
        val read = store.readback(window())
        assertTrue(read.sourceOrdinalGapDetected)
        assertEquals(listOf(100L, Long.MAX_VALUE), read.observations.map { it.identity.ordinal })
        assertUnavailable(store.append(window(), row(0)))
    }

    @Test fun authorizationIsRecheckedBeforeEveryWriteAndRevocationDoesNotDeliverAck() {
        val root = root(); var allowed = true
        val store = store(root, guard = { allowed })
        store.append(window(), row()); val before = file(root).readBytes()
        allowed = false
        assertEquals("APPEND_NOT_AUTHORIZED", store.append(window(), row(1)).reason)
        assertArrayEquals(before, file(root).readBytes())
        allowed = true
        assertUnavailable(store.append(window(), row(1)))
        assertArrayEquals(before, file(root).readBytes())
    }

    @Test fun authorizationChangeBeforeCreateWriteOrAckNeverDeliversAckAndClosesWriter() {
        for (denyAt in 2..4) {
            val root = root(); var calls = 0; var deny = true
            val store = store(root, guard = { calls++; !(deny && calls == denyAt) })
            assertUnavailable(store.append(window(), row()))
            val original = if (file(root).exists()) file(root).readBytes() else null
            deny = false
            assertUnavailable(store.append(window(), row(1)))
            if (original != null) assertArrayEquals(original, file(root).readBytes())
            else assertFalse(file(root).exists())
            if (denyAt == 4) {
                val recovered = store.readback(window())
                assertEquals(StartupStoreReadStatus.COMPLETE, recovered.status)
                assertEquals(StartupAckDeliveryKnowledge.UNKNOWN, recovered.ackDeliveryKnowledge)
            }
        }
    }

    @Test fun windowRowAndFrameBudgetsFailClosedWithoutRotation() {
        val root = root(); val store = store(root, limits(rows = 1)); store.append(window(), row())
        val before = file(root).readBytes()
        assertUnavailable(store.append(window(), row(1)))
        assertArrayEquals(before, file(root).readBytes())
        val tiny = root()
        val tinyBudget = StartupObservationStoreLimits(32, 1024, 2048, 1, 1, 1024)
        assertUnavailable(store(tiny, tinyBudget).append(window(), row()))
        assertFalse(file(tiny).exists())
    }

    @Test fun exactByteBudgetsDoNotOverflowAndGlobalBudgetAppliesAcrossInstances() {
        val sample = root(); store(sample).append(window(), row()); val bytes = file(sample).length()
        val budget = StartupObservationStoreLimits(bytes.toInt(), bytes, bytes, 8, 4, bytes)
        val root = root(); val first = store(root, budget)
        assertEquals(StartupStoreStatus.ACKNOWLEDGED, first.append(window(), row()).status)
        assertUnavailable(first.append(window(), row(1)))
        assertUnavailable(store(root, budget).append(window(2), row(token = window(2))))
        assertFalse(file(root, window(2)).exists())
        assertEquals(bytes, file(root).length())
    }

    @Test fun globalWindowBudgetIsSerializedAcrossConcurrentStoreInstances() {
        val root = root(); val start = CountDownLatch(1)
        val outcomes = Collections.synchronizedList(ArrayList<StartupStoreAppendResult>())
        val threads = (1L..2L).map { epoch -> Thread {
            start.await(); outcomes.add(store(root, limits(windows = 1)).append(window(epoch), row(token = window(epoch))))
        }.apply { start() } }
        start.countDown(); threads.forEach { it.join(5000); assertFalse(it.isAlive) }
        assertEquals(1, outcomes.count { it.status == StartupStoreStatus.ACKNOWLEDGED })
        assertEquals(1, outcomes.count { it.status == StartupStoreStatus.UNAVAILABLE })
    }

    @Test fun readByteAndRowCapsDoNotReturnUnboundedDataOrModifyFiles() {
        val root = root(); val writer = store(root); writer.append(window(), row()); writer.append(window(), row(1))
        val before = file(root).readBytes()
        assertEquals(StartupStoreReadStatus.UNAVAILABLE, store(root, limits(read = 32)).readback(window()).status)
        val rows = store(root, limits(rows = 1)).readback(window())
        assertEquals(StartupStoreReadStatus.DAMAGED_TAIL, rows.status)
        assertEquals(1, rows.observations.size)
        assertArrayEquals(before, file(root).readBytes())
    }

    @Test fun pathTraversalAndUnknownDirectoryEntriesAreRejectedWithoutDeletingAnything() {
        val parent = temporary.newFolder()
        val traversal = File(parent, "child/../outside")
        assertUnavailable(store(traversal).append(window(), row()))
        assertFalse(File(parent, "outside").exists())
        val root = root(); root.mkdir(); val foreign = File(root, "do-not-delete")
        foreign.writeText("original")
        assertUnavailable(store(root).append(window(), row()))
        assertEquals("original", foreign.readText())
    }

    @Test fun symbolicLinkRootAndFileAreRejectedWhenHostSupportsSymlinks() {
        val parent = temporary.newFolder(); val target = temporary.newFolder(); val linked = File(parent, "link")
        try { Files.createSymbolicLink(linked.toPath(), target.toPath()) }
        catch (failure: Exception) { assumeNoException(failure); return }
        assertUnavailable(store(linked).append(window(), row()))
        assertTrue(target.listFiles()!!.isEmpty())
        val root = root(); root.mkdir(); val foreign = File(target, "original"); foreign.writeText("original")
        Files.createSymbolicLink(file(root).toPath(), foreign.toPath())
        assertUnavailable(store(root).append(window(), row()))
        assertEquals("original", foreign.readText())
    }

    @Test fun sameLengthValidReplacementIsNotAcceptedForContinuedAppend() {
        val root = root(); val store = store(root); store.append(window(), row())
        val originalSize = file(root).length()
        val replacement = frame(1, 0, StartupObservationCodec.encodeWindow(window())) +
            frame(2, 1, StartupObservationCodec.encodeObservation(row().copy(latitudeDeg = 32.0)))
        assertEquals(originalSize, replacement.size.toLong()); file(root).writeBytes(replacement)
        assertEquals(StartupStoreReadStatus.COMPLETE, store.readback(window()).status)
        assertEquals("EXISTING_FILE_CHANGED_OR_DAMAGED", store.append(window(), row(1)).reason)
        assertArrayEquals(replacement, file(root).readBytes())
    }
}
