package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-220: the in-app updater's call hold reads [Calls.active]. A call started by a wake phrase, the side
 * key or the tile spends its first moments looking up its bot's voice, before there is a running call to
 * see; the hold must cover those moments too, or an install could replace the process under it.
 */
class CallsActiveTest {
    @After
    fun reset() = Calls.startAbandoned()

    @Test
    fun `with no call and no start it is not active`() = runBlocking {
        assertFalse(Calls.active.first())
    }

    @Test
    fun `a start the service accepted counts as a call until it is given up on`() = runBlocking {
        Calls.startAccepted()
        assertTrue(Calls.active.first())

        Calls.startAbandoned()
        assertFalse(Calls.active.first())
    }

    @Test fun `a start just before reservation wins even if the updater previously saw idle`() {
        assertFalse(Calls.isActive)
        assertTrue(Calls.startAccepted())
        assertFalse(Calls.reserveInstall())
        assertTrue(Calls.isActive)
    }

    @Test fun `an earlier cancellation finishing cannot release a retry's install hold`() {
        assertTrue(Calls.reserveInstall())
        assertTrue(Calls.reserveInstall())
        Calls.releaseInstall()
        try {
            assertFalse(Calls.startAccepted())
            assertFalse(Calls.isActive)
        } finally {
            Calls.releaseInstall()
        }
        assertTrue(Calls.startAccepted())
    }
}
