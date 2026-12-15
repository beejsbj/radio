package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.backend.LiveUnavailable
import dev.burooj.cockpitradio.backend.LiveUnavailableReason
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.feel.ModeChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a call starts (T-225; PR #36 round 2, Sonnet B3): the runtime's start path. A credential is asked for only in
 * Auto or Live and never in a dry run; it is waited for at most 4 s; End during the wait is kept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveStartTest {
    private val credential = LiveCredential("test-credential", "2027-01-15T08:10:00Z", "wss://provider.test/v1/realtime", "m", "Radio")
    private var asked = 0
    private val neverEnded = CompletableDeferred<Unit>()

    private fun start(answer: suspend () -> LiveCredential) = LiveStart({ asked++; answer() })

    @Test fun `Direct never asks for a credential`() = runTest {
        // The money guard: no credential, no session, nothing that could be paid for.
        val outcome = start { error("Direct asked for a credential") }.start(ModeChoice.Direct, dryRun = false, neverEnded)

        assertEquals(LiveStart.Outcome.Direct(), outcome)
        assertEquals(0, asked)
        assertFalse(LiveStart.asks(ModeChoice.Direct, dryRun = false))
    }

    @Test fun `a dry run never asks, whatever was chosen`() = runTest {
        for (choice in ModeChoice.entries) {
            assertEquals(LiveStart.Outcome.Direct(), start { credential }.start(choice, dryRun = true, neverEnded))
            assertFalse(LiveStart.asks(choice, dryRun = true))
        }
        assertEquals(0, asked)
    }

    @Test fun `Auto and Live start live with a credential`() = runTest {
        assertEquals(LiveStart.Outcome.Live(credential), start { credential }.start(ModeChoice.Auto, false, neverEnded))
        assertEquals(LiveStart.Outcome.Live(credential), start { credential }.start(ModeChoice.Live, false, neverEnded))
        assertEquals(2, asked)
    }

    @Test fun `Auto without a credential is direct, quietly`() = runTest {
        val outcome = start { throw LiveUnavailable(LiveUnavailableReason.Credit) }.start(ModeChoice.Auto, false, neverEnded)
        assertEquals(LiveStart.Outcome.Direct(LiveRefusal.Credit), outcome)
    }

    @Test fun `Live without a credential is told why at once`() = runTest {
        val outcome = start { throw LiveUnavailable(LiveUnavailableReason.Off) }.start(ModeChoice.Live, false, neverEnded)
        assertEquals(LiveStart.Outcome.LiveRefused(LiveRefusal.Network), outcome)
    }

    @Test fun `a backend that doesn't answer is given 4 s, then the call starts without it`() = runTest {
        var gaveUp = false
        val outcome = start {
            try {
                awaitCancellation()
            } finally {
                gaveUp = true
            }
        }.start(ModeChoice.Auto, false, neverEnded)

        assertEquals(LiveStart.Outcome.Direct(LiveRefusal.Network), outcome)
        assertEquals(LiveStart.TIMEOUT_MS, currentTime)
        assertTrue("the request was given up", gaveUp)
    }

    @Test fun `End during the wait is kept at once`() = runTest {
        val ended = CompletableDeferred<Unit>()
        var gaveUp = false
        val outcome = async {
            start {
                try {
                    awaitCancellation()
                } finally {
                    gaveUp = true
                }
            }.start(ModeChoice.Live, false, ended)
        }
        advanceTimeBy(1_000)
        runCurrent()
        ended.complete(Unit)

        assertEquals(LiveStart.Outcome.Ended, outcome.await())
        assertEquals("not held to the 4 s", 1_000L, currentTime)
        assertTrue("the request was given up", gaveUp)
    }
}
