package com.example.shanji.dev.ui

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.example.shanji.dev.navigation.RouteFollowingStatus
import com.example.shanji.dev.navigation.RouteFollowingResult
import com.example.shanji.dev.navigation.RouteFollowingPolicy
import kotlin.math.max

/** Repeat a continuing departure only on new, continuous valid evidence; never on a UI timer. */
internal class RouteFollowingAlertGate(private val policy: RouteFollowingPolicy = RouteFollowingPolicy()) {
    private var session: String? = null
    private var initialized = false
    private var offEpisode = false
    private var returnCount = 0
    private var returnAt: Long? = null
    private var returnGeneration: Long? = null
    private var lastOffAt: Long? = null
    private var lastOffGeneration: Long? = null
    private var repeatFromAt: Long? = null
    private fun clearReturn() { returnCount = 0; returnAt = null; returnGeneration = null }
    private fun clearRepeat() { lastOffAt = null; lastOffGeneration = null; repeatFromAt = null }
    private fun repeatDue(result: RouteFollowingResult?): Boolean {
        val fix = result?.fix
        val accuracy = fix?.reportedAccuracyMeters?.toDouble()
        val distance = result?.crossTrackMeters
        if (result == null || fix == null || accuracy == null || !accuracy.isFinite() || accuracy <= 0 ||
            accuracy > policy.maximumReportedAccuracyMeters || result.ambiguity ||
            distance == null || !distance.isFinite() ||
            distance <= max(policy.offRouteFloorMeters, accuracy * policy.offRouteUncertaintyFactor) ||
            fix.observedElapsedRealtimeNanos < 0 || fix.generation < 0 ||
            fix.receivedElapsedRealtimeNanos < fix.observedElapsedRealtimeNanos ||
            fix.receivedElapsedRealtimeNanos - fix.observedElapsedRealtimeNanos > policy.maximumGapNanos) {
            clearRepeat(); return false
        }
        val at = fix.observedElapsedRealtimeNanos
        val previous = lastOffAt
        if (previous != null && (at < previous || fix.generation < (lastOffGeneration ?: 0))) {
            clearRepeat(); return false
        }
        // Recomposition and toggling sound never turn one fix into another observation.
        if (previous == at) return false
        if (previous == null || at - previous > policy.maximumGapNanos) repeatFromAt = at
        lastOffAt = at
        lastOffGeneration = fix.generation
        val due = at - (repeatFromAt ?: at) >= 30_000_000_000L
        if (due) repeatFromAt = at // Consume the interval even while muted.
        return due
    }
    fun update(key: String?, active: Boolean, result: RouteFollowingResult?, enabled: Boolean): Boolean {
        val status = result?.status
        if (!active || key == null) { session = null; initialized = false; offEpisode = false; clearReturn(); clearRepeat(); return false }
        if (session != key) { session = key; initialized = false; offEpisode = false; clearReturn(); clearRepeat() }
        if (!initialized) {
            initialized = true; offEpisode = status == RouteFollowingStatus.OFF_ROUTE
            if (offEpisode) repeatDue(result)
            return false
        }
        if (status != RouteFollowingStatus.OFF_ROUTE) clearRepeat()
        if (offEpisode && result != null && status == RouteFollowingStatus.MATCHED) {
            val fix = result.fix
            val accuracy = fix?.reportedAccuracyMeters?.toDouble()
            val distance = result.crossTrackMeters
            if (fix == null || accuracy == null || accuracy > policy.maximumReportedAccuracyMeters ||
                result.ambiguity || distance == null || !distance.isFinite() || distance < 0 ||
                distance >= max(policy.returnFloorMeters, accuracy * policy.returnUncertaintyFactor) ||
                fix.receivedElapsedRealtimeNanos - fix.observedElapsedRealtimeNanos > policy.maximumGapNanos) {
                clearReturn()
            } else {
                val at = fix.observedElapsedRealtimeNanos
                val previous = returnAt
                // Recomposition, mute toggles and old callbacks never add return evidence.
                if (returnGeneration?.let { fix.generation < it } == true || previous?.let { at <= it } == true) return false
                if (previous != null && at - previous > policy.maximumGapNanos) clearReturn()
                returnAt = at
                returnGeneration = fix.generation
                if (++returnCount >= policy.returnObservationCount) { offEpisode = false; clearReturn() }
            }
        } else clearReturn()
        if (status != RouteFollowingStatus.OFF_ROUTE) return false
        val due = repeatDue(result)
        if (offEpisode) return due && enabled
        offEpisode = true
        return enabled
    }
}

@Composable
internal fun RouteFollowingAlert(owner: LifecycleOwner?, sessionKey: String?, active: Boolean,
    result: RouteFollowingResult?, enabled: Boolean) {
    val status = result?.status
    val context = LocalContext.current
    val gate = remember { RouteFollowingAlertGate() }
    val player = remember(context) { RouteFollowingAlertPlayer(context) }
    var previousSession by remember { mutableStateOf<String?>(null) }
    var resumed by remember(owner) { mutableStateOf(owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) }
    DisposableEffect(owner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumed = true
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                resumed = false
                gate.update(null, false, null, false)
                player.cancel()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer); player.cancel() }
    }
    LaunchedEffect(sessionKey, active, resumed, result, enabled) {
        if (previousSession != sessionKey) { player.cancel(); previousSession = sessionKey }
        if (gate.update(sessionKey, active && resumed, result, enabled)) player.play()
        if (!active || !resumed || !enabled || status != RouteFollowingStatus.OFF_ROUTE) player.cancel()
    }
}

internal class RouteFollowingAlertPlayer(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var tone: ToneGenerator? = null
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private fun soundAllowed(): Boolean = runCatching {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            audio != null && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
                audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0 &&
                (Build.VERSION.SDK_INT < 23 || notifications?.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL)
        }.getOrDefault(false)
    fun play() {
        cancel()
        if (!soundAllowed()) return
        runCatching {
            // BEEP has its own ~35ms limit; a duration argument cannot extend it.
            // Two 200ms prompts form one departure reminder, under system volume control.
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            tone?.startTone(ToneGenerator.TONE_PROP_PROMPT, 200)
            handler.postDelayed({
                if (soundAllowed()) tone?.startTone(ToneGenerator.TONE_PROP_PROMPT, 200) else cancel()
            }, 350)
            handler.postDelayed({ tone?.release(); tone = null }, 650)
        }
        runCatching {
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
                else @Suppress("DEPRECATION") vibrator.vibrate(150)
            }
        }
    }
    fun cancel() {
        handler.removeCallbacksAndMessages(null)
        runCatching { tone?.stopTone(); tone?.release() }; tone = null
        runCatching { vibrator?.cancel() }
    }
}
