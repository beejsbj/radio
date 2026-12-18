package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** T-312: a held line waits [AsideGuard.CLAIM_MS] for a bot's name, by its own clock as well as the call's tick. */
class AsideGuardTest {
    private val line = JudgeQueue.Line("delete the old ones", endedAt = 0, speechEndedAt = 0)

    @Test
    fun `a late stop retires only lines from before the stop`() {
        val guard = AsideGuard()
        val newer = JudgeQueue.Line("what is next", endedAt = 3_000, speechEndedAt = 2_500)
        guard.held(line, at = 1_000)
        guard.held(newer, at = 3_100)
        guard.stopped(2_000)
        assertEquals(listOf(newer), guard.claimed(4_000))
    }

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
    fun `a name alone, or with an explicit "for", claims, give or take an opener or a closer, and with no punctuation`() {
        val claims = mapOf(
            "Otto" to otto, "Otto." to otto, "Rose" to rose,
            "oh, Otto" to otto, "um, Otto" to otto, "uh Otto" to otto, "hey Otto" to otto, "so, Otto" to otto,
            "sorry, Otto" to otto, "well, Rose" to rose,
            "Otto, please" to otto, "Otto, thanks" to otto, "Rose, sorry" to rose,
            "for Otto" to otto, "that's for Rose" to rose, "that was for Otto" to otto, "that is for Otto" to otto,
            "this is for Rose" to rose, "it was for Otto" to otto, "it's for Rose" to rose, "that one was for Otto" to otto,
            "oh, that was for Otto, thanks" to otto,
            // The phone's recognizer writes no punctuation, so a name said as a question claims too (#48 round 2).
            "otto" to otto, "that was for otto" to otto, "Otto?" to otto,
        )
        for ((said, bot) in claims) assertEquals(said, bot, AsideGuard.bareName(said, bots))
    }

    @Test
    fun `other words, or a name that answers something, never claim`() {
        val never = listOf(
            "is it rose", "was that otto", "is that for rose",
            "it's Rose", "was that Otto", "Otto, yes", "yes Otto", "okay Otto", "tell Otto", "for Otto and Rose",
            "that was for Otto to see", "Otto Otto", "",
        )
        for (said in never) assertEquals(said, null, AsideGuard.bareName(said, bots))
    }

    // #48 round 3 (Codex P1): a claim is an explicit address, in its own word order; a name inside a question is not.
    @Test
    fun `round 3 - the name first with a short fixed tail claims, and a name inside other words never does`() {
        val claims = mapOf(
            "otto that was for you" to otto, "Otto, that was for you" to otto, "otto thats for you" to otto,
            "otto go ahead" to otto, "Rose, go ahead please" to rose,
        )
        for ((said, bot) in claims) assertEquals(said, bot, AsideGuard.bareName(said, bots))
        val never = listOf(
            "was otto talking to you", "did otto do it", "ask otto later", "otto go ahead and delete it",
            "otto that was for you to see", "go ahead otto", "you otto",
        )
        for (said in never) assertEquals(said, null, AsideGuard.bareName(said, bots))
    }
}
