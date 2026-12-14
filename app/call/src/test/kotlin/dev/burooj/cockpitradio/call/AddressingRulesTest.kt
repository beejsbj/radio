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

    // T-255, items 1-5 (the PR #25 re-checks).

    @Test fun `1 a name inside a comma list is only a mention`() {
        assertEquals(null, to("Lunch with Ben, Rose, at noon"))
        assertEquals(null, to("Invite Ben, Rose, and Sam to the party"))
        assertEquals("cook", to("can you, Cook, check the oven")) // a comma-set name followed by an ask still calls
    }

    @Test fun `2 a relation word near the name, not right before it, is still talk about someone`() {
        assertEquals(null, to("Lunch with a friend of mine, Rose, tomorrow"))
        assertEquals(null, to("Rose, my wife, is out"))
        assertEquals(null, to("Rose, the neighbour's daughter, brought the parcel"))
        assertEquals("rose", to("Rose, what's for dinner")) // a name opening with an ask is not an apposition
    }

    @Test fun `3 a greeting straight before the name wins over a word about it`() {
        assertEquals("rose", to("Hey Rose said Otto is late"))
        assertEquals(null, to("Hey, Rose said she'd be late")) // a pause after the greeting keeps it talk
    }

    @Test fun `4 a name, then a question with no comma, calls`() {
        assertEquals("rose", to("Rose is it going to rain"))
        assertEquals("cook", to("Cook is there any rice left"))
        assertEquals("rose", to("hi Rose is there bread"))
        assertEquals("rose", to("Rose will you call my mum"))
        assertEquals(null, to("Rose is coming over tonight"))
    }

    @Test fun `5 a relation word that opens the line is someone else called, and the bot after it is called`() {
        assertEquals("rose", to("Dad, Rose, what's for dinner"))
        assertEquals(null, to("My dad, Rose, is cooking tonight"))
    }

    // T-255, round 2 (PR #41 reviews, and the statement lines).

    @Test fun `a name then does or isn't is a statement about it, not a question`() {
        assertEquals(null, to("Rose does the cooking on Sundays"))
        assertEquals(null, to("Rose isn't there tonight"))
    }

    @Test fun `a greeting counts only when it opens the line`() {
        assertEquals(null, to("I said hi Rose is here"))
        assertEquals("rose", to("hi Rose is it raining"))
        assertEquals("rose", to("okay so hey Rose said Otto is late")) // fillers may come before it
    }

    @Test fun `a name then 'is there' is a question only with something asked after it`() {
        assertEquals(null, to("Rose is there already, she got in at six"))
        assertEquals(null, to("Cook is there on Thursdays"))
        assertEquals("rose", to("Rose is there any bread left"))
        assertEquals("cook", to("Cook is there enough flour for the cake"))
    }

    @Test fun `a possessive is not a relation word`() {
        assertEquals("rose", to("Rose, my wife's late, can you check the bus"))
    }

    // T-255, round 3 (the round-2 re-checks).

    @Test fun `a name then 'is the' is a miss, not a switch, because a statement and a question look alike`() {
        assertEquals(null, to("Rose is the best cook I know")) // a statement about Rose: must stay
        assertEquals(null, to("Rose is the dog fed yet")) // a question for Rose: missed on purpose, he says the name again
        assertEquals("rose", to("Rose, is the dog fed yet")) // with the comma it is a call
    }

    @Test fun `a name then 'is there' with no, or a lot, is a statement`() {
        assertEquals(null, to("Rose is there no matter what"))
        assertEquals(null, to("Rose is there a lot"))
        assertEquals(null, to("Cook is there a bit on Fridays"))
        assertEquals("rose", to("Rose is there a bus on Sundays")) // still a question
    }
}
