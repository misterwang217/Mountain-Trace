package com.example.shanji.dev.ui.map

import android.os.Handler
import android.os.Looper
import android.os.Message
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual production watch/Handler time, without constructing or initializing a MapView. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapSurfaceLoadWatchTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun seconds(value: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(value))

    @Test fun thirtyContinuousForegroundSecondsFailOnceAndDoNotAutomaticallyRetry() {
        val failures = mutableListOf<String>()
        var ready = 0
        val watch = MapSurfaceLoadWatch(onReady = { ready++ }, onFailure = failures::add)
        watch.resume()
        seconds(29)
        assertTrue(failures.isEmpty())
        watch.resume() // Repeated resume must not extend this same foreground interval.
        seconds(1)
        assertEquals(listOf("map_load_timeout"), failures)
        assertTrue(watch.isTerminal)
        watch.ready(); watch.pause(); watch.resume()
        seconds(60)
        assertEquals(0, ready)
        assertEquals(1, failures.size)
        watch.destroy()
    }

    @Test fun pauseDoesNotCountBackgroundTimeAndResumeStartsAWholeNewInterval() {
        val handler = CapturingHandler()
        val failures = mutableListOf<String>()
        val watch = MapSurfaceLoadWatch(handler, {}, failures::add)
        watch.resume()
        val oldTimeout = handler.callbacks.single()
        seconds(20)
        watch.pause()
        seconds(90)
        assertTrue(failures.isEmpty())
        watch.resume()
        // Simulate a timeout already delivered to another main queue before it was cancelled.
        handler.post(oldTimeout)
        idle()
        seconds(29)
        assertTrue(failures.isEmpty())
        seconds(1)
        assertEquals(listOf("map_load_timeout"), failures)
        watch.destroy()
    }

    @Test fun loadedCancelsTimeoutAndDuplicateOrPausedLoadedOnlyReportsReadyOnce() {
        val handler = CapturingHandler()
        var ready = 0
        val failures = mutableListOf<String>()
        val watch = MapSurfaceLoadWatch(handler, { ready++ }, failures::add)
        watch.resume()
        val stale = handler.callbacks.single()
        seconds(12)
        watch.pause()
        watch.ready()
        watch.ready()
        handler.post(stale)
        watch.resume()
        seconds(60)
        assertEquals(1, ready)
        assertTrue(failures.isEmpty())
        assertFalse(watch.isTerminal)
        watch.destroy()
    }

    @Test fun renderFailureAfterReadyTerminatesThisSurfaceAndCannotReadyAgain() {
        val handler = CapturingHandler()
        var ready = 0
        val failures = mutableListOf<String>()
        val watch = MapSurfaceLoadWatch(handler, { ready++ }, failures::add)
        watch.resume()
        val stale = handler.callbacks.single()
        watch.ready()
        assertEquals(1, ready)
        watch.fail("map_render_failed")
        watch.fail("map_camera_failed")
        watch.ready()
        handler.post(stale)
        watch.pause(); watch.resume()
        seconds(60)
        assertEquals(1, ready)
        assertEquals(listOf("map_render_failed"), failures)
        assertTrue(watch.isTerminal)
        watch.destroy()
    }

    @Test fun cancelAndDestroyRejectOldTimeoutAndLoadedWhileNewSurfaceIsIndependent() {
        val handler = CapturingHandler()
        var ready = 0
        val failures = mutableListOf<String>()
        for (destroy in listOf(false, true)) {
            val watch = MapSurfaceLoadWatch(handler, { ready++ }, failures::add)
            watch.resume()
            val oldTimeout = handler.callbacks.last()
            if (destroy) watch.destroy() else watch.cancel()
            handler.post(oldTimeout)
            watch.ready(); watch.resume()
            idle()
            assertTrue(watch.isTerminal)
        }
        seconds(60)
        assertEquals(0, ready)
        assertTrue(failures.isEmpty())
        val replacement = MapSurfaceLoadWatch(handler, { ready++ }, failures::add)
        replacement.resume()
        seconds(29)
        assertTrue(failures.isEmpty())
        replacement.ready()
        seconds(60)
        assertEquals(1, ready)
        assertTrue(failures.isEmpty())
        replacement.destroy()
    }

    private class CapturingHandler : Handler(Looper.getMainLooper()) {
        val callbacks = mutableListOf<Runnable>()
        override fun sendMessageAtTime(message: Message, uptimeMillis: Long): Boolean {
            message.callback?.let(callbacks::add)
            return super.sendMessageAtTime(message, uptimeMillis)
        }
    }
}
