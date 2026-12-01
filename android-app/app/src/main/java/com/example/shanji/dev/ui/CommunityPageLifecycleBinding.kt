package com.example.shanji.dev.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/** A community page can deliver results only while both mounted and foreground-visible. */
internal class CommunityPageLifecycleBinding(
    private val owner: LifecycleOwner?, private val changed: (Boolean) -> Unit,
) : AutoCloseable {
    private var closed = false
    private val observer = LifecycleEventObserver { _, _ -> update() }
    init {
        owner?.lifecycle?.addObserver(observer)
        update()
    }
    private fun update() {
        if (!closed) changed(owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true)
    }
    override fun close() {
        if (closed) return
        closed = true
        owner?.lifecycle?.removeObserver(observer)
        changed(false)
    }
}
