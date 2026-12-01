package com.example.shanji.dev.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityPageLifecycleBindingTest {
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test fun stopHidesAndRestartRechecksVisibility() {
        val owner = Owner()
        var visible = true
        val binding = CommunityPageLifecycleBinding(owner) { visible = it }
        assertFalse(visible)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertTrue(visible)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertFalse(visible)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertTrue(visible)
        binding.close()
    }

    @Test fun disposeHidesAndLaterStartCannotRevivePage() {
        val owner = Owner()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        val values = mutableListOf<Boolean>()
        val binding = CommunityPageLifecycleBinding(owner, values::add)
        assertTrue(values.last())
        binding.close()
        val count = values.size
        binding.close()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertEquals(count, values.size)
        assertFalse(values.last())
    }

    @Test fun missingLifecycleOwnerNeverAuthorizesRequests() {
        val values = mutableListOf<Boolean>()
        val binding = CommunityPageLifecycleBinding(null, values::add)
        assertEquals(listOf(false), values)
        binding.close()
        assertFalse(values.last())
    }
}
