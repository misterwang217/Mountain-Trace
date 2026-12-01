package com.example.shanji.dev.ui

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Looper
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToneGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RouteFollowingAlertPlayerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val player = RouteFollowingAlertPlayer(context)
    @Before fun audible() {
        ShadowToneGenerator.reset()
        shadowOf(notifications).setNotificationPolicyAccessGranted(true)
        notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 4, 0)
    }
    @After fun close() { player.cancel() }
    @Test fun departurePlaysTwoFullPromptsThenReleases() {
        player.play()
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(349))
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val tones = ShadowToneGenerator.getPlayedTones()
        assertEquals(2, tones.size)
        assertTrue(tones.all { it.type() == ToneGenerator.TONE_PROP_PROMPT && it.duration() == Duration.ofMillis(200) })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(2, ShadowToneGenerator.getPlayedTones().size)
        assertNull(tone())
    }
    @Test fun stopBeforeSecondPromptCancelsPendingSound() {
        player.play()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        player.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        assertNull(tone())
    }
    @Test fun silentDndAndZeroNotificationVolumeSuppressPlayback() {
        audio.ringerMode = AudioManager.RINGER_MODE_SILENT
        player.play()
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        player.play()
        notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        player.play()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty())
        assertNull(tone())
    }
    @Test fun enteringDndBetweenPromptsSuppressesSecondAndReleases() {
        player.play()
        notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        assertNull(tone())
    }
    private fun tone(): Any? = RouteFollowingAlertPlayer::class.java.getDeclaredField("tone")
        .apply { isAccessible = true }.get(player)
}
