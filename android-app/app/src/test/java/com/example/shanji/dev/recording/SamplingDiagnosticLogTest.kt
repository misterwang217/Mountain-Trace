package com.example.shanji.dev.recording

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SamplingDiagnosticLogTest {
    @get:Rule val temp = TemporaryFolder()

    private fun token(line: String, field: String): String? =
        Regex("\"$field\":\"([0-9a-f]+)\"").find(line)?.groupValues?.get(1)

    @Test fun tokensCorrelateSessionsAndSeparateLoggerInstancesWithoutRawIds() {
        val file = temp.newFile("tokens.jsonl")
        val session = "00000000-0000-0000-0000-000000000083"
        val first = SamplingDiagnosticLog(file, 0)
        val second = SamplingDiagnosticLog(file, 0)
        assertTrue(first.append(SamplingDiagnosticEvent.LISTENER_REGISTERED, 0, 1, 0, sessionId = session))
        assertTrue(first.append(SamplingDiagnosticEvent.CHECKPOINT_ACCEPTED, 1, 1, 1, sessionId = session))
        assertTrue(second.append(SamplingDiagnosticEvent.LISTENER_REGISTERED, 0, 1, 0, sessionId = session))
        assertTrue(second.append(SamplingDiagnosticEvent.LISTENER_REGISTERED, 0, 2, 0,
            sessionId = "00000000-0000-0000-0000-000000000084"))
        val lines = file.readLines()
        assertTrue(lines.all { it.startsWith("{\"version\":2,") })
        assertTrue(lines.all { token(it, "instanceToken")!!.matches(Regex("[0-9a-f]{32}")) })
        assertEquals(token(lines[0], "instanceToken"), token(lines[1], "instanceToken"))
        assertNotEquals(token(lines[0], "instanceToken"), token(lines[2], "instanceToken"))
        val expected = "52ac9a1eb97945a6fa2eda60c4c78e52b1a441e02b760b904182121606471a87"
        assertTrue(lines.take(3).all { token(it, "sessionToken") == expected })
        assertNotEquals(expected, token(lines[3], "sessionToken"))
        assertFalse(file.readText().contains(session))
    }

    @Test fun absentAndNoncanonicalSessionsAlwaysWriteNullWithoutEchoingInput() {
        val file = temp.newFile("invalid.jsonl")
        val log = SamplingDiagnosticLog(file, 0)
        val invalid = listOf(null, "", "secret-name \" latitude=30.0\n", "0-0-0-0-83",
            "00000000-0000-0000-0000-0000000000AB", " 00000000-0000-0000-0000-000000000083 ")
        for (session in invalid) {
            assertTrue(log.append(SamplingDiagnosticEvent.SERVICE_CREATED, 0, 0, 0, sessionId = session))
        }
        assertEquals(invalid.size, file.readLines().size)
        assertTrue(file.readLines().all { it.contains("\"sessionToken\":null") })
        assertFalse(file.readText().contains("secret"))
        assertFalse(file.readText().contains("latitude"))
        assertFalse(file.readText().contains("00000000-0000"))
    }

    @Test fun arbitraryReasonsCannotPersistPrivateContentAndTimesAreRelative() {
        val file = File(temp.root, "diagnostics/log.jsonl")
        val log = SamplingDiagnosticLog(file, 5_000_000_000L)
        assertTrue(log.append(SamplingDiagnosticEvent.CALLBACK_REJECTED, 8_000_000_000L, 3, 7,
            "secret-name \" latitude=30.0 key=value\n"))
        val text = file.readText()
        assertTrue(text.contains("\"relativeMs\":3000"))
        assertTrue(text.contains("\"reason\":\"other\""))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("latitude"))
        assertEquals(1, file.readLines().size)
    }

    @Test fun rotationBoundsBothFilesAndRetainsCompleteNewestEvents() {
        val file = File(temp.root, "log.jsonl")
        val log = SamplingDiagnosticLog(file, 0, 512)
        repeat(30) { assertTrue(log.append(SamplingDiagnosticEvent.CHECKPOINT_ACCEPTED, it * 1_000_000L, 1, it.toLong())) }
        val previous = File(temp.root, "log.jsonl.previous")
        assertTrue(previous.exists())
        for (part in listOf(file, previous)) {
            assertTrue(part.length() <= 512)
            assertTrue(part.readText().endsWith("\n"))
            assertTrue(part.readLines().all { it.startsWith("{") && it.endsWith("}") })
        }
        assertTrue(file.readLines().last().contains("\"durablePoints\":29"))
        assertEquals(2, temp.root.listFiles()!!.size)
    }

    @Test fun blockedStorageReturnsFailureInsteadOfThrowingIntoRecorder() {
        val parent = temp.newFile("blocked")
        val log = SamplingDiagnosticLog(File(parent, "log"), 0)
        assertFalse(log.append(SamplingDiagnosticEvent.CALLBACK_RECEIVED, 1, 1, 0))
        assertEquals(0, parent.length())
    }

    @Test fun oversizedOldLogsAreNotRetainedBeyondTheBound() {
        val file = temp.newFile("log")
        file.writeBytes(ByteArray(1024))
        File(temp.root, "log.previous").writeBytes(ByteArray(2048))
        val log = SamplingDiagnosticLog(file, 0, 512)
        assertTrue(log.append(SamplingDiagnosticEvent.SERVICE_CREATED, 0, 0, 0))
        assertTrue(temp.root.listFiles()!!.sumOf { it.length() } <= 1024)
        assertEquals(1, file.readLines().size)
    }

    @Test fun restartIsExplicitAndDoesNotPersistSystemUptime() {
        val file = temp.newFile("log")
        val first = SamplingDiagnosticLog(file, 900_000_000_000L)
        first.append(SamplingDiagnosticEvent.SERVICE_CREATED, 900_000_000_000L, 0, 0)
        first.append(SamplingDiagnosticEvent.LISTENER_REGISTERED, 901_000_000_000L, 1, 0)
        val next = SamplingDiagnosticLog(file, 999_000_000_000L)
        next.append(SamplingDiagnosticEvent.SERVICE_CREATED, 999_000_000_000L, 0, 0)
        assertEquals(2, file.readLines().count { it.contains("SERVICE_CREATED") })
        assertTrue(file.readLines().last().contains("\"relativeMs\":0"))
        assertFalse(file.readText().contains("999000"))
    }
}
