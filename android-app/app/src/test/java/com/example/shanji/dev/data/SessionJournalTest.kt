package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.*
import java.io.RandomAccessFile
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionJournalTest {
    @Test fun pressureFramesReopenAlongsideOriginalFramesWithoutRewritingTheirPrefix() {
        val root = temp.newFolder("pressure")
        val first = sample(1)
        val journal = SessionJournal(root, session)
        journal.append(first, policy)
        val prefix = journal.file.readBytes()
        val second = sample(2).copy(pressure = PressureObservation(1013.25, 1_900_000_000))
        assertEquals(SampleDecisionStatus.ACCEPTED, journal.append(second, policy).status)
        assertArrayEquals(prefix, journal.file.readBytes().copyOf(prefix.size))
        val reopened = SessionJournal(root, session, createIfMissing = false).read()
        assertEquals(JournalTail.CLEAN, reopened.tail)
        assertEquals(listOf(first, second), reopened.entries.map { it.sample })
        val invalid = sample(3).copy(pressure = PressureObservation(1013.25, 4_000_000_000))
        assertEquals(SampleDecisionStatus.REJECTED_INVALID, journal.append(invalid, policy).status)
    }
    @get:Rule val temp = TemporaryFolder()
    private val session = UUID.randomUUID().toString()
    private val policy = SampleQualityPolicy("journal-test-1")
    private fun sample(sequence: Long, segment: Int = 0, elapsed: Long = sequence * 1_000_000_000) =
        RecordedSample(session, sequence, segment, 30.0, 120.0 + sequence / 10_000.0,
            1_790_000_000_000 + sequence * 1000, elapsed, "gps", null, null, null,
            1_790_000_000_050 + sequence * 1000)

    @Test fun onlyAcceptedSamplesPersistAcrossReopen() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        assertEquals(SampleDecisionStatus.ACCEPTED, journal.append(sample(1), policy).status)
        val length = journal.file.length()
        assertEquals(SampleDecisionStatus.REJECTED_ORDER, journal.append(sample(1), policy).status)
        assertEquals(length, journal.file.length())
        assertEquals(SampleDecisionStatus.ACCEPTED, journal.append(sample(2, segment = 1, elapsed = 100), policy).status)
        val reopened = SessionJournal(root, session).read()
        assertEquals(JournalTail.CLEAN, reopened.tail)
        assertEquals(listOf(sample(1), sample(2, segment = 1, elapsed = 100)), reopened.entries.map { it.sample })
        assertEquals(listOf("journal-test-1", "journal-test-1"), reopened.entries.map { it.parameterVersion })
        assertEquals(journal.file.length(), reopened.lastValidOffset)
    }

    @Test fun partialTailIsReportedAndPreservedForExplicitRecovery() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        journal.append(sample(1), policy)
        val validOffset = journal.file.length()
        journal.append(sample(2), policy)
        RandomAccessFile(journal.file, "rw").use { it.setLength(it.length() - 2) }
        val damagedLength = journal.file.length()
        val reopened = SessionJournal(root, session)
        val result = reopened.read()
        assertEquals(JournalTail.PARTIAL, result.tail)
        assertEquals(listOf(sample(1)), result.entries.map { it.sample })
        assertEquals(validOffset, result.lastValidOffset)
        assertEquals(damagedLength, journal.file.length())
        assertThrows(IllegalStateException::class.java) { reopened.append(sample(3), policy) }
    }

    @Test fun checksumMismatchDoesNotPromoteDamagedFrame() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        journal.append(sample(1), policy)
        val validOffset = journal.file.length()
        journal.append(sample(2), policy)
        RandomAccessFile(journal.file, "rw").use { file ->
            file.seek(file.length() - 1)
            val byte = file.readByte().toInt()
            file.seek(file.length() - 1)
            file.writeByte(byte xor 1)
        }
        val result = SessionJournal(root, session).read()
        assertEquals(JournalTail.CORRUPT, result.tail)
        assertEquals(1, result.entries.size)
        assertEquals(validOffset, result.lastValidOffset)
    }

    @Test fun foreignSessionCannotReadExistingJournal() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        journal.append(sample(1), policy)
        assertThrows(JournalFormatException::class.java) {
            SessionJournal(root, UUID.randomUUID().toString()).also { other ->
                journal.file.copyTo(other.file, overwrite = true)
                other.read()
            }
        }
    }

    @Test fun partialTailRepairPreservesOriginalAndBecomesIdempotent() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        journal.append(sample(1), policy)
        val confirmedLength = journal.file.length()
        journal.append(sample(2), policy)
        RandomAccessFile(journal.file, "rw").use { it.setLength(it.length() - 2) }
        val original = journal.file.readBytes()
        val repair = SessionJournal(root, session, createIfMissing = false)
            .repairToConfirmedPrefix(1, 1)
        assertEquals(JournalTail.PARTIAL, repair.previousTail)
        assertEquals(0, repair.discardedFrames)
        assertArrayEquals(original, java.io.File(root, repair.preservedRelativePath!!).readBytes())
        assertEquals(confirmedLength, journal.file.length())
        assertEquals(listOf(1L), SessionJournal(root, session, createIfMissing = false)
            .read().entries.map { it.sample.sequence })
        assertEquals(JournalTail.CLEAN, SessionJournal(root, session, createIfMissing = false).read().tail)
        assertNull(SessionJournal(root, session, createIfMissing = false)
            .repairToConfirmedPrefix(1, 1).preservedRelativePath)
        assertEquals(1, journal.file.parentFile!!.listFiles()!!.count { it.name.startsWith("track.journal.recovery-") })
    }

    @Test fun damagedConfirmedFrameCannotBeDiscarded() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        journal.append(sample(1), policy)
        RandomAccessFile(journal.file, "rw").use { file ->
            file.seek(file.length() - 1)
            val value = file.readByte().toInt()
            file.seek(file.length() - 1)
            file.writeByte(value xor 1)
        }
        val original = journal.file.readBytes()
        assertThrows(IntegrityException::class.java) {
            SessionJournal(root, session, createIfMissing = false).repairToConfirmedPrefix(1, 1)
        }
        assertArrayEquals(original, journal.file.readBytes())
        assertEquals(1, journal.file.parentFile!!.listFiles()!!.size)
    }

    @Test fun zeroConfirmedPointsRepairKeepsOnlyHeaderAndBacksUpTail() {
        val root = temp.newFolder("private")
        val journal = SessionJournal(root, session)
        val headerLength = journal.file.length()
        journal.append(sample(1), policy)
        val original = journal.file.readBytes()
        val repair = SessionJournal(root, session, createIfMissing = false).repairToConfirmedPrefix(0, 0)
        assertEquals(1, repair.discardedFrames)
        assertArrayEquals(original, java.io.File(root, repair.preservedRelativePath!!).readBytes())
        assertEquals(headerLength, journal.file.length())
        assertTrue(SessionJournal(root, session, createIfMissing = false).read().entries.isEmpty())
    }
}
