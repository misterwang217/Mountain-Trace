package com.example.shanji.dev.recording

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordingMotionDiagnosticsTest {
    @get:Rule val temp=TemporaryFolder()
    private fun populated(vary:Boolean=false):AccelerationDiagnosticWindow=AccelerationDiagnosticWindow().also { w ->
        repeat(101) { i -> val t=i*100_000_000L;w.add(t,t,0.0,0.0,if(vary) 9.0+(i%2)*2 else 9.81) }
    }
    @Test fun constantGravityIsAvailableButNeverAStationaryVerdict() {
        val s=populated().snapshot(10_000_000_000,10_000_000_000)
        assertEquals("available",s.state);assertEquals(101,s.count);assertEquals(0.0,s.magnitudeRange!!,0.0)
    }
    @Test fun forceVariationIsNumericEvidenceOnly() {
        val s=populated(true).snapshot(10_000_000_000,10_000_000_000)
        assertEquals("available",s.state);assertTrue(s.magnitudeStdDev!!>0.9);assertEquals(2.0,s.magnitudeRange!!,0.0)
    }
    @Test fun futureEventsCannotContaminateOlderGpsObservation() {
        val w=AccelerationDiagnosticWindow();repeat(30) { i -> val t=i*100_000_000L;w.add(t,t,0.0,0.0,9.81) }
        val before=w.snapshot(2_900_000_000,2_900_000_000)
        w.add(3_000_000_000,3_000_000_000,100.0,0.0,0.0)
        assertEquals(before,w.snapshot(2_900_000_000,3_000_000_000))
    }
    @Test fun staleAndShortWindowsDoNotPublishMetrics() {
        val w=populated();assertEquals("stale",w.snapshot(11_000_000_001,11_000_000_001).state)
        val short=w.snapshot(1_000_000_000,1_000_000_000);assertEquals("insufficient",short.state);assertNull(short.magnitudeStdDev)
    }
    @Test fun oldOrFutureGpsObservationIsExplicitlyInvalid() {
        val w=populated();assertEquals("invalid_observation_time",w.snapshot(11,10).state)
        assertEquals("invalid_observation_time",w.snapshot(0,10_000_000_001).state)
    }
    @Test fun longSensorGapIsNotPresentedAsContinuousEvidence() {
        val w=AccelerationDiagnosticWindow()
        repeat(20) { i -> val t=i*100_000_000L;w.add(t,t,0.0,0.0,9.81) }
        repeat(20) { i -> val t=4_000_000_000L+i*100_000_000L;w.add(t,t,0.0,0.0,9.81) }
        val s=w.snapshot(5_900_000_000,5_900_000_000);assertEquals("gappy",s.state);assertNull(s.magnitudeStdDev)
    }
    @Test fun retentionAndRequestedRateAreBoundedEvenWithFastDelivery() {
        val w=AccelerationDiagnosticWindow();repeat(10_001) { i -> val t=i*10_000_000L;w.add(t,t,0.0,0.0,9.81) }
        val s=w.snapshot(100_000_000_000,100_000_000_000);assertEquals(101,s.count);assertEquals(10_000L,s.spanMs)
    }
    @Test fun invalidNumbersTimestampsAndLateEventsDiscardWindow() {
        for (bad in 0..4) {
            val w=populated();when(bad) {
                0 -> w.add(10_100_000_000,10_100_000_000,Double.NaN,0.0,0.0)
                1 -> w.add(10_100_000_000,10_100_000_000,201.0,0.0,0.0)
                2 -> w.add(10_000_000_000,10_000_000_000,0.0,0.0,9.81)
                3 -> w.add(10_100_000_000,10_000_000_000,0.0,0.0,9.81)
                4 -> w.add(10_100_000_000,12_100_000_001,0.0,0.0,9.81)
            }
            assertEquals("waiting",w.snapshot(12_100_000_001,12_100_000_001).state)
        }
    }
    @Test fun replacedOrStoppedListenersCannotRestoreEvidence() {
        val callbacks=mutableListOf<MotionDiagnosticListener>();val removed=mutableListOf<MotionDiagnosticListener>();var now=0L
        val m=RecordingMotionDiagnostics({callbacks+=it;true},{removed+=it},{now})
        m.start();repeat(30) { i -> now=i*100_000_000L;callbacks[0].receive(now,0.0,0.0,9.81) }
        assertEquals("available",m.snapshot(now,now).state)
        m.start();callbacks[0].receive(now,0.0,0.0,9.81);assertEquals("waiting",m.snapshot(now,now).state)
        m.stop();callbacks[1].receive(now,0.0,0.0,9.81);assertEquals("inactive",m.snapshot(now,now).state)
        assertEquals(2,removed.size)
    }
    @Test fun registrationAndUnregistrationFailureRemainDiagnosticOnly() {
        val m=RecordingMotionDiagnostics({throw IllegalStateException()},{throw IllegalStateException()},{0})
        m.start();assertEquals("unavailable",m.snapshot(0,0).state);m.stop();assertEquals("inactive",m.snapshot(0,0).state)
    }
    @Test fun logContainsOnlyBoundedSummaryAndHashedBinding() {
        val f=temp.newFile();val session="00000000-0000-0000-0000-000000000083"
        val log=MotionDiagnosticLog(f,"a".repeat(32));assertTrue(log.append(session,1,10_000_000_000,populated(true).snapshot(10_000_000_000,10_000_000_000)))
        val raw=f.readText();assertFalse(raw.contains(session));assertFalse(raw.contains("latitude"));assertFalse(raw.contains("longitude"))
        assertTrue(raw.contains("\"stationaryVerified\":false"));assertTrue(raw.contains("\"walkingVerified\":false"))
    }
    @Test fun rotationAndWriteFailureAreBounded() {
        val f=temp.newFile();val log=MotionDiagnosticLog(f,"a".repeat(32),1024);val session="00000000-0000-0000-0000-000000000083"
        repeat(30) { assertTrue(log.append(session,1,it.toLong(),MotionDiagnosticSnapshot("waiting"))) }
        assertTrue(f.length()<=1024);assertTrue(File(f.parentFile,f.name+".previous").length()<=1024)
        val blocked=temp.newFile();assertFalse(MotionDiagnosticLog(File(blocked,"log"),"a".repeat(32)).append(session,1,1,MotionDiagnosticSnapshot("waiting")))
    }
}
