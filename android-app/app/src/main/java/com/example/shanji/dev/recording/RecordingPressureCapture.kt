package com.example.shanji.dev.recording

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.shanji.dev.domain.track.PressureObservation
import com.example.shanji.dev.domain.track.PressureObservationBuffer

/** Optional, recording-only capture. A sensor failure never prevents GPS recording. */
internal class RecordingPressureCapture(private val context: Context) {
    private var manager: SensorManager? = null
    private var listener: SensorEventListener? = null
    private var buffer: PressureObservationBuffer? = null

    fun start(registeredAtNanos: Long) {
        stop()
        try {
            val sensors = context.getSystemService(SensorManager::class.java) ?: return
            val sensor = sensors.getDefaultSensor(Sensor.TYPE_PRESSURE) ?: return
            val current = PressureObservationBuffer(registeredAtNanos)
            val callback = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (buffer !== current || event.values.isEmpty()) return
                    current.observe(event.values[0].toDouble(), event.timestamp, SystemClock.elapsedRealtimeNanos())
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            manager = sensors; listener = callback; buffer = current
            if (!sensors.registerListener(callback, sensor, 1_000_000, Handler(Looper.getMainLooper()))) stop()
        } catch (_: Exception) { stop() }
    }

    fun at(fixAtNanos: Long, receivedAtNanos: Long): PressureObservation? = buffer?.at(fixAtNanos, receivedAtNanos)

    fun stop() {
        buffer = null
        val old = listener
        listener = null
        if (old != null) runCatching { manager?.unregisterListener(old) }
        manager = null
    }
}
