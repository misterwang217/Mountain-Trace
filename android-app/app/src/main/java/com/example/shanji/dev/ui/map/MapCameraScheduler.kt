package com.example.shanji.dev.ui.map

import android.os.Handler
import android.os.Looper
import android.view.View

/** Schedules only the latest display action while its actual surface can show it. */
internal class MapCameraScheduler(private val view: View, private val usable: () -> Boolean = { true }) {
    private val main = Handler(Looper.getMainLooper())
    private var ready = false
    private var resumed = false
    private var destroyed = false
    private var generation = 0L
    private data class Work(val intent: MapCameraIntent, val execute: () -> Boolean, val completed: () -> Unit)
    private var work: Work? = null
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> schedule() }
    init { view.addOnLayoutChangeListener(layout) }

    fun submit(intent: MapCameraIntent, execute: () -> Boolean, completed: () -> Unit) {
        if (destroyed) return
        work = Work(intent, execute, completed)
        schedule()
    }
    fun ready() { if (!destroyed) { ready = true; schedule() } }
    fun resume() { if (!destroyed) { resumed = true; schedule() } }
    fun pause() {
        resumed = false
        generation++
        // The VM clears the transient fix in the background. Never replay that old fix.
        if (work?.intent == MapCameraIntent.POSITION) work = null
    }
    fun cancel() { generation++; work = null }
    fun destroy() {
        destroyed = true
        cancel()
        view.removeOnLayoutChangeListener(layout)
    }
    private fun schedule() {
        val token = ++generation
        val current = work ?: return
        if (destroyed || !ready || !resumed || view.width <= 0 || view.height <= 0 || !usable()) return
        main.post {
            if (token != generation || work !== current || destroyed || !ready || !resumed ||
                view.width <= 0 || view.height <= 0 || !usable()) return@post
            work = null
            if (current.execute()) current.completed()
        }
    }
}
