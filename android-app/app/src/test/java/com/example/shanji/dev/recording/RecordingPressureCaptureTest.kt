package com.example.shanji.dev.recording

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RecordingPressureCaptureTest {
    @Test fun noSensorOrFailedRegistrationLeavesCaptureUnavailable() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(SensorManager::class.java)
        val shadow = shadowOf(manager)
        val capture = RecordingPressureCapture(context)
        capture.start(0)
        assertNull(capture.at(0, 0))
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_PRESSURE)
        shadow.addSensor(sensor)
        shadow.setForceListenersToFail(true)
        capture.start(0)
        assertNull(capture.at(0, 0))
        capture.stop()
        assertTrue(shadow.listeners.isEmpty())
    }

    @Test fun stopUnregistersAndPreviousRegistrationCannotSupplyNewFix() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(SensorManager::class.java)
        val shadow = shadowOf(manager)
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_PRESSURE)
        shadow.addSensor(sensor)
        val capture = RecordingPressureCapture(context)
        val now = SystemClock.elapsedRealtimeNanos()
        capture.start(now)
        val listener = shadow.listeners.single()
        val event = ShadowSensorManager.createSensorEvent(1).apply {
            this.sensor = sensor; timestamp = now; values[0] = 1013.25f
        }
        shadow.sendSensorEventToListeners(event, sensor)
        assertEquals(1013.25, capture.at(now, now)!!.hpa, 0.0)
        capture.stop()
        assertTrue(shadow.listeners.isEmpty())
        listener.onSensorChanged(event)
        assertNull(capture.at(now, now))
        capture.start(now + 1)
        listener.onSensorChanged(event)
        assertNull(capture.at(now + 1, now + 1))
        capture.stop()
        assertTrue(shadow.listeners.isEmpty())
    }
}
