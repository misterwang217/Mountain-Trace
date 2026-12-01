package com.example.shanji.dev.ui.map

import android.os.Handler
import android.os.Looper

/** Bounds one surface's continuous foreground loading wait, independently of SDK internals. */
internal class MapSurfaceLoadWatch(
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val onReady: () -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private var resumed = false
    private var ready = false
    var isTerminal = false
        private set
    private var generation = 0L
    private var timeout: Runnable? = null

    fun resume() {
        if (isTerminal || resumed) return
        resumed = true
        if (ready) return
        val token = ++generation
        timeout = Runnable {
            if (token == generation && resumed && !ready && !isTerminal) fail("map_load_timeout")
        }.also { handler.postDelayed(it, 30_000) }
    }

    fun pause() {
        resumed = false
        invalidateTimeout()
    }

    fun ready() {
        if (isTerminal || ready) return
        ready = true
        invalidateTimeout()
        onReady()
    }

    // A successfully loaded map can subsequently fail while rendering or moving its camera.
    fun fail(code: String) {
        if (isTerminal) return
        isTerminal = true
        invalidateTimeout()
        onFailure(code)
    }

    fun cancel() {
        isTerminal = true
        invalidateTimeout()
    }

    fun destroy() = cancel()

    private fun invalidateTimeout() {
        generation++
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }
}
