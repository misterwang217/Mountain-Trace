package com.example.shanji.dev.recording

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class RawGnssDiagnosticLogTest {
    @get:Rule val temp=TemporaryFolder()
    private val session="00000000-0000-0000-0000-000000000205"
    private fun sample()=RawGnssDiagnosticSnapshot("available",generation=1L,measurementCount=12,
        carrierFrequencyAvailableCount=12,sameSatelliteMultiFrequencyCount=3,adrValidRatio=0.75)

    @Test fun summaryIsBoundToHashedSessionAndExplicitlyNotRawEvidence() {
        val f=temp.newFile();val log=RawGnssDiagnosticLog(f,"a".repeat(32))
        assertTrue(log.append(session,1,100,sample()))
        val s=f.readText();assertFalse(s.contains(session));assertFalse(s.contains("latitude"))
        assertFalse(s.contains("longitude"));assertFalse(s.contains("svid"));assertFalse(s.contains("pseudorangeMeters"))
        assertTrue(s.contains("\"rawMeasurementsPreserved\":false"))
        assertTrue(s.contains("\"positionAccuracyVerified\":false"))
        assertTrue(s.contains("\"sameSatelliteMultiFrequencyCount\":3"))
    }
    @Test fun absentFieldsRemainNullAndInvalidNumbersCannotLeak() {
        val f=temp.newFile();val log=RawGnssDiagnosticLog(f,"a".repeat(32))
        assertTrue(log.append(session,1,100,RawGnssDiagnosticSnapshot("waiting",generation=1L,
            adrValidRatio=Double.NaN,adrResetRatio=2.0,measurementCount=-1)))
        val s=f.readText();assertFalse(s.contains("NaN"));assertTrue(s.contains("\"measurementCount\":null"))
        assertTrue(s.contains("\"adrValidRatio\":null"));assertTrue(s.contains("\"clockElapsedRealtimeNanos\":null"))
    }
    @Test fun staleGenerationAndInvalidIdentityCannotAppend() {
        val f=temp.newFile();val log=RawGnssDiagnosticLog(f,"a".repeat(32))
        assertFalse(log.append(session,2,100,sample()));assertFalse(log.append("invalid",1,100,sample()))
        assertFalse(log.append(session,1,-1,sample()));assertEquals(0,f.length())
    }
    @Test fun rotationBoundsBothFiles() {
        val f=temp.newFile();val log=RawGnssDiagnosticLog(f,"a".repeat(32),2048)
        repeat(30) { assertTrue(log.append(session,1,it.toLong(),sample())) }
        assertTrue(f.length()<=2048);assertTrue(File(f.parentFile,f.name+".previous").length()<=2048)
    }
    @Test fun writeFailureIsDiagnosticOnly() {
        val f=temp.newFolder();val log=RawGnssDiagnosticLog(f,"a".repeat(32))
        assertFalse(log.append(session,1,100,sample()))
    }
}
