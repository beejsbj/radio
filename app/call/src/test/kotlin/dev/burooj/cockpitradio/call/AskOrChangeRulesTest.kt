package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone's rules for "an ask or a change, or just talk?" (T-226), which decide every live turn before it reaches
 * the live voice.
 *
 * The tables hold every line the reviews tried. Round 2's are Opus's realistic asks and casual lines (`opus`), Sonnet's
 * two (`sonnet`), and lines written here to fill them to 20 and 10. Round 3 adds every line both reviewers listed
 * (`opus r3`, `sonnet r3`): Opus's casual lines that began with a doing verb and asks the rules missed, Sonnet's 16
 * missed asks and 17 casual lines that started runs. The targets after round 3:
 * - a casual line starts a run without Burooj's yes only where the table says so, with the reason (4 of 36);
 * - an ask is taken for talk only where the table says so (4 of 43): a miss fails safe, the voice says nothing was passed.
 * These are the rules' rates on lines written to probe them, not rates measured on real speech.
 */
class AskOrChangeRulesTest {
    private val names = listOf("Otto", "Rose")
    private fun decide(line: String) = AskOrChangeRules.decide(line, names)

    private val asks = listOf(
        "Okay. Add milk to my list." to AskVerdict.Unsure, // opus; names no bot: asked first (r4)
        "Hey Otto, add milk" to AskVerdict.Ask, // opus
        "Otto add milk to the list" to AskVerdict.Ask, // opus
        "Make a note to buy milk" to AskVerdict.Unsure, // opus; names no bot: asked first (r4)
        "Remember to buy milk" to AskVerdict.Unsure, // opus; names no bot: asked first (r4)
        "I want to add milk" to AskVerdict.Unsure, // opus
        "Tell Otto to add milk" to AskVerdict.Ask, // opus
        "Check my email" to AskVerdict.Unsure, // opus; names no bot: asked first (r4)
        "I need to buy cat food" to AskVerdict.Unsure, // sonnet
        "tell Rose I'm late" to AskVerdict.Unsure, // sonnet
        "Add milk to my list" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Remind me to call mum at five" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Can you move the dentist to Thursday?" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Please book a table for two" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Text Sam that I'm running late" to AskVerdict.Unsure,
        "Put eggs on the shopping list" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Um, could you cancel my three o'clock" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Schedule a call with Priya tomorrow" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Send Sam a message saying I'm late" to AskVerdict.Unsure, // names no bot: asked first (r4)
        "Otto, don't forget the bins" to AskVerdict.Ask,
        "Get Otto to add milk" to AskVerdict.Ask, // opus r3
        "Have Otto add milk to the list" to AskVerdict.Ask, // opus r3
        "Let's add milk to the list" to AskVerdict.Unsure, // opus r3; names no bot: asked first (r4)
        "Milk on the list please" to AskVerdict.Talk, // opus r3: missed, no verb to go by
        "Let Rose know I'm late" to AskVerdict.Ask, // opus r3
        "Ping Sam" to AskVerdict.Unsure, // opus r3
        "Start a timer for ten minutes" to AskVerdict.Unsure, // opus r3; names no bot: asked first (r4)
        "We're out of milk, put it on the list" to AskVerdict.Unsure, // sonnet r3
        "I'm out of milk, add it to the list" to AskVerdict.Unsure, // sonnet r3
        "Let Sam know I'm running late" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "Turn off the living room lights" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "Can you see if the invoice came in?" to AskVerdict.Talk, // sonnet r3: missed ("see you" is a goodbye)
        "Make sure you remind me about the bins" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "Don't let me forget the bins" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "Could you maybe add milk" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "I'd like milk added to my list" to AskVerdict.Talk, // sonnet r3: missed, the verb comes last
        "Milk, eggs and bread, put those on the list" to AskVerdict.Unsure, // sonnet r3
        "Make a reservation for two" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "Get me a ticket for Friday" to AskVerdict.Talk, // sonnet r3: missed ("get me" is as often talk)
        "Call mum at five, remind me" to AskVerdict.Unsure, // sonnet r3
        "Mum's birthday is Friday, put it in the calendar" to AskVerdict.Unsure, // sonnet r3
        "Would it be possible to add milk?" to AskVerdict.Unsure, // sonnet r3; names no bot: asked first (r4)
        "What's the weather, and add milk to the list" to AskVerdict.Unsure, // sonnet r3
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
        "Cancel that" to AskVerdict.Unsure, // opus r3
        "Delete that, I didn't mean it" to AskVerdict.Unsure, // opus r3
        "Undo that" to AskVerdict.Unsure, // opus r3
        "Remind me why we're doing this" to AskVerdict.Unsure, // opus r3
        "Check it out" to AskVerdict.Unsure, // opus r3
        "Send my love to Rose" to AskVerdict.Unsure, // opus r3
        "Remember to breathe" to AskVerdict.Unsure, // opus r3: "remember to" asks; names no bot: asked first (r4)
        "Read the room" to AskVerdict.Talk, // opus r3
        "Change the subject" to AskVerdict.Talk, // opus r3
        "Cancel that." to AskVerdict.Unsure, // sonnet r3
        "No, cancel that, I meant tomorrow." to AskVerdict.Unsure, // sonnet r3
        "Undo that." to AskVerdict.Unsure, // sonnet r3
        "Remind me what we were saying." to AskVerdict.Unsure, // sonnet r3
        "Remind me, what's the weather?" to AskVerdict.Unsure, // sonnet r3
        "Move on, tell me about the weather." to AskVerdict.Talk, // sonnet r3
        "Put it this way, it was a disaster." to AskVerdict.Talk, // sonnet r3
        "Delete that last bit." to AskVerdict.Unsure, // sonnet r3
        "Schedule is packed this week." to AskVerdict.Talk, // sonnet r3
        "Archive of my life, honestly." to AskVerdict.Talk, // sonnet r3
        "Forward thinking, that's what I like." to AskVerdict.Talk, // sonnet r3
        "Edit: I meant Friday." to AskVerdict.Unsure, // sonnet r3
        "Move over, I'm driving." to AskVerdict.Talk, // sonnet r3
        "Remove the noise, it's loud here." to AskVerdict.Unsure, // sonnet r3: kept, the same words ask for real work; names no bot: asked first (r4)
        "Accept that it's gone, I guess." to AskVerdict.Unsure, // sonnet r3
        "Draft a limerick about cats." to AskVerdict.Unsure, // sonnet r3: kept, a job the bot can do; names no bot: asked first (r4)
        "Create a poem for my wife." to AskVerdict.Unsure, // sonnet r3: kept, a job the bot can do; names no bot: asked first (r4)
    )

