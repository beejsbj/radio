package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** T-312: a held line waits [AsideGuard.CLAIM_MS] for a bot's name, by its own clock as well as the call's tick. */
class AsideGuardTest {
    private val line = JudgeQueue.Line("delete the old ones", endedAt = 0, speechEndedAt = 0)

    @Test
    fun `a name inside the claim time gets the held line`() {
        val guard = AsideGuard()
        guard.held(line, at = 1_000)
        assertEquals(listOf(line), guard.claimed(1_000 + AsideGuard.CLAIM_MS))
    }

    @Test
    fun `a name after the claim time gets nothing, even if no tick has let the line go yet`() {
        val guard = AsideGuard()
        guard.held(line, at = 1_000)
        assertEquals(emptyList<JudgeQueue.Line>(), guard.claimed(1_000 + AsideGuard.CLAIM_MS + 1))
        assertEquals("released either way", false, guard.holding)
    }
}
