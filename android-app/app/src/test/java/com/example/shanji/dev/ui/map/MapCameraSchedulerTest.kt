package com.example.shanji.dev.ui.map

import android.os.Looper
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual production scheduler/View/main queue, with a fake camera action; no SDK host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapCameraSchedulerTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun waitsForReadyResumeAndUsableDimensionsThenExecutesLatestOnly() {
        val view = FrameLayout(RuntimeEnvironment.getApplication())
        var usable = false
        val scheduler = MapCameraScheduler(view) { usable }
        val moved = mutableListOf<String>()
        var consumed = false
        scheduler.submit(MapCameraIntent.ROUTE, { moved += "old-route"; true }, {})
        scheduler.submit(MapCameraIntent.POSITION, { moved += "latest-position"; true }, { consumed = true })
        idle()
        assertTrue(moved.isEmpty())
        scheduler.ready()
        scheduler.resume()
        idle()
        assertFalse(consumed)
        view.layout(0, 0, 300, 400)
        idle()
        assertTrue(moved.isEmpty())
        usable = true
        // A later layout/ready notification retries availability, without a busy loop.
        scheduler.ready()
        assertFalse(consumed)
        idle()
        assertEquals(listOf("latest-position"), moved)
        assertTrue(consumed)
        scheduler.ready()
        view.layout(0, 0, 301, 401)
        idle()
        assertEquals(1, moved.size)
        scheduler.destroy()
    }

    @Test fun pauseInvalidatesPostedPositionAndResumeUsesOnlyNewPendingRoute() {
        val view = FrameLayout(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 300, 400) }
        val scheduler = MapCameraScheduler(view)
        val moved = mutableListOf<String>()
        scheduler.ready(); scheduler.resume()
        scheduler.submit(MapCameraIntent.POSITION, { moved += "old-position"; true }, {})
        scheduler.pause()
        scheduler.resume()
        idle()
        assertTrue(moved.isEmpty())
        scheduler.submit(MapCameraIntent.ROUTE, { moved += "old-route"; true }, {})
        scheduler.pause()
        scheduler.submit(MapCameraIntent.ROUTE, { moved += "latest-route"; true }, {})
        idle()
        assertTrue(moved.isEmpty())
        scheduler.resume()
        idle()
        assertEquals(listOf("latest-route"), moved)
        scheduler.destroy()
    }

    @Test fun destroyAndCancelRejectAlreadyPostedCameraAndLateReady() {
        val view = FrameLayout(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 300, 400) }
        val scheduler = MapCameraScheduler(view)
        var moves = 0
        scheduler.ready(); scheduler.resume()
        scheduler.submit(MapCameraIntent.ROUTE, { moves++; true }, {})
        scheduler.cancel()
        idle()
        assertEquals(0, moves)
        scheduler.submit(MapCameraIntent.POSITION, { moves++; true }, {})
        scheduler.destroy()
        scheduler.ready(); scheduler.resume()
        view.layout(0, 0, 301, 401)
        idle()
        assertEquals(0, moves)
    }

    @Test fun failedCameraDoesNotConsumeOrAutomaticallyRetryForever() {
        val view = FrameLayout(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 300, 400) }
        val scheduler = MapCameraScheduler(view)
        var attempts = 0
        var consumed = false
        scheduler.ready(); scheduler.resume()
        scheduler.submit(MapCameraIntent.ROUTE, { attempts++; false }, { consumed = true })
        idle()
        assertEquals(1, attempts)
        assertFalse(consumed)
        scheduler.ready(); scheduler.resume()
        view.layout(0, 0, 301, 401)
        idle()
        assertEquals(1, attempts)
        scheduler.submit(MapCameraIntent.ROUTE, { attempts++; true }, { consumed = true })
        idle()
        assertEquals(2, attempts)
        assertTrue(consumed)
        scheduler.destroy()
    }
}
