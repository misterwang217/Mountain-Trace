package com.example.shanji.dev.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/** The map page owns this binding, independently of its Activity-scoped ViewModel. */
internal class MapPageLifecycleBinding(private val model: MapViewModel, private val owner: LifecycleOwner?) : AutoCloseable {
    private var closed = false
    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> model.onMapForeground(true)
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> model.onMapForeground(false)
            Lifecycle.Event.ON_DESTROY -> close()
            else -> Unit
        }
    }
    init {
        model.onMapVisible()
        model.onMapForeground(owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
        owner?.lifecycle?.addObserver(observer)
    }
    override fun close() {
        if (closed) return
        closed = true
        owner?.lifecycle?.removeObserver(observer)
        model.onMapHidden()
    }
}