    @Test fun `each realistic ask, and each casual line, is placed as the table says`() {
        for ((line, verdict) in asks + talk) assertEquals(line, verdict, decide(line))
    }

    @Test fun `the targets hold`() {
        val askVerdicts = asks.map { decide(it.first) }
        val talkVerdicts = talk.map { decide(it.first) }
        assertEquals(43, asks.size)
        assertEquals(36, talk.size)
        assertEquals("asks taken for talk: the four the table names", 4, askVerdicts.count { it == AskVerdict.Talk })
        assertEquals("asks that start their run: the seven that name a bot", 7, askVerdicts.count { it == AskVerdict.Ask })
        assertEquals("asks asked about before they go", 32, askVerdicts.count { it == AskVerdict.Unsure })
        assertEquals("casual lines that start a run without a yes: none, as none names a bot", 0, talkVerdicts.count { it == AskVerdict.Ask })
        assertEquals("casual lines asked about", 22, talkVerdicts.count { it == AskVerdict.Unsure })
    }

    // PR #45 round 3 (Opus N1, Sonnet): a verb whose only object is a pointer ("that", "it") may be about the talk
    // itself, and a question about the conversation ("remind me why") is never a job: the voice asks first.
    @Test fun `a verb whose object is only a pointer, or a question about the talk, is asked about, never passed on`() {
        for (line in listOf("cancel that", "undo it", "delete those", "put it on the list", "add that to my list",
            "remind me what you said", "remind me how this works", "book it", "check this")) {
            assertEquals(line, AskVerdict.Unsure, decide(line))
        }
    }

    private val asksAndChanges = listOf(
        "add buy cat food to my list",
        "please remind me to call mum at six",
        "can you move the dentist to thursday",
        "could you cancel tomorrow's run",
        "set a timer for ten minutes",
        "send Sam the address",
        "go ahead and book a table",
        "mark the oil change as done",
        "Sam, add milk",
        "it's late. add milk to the list",
    )

