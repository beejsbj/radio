package dev.burooj.cockpitradio.voice

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-224: the conversation screen's own player stops speaking when the screen is stopped (Burooj leaves the app).
 * Pushed replies belong to the playback service and go on, as designed; only the screen's player is hushed.
 */
class HushWhenStoppedTest {
    private fun owner(): Pair<LifecycleOwner, LifecycleRegistry> {
        lateinit var registry: LifecycleRegistry
        val owner = object : LifecycleOwner { override val lifecycle: Lifecycle get() = registry }
        registry = LifecycleRegistry.createUnsafe(owner)
        return owner to registry
    }

    @Test fun `the screen's player is hushed when the screen stops, and not before`() {
        val (owner, registry) = owner()
        var hushed = 0
        hushWhenStopped(owner.lifecycle) { hushed++ }

        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) // the notification shade, a dialog: the reply goes on
        assertEquals(0, hushed)

        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals("leaving the app hushes the reply that was playing", 1, hushed)
    }

    @Test fun `a screen that comes back and stops again is hushed again, and one that was removed is not`() {
        val (owner, registry) = owner()
        var hushed = 0
        val observer = hushWhenStopped(owner.lifecycle) { hushed++ }
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(2, hushed)

        owner.lifecycle.removeObserver(observer)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(2, hushed)
    }
}
