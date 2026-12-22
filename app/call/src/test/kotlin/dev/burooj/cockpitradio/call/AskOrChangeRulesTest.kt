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
        "can you please move the dentist to thursday",
        "could you please cancel tomorrow's run",
        "set a timer for ten minutes",
        "send Sam the address",
        "go ahead and book a table",
        "mark the oil change as done",
        "it's late. add milk to the list",
    )

    @Test fun aBotNameCannotSupplyTheQuestionAboutBookingTimes() {
        val name = "Will Power"
        for (line in listOf("$name, maybe cancel a booking before departure",
                "$name, cancel a booking before departure", "$name, let's cancel a booking before departure")) {
            assertEquals(line, AskVerdict.Choice, AskOrChangeRules.decide(line, listOf(name), name))
        }
    }

    @Test fun comparisonStripsTheAddressButPreservesTheJob() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        val request = "log -3.50 for Sam-Jo"
        for (line in listOf("Otto — $request", "Hey, Otto,$request", "$request – Otto", "ask Otto to $request")) {
            assertEquals(line, key(request), key(line))
        }
        for (other in listOf("log +3.50 for Sam-Jo", "log -350 for Sam-Jo", "log -3.50 for Sam Jo",
            "log -3.50 for Otto", "log -3.50 for Sam-Jo and Otto")) {
            assertTrue(other, key(request) != key(other))
        }
    }

    @Test fun theSameAddressAfterAnOpeningPhraseStillBelongsToTheSameJob() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        for (lead in listOf("Please", "Well, please", "Okay", "Now", "I need you to", "Go ahead and", "Could you please")) {
            val request = "send my draft to Sam"
            val line = "$lead, Otto, $request"
            assertEquals(line, AskVerdict.Ask, decide(line))
            assertEquals(line, key("$lead $request"), key(line))
        }
        for (lead in listOf("Okay", "Well", "It's late", "Hi")) {
            val request = "log -3.50 for Sam-Jo"
            assertEquals(key(request), key("$lead. Otto, $request"))
        }
        val request = "log the -3.50 for Sam-Jo"
        for (address in listOf(", Otto, please", " — Otto thanks", " -- Otto, thanks")) {
            val line = request + address
            assertEquals(line, AskVerdict.Ask, decide(line))
            assertEquals(line, key(request), key(line))
            assertEquals(line, key("$request, please"), key(line))
            assertTrue(line, key("log the +3.50 for Sam-Jo, please") != key(line))
        }
        assertTrue(key("Send my draft to Otto, please") != key("Send my draft to Sam, please"))
        assertTrue(key("Add milk. Otto, send my draft") != key("Otto, send my draft"))
        assertTrue(key("Tell Sam to log -3.50") != key("Tell Pat to log -3.50"))
        assertTrue(key("Send Otto the address") != key("Send the address"))
    }

    @Test fun theParsedOpeningAppliesToMultiwordAndConfirmedRequestsToo() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        val requests = asksAndChanges.filter { '.' !in it } + listOf(
            "don't forget to send my draft to Sam", "don't let me forget my notes",
            "I need to buy groceries", "tell Sam to log -3.50", "can you cancel tomorrow's run",
            "ask Otto if the parcel arrived", "-3.50 for Sam",
        )
        for (request in requests) {
            for (lead in listOf("Otto, ", "Okay. Otto, ", "Please, Otto — ")) {
                val line = lead + request.replace('\'', '’')
                assertEquals(line, key(request), key(line))
            }
        }
        assertTrue(key("Otto, -3.50 for Sam") != key("Otto, +3.50 for Sam"))
        assertTrue(key("Otto, don't forget to send the draft") != key("Otto, send the draft"))
    }

    @Test fun anOpeningStopDoesNotChangeTheJobOrItsValues() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        val job = "log -3.50 for Sam-Jo"
        assertEquals(key("-3.50 for Sam-Jo"), key("Stop, -3.50 for Sam-Jo"))
        for (preface in listOf("Well", "Hi", "It's early", "It’s late", "Right, please", "Otto, well",
            "Hmm", "Hm", "Mm", "Hmmm", "Ah", "Erm", "Well, ummm", "Otto, hmm", "Hello", "Alright")) {
            assertEquals(preface, key(job), key("$preface, stop, Otto, $job"))
            assertEquals(preface, key(job), key("$preface…wait—Otto, $job"))
        }
        for (prefix in listOf("Wait, Otto, wait", "Wait, well, stop", "Wait…Otto—hold on a second",
            "Wait, Otto, hmm, wait, Otto, stop")) {
            assertEquals(prefix, key(job), key("$prefix, $job"))
        }
        for (prefix in listOf("Wait, Otto, wait", "Wait Otto wait", "Wait, hmm, Otto, wait", "Hold on, Otto, hold-on")) {
            assertEquals(prefix, key(job), key("$prefix $job"))
        }
        assertEquals("stop the timer", key("Wait, Otto, stop the timer"))
        assertEquals("stop the timer", key("Wait, stop the timer"))
        assertEquals(key(job), key("Stop, hmmm, Otto, $job"))
        assertEquals(key(job), key("Hmm, Otto, $job"))
        assertTrue(key("Send Pat a note. Stop, Otto, $job") != key(job))
        assertTrue(key("Hmm, stop, Otto, send Hmm to Pat") != key("send to Pat"))
        assertTrue(key("Hmm, stop, Otto, thank Sam") != key("Sam"))
        val retry = "Hmm, stop, Otto, $job"
        assertEquals(retry, InterruptionRules.withoutStop(retry, listOf("Otto")))
        for (pause in listOf(", ", "…", " — ", "–", "...", " - ")) {
            val prefix = "Okay${pause}stop${pause}Otto, "
            assertEquals(prefix, key(job), key(prefix + job))
            assertTrue(prefix, key(job) != key(prefix + "log +3.50 for Sam-Jo"))
        }
    }

    @Test fun pausesBetweenInstructionsDoNotChangeTheJobOrEraseData() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        val first = "Otto, send Sam.Jo@example.org -3.50 at 5:30"
        val second = "Add milk"
        for (pause in listOf("…", ".", "...", ":", ";", "!", "?", ",", " — ")) {
            assertEquals(pause, key("$first $second"), key("$first$pause$second"))
        }
        for (changed in listOf("Sam Jo@example.org", "Sam.Jo@exampleorg", "Sam.Jo@other.org")) {
            assertTrue(key(first) != key(first.replace("Sam.Jo@example.org", changed)))
        }
        assertTrue(key(first) != key(first.replace("3.50", "3 50")))
        assertTrue(key(first) != key(first.replace("5:30", "5 30")))
    }

    @Test fun writtenConjunctionsMatchSpokenOnesWithoutChangingAddressesOrAmounts() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        assertEquals(key("add milk and send my draft"), key("Otto, add milk&send my draft"))
        assertEquals(key("add milk plus send my draft"), key("Otto, add milk + send my draft"))
        assertTrue(key("log +3.50") != key("log plus 3.50"))
        for (address in listOf("a+b@example.org", "a&b@example.org")) {
            assertEquals("email $address", key("Otto, email $address"))
        }
        assertTrue(key("send to Sam and Lee") != key("send to Sam Lee"))
    }

    @Test fun pausesAroundThePayloadDoNotChangeItsIdentity() {
        fun key(line: String) = AskOrChangeRules.jobKey("Otto", line)
        val job = "send Sam-Jo -3.50 at 5:30"
        for (pause in listOf(", ", ".", ". ", " — ", " -- ", "; ", "?! ", ": ")) {
            for (ending in listOf("please", "Otto, please", "Otto. Thanks!", "please. Thanks.",
                "please, Otto", "thanks — Otto, please", "thank you, Otto", "uh, Otto")) {
                val line = "Okay${pause}Otto${pause}$job$pause$ending"
                assertEquals(line, key(job), key(line))
            }
        }
        assertTrue(key(job) != key("send Sam-Jo -3.50 at 530"))
        assertTrue(key("send to sam.jo@example.org") != key("send to samjo@example.org"))
    }

    @Test fun aTwoWordAddressCanOfferTheJobWithOrWithoutAPause() {
        val name = "Blue Finch"
        for (line in listOf("Blue Finch add milk", "Blue Finch, add milk", "Add milk, Blue Finch, please", "Add milk please, Blue Finch")) {
            assertEquals(line, AskVerdict.Unsure, AskOrChangeRules.decide(line, listOf(name), name))
            assertEquals(line, "add milk", AskOrChangeRules.jobKey(name, line))
        }
        assertEquals(AskVerdict.Unsure, AskOrChangeRules.decide("Blue Finch add milk", listOf("Blue", name), "Blue"))
        assertEquals(AskVerdict.Talk, AskOrChangeRules.decide("Blue Finch said add milk", listOf(name), name))
    }

    @Test fun aModalQuestionNeedsConfirmationEvenWhenAddressed() {
        for (line in listOf("Otto, can you move the dentist to thursday", "Otto, could you cancel tomorrow's run",
            "Otto, would you delete a draft?", "Otto, will you cancel my reservation", "can you ask Otto whether the parcel came",
            "can you move the dentist to thursday", "could you cancel tomorrow's run")) {
            assertEquals(line, AskVerdict.Unsure, decide(line))
        }
    }

    @Test fun aLaterAddresseeClearsTheEarlierBotName() {
        val words = listOf("Otto, wait — Sam, send the draft", "Otto, Sam, add milk",
            "Otto, Rose, send the draft", "Hey Otto, honey, turn off the stove",
            "Otto, sorry, Sam, cancel your plans, we're going out")
        assertEquals(emptyList<String>(), words.filter { decide(it) == AskVerdict.Ask })
        assertEquals(AskVerdict.Ask, decide("Otto, please, add milk"))
    }

    @Test fun eachClauseAfterYesCanWithdrawIt() {
        val answers = listOf("yes, and on second thought, cancel that", "yes and you know what, cancel it",
            "yes and Otto, add eggs, actually, wait")
        assertEquals(emptyList<String>(), answers.filter {
            AskOrChangeRules.confirmation(it, "Otto").reply != AskOrChangeRules.Reply.Changed
        })
    }

    // PR #45 round 4, the orchestrator's design call: only a line that names a bot starts its run.
    @Test fun `asks and changes that name a bot start their run`() {
        // One row has two sentences: "Otto, it's late. add milk…" names him in the first only, so it is asked about (round 5).
        for (line in asksAndChanges.filter { '.' !in it }.map { "Otto, $it" } + listOf("hey Otto add milk", "ask Rose to add milk",
            "get Otto to add milk", "have Otto add milk", "let Otto know I'm late", "it's late. Otto, add milk to the list")) {
            assertEquals(line, AskVerdict.Ask, decide(line))
        }
        assertEquals(AskVerdict.Ask, decide("Otto, send the draft as soon as possible"))
        assertEquals(AskVerdict.Choice, decide("Otto, send the draft as soon as possible after Legal clears it"))
        assertEquals(AskVerdict.Unsure, decide("Otto, it's late. add milk to the list"))
    }

    @Test fun `asks and changes that name no bot are asked about, like a line to someone in the room`() {
        val room = listOf(
            "Sam, add milk", "Put the kettle on, would you?", "Send him in", "Move your bag, I need to sit", "Check the oven",
            "Add some salt to it", "Turn off the stove", "Set the table", "Start the car", "Clear the table",
            "Pay the bill", "Move the chair", "Send me the photo from last night", "Buy milk on the way home",
            "Don't forget to lock the door", "Cancel your plans, we're going out", "Buy yourself something nice",
            "Remind me to call your mum later", "tell Sam to add milk",
        )
        for (line in asksAndChanges + room) assertTrue(line, decide(line) != AskVerdict.Ask)
    }

    // PR #45 round 5 (Opus B2, Sonnet 2): the bot is named in the sentence that asks, not anywhere in the turn.
    @Test fun `an ask names its bot in its own sentence, or is asked about`() {
        for (line in listOf(
            "Otto, hang on. Cancel your plans, we're going out.", "Otto, one sec. Sam, set the table.",
            "Okay Otto. Put the kettle on, would you?", "Otto, how are you? Send him in.", "Hey Otto. Turn off the stove.",
            "Otto is coming over. Put the kettle on", "Hey Otto, how are you? Honey, turn off the stove",
        )) assertEquals(line, AskVerdict.Unsure, decide(line))
        for (line in listOf("add cat food, Otto", "add cat food to my list, Otto, please", "Ask Otto if the invoice came in",
            "can you please ask Otto whether the parcel came")) {
            assertEquals(line, AskVerdict.Ask, decide(line))
        }
        assertEquals(AskVerdict.Mixed, decide("add cat food, get me a ticket, Otto, please"))
        assertEquals("a person asked about is talk", AskVerdict.Talk, decide("ask Sam if he's free"))
        // Codex, round 5: a lookup of what only the bot can read is never the live voice's.
        for (line in listOf("check today's email", "find my email about the calendar")) assertEquals(line, AskVerdict.Unsure, decide(line))
        assertEquals(AskVerdict.Ask, decide("Otto, check today's email"))
    }

    // Codex, round 5: the addressing rules may leave a turn with Otto that names Rose ("please Rose, …"). Only the name
    // of the bot the turn is with makes an ask its run.
    @Test fun `only the name of the bot the turn is with starts its run`() {
        assertEquals(AskVerdict.Unsure, AskOrChangeRules.decide("please Rose, add milk to my list", names, to = "Otto"))
        assertEquals(AskVerdict.Unsure, AskOrChangeRules.decide("add milk to my list, Rose", names, to = "Otto"))
        assertEquals(AskVerdict.Ask, AskOrChangeRules.decide("please Rose, add milk to my list", names, to = "Rose"))
        assertEquals(AskVerdict.Ask, AskOrChangeRules.decide("Otto, add milk to my list", names, to = "Otto"))
    }

    @Test fun anExtraSentenceCannotHideInsideANamedAsk() {
        for (ending in listOf(".Cancel my appointment.", ". I have a condition.", ". Otto, add eggs.")) {
            assertEquals(ending, AskVerdict.Mixed, decide("Otto, add milk$ending"))
            assertEquals(ending, AskVerdict.Mixed, decide("${ending.drop(1)} Otto, add milk."))
        }
        for (lead in listOf("Okay. Get me a ticket.", "It’s late, get me a ticket.", "I have a condition.")) {
            assertEquals(lead, AskVerdict.Mixed, decide("$lead Otto, add milk"))
        }
        for (words in listOf("Otto, remind me at 5:30 to email Pat@example.com", "Otto, add 1.5 cups of rice.")) {
            assertEquals(words, AskVerdict.Ask, decide(words))
        }
    }

    @Test fun aLookupCannotBorrowAnotherSentencesRecipient() {
        for (tools in listOf(emptySet(), setOf("calendar", "todays_plan"))) {
            for (lookup in listOf("Check my calendar", "Check my plan", "Show me my calendar",
                "Pull up my plan", "What's on my calendar today?")) {
                assertEquals(AskVerdict.Talk, AskOrChangeRules.decide(lookup, names, "Otto", tools))
                assertEquals(AskVerdict.Mixed, AskOrChangeRules.decide("Otto, add milk. $lookup", names, "Otto", tools))
            }
        }
        assertEquals(AskVerdict.Ask, decide("Otto, add milk and eggs"))
        assertEquals(AskVerdict.Mixed, decide("Otto, add milk and buy eggs"))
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
            // Round 5: "then" alone, politeness after "and", and the line again after "and" are the yes and nothing new.
            "okay then" to "", "yes, and thanks" to "", "go ahead and add it" to "", "yes, and put it on the list" to "",
            "yes, and Otto, add eggs" to "Otto, add eggs",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Yes, rest), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    @Test fun questioningAnAnswerCannotAuthorizeEitherPartOfTheLine() {
        for (answer in listOf("Do it?", "Send it?", "Yes?", "Otto, yes?!", "Yes？", "Yes؟", "¿Yes?",
            "Yes? And Otto, add eggs", "No, but Otto, send the draft?")) {
            assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Changed, ""),
                AskOrChangeRules.confirmation(answer, "Otto"))
            assertEquals(answer, JudgeAnswer.YesOrNo.Unclear, YesOrNoRules.judge(answer))
        }
    }

    @Test fun `a leading no is a no`() {
        for ((answer, rest) in listOf(
            "no" to "", "nah" to "", "nope, never mind" to "", "never mind" to "", "don't" to "", "no thanks" to "",
            "no, but add eggs" to "add eggs",
            // Codex P1, round 5: a negated verb is the no, not a new line.
            "Don't delete my notes" to "", "No, do not cancel my appointment" to "", "no, don't add it, Otto" to "",
            "not now, Otto" to "", "Do not, please, delete my notes, Otto." to "",
            "Don't, delete my notes, Otto." to "", "No, do not, Otto, delete my notes." to "",
            "No, please, delete my notes, Otto." to "", "No, but don't, delete my notes, Otto." to "",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.No, rest), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    // PR #45 round 4 (Sonnet's blocker, Opus 1): a yes counts only when nothing but politeness, the line asked about
    // again, or "and" and a new line follows it. Anything else takes it back or changes it, and passes nothing.
    @Test fun `a yes taken back or changed is changed, and passes nothing`() {
        for (answer in listOf(
            "yeah no", "yes, actually no", "sure, but wait", "ok wait no", "yes, but put it on Friday's list",
            "yes, send it to Rose", "yes, ask Rose to do it", "Okay so anyway, what were we saying",
            "Yes, put it on the shopping list.", "Yes, send it to her.", "Yes, add it to my list.",
            "why not just leave it", "do it later", "yes Rose", "yes, put it on Friday's list", "yes, but", "yes and",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Changed, ""), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    // PR #45 round 5 (both re-checks): what follows "and" or "then" after a yes passes as a new line only when it is
    // one. A retraction there takes the yes back, as it does with no joiner.
    @Test fun `a yes followed by and or then and a retraction is changed, and passes nothing`() {
        for (answer in listOf(
            "yes and no", "Yeah. And no, wait.", "yes, and then forget it", "yes and actually no", "yes, and never mind",
            "okay then, never mind", "sure, and actually don't", "ok, then forget it", "yeah, and wait, no",
            "okay, and hold on", "sure, then again maybe not", "sure, and scratch that", "yes, and don't",
            "okay, and no, don't", "yes and don't", "yes, then wait", "yes plus no", "go ahead and don't", "yes and stop",
            "yes, and cancel that", "yes, no wait", "yes. Never mind.", "yes, and add it to Rose's list",
            "yes, and how's the weather", "yes, and add eggs but never send the draft", "yes and add eggs but wait",
            "yes and add eggs. I changed my mind.", "yes and you know what, cancel it", "yes and remind me why",
            "yes and add eggs, scratch the draft", "yes and add eggs instead", "yes and add eggs or hold the draft",
        )) assertEquals(answer, AskOrChangeRules.Confirmation(AskOrChangeRules.Reply.Changed, ""), AskOrChangeRules.confirmation(answer, "Otto"))
    }

    @Test fun `the bot's own name before or after the yes is still a yes`() {
        for (answer in listOf("Otto, yes", "yes Otto", "yes, send it to Otto", "yeah, pass it on to Otto")) {
            assertEquals(answer, AskOrChangeRules.Reply.Yes, AskOrChangeRules.confirmation(answer, "Otto").reply)
        }
    }

    // Codex on #45: a bot's name of two words ("Burooj Inc", which the wake phrases allow) is matched whole, in order.
    @Test fun `a named answer needs both words of the bot name in order`() {
        assertEquals(AskOrChangeRules.Reply.Yes, AskOrChangeRules.confirmation("yes", "Burooj Inc").reply)
        assertEquals(AskOrChangeRules.Reply.Yes, AskOrChangeRules.confirmation("Burooj Inc, yes.", "Burooj Inc").reply)
        for (wrong in listOf("Burooj, yes", "Inc Burooj, yes", "Burooj Inc, yes, actually no")) {
            assertTrue(wrong, AskOrChangeRules.confirmation(wrong, "Burooj Inc").reply != AskOrChangeRules.Reply.Yes)
        }
    }

    @Test fun `anything else answers neither, and is a line of its own`() {
        for (answer in listOf("what's the weather", "add eggs", "hmm, let me think", "please add eggs", "")) {
            assertEquals(answer, AskOrChangeRules.Reply.Neither, AskOrChangeRules.confirmation(answer, "Otto").reply)
        }
    }
}
