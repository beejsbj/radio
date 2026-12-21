package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-313: which outstanding request a line corrects, if any. */
class CorrectionRulesTest {
    private val names = listOf("Otto", "Rose")
    private val email = listOf("email Sam the report")
    private val two = listOf("email Sam the report", "set a timer for ten minutes")

    private fun target(text: String, outstanding: List<String> = email, bots: List<String> = names) =
        CorrectionRules.change(text, outstanding.indices.associateWith { outstanding[it] }, bots)?.target

    @Test fun `only the negation on its own overrides a completed pause during replay`() {
        for (text in listOf("don't", "Otto, don’t", "please do not", "dont")) {
            assertTrue(text, CorrectionRules.unfinishedNegation(text, names))
        }
        for (text in listOf("don't email Sam", "don't do that", "stop", "actually", "no", "Otto")) {
            assertFalse(text, CorrectionRules.unfinishedNegation(text, names))
        }
    }

    @Test
    fun `a correction that says "instead" needs an identifiable request`() {
        assertEquals(0, target("actually, send it to Alex instead"))
        assertEquals(0, target("no, send it to Alex instead"))
        assertEquals(0, target("Otto, actually, send it to Alex instead"))
        assertEquals(null, target("actually, do it at noon instead", two))
    }

    @Test
    fun `a correction that names the request changes that one, not the latest`() {
        assertEquals(null, target("actually, make the report for Alex", two))
        assertEquals(0, target("actually, use Alex for the report", two))
        assertEquals(1, target("no, make the timer twenty minutes", two))
    }

    @Test
    fun `a line that only starts like a correction is a new request`() {
        assertEquals(null, target("don't forget to add milk"))
        assertEquals(null, target("actually, what time is it"))
        assertEquals(null, target("no worries, what's the weather"))
        assertEquals(null, target("what's on my list"))
    }

    @Test
    fun `an answer is never a correction`() {
        assertEquals(null, target("yes"))
        assertEquals(null, target("no"))
        assertEquals(null, target("no thanks"))
        assertEquals(null, target("um"))
    }

    @Test
    fun `nothing outstanding, nothing to correct`() {
        assertEquals(null, target("actually, send it to Alex instead", emptyList()))
    }

    @Test
    fun `a bare cancel requires exactly one job and asks for nothing new`() {
        assertEquals(null, target("scratch that", two))
        assertEquals(0, target("Otto, cancel that"))
        assertEquals(0, target("never mind that"))
        assertTrue(CorrectionRules.cancelOnly("scratch that", names))
        assertTrue(CorrectionRules.cancelOnly("okay, cancel that", names))
        assertFalse(CorrectionRules.cancelOnly("scratch that, send it to Alex", names))
        assertFalse(CorrectionRules.cancelOnly("actually, send it to Alex instead", names))
    }

    @Test fun aCancellationDoesNotReplaceWorkWithAnAddressOrThanks() {
        for (words in listOf("Scratch that, Otto", "Cancel that, thanks", "Forget it, never mind",
            "Cancel that, thank you very much", "Forget that, thanks a lot", "Wait no, stop, please",
            "Scratch that, never mind that", "Forget it, it's fine", "Scratch that, my mistake", "Cancel that, that's all",
            "No wait, Otto, cancel that, no worries", "Cancel it, thank you, Otto")) {
            assertTrue(words, CorrectionRules.cancelOnly(words, names))
            assertEquals(words, null, target(words, listOf("Otto, never forget the thanks", "email Sam")))
            assertEquals(words, 0, target(words))
        }
        assertFalse(CorrectionRules.cancelOnly("cancel that, thank Sam instead", names))
        assertTrue(CorrectionRules.incompleteChange("no wait, thank you", names))
        for (words in listOf("Scratch that, email Alex instead, Otto", "Cancel that, email Alex instead, thanks")) {
            assertFalse(words, CorrectionRules.cancelOnly(words, names))
            assertEquals(words, 0, target(words, listOf("email Sam", "Otto, send thanks")))
        }
    }

    @Test fun aNameAfterAPauseIsAnAddressNotAJobMatch() {
        for (pause in listOf("no wait", "wait no")) {
            val cancel = "$pause, Otto, stop"
            assertTrue(CorrectionRules.cancelOnly(cancel, names))
            assertEquals(null, target(cancel, listOf("stop the timer", "email Sam")))
            val change = "$pause, Otto, email Alex instead"
            assertFalse(CorrectionRules.cancelOnly(change, names))
            assertEquals(0, target(change, listOf("email Sam", "Otto, set a timer")))
        }
    }

    @Test fun aChangeNeedsWordsButACancellationDoesNot() {
        for (pause in listOf("no wait", "wait no", "make it", "change it", "I meant", "not that")) {
            assertEquals(null, target("Otto, $pause"))
            assertTrue(CorrectionRules.incompleteChange("$pause, Otto, please", names))
        }
        assertFalse(CorrectionRules.incompleteChange("Otto, scratch that", names))
        assertFalse(CorrectionRules.incompleteChange("Otto, wait no, book a taxi", names))
    }

    @Test fun `the longest complete bot name before the marker applies to targeting and cancellation`() {
        val bots = listOf("Test", "Test Bot", "North Star")
        assertEquals(0, target("hey Test Bot, actually use Alex for the report", two, bots))
        assertTrue(CorrectionRules.cancelOnly("Okay, TEST BOT, cancel that", bots))
        assertEquals(null, target("North Star, scratch that", two, bots))
        assertFalse(CorrectionRules.cancelOnly("North, scratch that", bots))
        assertEquals(null, target("Star, cancel that", two, bots))
        assertFalse(CorrectionRules.cancelOnly("Test Bot, cancel that and start again", bots))
    }
}
