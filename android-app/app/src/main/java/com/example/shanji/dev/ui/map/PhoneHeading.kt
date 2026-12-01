package com.example.shanji.dev.ui.map

import android.hardware.*
import android.view.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.*
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Foreground compass only. It neither requests GPS nor writes a recording. */
@Composable
internal fun rememberPhoneHeading(enabled: Boolean, coordinate: Wgs84Coordinate?): Float? {
    val context = LocalContext.current
    val view = LocalView.current
    val owner = view.findViewTreeLifecycleOwner()
    var heading by remember { mutableStateOf<Float?>(null) }
    var observedAt by remember { mutableStateOf(0L) }
    var now by remember { mutableStateOf(android.os.SystemClock.elapsedRealtimeNanos()) }
    val currentCoordinate by rememberUpdatedState(coordinate)
    LaunchedEffect(enabled) {
        if (enabled) while (true) { now = android.os.SystemClock.elapsedRealtimeNanos(); delay(1_000) }
    }
    DisposableEffect(enabled, owner) {
        heading = null
        val sensors = context.getSystemService(SensorManager::class.java)
        val sensor = sensors?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        var registered = false
        var smoothed: Float? = null
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) { heading = null; smoothed = null }
            }
            override fun onSensorChanged(event: SensorEvent) {
                if (!registered || event.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
                    heading = null; smoothed = null; return
                }
                val point = currentCoordinate ?: return
                val rotation = FloatArray(9); val adjusted = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(rotation, event.values)
                val axes = when (view.display?.rotation) {
                    Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                    Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                    Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                    else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                }
                if (!SensorManager.remapCoordinateSystem(rotation, axes.first, axes.second, adjusted)) return
                val azimuth = SensorManager.getOrientation(adjusted, FloatArray(3))[0]
                val declination = GeomagneticField(point.latitudeDeg.toFloat(), point.longitudeDeg.toFloat(),
                    0f, System.currentTimeMillis()).declination
                val value = ((Math.toDegrees(azimuth.toDouble()).toFloat() + declination + 360f) % 360f)
                if (!value.isFinite()) return
                val previous = smoothed
                val next = if (previous == null) value else (previous + ((value - previous + 540f) % 360f - 180f) * .2f + 360f) % 360f
                smoothed = next
                observedAt = android.os.SystemClock.elapsedRealtimeNanos()
                if (heading == null || abs((next - heading!! + 540f) % 360f - 180f) >= 2f) heading = next
            }
        }
        fun stop() { sensors?.unregisterListener(listener); registered = false; heading = null; smoothed = null }
        fun start() {
            if (enabled && !registered && sensor != null) registered = sensors?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI) == true
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) start()
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) stop()
        }
        owner?.lifecycle?.addObserver(observer)
        if (owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) start()
        onDispose { owner?.lifecycle?.removeObserver(observer); stop() }
    }
    return heading?.takeIf { enabled && now - observedAt <= 3_000_000_000L }
}
