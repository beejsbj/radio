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

    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val bots = listOf(otto, rose)

    @Test
    fun `a name alone, or with an explicit "for", claims, give or take an opener or a closer`() {
        val claims = mapOf(
            "Otto" to otto, "Otto." to otto, "Rose" to rose,
            "oh, Otto" to otto, "um, Otto" to otto, "uh Otto" to otto, "hey Otto" to otto, "so, Otto" to otto,
            "sorry, Otto" to otto, "well, Rose" to rose,
            "Otto, please" to otto, "Otto, thanks" to otto, "Rose, sorry" to rose,
            "for Otto" to otto, "that's for Rose" to rose, "that was for Otto" to otto, "that is for Otto" to otto,
            "this is for Rose" to rose, "it was for Otto" to otto, "it's for Rose" to rose, "that one was for Otto" to otto,
            "oh, that was for Otto, thanks" to otto,
        )
        for ((said, bot) in claims) assertEquals(said, bot, AsideGuard.bareName(said, bots))
    }

    @Test
    fun `a question, other words, or a name that answers something never claims`() {
        val never = listOf(
            "is it Rose?", "was that Otto?", "that was for Otto?", "Otto?",
            "it's Rose", "was that Otto", "Otto, yes", "yes Otto", "okay Otto", "tell Otto", "for Otto and Rose",
            "that was for Otto to see", "Otto Otto", "",
        )
        for (said in never) assertEquals(said, null, AsideGuard.bareName(said, bots))
    }
}
