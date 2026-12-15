package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone's rules for "an ask or a change, or just talk?" (T-226), which decide every live turn before it reaches
 * the live voice.
 *
 * The two tables are PR #45 round 2's: Opus's realistic asks and casual lines, the ones its review names (marked
 * `opus`), Sonnet's two (`sonnet`), and the rest written here to fill the table to 20 and 10. Targets, stated before
 * the rules were changed:
 * - an ask is never taken for talk (0 of 20), and at least 15 of 20 start their run at once;
 * - talk never starts a run without Burooj's yes (0 of 10 asks), and at least 6 of 10 pass with no question.
 */
class AskOrChangeRulesTest {
    private val names = listOf("Otto", "Rose")
    private fun decide(line: String) = AskOrChangeRules.decide(line, names)

    private val asks = listOf(
        "Okay. Add milk to my list." to AskVerdict.Ask, // opus
        "Hey Otto, add milk" to AskVerdict.Ask, // opus
        "Otto add milk to the list" to AskVerdict.Ask, // opus
        "Make a note to buy milk" to AskVerdict.Ask, // opus
        "Remember to buy milk" to AskVerdict.Ask, // opus
        "I want to add milk" to AskVerdict.Unsure, // opus
        "Tell Otto to add milk" to AskVerdict.Ask, // opus
        "Check my email" to AskVerdict.Ask, // opus
        "I need to buy cat food" to AskVerdict.Unsure, // sonnet
        "tell Rose I'm late" to AskVerdict.Unsure, // sonnet
        "Add milk to my list" to AskVerdict.Ask,
        "Remind me to call mum at five" to AskVerdict.Ask,
        "Can you move the dentist to Thursday?" to AskVerdict.Ask,
        "Please book a table for two" to AskVerdict.Ask,
        "Text Sam that I'm running late" to AskVerdict.Unsure,
        "Put eggs on the shopping list" to AskVerdict.Ask,
        "Um, could you cancel my three o'clock" to AskVerdict.Ask,
        "Schedule a call with Priya tomorrow" to AskVerdict.Ask,
        "Send Sam a message saying I'm late" to AskVerdict.Ask,
        "Otto, don't forget the bins" to AskVerdict.Ask,
    )

    private val talk = listOf(
        "Book was great." to AskVerdict.Talk, // opus
        "Change of plans, I'm heading home." to AskVerdict.Talk, // opus
        "Update: I'm home." to AskVerdict.Talk, // opus
        "Mark my words, it'll rain." to AskVerdict.Talk, // opus
        "Note to self, I'm tired" to AskVerdict.Unsure, // opus
        "Order came late again." to AskVerdict.Talk,
        "Pay day is Friday." to AskVerdict.Unsure,
        "Text from Sam, he's running late." to AskVerdict.Talk,
        "Set off a bit early today." to AskVerdict.Unsure,
        "Clear skies all day, nice." to AskVerdict.Unsure,
    )

    @Test fun `each realistic ask, and each casual line, is placed as the table says`() {
        for ((line, verdict) in asks + talk) assertEquals(line, verdict, decide(line))
    }

    @Test fun `the targets hold`() {
        val askVerdicts = asks.map { decide(it.first) }
        val talkVerdicts = talk.map { decide(it.first) }
        assertEquals("no ask is taken for talk", 0, askVerdicts.count { it == AskVerdict.Talk })
        assertTrue("at least 15 of 20 asks start their run at once", askVerdicts.count { it == AskVerdict.Ask } >= 15)
        assertEquals("no casual line starts a run without a yes", 0, talkVerdicts.count { it == AskVerdict.Ask })
        assertTrue("at least 6 of 10 casual lines pass with no question", talkVerdicts.count { it == AskVerdict.Talk } >= 6)
    }

    @Test fun `asks and changes`() {
        for (line in listOf(
            "add buy cat food to my list",
            "Otto, add milk to the list",
            "please remind me to call mum at six",
            "can you move the dentist to thursday",
            "could you cancel tomorrow's run",
            "set a timer for ten minutes",
            "send Rose the address",
            "go ahead and book it",
            "mark the oil change as done",
            "Sam, add milk",
            "it's late. add milk to the list",
        )) assertEquals(line, AskVerdict.Ask, decide(line))
    }

    @Test fun `talk, and questions the live voice answers with its own tools`() {
        for (line in listOf(
            "how's it going",
            "what's on my calendar today",
            "what time is it",
            "it's raining again",
            "I think the van needs oil",
            "can you believe this traffic",
            "check the weather for me",
            "look at my calendar",
            "tell me a story",
            "cat food, we're out",
            "okay",
            "",
        )) assertEquals(line, AskVerdict.Talk, decide(line))
    }
}
