package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's own addressing rules (T-215), case by case. Their accuracy over the whole labelled
 *  set is [AddressingQualityTest]'s. */
class AddressingRulesTest {
    private val otto = CallBot("otto", "Otto")
    private val rose = CallBot("rose", "Rose")
    private val cook = CallBot("cook", "Cook")
    private val inc = CallBot("burooj-inc", "Burooj Inc")
    private val bots = listOf(otto, rose, cook, inc)

    private fun to(line: String, current: String = "otto") = AddressingRules.addressed(line, current, bots).botId

    @Test fun `a name that opens the line, then a comma, speaks to that bot`() = assertEquals("rose", to("Rose, what's for dinner"))

    @Test fun `without punctuation, a name followed by an ask still speaks to that bot`() =
        assertEquals("rose", to("rose what's for dinner"))

    @Test fun `a name that closes the line after a comma speaks to that bot`() = assertEquals("rose", to("What's for dinner, Rose?"))

    @Test fun `a greeting anywhere before the name speaks to that bot`() = assertEquals("cook", to("okay so hi Cook, I've got rice"))

    @Test fun `a possessive is only a mention`() = assertEquals(null, to("tell Rose's sister I'm late"))

    @Test fun `a name as the subject is only a mention`() = assertEquals(null, to("Rose is coming over tonight"))

    @Test fun `a name as an object is only a mention`() = assertEquals(null, to("remind me to call Rose at six"))

    @Test fun `a name that is also a verb is only a verb`() = assertEquals(null, to("cook the rice for ten minutes"))

    @Test fun `a name in a later sentence still counts`() = assertEquals("cook", to("Thanks Rose. Cook, what can I make?", current = "rose"))

    @Test fun `a two-word name is matched whole`() = assertEquals("burooj-inc", to("Burooj Inc, what's the plan"))

    @Test fun `a bot only mentioned after the bot spoken to doesn't take the call`() =
        assertEquals("otto", to("Otto, ask Rose what's for dinner"))

    @Test fun `a name set off by commas mid-sentence speaks to that bot`() =
        assertEquals("cook", to("can you, Cook, check the oven"))

    @Test fun `when a line calls to two bots, the last one called wins`() =
        assertEquals("cook", to("Otto, ask Rose to sit down, no sorry, Cook, can you put the kettle on"))

    @Test fun `the judge is asked only when another bot is named`() {
        assertTrue(AddressingRules.namesAnotherBot("tell Rose's sister I'm late", otto, bots))
        assertTrue(AddressingRules.namesAnotherBot("what's for dinner, rose", otto, bots))
        assertFalse(AddressingRules.namesAnotherBot("Otto, what time is it", otto, bots))
        assertFalse(AddressingRules.namesAnotherBot("what time is it", otto, bots))
        assertFalse("a name inside another word is not a name", AddressingRules.namesAnotherBot("the roses are out", otto, bots))
    }
}