    // PR #45 round 4, the orchestrator's design call: only a line that names a bot starts its run.
    @Test fun `asks and changes that name a bot start their run`() {
        for (line in asksAndChanges.map { "Otto, $it" } + listOf("hey Otto add milk", "ask Rose to add milk",
            "get Otto to add milk", "have Otto add milk", "let Otto know I'm late", "it's late. Otto, add milk to the list")) {
            assertEquals(line, AskVerdict.Ask, decide(line))
        }
    }

    @Test fun `asks and changes that name no bot are asked about, like a line to someone in the room`() {
        val room = listOf(
            "Put the kettle on, would you?", "Send him in", "Move your bag, I need to sit", "Check the oven",
            "Add some salt to it", "Turn off the stove", "Set the table", "Start the car", "Clear the table",
            "Pay the bill", "Move the chair", "Send me the photo from last night", "Buy milk on the way home",
            "Don't forget to lock the door", "Cancel your plans, we're going out", "Buy yourself something nice",
            "Remind me to call your mum later", "tell Sam to add milk",
        )
        for (line in asksAndChanges + room) assertTrue(line, decide(line) != AskVerdict.Ask)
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

    // PR #45 round 3, B1 (Opus): the answer to "Want me to pass that to Otto?". A leading yes is a yes for the line asked
    // about, whatever follows; what follows is a line of its own, unless it only points back at that line.
    @Test fun `a leading yes is a yes, and what follows is a line of its own unless it points back`() {
        for ((answer, rest) in listOf(
            "yes" to "", "yes, send it" to "", "yes please" to "", "please do" to "", "yes please do" to "",
            "yeah, pass it on" to "", "yes, add it" to "", "yeah, put it on the list" to "", "go ahead" to "",
            "sure, Otto" to "", "yep, do it" to "", "okay, thanks" to "",
            "yes, and add eggs too" to "add eggs too", "yeah, also remind me to call mum" to "remind me to call mum",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Yes, rest), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    @Test fun `a leading no is a no`() {
        for ((answer, rest) in listOf(
            "no" to "", "nah" to "", "nope, never mind" to "", "never mind" to "", "don't" to "", "no thanks" to "",
            "no, but add eggs" to "add eggs",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.No, rest), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    // PR #45 round 4 (Sonnet's blocker, Opus 1): a yes counts only when nothing but politeness, the line asked about
    // again, or "and" and a new line follows it. Anything else takes it back or changes it, and passes nothing.
    @Test fun `a yes taken back or changed is changed, and passes nothing`() {
        for (answer in listOf(
            "yeah no", "yes, actually no", "sure, but wait", "ok wait no", "yes, but put it on Friday's list",
            "yes, send it to Rose", "yes, ask Rose to do it", "Okay so anyway, what were we saying",
            "why not just leave it", "do it later", "yes Rose", "yes, put it on Friday's list", "yes, but", "yes and",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Changed, ""), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    @Test fun `the bot's own name before or after the yes is still a yes`() {
        for (answer in listOf("Otto, yes", "yes Otto", "yes, send it to Otto", "yeah, pass it on to Otto")) {
            assertEquals(answer, AskOrChangeRules.Reply.Yes, AskOrChangeRules.confirmation(answer, "Otto").reply)
        }
    }

    @Test fun `the voice has asked the question only when its words end by asking to pass the line to that bot`() {
        for (said in listOf("Want me to pass that to Otto?", "Sure. Should I pass that on to Otto?", "Passing that to Otto, okay?")) {
            assertTrue(said, AskOrChangeRules.asksToPass(said, "Otto"))
        }
        for (said in listOf("What list?", "Want me to pass that to Otto? Or not.", "Want me to pass that to Rose?",
            "I'll pass that to Otto.", "Should I add it to the shopping list?")) {
            assertTrue(said, !AskOrChangeRules.asksToPass(said, "Otto"))
        }
    }

    @Test fun `anything else answers neither, and is a line of its own`() {
        for (answer in listOf("what's the weather", "add eggs", "hmm, let me think", "please add eggs", "")) {
            assertEquals(answer, AskOrChangeRules.Reply.Neither, AskOrChangeRules.confirmation(answer, "Otto").reply)
        }
    }
}
