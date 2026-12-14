package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-241 (Sonnet's delta check of PR #12, finding 3; Hydrogen's review): loading the hands-free
 * models. A failure that is an `Error`, not an `Exception`, used to lose the turn model that had
 * loaded before it.
 */
class HandsFreeModelsLoadTest {
    private class Model(private val closeFails: Exception? = null) : AutoCloseable {
        var closes = 0
        override fun close() { closes++; closeFails?.let { throw it } }
    }

    @Test fun `both load`() {
        val model = Model()
        val spotter = Model()
        val (m, s) = loadHandsFreeModels({ model }, { spotter }, { fail("turn model") }, { fail("spotter") })
        assertSame(model, m)
        assertSame(spotter, s)
        assertEquals(0, model.closes)
    }

    @Test fun `a spotter that throws an Error frees the turn model that had loaded`() {
        val model = Model()
        try {
            loadHandsFreeModels<Model, Model>({ model }, { throw UnsatisfiedLinkError("no libsherpa") }, { fail("turn model") }, { fail("exception path") })
            fail("the Error should have stopped the load")
        } catch (e: UnsatisfiedLinkError) {
            // The call's load fails with it, but the turn model is not left open.
        }
        assertEquals("closed once", 1, model.closes)
    }

    @Test fun `a spotter that throws an Exception leaves the turn model, and the call, without commands`() {
        val model = Model()
        var reported: Exception? = null
        val (m, s) = loadHandsFreeModels<Model, Model>({ model }, { throw IllegalStateException("bad bundle") }, { fail("turn model") }, { reported = it })
        assertSame(model, m)
        assertNull(s)
        assertEquals("bad bundle", reported?.message)
        assertEquals("the turn model stays open", 0, model.closes)
    }

    @Test fun `a turn model that fails is reported and the spotter still loads`() {
        val spotter = Model()
        var reported: Exception? = null
        val (m, s) = loadHandsFreeModels<Model, Model>({ throw IllegalStateException("no model file") }, { spotter }, { reported = it }, { fail("spotter") })
        assertNull(m)
        assertSame(spotter, s)
        assertTrue(reported is IllegalStateException)
    }

    @Test fun `no bundle on the phone is no spotter, not a failure`() {
        val model = Model()
        val (m, s) = loadHandsFreeModels<Model, Model>({ model }, { null }, { fail("turn model") }, { fail("spotter") })
        assertSame(model, m)
        assertNull(s)
    }

    // T-259 (Opus, PR #30): if freeing the turn model throws while the Error is on its way out, the
    // Error is what the caller must see, with the failure to close attached to it.
    @Test fun `an Error from the spotter is not hidden by a turn model that fails to close`() {
        val model = Model(closeFails = IllegalStateException("close broke"))
        val error = UnsatisfiedLinkError("no libsherpa")

        val thrown = try {
            loadHandsFreeModels<Model, Model>({ model }, { throw error }, { fail("turn model") }, { fail("exception path") })
            null
        } catch (e: Throwable) { e }

        assertSame("the Error, not the close failure", error, thrown)
        assertEquals(listOf("close broke"), error.suppressed.map { it.message })
    }
}
