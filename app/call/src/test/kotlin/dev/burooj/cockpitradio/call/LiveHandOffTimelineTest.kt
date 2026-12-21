package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-226: hand-offs from live mode, as timelines (seam 1).
 *
 * In a live call the live voice chats, and the call engine decides when there is work: before a turn reaches the
 * live voice, the phone's rules say whether it is an ask, talk, or unsure, and the turn goes with a silent note of
 * that. An ask starts exactly one run of the bot, from the engine (ADR 0002), through a hand-off target (today a bot);
 * when unsure, the phone reads a question. Progress reaches the live voice silently. The phone reads the
 * result once the run has finished. A free-form reply can still make an unsupported claim.
 */
class LiveHandOffTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val finch = CallBot("finch", "Blue Finch")

    /** The judge chain off (the default): the phone's rules answer everything. */
    private fun call(cues: Boolean = true, locked: Boolean = true) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(chain = null)
        burooj.handsFree = true
        at(0) {
            CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = cues, gateQuietMs = 30_000),
                roster = listOf(otto, rose), startedLocked = locked)
        }
        ticks(untilMs = 90_000)
    }

    private fun CallTimeline.handOffs(): List<Timed<CallAction.StartHandOff>> =
        actions.mapNotNull { t -> (t.value as? CallAction.StartHandOff)?.let { Timed(t.at, it) } }

    private fun CallTimeline.completedAt(): Long =
        events.filterIsInstance<CallEvent.Run>().single { it.event is RunEvent.TurnCompleted }.at

    private fun CallTimeline.cues(): List<Timed<Cue>> =
        actions.mapNotNull { t -> (t.value as? CallAction.PlayCue)?.let { Timed(t.at, it.cue) } }

    @Test
    fun `an ask starts exactly one bot run, from the engine`() {
        val call = call()
        call.liveVoice.answers("Sure, Otto will add it.")
        call.backend.answers("otto", "Added buy cat food to your list.")
        call.liveVoice.answers("Done: cat food is on your list.")
        call.burooj.says("Otto, add buy cat food to my list", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        val handOff = call.handOffs().single()
        assertEquals(otto, handOff.value.bot)
        assertEquals("Otto, add buy cat food to my list", handOff.value.text)
        assertEquals("one run, and it is the hand-off the engine started",
            listOf(ReceivedTurn(handOff.at, "otto", "Otto, add buy cat food to my list", TurnKind.HandOff)), call.backend.received)
        assertEquals("the live voice still heard the turn", listOf("Otto, add buy cat food to my list"), call.liveVoice.received.map { it.second })
    }

    @Test
    fun `small talk starts no run`() {
        val call = call()
        call.liveVoice.answers("Pretty good, thanks.")
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 15_000)

        assertTrue(call.handOffs().isEmpty())
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `the phone gets the reading only after the run has finished`() {
        val call = call()
        call.liveVoice.answers("Otto's on it.")
        call.backend.answers("otto", "Moved the dentist to Thursday at 3.", afterMs = 4_000, tools = listOf("calendar_update"))
        call.liveVoice.answers("Unrelated provider wording.")
        call.burooj.says("Otto, move the dentist to thursday", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        val finished = call.completedAt()
        val report = call.actions.single { (it.value as? CallAction.PassContextToLiveVoice)?.spoken == true }
        assertTrue((report.value as CallAction.PassContextToLiveVoice).pendingResult?.verifiedResult == true)
        val (spokenAt, said, _) = call.liveVoice.contexts.single { it.third }
        assertTrue("the phone got the reading at the run's end ($spokenAt ms), not before ($finished ms)", spokenAt >= finished)
        assertEquals("Otto says: Moved the dentist to Thursday at 3.", said)
        val reading = call.events.filterIsInstance<CallEvent.LiveVoice>()
            .single { (it.event as? LiveVoiceEvent.Said)?.text == said }
        assertEquals(spokenAt + call.liveVoice.firstAudioMs + said.length * call.liveVoice.msPerChar, reading.at)
        assertTrue("no \"done\" cue before the run finished", call.cues().none { it.value == Cue.Done && it.at < finished })
        assertEquals("the bot's result is in the transcript under its name",
            listOf("Moved the dentist to Thursday at 3."), call.transcript.filter { it.speaker == Speaker.Bot("otto") }.map { it.text })
    }

    @Test
    fun `progress reaches the live voice silently, with no cue over it`() {
        val call = call(cues = true)
        call.liveVoice.answers("Otto's on it.")
        call.backend.answers("otto", "Moved it.", afterMs = 4_000, tools = listOf("calendar_update"))
        call.liveVoice.answers("Done, it's Thursday.")
        call.burooj.says("Otto, move the dentist to thursday", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        val finished = call.completedAt()
        val silent = call.liveVoice.contexts.filter { !it.third }
        assertTrue("progress was passed on before the end: $silent", silent.isNotEmpty() && silent.all { it.first < finished })
        assertEquals(listOf("Otto is working."), silent.map { it.second })
        assertTrue("no \"working\" over the live voice", call.cues().none { it.value == Cue.Working })
    }

    @Test
    fun `a provider claim without a run has no bot attribution or done cue`() {
        // The judge hears small talk; the live voice claims the job anyway.
        val call = call()
        call.liveVoice.answers("Done! I've added cat food to your list.")
        call.burooj.says("cat food, we're out", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertTrue("no run", call.handOffs().isEmpty() && call.backend.received.isEmpty())
        assertTrue("no result given to the live voice", call.liveVoice.contexts.none { it.third })
        assertTrue("no \"done\" cue", call.cues().none { it.value == Cue.Done })
        assertTrue("nothing in the transcript under a bot's name", call.transcript.none { it.speaker is Speaker.Bot })
        assertEquals("its words are only its own line", listOf(Speaker.Burooj, Speaker.Hermes), call.transcript.map { it.speaker })
    }

    @Test
    fun `a turn handed off before live mode is lost is sent once, not also as a direct turn`() {
        // PR #45 round 2 (Opus 6): the fallback skips a turn whose run is under way.
        val call = call()
        call.liveVoice.refuses(LiveRefusal.Credit)
        call.backend.answers("otto", "Added milk.")
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertEquals("one run: the hand-off", listOf(TurnKind.HandOff), call.backend.received.map { it.kind })
        assertEquals("its result, in the bot's own voice", listOf("Added milk."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `talk that the live voice can't keep is sent to the bot at the fallback, once`() {
        val call = call()
        call.liveVoice.refuses(LiveRefusal.Credit)
        call.backend.answers("otto", "Pretty good.")
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertEquals(listOf(TurnKind.Voice), call.backend.received.map { it.kind })
        assertTrue(call.handOffs().isEmpty())
    }

    @Test
    fun `live mode lost while the bot works, so the result is spoken in the bot's own voice`() {
        val call = call()
        call.liveVoice.answers("Otto will add it.")
        call.backend.answers("otto", "Added milk.", afterMs = 6_000)
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)
        call.at(5_000) { CallEvent.Credit(it, liveAvailable = false) }

        call.run(untilMs = 25_000)

        assertEquals(listOf(TurnKind.HandOff), call.backend.received.map { it.kind })
        assertEquals(listOf("Added milk."), call.speaker.spoken.map { it.text })
        assertTrue(call.actions.map { it.value }.filterIsInstance<CallAction.Speak>().single().verifiedResult)
        assertEquals("am_michael", call.speaker.spoken.single().voice)
        assertTrue(call.liveVoice.contexts.none { it.third })
    }

    @Test
    fun `a hand-off that needs an approval asks it aloud once the live voice is quiet, and the yes goes to the card`() {
        // The ticket's "with the approval spoken if one is needed", on #35's spoken cards (T-218).
        val call = call(locked = false)
        call.liveVoice.answers("Sure, I'm passing that to Otto.")
        call.liveVoice.answers("Done: cat food is on your list.")
        call.backend.ignores("otto") // the run's events are scripted below
        call.burooj.says("Otto, add buy cat food to my list", fromMs = 1_000, toMs = 2_500)
        val run = "call-1-handoff-1"
        call.at(4_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", run)) }
        call.at(4_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        call.burooj.says("yes", fromMs = 12_000, toMs = 12_400)
        call.at(16_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Added buy cat food.", complete = true, seq = 2)) }
        call.at(16_020) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success", verifiedResultSeq = 2)) }

        call.run(untilMs = 30_000)

        val quietAt = call.events.filterIsInstance<CallEvent.LiveVoice>()
            .first { (it.event as? LiveVoiceEvent.Speaking)?.started == false }.at
        val card = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue("the card waited for the live voice: read at ${card.at}, quiet at $quietAt", card.at >= quietAt)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertEquals("the yes went to the card, not to the live voice or a bot",
            listOf("Otto, add buy cat food to my list"), call.liveVoice.received.map { it.second })
        assertEquals(1, call.backend.received.size)
        // Only the finished run supplies a reading.
        val relay = call.actions.single { (it.value as? CallAction.PassContextToLiveVoice)?.spoken == true }
        assertTrue(relay.at >= 16_020)
        val action = relay.value as CallAction.PassContextToLiveVoice
        assertEquals("Otto says: Added buy cat food.", action.pendingResult?.reading)
        assertEquals(action.pendingResult?.reading, action.text)
    }

    // PR #45 round 2 (Opus 1, blocking): the engine decides before the turn reaches the live voice, and tells it.

    private fun CallTimeline.questionFor(line: String) =
        actions.map { it.value }.filterIsInstance<CallAction.SendToLiveVoice>().first { it.text == line }.route.question

    private fun CallTimeline.noticeFor(line: String) =
        actions.map { it.value }.filterIsInstance<CallAction.SendToLiveVoice>().first { it.text == line }.route.notice

    private fun CallTimeline.noteFor(line: String): String? =
        liveVoice.received.indexOfFirst { it.second == line }.let { liveVoice.notes.getOrNull(it) }

    @Test
    fun `the live voice hears an attempt, not dispatch, before it answers the turn`() {
        // Opus's probe: speech-to-text split the filler off, and the old rules read only "okay".
        val call = call()
        call.liveVoice.answers("I'm passing that to Otto.")
        call.backend.answers("otto", "Added milk.", afterMs = 5_000)
        call.burooj.says("okay. Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        val handOff = call.handOffs().single()
        val (sentAt, _) = call.liveVoice.received.single()
        assertTrue("the app requested the send before the Live turn", handOff.at <= sentAt)
        val note = call.noteFor("okay. Otto, add milk to the list")!!
        assertTrue(note, note.startsWith("The app is trying to pass this line of Burooj's to Otto as a job"))
        assertTrue(note, "only the phone" in note.lowercase() && "tells you when" !in note)
    }

    @Test
    fun `talk goes with a note that nothing was passed on`() {
        val call = call()
        call.liveVoice.answers("Glad to hear it.")
        call.burooj.says("book was great", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertTrue("Opus's false hit starts no run", call.handOffs().isEmpty() && call.backend.received.isEmpty())
        assertTrue(call.noteFor("book was great")!!.startsWith("The app has passed nothing from this line"))
    }

    @Test
    fun `when unsure the live voice asks, and Burooj's yes makes the engine start the run`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Okay, Otto's on it.")
        call.backend.answers("otto", "Added cat food to your list.", afterMs = 4_000)
        call.liveVoice.answers("Otto added cat food to your list.")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("yes", fromMs = 8_000, toMs = 8_400)

        call.run(untilMs = 30_000)

        assertEquals("Want me to pass that to Otto?", call.questionFor("I need to buy cat food"))
        assertEquals(null, call.noteFor("I need to buy cat food"))
        val handOff = call.handOffs().single()
        assertEquals("the run is of the line he was asked about", "I need to buy cat food", handOff.value.text)
        assertTrue("started on his yes, not before", handOff.at >= 8_400)
        assertEquals("Trying Otto.", call.noticeFor("yes"))
        assertEquals(null, call.noteFor("yes"))
        assertEquals(listOf(TurnKind.HandOff), call.backend.received.map { it.kind })
    }

    @Test
    fun `when unsure, a no or anything else starts no run`() {
        for (answer in listOf("no", "never mind, how's the traffic")) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay.")
            call.liveVoice.answers("Yes what?")
            call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
            call.burooj.says(answer, fromMs = 8_000, toMs = 8_400)
            call.burooj.says("yes", fromMs = 14_000, toMs = 14_400)

            call.run(untilMs = 30_000)

            assertTrue(answer, call.handOffs().isEmpty() && call.backend.received.isEmpty())
            assertTrue("a yes after the moment has passed is only a yes", call.noteFor("yes")!!.startsWith("The app has passed nothing"))
        }
    }

    @Test
    fun `a line the live voice was asking about starts nothing when the call ends`() {
        // Sonnet K10, Opus 6: at hang-up, only a yes would have started it.
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.at(8_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 20_000)

        assertTrue(call.handOffs().isEmpty() && call.backend.received.isEmpty())
    }

    @Test
    fun `a quiet turn, likely a cue's echo, is never taken for work`() {
        // Sonnet K9, Opus 6: words heard only while a cue played.
        val call = call()
        call.liveVoice.answers("Hm?")
        // Heard only while a cue played, and short enough to be its echo (MAX_ECHO_WORDS): not Burooj's own speech.
        call.at(1_000) { CallEvent.CueSounding(it, true, "Working.") }
        call.at(1_900) { CallEvent.CueSounding(it, false, "Working.") }
        call.burooj.stretch("add milk to list", 1_100, 1_800).forEach { (t, make) -> call.at(t, make) }

        call.run(untilMs = 30_000)

        assertTrue("the echo reached the live voice: ${call.liveVoice.received}",
            call.liveVoice.received.any { it.second == "add milk to list" })
        assertTrue("and started no run", call.handOffs().isEmpty() && call.backend.received.isEmpty())
        assertTrue(call.noteFor("add milk to list")!!.startsWith("The app has passed nothing"))
    }

    @Test fun onlyAnExplicitlyNamedUnavailableReadOffersAHandOff() {
        for ((topic, tool) in listOf("calendar" to "calendar", "plan" to "todays_plan")) {
            for (enabled in listOf(true, false)) for (named in listOf(true, false)) {
                val call = CallTimeline(CallEngine("reads"))
                call.judge = FallbackJudge(chain = null)
                call.at(0) {
                    CallEvent.CallStarted(it, otto, CallMode.Live,
                        liveReadTools = if (enabled) setOf(tool) else emptySet())
                }
                val line = (if (named) "Otto, " else "") + "check my $topic"
                val offer = named && !enabled
                call.liveVoice.answers(if (offer) "Want me to pass that to Otto?" else "Checking.")
                call.pressAndSay(line, 500)
                call.run(7_000)
                assertEquals("$line enabled=$enabled", offer, call.questionFor(line) != null)
                assertTrue(call.backend.received.isEmpty())
                if (offer) {
                    call.pressAndSay("yes", 8_000)
                    call.run(12_000)
                    assertEquals(listOf(line), call.backend.received.map { it.text })
                }
            }
        }
    }

    @Test fun aNamedAskCannotCarryAnUnconfirmedSecondRequest() {
        for (words in listOf(
            "Otto, add milk. Cancel my appointment.", "Otto, add milk… Cancel my appointment.",
            "Otto, add milk…Cancel my appointment.",
            "Get me a ticket for Friday. Otto, add milk.", "Otto, add milk. Get me a ticket for Friday.",
            "Otto, add milk, get me a ticket for Friday", "Otto, add milk and get me a ticket for Friday",
            "Otto, add milk then get me a ticket for Friday",
            "Otto, add milk plus send my draft to Sam", "Otto, add milk — get me a ticket for Friday",
            "Otto, add milk also send my draft", "Otto, add milk - get me a ticket for Friday",
            "Otto, add milk & send my draft",
            "I’d like milk added to my list. Otto, check my email.",
            "Otto, add milk. There's a condition.",
            "Otto, add milk. Otto, add eggs.",
            "Cancel my appointment. Otto, add milk.",
            "Otto, add milk. Otto, check my calendar.",
            "Otto, add milk. Check my calendar.",
            "Otto, add milk. Check my plan.",
            "Otto, add milk. Show me my calendar.",
            "Pull up my plan. Otto, add milk.",
            "Check my plan. Otto, add milk.",
            "Otto, add milk, then cancel my appointment.",
        )) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.pressAndSay(words, 500)
            call.run(7_000)
            assertEquals(words, emptyList<String>(), call.backend.received.map { it.text })
            assertTrue(words, call.questionFor(words) != null)
            call.pressAndSay("yes", 8_000)
            call.run(12_000)
            assertEquals(words, listOf(words), call.handOffs().map { it.value.text })
            assertEquals(words, listOf(words), call.backend.received.map { it.text })
            for (loss in listOf(2_100L, 2_800L)) {
                val lost = pushToTalkCall()
                lost.pressAndSay(words, 500)
                lost.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                lost.run(7_000)
                assertTrue(words, lost.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
                assertTrue("$words / $loss", lost.backend.received.isEmpty() && lost.handOffs().isEmpty())
            }
        }
    }

    @Test fun losingLiveNeverGivesABotPermissionForAnUnconfirmedRequest() {
        for (words in listOf("check my calendar", "Otto, check my calendar", "check my plan",
            "Otto, check my plan", "Show me my calendar", "Pull up my plan",
            "Cancel my appointment", "Otto, cancel that", "Otto, add milk… Cancel my appointment.")) {
            for (failure in listOf("refused", "timeout", "recognizing")) {
                val call = pushToTalkCall()
                when (failure) {
                    "refused" -> call.liveVoice.refuses()
                    "timeout" -> call.liveVoice.ignores()
                    else -> call.at(2_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                }
                call.pressAndSay(words, 500)
                call.run(18_000)
                assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
                assertEquals("$words / $failure", emptyList<String>(), call.backend.received.map { it.text })
                assertTrue(call.handOffs().isEmpty())
            }
        }
    }

    private val compound = "Otto, add milk. Cancel my appointment."
    private val namedPrompt = "Say the name before yes. Want me to pass that to Otto?"

    private fun enrolledOffer(
        request: String = compound,
        prompt: String = namedPrompt,
        answer: String = "Otto, yes",
        start: Long = 9_000,
        recipient: CallBot = otto,
        interrupt: CallTimeline.() -> Unit = {},
    ) = CallTimeline(CallEngine("offer")).apply {
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, recipient, CallMode.Live, CallSettings(handsFree = true, cues = false),
            roster = listOf(recipient, rose), ownVoice = true, startedLocked = true, protectDirect = true) }
        liveVoice.answers(prompt)
        liveVoice.answers("Okay.")
        backend.ignores(recipient.id)
        burooj.says(request, 1_000, 2_000)
        interrupt()
        burooj.says(answer, start, start + 600)
        ticks(untilMs = 42_000)
        run(start + 4_000)
    }

    @Test fun anUnnamedListRequestNeedsTheNamedAnswerBeforeDispatch() {
        val request = "add buy cat food to my list"
        val yes = enrolledOffer(request)
        assertEquals(namedPrompt, yes.questionFor(request))
        assertEquals(listOf(request), yes.handOffs().map { it.value.text })
        assertTrue(yes.handOffs().single().at > 9_600)
        for (answer in listOf("yes", "no", "Otto, no", "Otto, yes, wait no")) {
            assertTrue(answer, enrolledOffer(request, answer = answer).backend.received.isEmpty())
        }
    }

    @Test fun enrolledHandsFreeTellsTheCallerHowToConfirmWithTheJudgeOff() {
        val call = enrolledOffer()
        assertEquals(namedPrompt, call.questionFor(compound))
        assertTrue(call.events.filterIsInstance<CallEvent.LiveVoice>().any {
            it.event == LiveVoiceEvent.Speaking(false) && it.at < 9_000
        })
        assertEquals(listOf(compound), call.handOffs().map { it.value.text })
        assertEquals(listOf(otto.id to compound), call.backend.received.map { it.botId to it.text })
        assertTrue(call.handOffs().single().at > 9_600 && call.backend.cardAnswers.isEmpty())
    }

    @Test fun theNamedAnswerDoesNotNeedRecognizerPunctuation() {
        val call = enrolledOffer(answer = "otto yes")
        assertEquals(listOf(compound), call.backend.received.map { it.text })
        assertTrue(enrolledOffer(answer = "otto yes and cancel the taxi").backend.received.isEmpty())
        assertTrue(enrolledOffer(answer = "Otto, yes") {
            at(7_500) { CallEvent.Roster(it, listOf(otto, CallBot("other", "Otto"))) }
        }.backend.received.isEmpty())
    }

    @Test fun enrolledHandsFreeDoesNotTreatARoomYesAsPermission() {
        val old = enrolledOffer(prompt = "Want me to pass that to Otto?", answer = "yes")
        assertTrue(old.backend.received.isEmpty())
        assertTrue(old.noteFor("yes").orEmpty(), "repeat the full request" in old.noteFor("yes").orEmpty())
        for (words in listOf("yes", "Otto, yes, actually no", "Rose, yes")) {
            assertTrue(words, enrolledOffer(answer = words).backend.received.isEmpty())
        }
    }

    @Test fun aTwoWordAddressInEitherPositionNeedsConfirmationInTalk() {
        val prompt = "Want me to pass that to Blue Finch?"
        val valid = listOf("yes", "Blue Finch, yes")
        for (request in listOf("Blue Finch, add eggs", "add eggs, Blue Finch")) {
            for (answer in valid + listOf("yes, Blue Finch", "yes Blue Finch")) {
                val call = pushToTalkCall(recipient = finch)
                call.liveVoice.answers(prompt)
                call.pressAndSay(request, 500)
                call.run(5_500)
                assertEquals(request, prompt, call.questionFor(request))
                assertTrue(request, call.handOffs().isEmpty() && call.backend.received.isEmpty())
                call.pressAndSay(answer, 6_000)
                call.run(12_000)
                val expected = if (answer in valid) listOf(finch.id to request) else emptyList()
                assertEquals(answer, expected, call.handOffs().map { it.value.bot.id to it.value.text })
                assertEquals(answer, expected, call.backend.received.map { it.botId to it.text })
            }
        }
    }

    @Test fun enrolledHandsFreeNeedsTheWholeTwoWordNameBeforeYes() {
        val prompt = "Say the name before yes. Want me to pass that to Blue Finch?"
        val valid = listOf("Blue Finch, yes", "Blue Finch yes")
        for (answer in valid + listOf("Blue, yes", "yes", "yes, Blue Finch", "yes Blue Finch")) {
            val call = enrolledOffer("add eggs", prompt, answer, recipient = finch)
            assertEquals(answer, prompt, call.questionFor("add eggs"))
            val expected = if (answer in valid) listOf(finch.id to "add eggs") else emptyList()
            assertEquals(answer, expected, call.handOffs().map { it.value.bot.id to it.value.text })
            assertEquals(answer, expected, call.backend.received.map { it.botId to it.text })
        }
    }

    @Test fun enrolledHandsFreeNeedsAFreshAnswerFromTheCaller() {
        assertTrue(enrolledOffer(start = 5_000).backend.received.isEmpty())
        assertTrue(enrolledOffer(start = 36_000).backend.received.isEmpty())
        assertTrue(enrolledOffer { burooj.someoneElseSays("Otto, yes", 7_500, 8_000) }.backend.received.isEmpty())
        assertTrue(enrolledOffer { at(7_500) { CallEvent.Roster(it, listOf(rose)) } }.backend.received.isEmpty())
        assertTrue(enrolledOffer { at(9_300) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) } }
            .backend.received.isEmpty())
    }

    @Test fun anUnplacedAsideCannotReachTheProviderWhileABotWorks() = asideDuringWork(false)
    @Test fun finishingDuringAdmissionCannotReleaseAnAside() = asideDuringWork(true)

    private fun roomAndCard(
        card: RunEvent, reply: String, voice: OwnVoice?, locked: Boolean = false, fallback: Boolean = false,
        setup: CallTimeline.() -> Unit = {},
    ) = CallTimeline(CallEngine("room")).apply {
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
            roster = listOf(otto), ownVoice = true, startedLocked = locked, protectDirect = true) }
        backend.answers("otto", "One route.", afterMs = 30_000)
        liveVoice.answers("Checking.")
        burooj.says("Otto, check my route options", 1_000, 2_000)
        at(5_500) { CallEvent.Run(it, card) }
        if (voice != null) {
            val words = if (voice == OwnVoice.Unjudged) "" else "Is the parcel here?"
            burooj.stretch(words, 10_000, 10_800, voice = voice).forEach { (time, event) -> at(time, event) }
        }
        if (fallback) at(11_700) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        setup()
        burooj.says(reply, 12_500, 13_100)
        burooj.says("Radio, that felt off", 17_000, 17_700)
        // T-394 keeps the spoken mark pending until the spotter's window closes.
        val marked = 17_700 + FeltOff.SPOT_LAG_MS + 1
        burooj.says(if (card is RunEvent.ApprovalRequested) "yes" else "route B", marked + 500, marked + 1_300)
        ticks(untilMs = 23_000)
        run(marked)
        assertEquals(1, handOffs().size)
        assertTrue(speaker.spoken.first().at in 5_500L until 10_000)
    }

    private fun CallTimeline.checkPrivateAnswer(reply: String, fresh: CallAction) {
        assertEquals(emptyList<CallAction>(), backend.cardAnswers)
        assertEquals(1, backend.received.size)
        assertEquals(1, liveVoice.received.size)
        assertTrue(transcript.none { it.text == reply || it.text == "Is the parcel here?" })
        assertTrue(actions.none { it.at >= 12_500 && it.value is CallAction.AskJudge })
        val mark = actions.single { it.value is CallAction.MarkFeltOff }
        assertTrue(reply !in mark.value.toString())
        val readings = speaker.spoken.filter { it.text == speaker.spoken.first().text }
        assertEquals(2, readings.size)
        assertTrue(readings.last().at > 13_100)
        run(23_000)
        assertEquals(listOf(fresh), backend.cardAnswers)
    }

    @Test fun aYesToSomeoneElseCannotApproveAnOpenCard() {
        roomAndCard(approval, "yes", OwnVoice.SomeoneElse)
            .checkPrivateAnswer("yes", CallAction.AnswerApproval("otto", "a_1", true))
    }

    @Test fun closingTheCardWhileTheCallerAnswersTheRoomKeepsTheReplyPrivate() {
        val aside = "fixture porch is over there"
        val call = roomAndCard(RunEvent.QuestionAsked("otto", "q", "Which route?"), aside, OwnVoice.SomeoneElse) {
            at(12_900) { CallEvent.Run(it, RunEvent.CardClosed("otto", "q")) }
        }
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(1, call.speaker.spoken.size)
        assertTrue(call.actions.none { aside in it.value.toString() })
    }

    @Test fun aRoomAnswerCannotBecomeFreeTextOnACardEvenAfterFallback() {
        val aside = "fixture porch is over there"
        for (fallback in listOf(false, true)) {
            roomAndCard(RunEvent.QuestionAsked("otto", "q", "Which route?"), aside, OwnVoice.SomeoneElse, fallback = fallback)
                .checkPrivateAnswer(aside, CallAction.AnswerQuestion("otto", "q", "route B"))
        }
    }

    @Test fun speechTheVoiceCheckCannotPlaceAlsoBreaksConsentWithoutWords() {
        roomAndCard(approval, "yes", OwnVoice.Unjudged)
            .checkPrivateAnswer("yes", CallAction.AnswerApproval("otto", "a_1", true))
    }

    @Test fun anUninterruptedApprovalStillNeedsAnUnlockedStart() {
        val open = roomAndCard(approval, "yes", null)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", true)), open.backend.cardAnswers)
        val locked = roomAndCard(approval, "yes", OwnVoice.SomeoneElse, locked = true)
        locked.run(23_000)
        assertTrue(locked.backend.cardAnswers.isEmpty())
        assertTrue(locked.speaker.spoken.single().text.contains("on the phone"))
    }

    private fun asideDuringWork(finishDuringAdmission: Boolean) {
        val first = "Otto, check my route options"
        val aside = "fixture porch is over there"
        val call = CallTimeline(CallEngine("busy")).apply {
            judge = FallbackJudge(null)
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
                roster = listOf(otto), ownVoice = true, startedLocked = true, protectDirect = true) }
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript == aside) 2_000L else null }
            backend.answers("otto", "One route.", afterMs = if (finishDuringAdmission) 4_100 else 16_000)
            liveVoice.answers("Checking.")
            liveVoice.answers("Okay.")
            burooj.says(first, 1_000, 2_000)
            burooj.says(aside, 5_000, 5_800)
            if (!finishDuringAdmission) {
                burooj.someoneElseSays("fixture parcel", 7_000, 7_800)
                burooj.says("actually, include the other option too", 9_000, 10_000)
            }
            ticks(untilMs = 30_000)
            run(28_000)
        }
        val asked = call.actions.single { ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == aside }
        val answered = call.events.filterIsInstance<CallEvent.JudgeAnswered>().single {
            it.questionId == (asked.value as CallAction.AskJudge).questionId
        }
        val done = call.events.filterIsInstance<CallEvent.Run>().single { it.event is RunEvent.TurnCompleted }
        assertEquals(finishDuringAdmission, done.at in asked.at until answered.at)
        assertEquals(listOf(first), call.handOffs().map { it.value.text })
        assertEquals(listOf(first), call.liveVoice.received.map { it.second })
        assertEquals(1, call.transcript.count { it.text == "One route." })
        assertTrue(call.actions.none { it.value !is CallAction.AskJudge && "fixture" in it.value.toString() })
    }

    @Test fun cueEchoCannotReachABotOnRefusalOrTimeout() {
        for (silence in listOf(true, false)) {
            val call = call()
            if (silence) call.liveVoice.ignores() else call.liveVoice.refuses(LiveRefusal.Network)
            call.at(1_000) { CallEvent.CueSounding(it, true, "Working.") }
            call.at(1_900) { CallEvent.CueSounding(it, false, "Working.") }
            call.burooj.stretch("add milk to list", 1_100, 1_800).forEach { (t, make) -> call.at(t, make) }
            call.run(22_000)
            assertTrue(call.noteFor("add milk to list")!!.startsWith("The app has passed nothing"))
            assertEquals(1, call.actions.count { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertTrue("silence=$silence", call.backend.received.isEmpty())
            assertTrue(call.handOffs().isEmpty())
        }
    }

    @Test fun onlyAnAudibleInterruptionDisarmsThePassQuestion() {
        for (spoken in listOf(false, true)) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            if (spoken) call.liveVoice.answers("Would you like me to repeat that?") else call.liveVoice.ignores()
            call.liveVoice.answers("Okay.")
            call.burooj.says("Cancel my appointment", 1_000, 2_000)
            call.at(8_000) { CallEvent.CueSounding(it, true, "Working.") }
            call.at(8_900) { CallEvent.CueSounding(it, false, "Working.") }
            call.burooj.stretch("yes", 8_100, 8_800).forEach { (t, make) -> call.at(t, make) }
            call.burooj.says("yes please", 14_000, 14_600)
            call.run(18_000)
            assertTrue(call.liveVoice.received.any { it.second == "yes" })
            val expected = if (spoken) emptyList() else listOf("Cancel my appointment")
            assertEquals(expected, call.handOffs().map { it.value.text })
            assertEquals(expected, call.backend.received.map { it.text })
            assertTrue(call.handOffs().all { it.at >= 14_600 })
        }
    }

    @Test fun aCardWaitsForTheAddressingVerdictAndTheWholeLiveQuestion() {
        val line = "I need to buy cat food"
        val call = CallTimeline(CallEngine("overlap")).apply {
            judge = FallbackJudge(Judge { q ->
                when (q) {
                    is JudgeQuestion.Addressed -> JudgeAnswer.Addressed(null, toABot = true)
                    is JudgeQuestion.YesOrNo -> YesOrNoRules.judge(q.transcript)
                    is JudgeQuestion.Interruption -> JudgeAnswer.Interruption.PlaysOn
                    else -> error("unexpected question $q")
                }
            })
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed) 2_000L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
                roster = listOf(otto, rose), ownVoice = true, startedLocked = false, protectDirect = true) }
            liveVoice.answers("Want me to pass that to Otto?")
            liveVoice.msPerChar = 90
            burooj.says(line, 1_000, 2_000)
            at(3_800) { CallEvent.Run(it, approval) }
            // After the Live question, before the new reading can have played out.
            burooj.says("yes", 8_400, 8_800)
            ticks(untilMs = 16_000)
            run(15_000)
        }
        val request = call.actions.first { it.value is CallAction.AskJudge }
        val admitted = call.liveVoice.received.first { it.second == line }.first
        assertTrue(3_800L in request.at until admitted)
        val quiet = call.events.filterIsInstance<CallEvent.LiveVoice>().first { it.event == LiveVoiceEvent.Speaking(false) }
        assertTrue(quiet.at < 8_400)
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.handOffs().isEmpty())
        assertTrue(call.speaker.spoken.first { "Yes or no?" in it.text }.at >= quiet.at)
    }

    @Test fun closingAnInterveningCardCannotRestoreAnOlderPassQuestion() {
        val call = pushToTalkCall(locked = false)
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Please ask again.")
        call.pressAndSay("Cancel my appointment", 500)
        call.at(7_000) { CallEvent.Run(it, approval) }
        call.at(13_000) { CallEvent.Run(it, RunEvent.CardClosed("otto", "a_1")) }
        call.pressAndSay("yes", 15_000)
        call.run(22_000)
        assertTrue(call.speaker.spoken.single().text.contains("Yes or no?"))
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.backend.received.isEmpty())
    }

    @Test fun yesAfterAnotherBotsResultNeedsAFreshReadingOfTheApproval() {
        for (loss in listOf(null, 8_500L, 3_900L)) checkCardAfterRelay(loss)
    }

    @Test fun firstAskRecognizedAfterLiveLossCannotLeaveAnotherBotsCardArmed() {
        checkCardAfterRelay(2_100L)
    }

    @Test fun aDifferentReplyAlsoDisarmsAnOpenApprovalInADirectCall() {
        checkCardAfterRelay(null, direct = true)
    }

    private fun checkCardAfterRelay(loss: Long?, direct: Boolean = false) {
        val call = pushToTalkCall(locked = false, mode = if (direct) CallMode.Direct else CallMode.Live)
        call.liveVoice.answers("Checking.")
        call.liveVoice.answers("Hello.")
        call.liveVoice.answers("Two invoices. Want the dates?")
        call.backend.answers("otto", "Two invoices. Want the dates?", afterMs = 7_000)
        call.backend.answers("rose", "Hello.")
        call.pressAndSay("Otto, check my email", 500)
        call.pressAndSay("Rose, hello", 4_000)
        call.at(8_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("rose", "save", "save the list")) }
        if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.pressAndSay("yes", 16_000)
        call.run(23_000)
        val first = call.speaker.spoken.first { "Rose" in it.text && "Yes or no?" in it.text }
        val jobs = if (direct) emptyList() else listOf("Otto, check my email")
        assertEquals("loss at $loss", jobs, call.handOffs().map { it.value.text })
        val relayAt = if (direct || loss != null) call.speaker.spoken.single { "Two invoices" in it.text }.at
            else call.liveVoice.contexts.single { it.third }.first
        assertTrue(relayAt in first.at until 16_000)
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(2, call.speaker.spoken.count { it.text == first.text })
        call.pressAndSay("yes", 24_000)
        call.run(32_000)
        assertEquals(listOf(CallAction.AnswerApproval("rose", "save", true)), call.backend.cardAnswers)
    }

    // A failed run and an accepted job with a missing stream are different (T-356).

    @Test
    fun `a failed run with unknown effects warns before a repeat`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.fails("otto")
        call.liveVoice.answers("Please check before repeating it.")
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        val told = call.liveVoice.contexts.filter { it.third }.map { it.second }
        assertEquals(listOf("I can't confirm whether Otto finished that job. Please check before repeating it."), told)
        assertTrue(call.liveVoice.contexts.none { "says:" in it.second })
    }

    @Test
    fun `an accepted job with no stream warns once without claiming success or failure`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.ignores("otto")
        call.liveVoice.answers("Please check before repeating it.")
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 2_000 + CallEngine.TURN_START_TIMEOUT_MS + 5_000)

        val told = call.liveVoice.contexts.filter { it.third }
        assertEquals(listOf("I can't confirm whether Otto finished that job. Please check before repeating it."), told.map { it.second })
        assertTrue("only once the run's time was up", told.single().first >= 2_000 + CallEngine.TURN_START_TIMEOUT_MS)
    }

    @Test
    fun `a failed run whose word live mode lost before saying it is told in direct mode`() {
        // Opus 5: the voice never gave the warning, then live mode was lost, and Burooj heard nothing of it.
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.fails("otto", afterMs = 3_000)
        call.liveVoice.ignores() // the warning is never said
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 30_000)

        assertTrue("live mode was lost", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertTrue(call.speaker.spoken.single().text.contains("check before repeating"))
        assertTrue(call.actions.none { it.value is CallAction.NoAnswer })
    }

    // Codex and CodeRabbit, round 5: two results live mode lost before saying them are said one after the other, each
    // in the transcript once.
    @Test
    fun `two results live mode lost before saying them are each said whole, and each is in the transcript once`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.liveVoice.answers("That one too.")
        call.liveVoice.ignores() // neither result is ever said
        call.liveVoice.ignores()
        call.backend.answers("otto", "Added milk.", afterMs = 2_000)
        call.backend.answers("otto", "Added eggs.", afterMs = 2_000)
        call.burooj.says("Otto, add milk to the list", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Otto, add eggs to the list", fromMs = 3_000, toMs = 4_000)

        call.run(untilMs = 40_000)

        assertTrue("live mode was lost", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertEquals(listOf("Added milk.", "Added eggs."), call.speaker.spoken.map { it.text })
        assertTrue("neither cut the other", call.events.none { it is CallEvent.Playback && it.state == PlaybackState.Stopped })
        for (result in listOf("Added milk.", "Added eggs.")) {
            assertEquals(result, 1, call.actions.count { (it.value as? CallAction.AppendTranscript)?.line?.text == result })
        }
    }

    @Test fun stoppingTheFirstRecoveredResultHoldsTheSecondEvenAfterBothRunsFinished() = recoveredResults()

    @Test fun deletingARecoveredResultBeforeTheSwitchPreventsANewReading() = withdrawSecond(9_500)
    @Test fun deletingARecoveredResultDuringPlaybackPreventsANewReading() = withdrawSecond(10_500)
    @Test fun deletingARecoveredResultDuringTheStopHoldPreventsANewReading() = withdrawSecond(13_000)

    private fun withdrawSecond(at: Long) =
        recoveredResults(at, RunEvent.MessageDeleted("otto", "m_2"), expectSecond = false)

    @Test fun unrelatedDeletionsLeaveTheRecoveredResultAlone() {
        recoveredResults(10_500, RunEvent.MessageDeleted("rose", "m_2"))
        recoveredResults(13_000, RunEvent.MessageDeleted("otto", "m_1"))
    }

    private fun recoveredResults(
        deletedAt: Long = 0, deletion: RunEvent.MessageDeleted? = null, expectSecond: Boolean = true,
    ) {
        val call = call()
        val first = "The long route follows the river to the old station, and crosses the bridge by the park."
        call.liveVoice.answers("Checking.")
        call.liveVoice.answers("That too.")
        repeat(2) { call.liveVoice.ignores() }
        // Finish both runs after the second acknowledgement and before the connection drops.
        // Otherwise the scripted voice consumes that acknowledgement as the first job's result.
        call.backend.answers("otto", first, afterMs = 4_300)
        call.backend.answers("otto", "No mail.", afterMs = 1_500)
        call.burooj.says("Otto, check the route", 1_000, 2_000)
        call.burooj.says("Otto, check my email", 4_000, 5_000)
        call.at(10_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.burooj.says("stop", 11_000, 11_600)
        if (deletion != null) call.at(deletedAt) { CallEvent.Run(it, deletion) }
        call.run(32_000)

        val completed = call.events.filterIsInstance<CallEvent.Run>().filter { it.event is RunEvent.TurnCompleted }
        assertEquals(2, completed.count { it.at < 10_000 })
        assertEquals(2, call.liveVoice.contexts.count { it.third && it.first < 10_000 })
        assertEquals(listOf("Checking.", "That too."), call.transcript.filter { it.speaker == Speaker.Hermes }.map { it.text })
        val expected = if (expectSecond) listOf(first, "No mail.") else listOf(first)
        assertEquals("deletion at $deletedAt", expected, call.speaker.spoken.map { it.text })
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.Speak)?.text })
        val cut = call.actions.single { it.value == CallAction.StopPlayback() }.at
        if (expectSecond) assertEquals(cut + StopHold.HOLD_MS + call.speaker.firstAudioMs, call.speaker.spoken.last().at)
        // The original transcript action preceded the deletion.
        assertEquals(1, call.transcript.count { it.text == "No mail." })
        assertEquals(2, call.backend.received.size)
    }

    @Test fun aYesAfterASpokenResultCannotAuthorizeAnOlderCancellation() {
        val call = call()
        val check = "Otto, check my email"
        call.liveVoice.answers("Checking.")
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Two invoices. Want the dates?")
        call.liveVoice.answers("Please ask again.")
        call.backend.answers("otto", "Two invoices. Want the dates?", afterMs = 9_000)
        call.burooj.says(check, 1_000, 2_000)
        call.burooj.says("Cancel my appointment", 5_000, 6_000)
        call.burooj.says("yes", 16_000, 16_400)
        call.run(26_000)

        assertEquals(listOf("Checking.", "Want me to pass that to Otto?", "Otto says: Two invoices. Want the dates?"),
            call.transcript.filter { it.speaker == Speaker.Hermes && it.at < 16_000 }.map { it.text })
        assertEquals(listOf(check), call.backend.received.map { it.text })
        assertTrue(call.noteFor("yes").orEmpty().contains("NOT passed"))
    }

    @Test fun aDifferentQuestionCannotArmTheLocalOffer() {
        for (said in listOf("Sure. Should I pass that on to Otto?", "Passing that to Otto, okay?",
            "Should I hold off on passing that to Otto?", "Should I not pass that to Otto?",
            "Don't pass that to Otto, okay?", "What list?", "Want me to pass that to Otto? Or not.", "Want me to pass that to Rose?",
            "I'll pass that to Otto.", "Should I add it to the shopping list?",
            // Round 5: not a yes-or-no question about this line.
            "What should I pass to Otto?", "Want me to pass that to Otto, or just note it myself?",
            "Should I pass that to Rose instead, or wait for Otto?", "Shall I pass anything else to Otto?")) {
            val call = call()
            call.liveVoice.answers(said)
            call.liveVoice.answers("Nothing sent.")
            call.burooj.says("Cancel my appointment", 1_000, 2_000)
            call.burooj.says("yes", 8_000, 8_400)
            call.run(18_000)
            assertTrue(said, call.backend.received.isEmpty())
            assertTrue(said, call.noteFor("yes").orEmpty().contains("NOT passed"))
        }
    }

    @Test fun theNextInstructionReachesTheBotWithItsOriginalTimeRecipientAndQuantity() {
        val initial = "I need to buy cat food"
        for ((answer, job) in listOf("No, but " to "Otto, remind me at 5:30 to email Pat@example.com",
            "Yes, and " to "Otto, add 1.5 cups of rice.")) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay.")
            call.backend.answers("otto", "First done.")
            call.backend.answers("otto", "Second done.")
            call.burooj.says(initial, 1_000, 2_000)
            call.burooj.says(answer + job, 8_000, 9_000)
            call.run(20_000)
            val expected = if (answer.startsWith("Yes")) listOf(initial, job) else listOf(job)
            assertEquals(expected, call.backend.received.map { it.text })
        }
    }

    // Only a yes that leaves the job unchanged passes the original words.
    @Test fun anInstructionInTheAnswerCannotDisappearFromAShoppingRequest() {
        val job = "I need to buy cat food"
        for (answer in listOf("Yeah, put it on the list", "yes, send it", "yes, add it", "go ahead and add it",
            "Yes, and put it on the list", "Yes, put it on the list, and Otto, add eggs too", "Yes.")) {
            for (loss in listOf(null, 7_600L, 8_000L)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.liveVoice.ignores()
                call.pressAndSay(job, 500)
                call.pressAndSay(answer, 6_000)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(18_000)
                assertEquals("Want me to pass that to Otto?", call.questionFor(job))
                // A yes still being recognized when Live drops cannot arm an expired offer.
                val expected = if (answer == "Yes." && loss != 7_600L) listOf(job) else emptyList()
                assertEquals("$answer / $loss", expected, call.backend.received.map { it.text })
                assertEquals("$answer / $loss", expected, call.handOffs().map { it.value.text })
                if (loss == null && expected.isEmpty()) {
                    val note = call.noteFor(answer).orEmpty()
                    assertTrue(answer, "NOT passed" in note && "one complete request" in note)
                }
            }
        }
    }

    @Test
    fun `a natural yes passes the line he was asked about, not the answer`() {
        for (answer in listOf("yes please do", "please do", "yeah, pass it on", "okay then")) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay, Otto's on it.")
            call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
            call.burooj.says(answer, fromMs = 8_000, toMs = 8_600)

            call.run(untilMs = 30_000)

            assertEquals(answer, listOf("I need to buy cat food"), call.handOffs().map { it.value.text })
            assertEquals(answer, "Trying Otto.", call.noticeFor(answer))
            assertEquals(answer, null, call.noteFor(answer))
            assertEquals(answer, null, call.questionFor(answer))
        }
    }

    @Test fun anAcknowledgementCannotAuthorizeACancellation() {
        for (answer in listOf("Hmm, okay", "Oh, okay", "Otto, uh, OK.", "Well, okay", "Hmm. Okay, thanks.")) {
            cancellationOffer(answer, emptyList())
        }
    }

    @Test fun aPlainYesStillAuthorizesACancellation() {
        for (answer in listOf("Yes.", "Okay", "Um, yes")) cancellationOffer(answer, listOf("Cancel my appointment"))
    }

    private fun cancellationOffer(answer: String, expected: List<String>) {
        val job = "Cancel my appointment"
        val call = pushToTalkCall()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.ignores()
        call.pressAndSay(job, 500)
        call.pressAndSay(answer, 6_000)
        call.at(8_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.run(18_000)
        assertEquals("Want me to pass that to Otto?", call.questionFor(job))
        assertEquals(answer, expected, call.handOffs().map { it.value.text })
        assertEquals(answer, expected, call.backend.received.map { it.text })
    }

    @Test fun aYesWhileOttoWorksDistinguishesARepeatFromAWaitingJob() {
        val first = "Otto, add milk to my list"
        for (prefix in listOf("", "Stop, Otto, ", "Well, stop, Otto, ", "Hmm, stop, Otto, ",
            "Wait, wait, Otto, ", "Wait, Otto, wait, ")) for (item in listOf("milk", "eggs")) {
            val call = pushToTalkCall()
            val second = "${prefix}add $item to my list"
            call.backend.answers("otto", "Milk added.", afterMs = 18_000)
            call.liveVoice.answers("Checking.")
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Done!")
            call.pressAndSay(first, 500)
            call.pressAndSay(second, 5_000)
            call.pressAndSay("yes", 10_000)
            call.run(18_000)
            assertEquals(listOf(first), call.backend.received.map { it.text })
            val repeated = item == "milk"
            val notice = if (repeated) "Nothing sent again. Please check the earlier request with Otto."
                else "Queued on this phone for Otto. Ending the call discards waiting jobs."
            assertEquals(item, notice, call.noticeFor("yes"))
            assertEquals(null, call.noteFor("yes"))
            assertTrue(call.transcript.any { it.text == notice } && call.transcript.none { it.text == "Done!" })
            call.run(26_000)
            assertEquals(if (repeated) listOf(first) else listOf(first, second), call.backend.received.map { it.text })
        }
    }

    @Test
    fun `a yes with a new ask that names the bot after it passes both, the new one once the first is done`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Okay, both to Otto.")
        call.backend.answers("otto", "Added cat food.", afterMs = 4_000)
        call.backend.answers("otto", "Added eggs.", afterMs = 2_000)
        call.liveVoice.answers("Otto added cat food.")
        call.liveVoice.answers("Otto added eggs.")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("yes, and Otto, add eggs too", fromMs = 8_000, toMs = 9_000)

        call.run(untilMs = 40_000)

        val handOffs = call.handOffs()
        assertEquals(listOf("I need to buy cat food", "Otto, add eggs too"), handOffs.map { it.value.text })
        val firstDone = call.events.filterIsInstance<CallEvent.Run>().first { it.event is RunEvent.TurnCompleted }.at
        assertTrue("the second waits for the first, not to interrupt it", handOffs[1].at >= firstDone)
        assertTrue(call.noteFor("yes, and Otto, add eggs too")!!.contains("as a second job"))
    }

    @Test
    fun `an answer that isn't a yes tells the voice outright that the earlier line was not passed`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Take your time.")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("hmm, let me think", fromMs = 8_000, toMs = 8_600)

        call.run(untilMs = 30_000)

        assertTrue(call.handOffs().isEmpty())
        assertTrue(call.noteFor("hmm, let me think")!!.startsWith("Burooj didn't say yes: the app has NOT passed his earlier line"))
    }

    // N3 (Opus) and Sonnet 4: the gateway's busy-input mode is interrupt, so a hand-off sent while the bot still works
    // on the one before would cut that one short. The second waits for the first's run to end.
    @Test
    fun `two asks in a row - the second is passed once the first's run is done, and each result is told in order`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.liveVoice.answers("That too, once Otto's done.")
        call.backend.answers("otto", "Added milk.", afterMs = 9_000)
        call.backend.answers("otto", "Added eggs.", afterMs = 2_000)
        call.liveVoice.answers("Otto added milk.")
        call.liveVoice.answers("Otto added eggs.")
        call.burooj.says("Otto, add milk to my list", fromMs = 1_000, toMs = 2_000)
        // After the voice's "Passing that to Otto." has ended, while Otto still works on the milk.
        call.burooj.says("Otto, add eggs to my list", fromMs = 6_000, toMs = 7_000)

        call.run(untilMs = 40_000)

        val handOffs = call.handOffs()
        assertEquals(listOf("Otto, add milk to my list", "Otto, add eggs to my list"), handOffs.map { it.value.text })
        val firstDone = call.events.filterIsInstance<CallEvent.Run>().first { it.event is RunEvent.TurnCompleted }.at
        assertTrue("the second waits for the first: ${handOffs[1].at} >= $firstDone", handOffs[1].at >= firstDone)
        assertTrue(call.noteFor("Otto, add eggs to my list")!!.contains("once the job before it is done"))
        assertEquals(listOf("Otto says: Added milk.", "Otto says: Added eggs."),
            call.liveVoice.contexts.filter { it.third }.map { it.second })
    }

    // Sonnet 1: the yes started the run; if live mode is lost before the voice answers it, the bare "yes" must not go
    // to the bot as a turn of its own.
    @Test
    fun `a yes whose answer live mode lost is not sent to the bot as a turn`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.ignores()
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("yes", fromMs = 8_000, toMs = 8_400)

        call.run(untilMs = 40_000)

        assertTrue("live mode was lost", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertEquals(listOf("I need to buy cat food"), call.backend.received.map { it.text })
    }

    // Sonnet 2: the question has an end. A yes long after it, or after a card took his answer, starts nothing.
    @Test
    fun `a yes after the question has lapsed starts nothing`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Yes to what?")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        val late = 2_000 + CallEngine.CONFIRM_MS + 5_000
        call.burooj.says("yes", fromMs = late, toMs = late + 400)

        call.run(untilMs = late + 20_000)

        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `a card that takes his yes ends the question, so a later yes starts nothing`() {
        val call = call(locked = false)
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Okay.")
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.at(3_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'eggs' to tududi")) }
        call.burooj.says("yes", fromMs = 14_000, toMs = 14_400)
        call.burooj.says("do it", fromMs = 20_000, toMs = 20_400)

        call.run(untilMs = 40_000)

        assertEquals("the yes answered the card", listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertTrue("and the question about cat food is over", call.handOffs().isEmpty())
    }

    // PR #45 round 4.

    /** Lose Live while the voice owes an answer, or just after it put the question. */
    private fun answeredThenLost(answer: String, start: Long = 8_000, loseFirst: Boolean = false): CallTimeline {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.ignores()
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        if (loseFirst) call.at(6_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.burooj.says(answer, fromMs = start, toMs = start + 400)
        call.run(untilMs = start + 32_000)
        assertTrue("live mode was lost", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        return call
    }

    @Test fun aDelayedReadingDoesNotRenewAnOldOffer() {
        val job = "Cancel my hotel reservation"
        val prompt = "Want me to pass that to Otto?"
        for (delay in listOf(25_000L, 28_000L)) {
            val call = pushToTalkCall()
            call.liveVoice.firstAudioMs = delay
            call.liveVoice.answers(prompt)
            call.pressAndSay(job, 500)
            // A phone hold delays playback without triggering the 8 s network timeout.
            call.at(3_000) { CallEvent.PhoneHold(it, held = true) }
            call.at(2_100 + delay) { CallEvent.PhoneHold(it, held = false) }
            // Start answering just after playback. In the second case recognition
            // finishes outside the original window even though the caller did not wait.
            call.pressAndSay("Yes.", 2_250 + delay + prompt.length * call.liveVoice.msPerChar + 100)
            call.run(36_000)
            assertTrue(call.actions.none { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals(prompt, call.questionFor(job))
            assertEquals("delay $delay", if (delay == 25_000L) listOf(job) else emptyList(),
                call.backend.received.map { it.text })
        }
    }

    @Test fun expiredWhenRecognitionFinishesCannotTransferYesToDirect() {
        // The question was sent at 2.55 s. Speech ends at 32.4 s, recognition at 32.95 s.
        val call = answeredThenLost("yes", 32_000)
        val deadline = call.liveVoice.received.first().first + CallEngine.CONFIRM_MS
        assertTrue(32_400 < deadline && deadline < call.liveVoice.received.last().first)
        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
    }

    @Test fun expiredCompoundAnswerCannotTransferItsInstructionToDirect() {
        val call = answeredThenLost("yes and cancel my appointment", 37_000)
        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
    }

    @Test fun expiredAnswerAfterAnEarlierSwitchStillBelongsToTheLostQuestion() {
        val call = answeredThenLost("yes and cancel my appointment", 37_000, loseFirst = true)
        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
    }

    @Test fun expiredQuestionStillAllowsAnIndependentConversation() {
        for (loseFirst in listOf(false, true)) {
            val call = answeredThenLost("how's it going", 37_000, loseFirst)
            assertEquals(listOf(TurnKind.Voice to "how's it going"), call.backend.received.map { it.kind to it.text })
        }
    }

    // B2 (Opus and Sonnet): an answer is never also sent to the bot as a turn at the fallback, whatever follows it.
    @Test
    fun `an answer live mode lost is never sent to the bot as a turn, whatever follows it`() {
        for (answer in listOf("yes, and add eggs too", "no, but add eggs to my list", "no")) {
            val call = answeredThenLost(answer)
            assertEquals(answer, emptyList<String>(), call.backend.received.filter { it.kind != TurnKind.HandOff }.map { it.text })
        }
        assertEquals("the yes passed the line it answered, and the eggs only got a question",
            listOf("I need to buy cat food"), answeredThenLost("yes, and add eggs too").handOffs().map { it.value.text })
        assertTrue("a no passes nothing", answeredThenLost("no, but add eggs to my list").handOffs().isEmpty())
    }

    @Test fun `after losing Live the unconfirmed rest is heard once as a request to repeat it`() {
        val call = answeredThenLost("yes, and add eggs too")
        val reminder = call.speaker.spoken.single { it.text.contains("add eggs too") }
        assertTrue(reminder.text.contains("ask again", ignoreCase = true))
        assertEquals(listOf("I need to buy cat food"), call.backend.received.map { it.text })
    }

    // Sonnet's blocker, Opus 1: a yes he takes back, or changes, passes nothing; the voice says so.
    @Test
    fun `a yes taken back or changed passes nothing, and the voice is told it was not passed`() {
        val answers = listOf(
            "yeah no", "yes, actually no", "sure, but wait", "ok wait no", "yes, but put it on Friday's list",
            "yes, send it to Rose", "yes, ask Rose to do it", "Okay so anyway, what were we saying",
            "why not just leave it", "do it later",
        )
        for (answer in answers) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay, I haven't passed it on.")
            call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
            call.burooj.says(answer, fromMs = 8_000, toMs = 9_000)

            call.run(untilMs = 30_000)

            assertTrue(answer, call.handOffs().isEmpty() && call.backend.received.isEmpty())
            val note = call.noteFor(answer)!!
            assertTrue("$answer: $note", note.contains("NOT passed"))
        }
    }

    // PR #45 round 5 (both re-checks): a yes followed by "and" or "then" and a retraction passes nothing.
    @Test
    fun `a yes followed by and or then and a retraction passes nothing, and the voice is told it was not passed`() {
        for (answer in listOf(
            "yes and no", "Yeah. And no, wait.", "yes, and then forget it", "yes and actually no", "yes, and never mind",
            "okay then, never mind", "sure, and actually don't", "ok, then forget it", "yeah, and wait, no",
            "okay, and hold on", "sure, then again maybe not", "sure, and scratch that", "yes, and don't",
            "okay, and no, don't", "yes, then wait", "yes plus no", "go ahead and don't", "yes and stop",
            "yes, and on second thought, cancel that", "yes, and cancel that", "yes, no wait", "yes. Never mind.",
        )) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay, I haven't passed it on.")
            call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
            call.burooj.says(answer, fromMs = 8_000, toMs = 9_000)

            call.run(untilMs = 30_000)

            assertTrue(answer, call.handOffs().isEmpty() && call.backend.received.isEmpty())
            val note = call.noteFor(answer)!!
            assertTrue("$answer: $note", note.contains("NOT passed") && !note.contains("is working on it"))
        }
    }

    @Test
    fun aNamedRequestTakenBackInTheSameBreathNeverReachesABotEvenOnFallback() {
        for (words in listOf("Otto, delete my notes? No wait", "Otto, delete my notes, actually don’t",
            "Otto add milk no wait", "Otto, add milk. Never mind.",
            "Otto, send the draft. Wait, don’t.", "Otto, send the draft. No, do not.",
            "Otto send the draft wait dont")) {
            val call = pushToTalkCall()
            call.liveVoice.refuses()
            call.pressAndSay(words, 500)
            call.run(untilMs = 10_000)
            assertTrue(words, call.backend.received.isEmpty())
            assertTrue(words, call.noteFor(words).orEmpty().contains("passed nothing"))
        }
    }

    @Test fun anInstructionAddressedToTheRoomStaysThereEvenOnLiveLoss() {
        for (words in listOf("Otto, wait — Sam, send the draft", "Otto, wait, send the draft",
            "Hey Otto, honey, turn off the stove", "Otto, Sam, set the table",
            "Otto, Rose, send the draft",
            "Otto, sorry, Sam, cancel your plans, we're going out")) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(words, 500)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                val label = "$words / loss=$loss"
                assertEquals(label, emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(label, call.handOffs().isEmpty())
                assertTrue(label, call.liveVoice.received.none { it.second == words })
                assertTrue(label, call.transcript.none { it.text == words })
            }
        }
    }

    @Test fun aHesitationCannotSupplyAMissingRecipient() = needsOffer(
        "Otto, send my draft to, um…", "Otto send my draft to um", "Otto, send my draft to, uh, please",
        "Send my draft to, um, Otto", "Otto, send my draft to, umm",
    )

    @Test fun aHesitationCannotSupplyAMissingObject() = needsOffer(
        "Otto, delete, uh…", "Otto delete uh", "Delete, Otto, uh", "Otto, delete, please, erm",
        "Otto, turn off, hmm", "Otto, delete, er", "Otto, delete the, uh, um…",
    )

    @Test fun anIncompleteInstructionCannotBorrowItsMissingWordsFromAnAddress() = needsOffer(
        "Otto, delete", "Delete, Otto.", "Otto, delete please", "Delete please, Otto",
        "Delete, Otto, thanks.", "Otto, delete thank you", "Delete, Otto, cheers",
        "Otto, turn off", "Turn on, Otto", "Otto, turn off the", "Otto, ask", "Ask Otto if",
        "Ask Otto whether", "Ask Otto about", "Otto, remind me", "Otto, remember to",
        "Otto, don't forget", "Otto, let Sam know", "Otto, delete my",
    )

    private fun needsOffer(vararg lines: String) {
        for (line in lines) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(line, 500)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                val label = "$line / loss=$loss"
                assertEquals(label, emptyList<ReceivedTurn>(), call.backend.received)
                if (loss == null) assertEquals(label, "Want me to pass that to Otto?",
                    call.actions.mapNotNull { (it.value as? CallAction.SendToLiveVoice)?.route?.question }.singleOrNull())
            }
        }
    }

    @Test fun aTrailingInviteeCannotTakeAJobAddressedToAnotherBot() {
        for (loss in listOf(null, 2_100L, 2_800L)) {
            for (words in listOf("Otto, invite Sam, Rose.", "Rose, invite Sam, Otto.", "Ask Otto to invite Sam, Rose.")) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(words, 500)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                val label = "$words / loss=$loss"
                assertEquals(label, emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(label, call.actions.none { it.value is CallAction.SwitchBot })
                assertTrue(label, call.liveVoice.received.isEmpty() && call.transcript.isEmpty())
            }
        }
    }

    @Test fun aSingleAddressAndACompleteRequestStillStartOneJob() {
        for ((line, recipient) in listOf("Otto, invite Sam" to otto, "Invite Sam, Rose" to rose,
                "Delete the draft, Otto" to otto, "Otto, delete the draft please" to otto,
                "Otto, turn off the lights" to otto, "Ask Otto if the invoice came in" to otto,
                "Ask Otto if the folder is available" to otto, "Ask Otto if the book is available" to otto,
                "Ask Otto whether the draft is available" to otto,
                "Otto, don't forget the bins" to otto, "Otto, don’t let me forget the bins" to otto,
                "Otto, delete the draft" to otto, "Otto, send my draft to Sam" to otto,
                "Send my draft to Sam, Otto" to otto, "Send my draft to Sam please, Otto" to otto,
                "Otto, delete the draft, please" to otto, "Otto, add milk and eggs" to otto,
                "Otto, add milk, eggs" to otto)) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(line, 500)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                assertEquals("$line / loss=$loss", listOf(recipient.id to line),
                    call.backend.received.map { it.botId to it.text })
            }
        }
    }

    @Test fun theRecipientOfTheDraftIsNotAChangeOfAddressee() {
        val line = "Otto, send the draft to Sam"
        for (loss in listOf(null, 2_100L, 2_800L)) {
            val call = pushToTalkCall()
            call.liveVoice.ignores()
            call.pressAndSay(line, 500)
            if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(12_000)
            val job = call.handOffs().single()
            assertEquals(listOf(ReceivedTurn(job.at, "otto", line, TurnKind.HandOff)), call.backend.received)
        }
    }

    @Test fun aChangeOfMindWithdrawsTheRequestBeforeDispatch() = changedMind(null)
    @Test fun aChangeOfMindDuringRecognitionCannotTransferOnLoss() = changedMind(2_100)
    @Test fun aChangeOfMindCannotReviveTheRequestAfterDispatchTime() = changedMind(2_800)

    private fun changedMind(loss: Long?) {
        val draft = "Otto send my draft to Sam"
        for (ending in listOf(" I changed my mind", ". I’ve changed my mind.", " changed my mind send it to Pat",
            " change of plans", " disregard that", " ignore that", " ignore it", " disregard it", "")) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Okay.")
            call.pressAndSay(draft + ending, 500)
            if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(12_000)
            val label = "$draft$ending / loss=$loss"
            val expected = if (ending.isEmpty()) listOf(draft) else emptyList()
            assertEquals(label, expected, call.backend.received.map { it.text })
            assertEquals(label, expected, call.handOffs().map { it.value.text })
            assertTrue(label, call.actions.none { (it.value as? CallAction.SendToLiveVoice)?.route?.question != null })
        }
    }

    @Test fun aLaterNegationStopsTheWholeRequestInLiveAndOnFallback() {
        for (words in listOf("Otto, send my draft. Wait, don't send it.", "Otto, send my draft. Do not send it.",
            "Otto send my draft wait dont send it", "Otto, add milk and then don’t add it", "Otto, add milk. No, wait.",
            "Otto, make a booking. Do not book anything.", "Otto, send my draft. Forget it.",
            "Otto, send my draft to Sam. Please never send it.", "Otto send my draft never send it",
            "Otto send my draft to Sam hold off on that", "Otto send my draft to Sam forget about it",
            "Otto, send my draft to Sam, hang on a minute", "Otto, send my draft to Sam maybe later",
            "Otto, send my draft to Sam, nope", "Otto, send my draft to Sam nope",
            "Otto, send my draft to Sam, nah", "Otto, send my draft to Sam nah",
            "Otto, send my draft to Sam. No.", "Otto, send my draft to Sam. Wait, stop.",
            "Otto, send my draft to Sam. I take that back.", "Otto send my draft to Sam I take that back",
            "Otto send my draft to Sam wait stop", "Otto add milk cancel that")) {
            for (loss in listOf("none", "during", "recognizing", "after")) {
                val call = pushToTalkCall()
                if (loss == "recognizing") call.at(2_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                if (loss == "during") call.at(1_200) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                if (loss == "after") call.liveVoice.refuses() else call.liveVoice.answers("Nothing passed.")
                call.pressAndSay(words, 500)
                call.run(12_000)
                assertEquals("$loss $words", loss != "none", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
                assertEquals("$loss $words", emptyList<ReceivedTurn>(), call.backend.received)
                if (loss == "none") {
                    assertTrue(words, "passed nothing" in call.noteFor(words).orEmpty())
                    assertEquals(words, null, call.questionFor(words))
                }
                assertTrue("$loss $words", call.handOffs().isEmpty())
            }
        }
    }

    @Test fun twoBotsWithOneSpokenNameCannotChooseTheRecipientByRosterOrder() {
        val words = "Otto, send my draft to Sam"
        val other = CallBot("other", "OTTO")
        for (loss in listOf(false, true)) {
            for (bots in listOf(listOf(other, otto), listOf(otto, other), listOf(otto, rose))) {
                val call = CallTimeline(CallEngine("names")).apply {
                    judge = FallbackJudge(chain = null)
                    at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, roster = bots) }
                    ticks(untilMs = 15_000)
                    liveVoice.answers("Checking.")
                    pressAndSay(words, 500)
                    if (loss) at(1_950) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                    run(12_000)
                }
                val label = "bots=$bots loss=$loss"
                val expected = if (other in bots) emptyList() else listOf(otto.id)
                assertEquals(label, expected, call.backend.received.map { it.botId })
                assertEquals(label, expected, call.handOffs().map { it.value.bot.id })
                assertTrue(label, call.actions.none { it.value is CallAction.SwitchBot })
                if (other in bots) {
                    assertTrue(label, call.liveVoice.received.isEmpty() && call.transcript.isEmpty())
                }
            }
        }
    }

    @Test fun aSecondOttoRetiresAnOfferEvenIfOnlyOneIsLeftAtYes() {
        val call = pushToTalkCall().apply {
            liveVoice.answers("Want me to pass that to Otto?")
            liveVoice.answers("Okay.")
            pressAndSay("Send my draft to Sam", 500)
            at(5_000) { CallEvent.Roster(it, listOf(otto, CallBot("other", "Otto"))) }
            at(6_000) { CallEvent.Roster(it, listOf(otto, rose)) }
            pressAndSay("yes", 7_000)
            run(15_000)
        }
        assertTrue(call.backend.received.isEmpty() && call.handOffs().isEmpty())
    }

    @Test fun theFirstRosterCanRuleOutTheStartingBotBeforeOrAfterAnOffer() {
        for (arrival in listOf(300L, 5_500L)) {
            for (bots in listOf(null, emptyList(), listOf(rose), listOf(CallBot("other", "Otto")), listOf(otto, rose))) {
                val call = CallTimeline(CallEngine("early")).apply {
                    judge = FallbackJudge(chain = null)
                    at(0) { CallEvent.CallStarted(it, otto, CallMode.Live) }
                    ticks(untilMs = 15_000)
                    liveVoice.answers("Want me to pass that to Otto?")
                    liveVoice.refuses()
                    pressAndSay("Send my draft to Sam", 500)
                    if (bots != null) at(arrival) { CallEvent.Roster(it, bots) }
                    pressAndSay("yes", 7_000)
                    run(15_000)
                }
                val expected = if (bots == null || otto in bots) listOf(otto) else emptyList()
                val case = "at $arrival with $bots"
                assertTrue(case, call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
                assertEquals(case, expected, call.handOffs().map { it.value.bot })
                assertEquals(case, expected.map { it.id }, call.backend.received.map { it.botId })
            }
        }
    }

    @Test fun theFirstRosterCanCancelWaitingWorkButCannotRecallASentJob() {
        for (fallback in listOf(false, true)) {
            val call = CallTimeline(CallEngine("early")).apply {
                judge = FallbackJudge(chain = null)
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Live) }
                ticks(untilMs = 30_000)
                liveVoice.answers("Checking.")
                liveVoice.answers("The next job is waiting.")
                liveVoice.answers("No mail.")
                backend.answers("otto", "No mail.", afterMs = 12_000)
                pressAndSay("Otto, check my email", 500)
                pressAndSay("Otto, send my draft", 5_000)
                if (fallback) at(8_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                at(9_000) { CallEvent.Roster(it, listOf(rose)) }
                at(10_000) { CallEvent.Roster(it, listOf(otto, rose)) }
                run(30_000)
            }
            assertTrue(call.noteFor("Otto, send my draft").orEmpty().contains("queued"))
            assertEquals(listOf("Otto, check my email"), call.backend.received.map { it.text })
            assertEquals(1, call.speaker.spoken.count { it.text.contains("didn't send") })
            assertEquals(1, call.transcript.count { it.speaker == Speaker.Bot(otto.id) && it.text == "No mail." })
            assertEquals(fallback, call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        }
    }

    @Test fun anOfferCannotOutliveItsListedRecipientInTalk() {
        for (returning in listOf(false, true)) for (answer in listOf("yes", "yes, and Otto, add eggs")) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.refuses()
            call.pressAndSay("Send my draft to Sam", 500)
            call.at(5_500) { CallEvent.Roster(it, listOf(rose)) }
            if (returning) call.at(6_000) { CallEvent.Roster(it, listOf(otto, rose)) }
            call.pressAndSay(answer, 7_000)
            call.run(15_000)
            assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals("returning=$returning $answer", emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(call.handOffs().isEmpty())
        }
    }

    @Test fun aWithdrawalBeforeTheQuestionCannotBecomeADirectRequest() {
        for (answer in listOf("No, never mind", "No", "Yes, actually no", "Yes", "forget it")) {
            val call = pushToTalkCall()
            call.liveVoice.ignores()
            call.pressAndSay("Cancel my appointment", 500)
            call.pressAndSay(answer, 3_500)
            call.run(20_000)
            assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals(answer, emptyList<ReceivedTurn>(), call.backend.received)
        }
    }

    private fun draftAfter(answer: String) = pushToTalkCall().apply {
        liveVoice.answers("Want me to pass that to Otto?")
        liveVoice.refuses(LiveRefusal.Network)
        pressAndSay("Send my draft to Sam", 500)
        pressAndSay(answer, 6_000)
        run(13_000)
        assertTrue(actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
    }

    @Test fun aFirstTurnProhibitionIsNotAnAskEvenWithAClosingName() {
        for (line in listOf("Don’t, delete my notes, Otto.", "Do not, please, delete my notes, Otto.",
            "Don't delete my notes, Otto.", "No, delete my notes, Otto.")) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(line, 500)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(15_000)
                assertEquals("$line / $loss", emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(line, call.handOffs().isEmpty())
                // A standalone “No,” can introduce a correction. An outright
                // prohibition cannot arm an offer even if Live stays connected.
                if (!line.startsWith("No,")) assertTrue(line, call.actions.none {
                    (it.value as? CallAction.SendToLiveVoice)?.route?.question != null
                })
            }
        }
    }

    @Test fun aRenameCannotReleaseAnUncertainWriteOnFallback() {
        val job = "Otto, send my draft to Sam"
        val other = "Harper, send my draft to Pat"
        for (id in listOf("otto", "courier")) for (retry in listOf(job, "Send my draft to Sam, Otto.",
                "Harper, send my draft to Sam", "Send my draft to Sam.", "$id, send my draft to Sam")) {
            val call = CallTimeline(CallEngine("rename")).apply {
                judge = FallbackJudge(null)
                at(0) { CallEvent.CallStarted(it, CallBot(id, "Otto"), CallMode.Live) }
                ticks(untilMs = 24_000)
                liveVoice.answers("Checking.")
                liveVoice.answers("Check before repeating it.")
                backend.fails(id, afterMs = 3_000)
                pressAndSay(job, 500)
                at(3_000) { CallEvent.Roster(it, listOf(CallBot(id, "Harper"), rose)) }
                at(8_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                pressAndSay(retry, 10_000)
                pressAndSay(other, 16_000)
                run(24_000)
            }
            val label = "$id / $retry"
            assertTrue(label, call.handOffs().single().at < 3_000)
            assertEquals(label, listOf(job to TurnKind.HandOff, other to TurnKind.Voice),
                call.backend.received.map { it.text to it.kind })
            assertTrue(label, call.backend.received.all { it.botId == id })
        }
    }

    @Test fun anUnspacedPeriodCannotRepeatAnUncertainJob() = repeatAfterPause(".", "…")
    @Test fun anUnspacedEllipsisCannotRepeatAnUncertainJob() = repeatAfterPause("…", ".")

    @Test fun aWrittenConjunctionCannotRepeatAnUncertainJob() {
        repeatAfterPause(" & ", " and ", "send my draft")
        repeatAfterPause(" + ", " plus ", "send my draft")
    }

    @Test fun aSpokenConjunctionCannotRepeatAnUncertainJob() {
        repeatAfterPause(" and ", " & ", "send my draft")
        repeatAfterPause(" plus ", " + ", "send my draft")
    }

    private fun repeatAfterPause(retryBreak: String, originalBreak: String, tail: String = "Cancel my appointment.") {
        fun job(pause: String) = "Otto, add milk$pause$tail"
        val original = job(originalBreak)
        val other = "Otto, add rice"
        val call = pushToTalkCall()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Trying Otto.")
        call.liveVoice.readResultsVerbatim = true
        call.backend.fails("otto")
        call.pressAndSay(original, 500)
        call.run(7_000)
        assertTrue(call.questionFor(original) != null && call.backend.received.isEmpty())
        call.pressAndSay("yes", 8_000)
        call.at(16_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.pressAndSay(job(retryBreak), 18_000)
        call.pressAndSay(other, 24_000)
        call.run(30_000)
        assertTrue(call.liveVoice.contexts.any { (at, text, spoken) -> at < 16_000 && spoken && text == failure })
        assertEquals(listOf(original to TurnKind.HandOff, other to TurnKind.Voice),
            call.backend.received.map { it.text to it.kind })
    }

    @Test fun droppingTheAddressAfterFallbackDoesNotRetryAnUncertainWrite() {
        val job = "send my draft to Sam"
        val other = "Send my draft to Otto"
        val ordinary = listOf("Otto, $job", "Hey Otto $job.", "$job, Otto", "Otto — $job", "Otto–$job",
            "Otto - $job", "Otto,$job", "$job — Otto").map { it to "Send my draft to Sam." }
        for ((line, retry) in ordinary + listOf(
            "Otto, $job…" to "Send my draft to Sam.", "Otto, $job." to "Send my draft to Sam…",
            "Please, Otto, $job" to "Please $job.", "Okay, please Otto $job" to "Please $job.",
            "Otto, please $job" to "Please $job.", "Okay. Otto, $job" to "Okay, Otto, $job",
            "Okay, Otto, $job" to "Okay. Otto, $job", "Send my draft to Sam, Otto, please." to "$job, please.",
            "Send my draft to Sam please, Otto." to "$job please.",
            "$job — Otto, thanks" to "$job, thanks.", "$job, Otto please" to "$job, please.",
            "Otto, don't forget to $job" to "Don't forget to $job",
            "Otto, don’t let me forget to $job" to "Don't let me forget to $job.",
            "Otto, cancel tomorrow’s run" to "Cancel tomorrow's run",
        )) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Checking.")
            call.backend.fails("otto")
            call.liveVoice.answers("Please check before repeating it.")
            call.pressAndSay(line, 500)
            call.at(8_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.pressAndSay(retry, 10_000)
            call.pressAndSay(other, 16_000)
            call.run(25_000)
            assertEquals(line, listOf(line), call.handOffs().map { it.value.text })
            assertEquals(line, listOf(line, other), call.backend.received.map { it.text })
        }
    }

    @Test fun anUnheardResultStillProtectsTheCompletedJobInLive() = unheardResult(loss = false)
    @Test fun cuttingTheDirectRecoveryCannotRepeatTheCompletedJob() = unheardResult(loss = true)

    private fun unheardResult(loss: Boolean) {
        val job = "Otto, send my draft to Sam"
        val other = "Otto, send my draft to Pat"
        val call = pushToTalkCall()
        call.liveVoice.ignores() // no first frame for the acknowledgement
        call.liveVoice.ignores() // result waiting behind it
        call.backend.answers("otto", "Sent the draft to Sam.", afterMs = 800)
        call.backend.answers("otto", "Second delivery.")
        call.pressAndSay(job, 500)
        if (loss) call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.pressAndSay(job, 4_500)
        call.pressAndSay(other, 8_000)
        call.run(10_200)
        assertTrue(call.liveVoice.contexts.any { it.third && it.first < 4_000 && "Sent the draft to Sam." in it.second })
        if (loss) assertTrue(call.actions.any { it.at == 4_500L && it.value is CallAction.StopPlayback })
        assertEquals(listOf(job, other), call.backend.received.map { it.text })
    }

    @Test fun aStopDuringSynthesisCannotRepeatAnUnreadJob() {
        for (stop in listOf("Stop", "Okay, stop", "Okay…stop", "Okay—stop", "Well, stop", "Hi…stop", "Hmm, stop"))
            checkStopDuringSynthesis("$stop, Otto, ")
        checkStopDuringSynthesis("Wait, wait, Otto, ")
        checkStopDuringSynthesis("Wait, Otto, wait, ")
        checkStopDuringSynthesis("Wait, Otto, wait ")
    }

    private fun checkStopDuringSynthesis(prefix: String) {
        for ((recipient, withdraw) in listOf("Sam" to false, "Pat" to false, "Sam" to true)) {
            val call = call(cues = false)
            val job = "Otto, send my draft to Sam"
            call.liveVoice.ignores()
            call.liveVoice.ignores()
            call.backend.answers("otto", "Sent the draft to Sam.", afterMs = 800)
            call.burooj.says(job, 1_000, 2_000)
            call.at(4_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            val retry = "${prefix}send my draft to $recipient"
            call.burooj.says(retry, 4_600, 5_400)
            if (withdraw) call.at(4_750) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "m_1")) }
            call.run(12_000)

            val reports = call.actions.mapNotNull { it.value as? CallAction.Speak }.filter { it.verifiedResult }
            assertEquals(4_500L, call.actions.first { it.value == reports.first() }.at)
            assertTrue(call.actions.any { it.at == 4_600L && it.value == CallAction.StopPlayback() })
            val starts = call.events.filterIsInstance<CallEvent.Playback>().filter { it.state == PlaybackState.Started }
            assertTrue(starts.none { it.utteranceId == reports.first().utteranceId })
            assertEquals(if (withdraw) 0 else 1, starts.count { event -> reports.any { it.utteranceId == event.utteranceId } })
            val sent = call.backend.received.map { it.text }
            assertEquals("$retry / withdraw=$withdraw", if (recipient == "Sam") listOf(job) else listOf(job, retry), sent)
        }
    }

    @Test fun aCorrectionOverARecoveredEmailCannotSendAnotherEmail() = correctRecoveredEmail(verified = true)

    @Test fun aCorrectionOverAnUnconfirmedEmailCannotSendAnotherEmail() = correctRecoveredEmail(verified = false)

    private fun correctRecoveredEmail(verified: Boolean) {
        // The result can reach Direct either side of fallback. Recognition can outlast playback.
        for (afterMs in listOf(800L, 2_500L)) for (delay in listOf(100L, 3_000L)) {
            val original = "Otto, email Sam the report"
            val fresh = "Otto, email Alex the report"
            val call = CallTimeline(CallEngine("recovery")).apply {
                judge = FallbackJudge(null)
                judgeLatencyFor = { if (it is JudgeQuestion.Interruption) delay else null }
                burooj.handsFree = true
                burooj.checksVoice = true
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
                    roster = listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
                liveVoice.answers(namedPrompt)
                liveVoice.ignores()
                liveVoice.ignores()
                if (verified) backend.answers("otto", "Sent the report to Sam.", afterMs = afterMs)
                else {
                    // The run finished, but the destination did not corroborate the words.
                    backend.ignores("otto")
                    at(10_200) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "recovery-handoff-1")) }
                    at(10_000 + afterMs) { CallEvent.Run(it,
                        RunEvent.BotMessage("otto", "t_1", "m_1", "Sent the report to Sam.", true, seq = 2)) }
                    at(10_020 + afterMs) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
                }
                backend.answers("otto", "Sent it to Alex.")
                burooj.says(original, 1_000, 2_000)
                burooj.says("Otto, yes", 8_500, 9_000)
                at(11_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                val start = if (afterMs == 800L) 12_000L else 13_000L
                // The warning is longer. Let the late verdict follow the final audio in both cases.
                val over = if (verified) start else start + 2_000
                burooj.says("Otto, actually, email Alex the report instead", over, over + 350)
                burooj.says(fresh, 33_000, 34_000)
                ticks(untilMs = 39_000)
            }.run(39_000)

            assertTrue(call.handOffs().single().at > 9_000)
            val lines = call.actions.mapNotNull { it.value as? CallAction.Speak }
            val report = lines.single { it.text == if (verified) "Sent the report to Sam." else failure }
            assertEquals(verified, report.verifiedResult)
            if (!verified) assertTrue(lines.none { it.verifiedResult || "Sent the report to Sam." in it.text })
            val played = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == report.utteranceId }
            assertEquals(PlaybackState.Started, played.first().state)
            val duck = call.actions.single { it.value == CallAction.DuckPlayback }.at
            assertTrue(duck in played.first().at until played.last().at)
            assertEquals(if (delay == 100L) PlaybackState.Stopped else PlaybackState.Finished, played.last().state)
            assertTrue(call.speaker.spoken.any { it.text.startsWith("I didn't stop or send anything.") })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(listOf(TurnKind.HandOff to original, TurnKind.Voice to fresh),
                call.backend.received.map { it.kind to it.text })
            assertTrue(call.backend.received.last().at >= 34_000)
        }
    }

    @Test fun cancellingDuringARecoveredReportNeedsToIdentifyTheOtherJob() {
        for (specific in listOf(false, true)) {
            val draft = "Otto, send my draft to Sam"
            val timer = "Otto, set a timer"
            val call = CallTimeline(CallEngine("two-jobs")).apply {
                judge = FallbackJudge(null)
                burooj.handsFree = true
                burooj.checksVoice = true
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, cues = false),
                    roster = listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
                liveVoice.ignores()
                liveVoice.ignores()
                backend.answers("otto", "Sent the draft to Sam with the requested changes.", afterMs = 800)
                backend.works("otto", "timer", effectAfterMs = 20_000)
                burooj.says(draft, 1_000, 2_000)
                at(4_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                burooj.says(timer, 4_600, 5_400)
                burooj.says(if (specific) "Otto, cancel the timer" else "Otto, scratch that", 7_000, 7_500)
                ticks(untilMs = 15_000)
            }.run(15_000)
            assertEquals(listOf(draft, timer), call.backend.received.map { it.text })
            assertTrue(call.actions.any { it.at == 4_600L && it.value == CallAction.StopPlayback() })
            assertTrue(call.actions.any { it.at == 7_000L && it.value == CallAction.DuckPlayback })
            val stops = call.actions.mapNotNull { (it.value as? CallAction.StopBotTurn)?.turnId }
            assertEquals(if (specific) listOf("t_2") else emptyList<String>(), stops)
            if (!specific) assertTrue(call.speaker.spoken.any { it.text.startsWith("I didn't stop or send anything.") })
        }
    }

    @Test fun aLateStopCannotRepeatTheJobWhoseResultWasPlaying() = interruptRecovery(5_400, "Sam")

    @Test fun aLateTranscriptCannotRepeatTheJobWhoseResultWasPlaying() = interruptRecovery(6_800, "Sam")

    @Test fun aLateStopStillAdmitsADifferentDestination() = interruptRecovery(5_400, "Pat")

    private fun interruptRecovery(end: Long, recipient: String) {
        val job = "Otto, send my draft to Sam"
        val repeat = "Otto, send my draft to $recipient"
        val call = call(cues = false)
        call.liveVoice.ignores()
        call.liveVoice.ignores()
        call.backend.answers("otto", "Sent the draft to Sam.", afterMs = 800)
        call.backend.answers("otto", "Sent.")
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 2_000L else null }
        call.burooj.says(job, 1_000, 2_000)
        call.at(4_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.burooj.says("Stop, $repeat", 5_000, end)
        call.burooj.says(job, 15_000, 16_000)
        call.run(22_000)

        val reading = call.actions.mapNotNull { it.value as? CallAction.Speak }.first()
        assertEquals("Sent the draft to Sam.", reading.text)
        val finish = call.events.filterIsInstance<CallEvent.Playback>().single {
            it.utteranceId == reading.utteranceId && it.state == PlaybackState.Finished
        }.at
        val verdict = call.events.filterIsInstance<CallEvent.JudgeAnswered>().single {
            it.answer == JudgeAnswer.Interruption.Stop
        }.at
        assertTrue(call.actions.any { it.at == 5_000L && it.value == CallAction.DuckPlayback })
        assertTrue(5_000 < finish && finish < verdict)
        assertEquals(end > finish, verdict - 2_000 > finish)
        val beforeFresh = call.backend.received.filter { it.at < 15_000 }
        assertEquals(if (job == repeat) listOf(job) else listOf(job, repeat), beforeFresh.map { it.text })
        assertEquals(TurnKind.HandOff, beforeFresh.first().kind)
        val fresh = call.backend.received.single { it.at >= 15_000 }
        assertEquals(TurnKind.Voice to job, fresh.kind to fresh.text)
    }

    @Test fun aRecoveryWithoutFirstAudioCannotReleaseTheJob() {
        val job = "Otto, send my draft to Sam"
        val call = pushToTalkCall()
        call.liveVoice.ignores()
        call.liveVoice.ignores()
        call.backend.answers("otto", "Sent.", afterMs = 800)
        call.speaker.fails(ScriptedSpeaker.Failure.FinishedUnheard) { it == "Sent." }
        call.pressAndSay(job, 500)
        call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.pressAndSay(job, 8_000)
        call.run(12_000)
        assertTrue(call.speaker.spoken.none { it.text == "Sent." })
        assertEquals(listOf(job), call.backend.received.map { it.text })
    }

    @Test fun cuttingAScriptedReadingBeforeDrainKeepsTheJobUnread() {
        val job = "Otto, send my draft to Sam"
        val call = pushToTalkCall()
        call.liveVoice.answers("Okay.")
        call.liveVoice.answers("A different answer.")
        call.backend.answers("otto", "Sent the draft to Sam.", afterMs = 800)
        call.pressAndSay(job, 500)
        call.pressAndSay(job, 4_000)
        call.run(10_000)
        assertTrue(call.actions.any { it.at == 4_000L && it.value == CallAction.StopPlayback() })
        assertTrue(call.events.filterIsInstance<CallEvent.LiveVoice>().none { (it.event as? LiveVoiceEvent.Said)?.localResult != null })
        assertEquals(listOf(job), call.backend.received.map { it.text })
    }

    @Test fun identicalProviderWordsCannotReleaseAnUnreadJob() {
        val job = "Otto, send my draft to Sam"
        val call = pushToTalkCall()
        call.liveVoice.answers("Okay.")
        call.liveVoice.ignores()
        call.backend.answers("otto", "Sent.", afterMs = 800)
        call.pressAndSay(job, 500)
        call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
        call.at(5_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Said("Otto says: Sent.")) }
        call.at(5_001) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
        call.pressAndSay(job, 8_000)
        call.run(11_000)
        assertEquals(listOf(job), call.backend.received.map { it.text })
        assertEquals(1, call.actions.count {
            (it.value as? CallAction.PassContextToLiveVoice)?.pendingResult?.verifiedResult == true
        })
    }

    @Test fun aFreshRequestCanRepeatAfterTheResultFinishes() {
        for (loss in listOf(false, true)) {
            val job = "Otto, send my draft to Sam"
            val call = pushToTalkCall()
            if (loss) {
                call.liveVoice.ignores()
                call.liveVoice.ignores()
                call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            } else {
                call.liveVoice.answers("Okay.")
                call.liveVoice.ignores()
                // The actual local player reports the words after drain, just before quiet.
                call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
                call.at(5_000) { at ->
                    val report = call.actions.mapNotNull { (it.value as? CallAction.PassContextToLiveVoice)?.pendingResult }.single()
                    CallEvent.LiveVoice(at, LiveVoiceEvent.Said(report.reading, localResult = report))
                }
                call.at(5_001) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
            }
            call.backend.answers("otto", "Sent.", afterMs = 800)
            call.pressAndSay(job, 500)
            call.pressAndSay(job, 8_000)
            call.run(11_000)
            assertEquals("loss=$loss", listOf(job, job), call.backend.received.map { it.text })
        }
    }

    @Test fun aCourtesySentenceCannotRepeatAnUncertainSendInEitherDirection() {
        val job = "Otto, send my draft to Sam"
        val other = "Otto, send my draft to Pat."
        val plain = "Send my draft to Sam please."
        for ((original, retry) in listOf(
            "$job, please." to "$job. Please.", "$job. Please." to "$job, please.",
            plain to "Send my draft to Sam please, Otto.",
        )) {
            val call = pushToTalkCall()
            if (". Please" in original || original == plain) {
                // Two sentences or no address need consent. Only comparison treats them alike.
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.pressAndSay("Yes.", 5_500)
            }
            call.liveVoice.answers("Checking.")
            call.backend.fails("otto")
            call.pressAndSay(original, 500)
            call.at(13_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.pressAndSay(retry, 15_500)
            call.pressAndSay(other, 21_500)
            call.run(31_000)
            assertEquals(original, listOf(original), call.handOffs().map { it.value.text })
            assertEquals(original, listOf(original, other), call.backend.received.map { it.text })
        }
    }

    @Test fun aConfirmedModalRequestStillGoesOnce() {
        val job = "Otto, could you cancel tomorrow's run"
        val call = pushToTalkCall()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Checking.")
        call.pressAndSay(job, 500)
        call.pressAndSay("Yes.", 6_000)
        call.run(14_000)
        assertEquals("Want me to pass that to Otto?", call.questionFor(job))
        assertEquals(listOf(job), call.backend.received.map { it.text })
        assertTrue(call.handOffs().single().at > 6_000)
    }

    @Test fun aBookingPolicyQuestionCanStillBePassedWithConsent() {
        for (loss in listOf(null, 2_100L, 2_800L)) checkConsent(loss, listOf(
            "Otto, is it possible to cancel a booking before departure?",
            "Otto would it be possible to cancel a hotel reservation after check-in",
        ))
    }

    @Test fun aTimedCancellationNeedsANewInstruction() = needsSelection(
        "Otto, would you cancel a booking before departure?",
        "Otto, would you please cancel a booking before departure?",
        "Otto, could you cancel a booking before departure?",
        "Otto, can you cancel a hotel reservation after check-in?",
        "Otto can you cancel a hotel reservation after check-in",
        "Otto, will you cancel a booking after the deadline",
        "Otto, could you cancel a booking before check-in?",
        "Otto can you cancel a booking before the deadline",
        "Otto, can we cancel a booking before departure?",
    )

    @Test fun feasibilityIsNotPermissionToCancelEvenOnFallback() = bookingQuestion(ask = false)

    @Test fun aClearAddressedCancellationStillStartsOnce() = bookingQuestion(ask = true)

    private fun bookingQuestion(ask: Boolean) {
        val texts = if (ask) listOf("Otto, cancel my hotel reservation", "Otto, can you please cancel my reservation") else listOf(
            "Otto, could you cancel tomorrow's run", "Would you cancel my reservation, Otto?",
            "Otto, is it possible to cancel my hotel reservation without a fee?",
            "Otto would it be possible to cancel my hotel reservation",
            "Otto, maybe cancel my hotel reservation", "Otto, can we cancel my hotel reservation?",
            "Could you maybe ask Otto to cancel my hotel reservation",
        )
        for (text in texts) for (loss in listOf(null, 2_100L, 2_800L)) {
            val call = pushToTalkCall()
            call.liveVoice.ignores()
            call.pressAndSay(text, 500)
            if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(12_000)
            val expected = if (ask) listOf(text) else emptyList()
            assertEquals("$text / $loss", expected, call.backend.received.map { it.text })
            assertEquals("$text / $loss", expected, call.handOffs().map { it.value.text })
            if (!ask && loss == null) assertEquals(text, "Want me to pass that to Otto?", call.questionFor(text))
            if (loss != null) assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        }
    }

    @Test fun aClosingAddressCannotHideAHesitation() = checkConsent(null, hesitations)
    @Test fun aClosingAddressCannotHideAHesitationDuringRecognition() = checkConsent(2_100, hesitations)
    @Test fun aClosingAddressCannotHideAHesitationAfterRecognition() = checkConsent(2_800, hesitations)

    private val hesitations = listOf("Send my draft to Sam um, Otto", "Send my draft to Sam uh, Otto, please",
        "Send my draft to Sam, Otto, uh", "Otto, send my draft to Sam, um")

    @Test fun aQuestionAfterAnInstructionNeedsConsentEvenAcrossLoss() {
        for (loss in listOf(null, 2_100L, 2_800L)) checkConsent(loss, listOf(
            "Otto, delete the draft, right?", "Otto, delete the draft, right", "Otto delete the draft right",
            "Otto, delete the draft?", "Delete the draft, Otto？", "Otto, add milk, okay?", "Otto, add milk right",
            "Otto, send the draft, okay?",
            "Otto, send the draft, correct", "Otto, delete the draft, tomorrow", "Otto, delete the draft, yes"))
    }

    private fun checkConsent(loss: Long?, lines: List<String>) {
        for (text in lines) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.pressAndSay(text, 500)
            if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.run(7_000)
            assertEquals("$text / $loss", emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue("$text / $loss", call.handOffs().isEmpty())
            if (loss == null) {
                assertEquals(text, "Want me to pass that to Otto?", call.questionFor(text))
                call.pressAndSay("yes", 8_000)
                call.run(12_000)
                assertEquals(text, listOf(text), call.backend.received.map { it.text })
                assertEquals(text, listOf(text), call.handOffs().map { it.value.text })
            }
        }
    }

    @Test fun aDifferentActionCannotApproveTheOriginalBookingChange() {
        val job = "Cancel my hotel reservation"
        for (answer in listOf("Yes, book it.", "Yes, forward it.", "Yes, and book it.", "Yes, send it.", "Yes.")) {
            for (loss in listOf(false, true)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.liveVoice.answers("Okay.")
                call.pressAndSay(job, 500)
                call.pressAndSay(answer, 6_000)
                if (loss) call.at(8_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(18_000)
                assertEquals("Want me to pass that to Otto?", call.questionFor(job))
                val expected = if (answer == "Yes.") listOf(job) else emptyList()
                assertEquals("$answer / $loss", expected, call.backend.received.map { it.text })
                assertEquals(expected, call.handOffs().map { it.value.text })
            }
        }
    }

    @Test fun aSecondInstructionCannotChangeTheRecipientAfterTheOriginalIsSent() {
        for (answer in listOf("Yes, and change the recipient from Sam to Alex.",
            "Yes, and Otto, send the draft to Alex.", "Yes, and add Alex too.", "Yes, put it on the list.", "Yes.")) {
            for (loss in listOf(false, true)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.liveVoice.answers("Okay.")
                call.pressAndSay("Send my draft to Sam", 500)
                call.pressAndSay(answer, 6_000)
                if (loss) call.at(8_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(18_000)
                val expected = if (answer == "Yes.") listOf("Send my draft to Sam") else emptyList()
                assertEquals("$answer / $loss", expected, call.backend.received.map { it.text })
                assertEquals(expected, call.handOffs().map { it.value.text })
            }
        }
    }

    @Test fun changingTheListCannotSendTheOriginalDestination() {
        val job = "Add milk to my work list."
        for (answer in listOf("Yes, put it on the shopping list.", "Yes, add it to my list.",
            "Yes, and put it on the shopping list.", "Yes, and change the list to the shopping list.", "Yes.")) {
            for (loss in listOf(false, true)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.liveVoice.answers("Okay.")
                call.pressAndSay(job, 500)
                call.pressAndSay(answer, 6_000)
                if (loss) call.at(8_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(18_000)
                assertEquals(job, "Want me to pass that to Otto?", call.questionFor(job))
                val expected = if (answer == "Yes.") listOf(job) else emptyList()
                assertEquals("$answer / $loss", expected, call.backend.received.map { it.text })
                assertEquals(expected, call.handOffs().map { it.value.text })
            }
        }
    }

    @Test fun aRefusalNeverBecomesTheInstructionItProhibits() {
        for (answer in listOf("Do not, please, delete my notes, Otto.", "Don’t, delete my notes, Otto.",
            "No, do not, Otto, delete my notes.", "No, please, delete my notes, Otto.")) {
            for (loss in listOf(null, 7_600L, 8_000L)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.liveVoice.answers("Nothing sent.")
                call.pressAndSay("Delete my notes", 500)
                call.pressAndSay(answer, 6_000)
                if (loss != null) call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(18_000)
                val label = "$answer / loss=$loss"
                assertEquals(label, "Want me to pass that to Otto?", call.questionFor("Delete my notes"))
                assertEquals(label, emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(label, call.handOffs().isEmpty())
                if (loss != null) assertTrue(label, call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            }
        }
    }

    @Test fun aFreshNamedTurnAfterARefusalCanStillStartWork() {
        val call = pushToTalkCall()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Nothing sent.")
        call.liveVoice.answers("Passing that to Otto.")
        call.pressAndSay("Delete my notes", 500)
        call.pressAndSay("Do not, please, delete my notes, Otto.", 6_000)
        call.pressAndSay("Otto, delete my notes", 12_000)
        call.run(21_000)
        assertEquals(listOf("Otto, delete my notes"), call.backend.received.map { it.text })
        assertTrue(call.handOffs().single().at > 12_000)
    }

    private fun milkRequest(request: String, answer: String, loss: Long? = null) = pushToTalkCall().apply {
        // The voice can sound like it asked even when the app made no offer.
        liveVoice.answers("Want me to pass that to Otto?")
        liveVoice.answers("Okay.")
        pressAndSay(request, 500)
        pressAndSay(answer, 6_000)
        if (loss != null) at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        run(18_000)
    }

    @Test fun aRetractedYesCannotPassTheOfferAcrossLiveLoss() {
        for (answer in listOf("yes, and on second thought, cancel that", "yes and you know what, cancel it")) {
            for (loss in listOf(null, 7_600L, 8_000L)) {
                val call = milkRequest("add milk", answer, loss)
                val label = "$answer / loss=$loss"
                assertEquals(label, "Want me to pass that to Otto?", call.questionFor("add milk"))
                val heardAt = call.events.filterIsInstance<CallEvent.SpeechSegment>().single { it.transcript == answer }.at
                val switches = call.actions.filter { it.value == CallAction.SwitchMode(CallMode.Direct) }
                when (loss) {
                    null -> assertTrue(label, switches.isEmpty())
                    7_600L -> assertTrue(label, switches.single().at < heardAt)
                    else -> assertTrue(label, switches.single().at > heardAt)
                }
                assertEquals(label, emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(label, call.handOffs().isEmpty())
            }
        }
    }

    @Test fun aBareYesCanAcceptAnOfferButCannotReviveAWithdrawnRequest() {
        for (request in listOf("add milk", "Otto, add milk. No, wait.")) {
            val call = milkRequest(request, "yes")
            val offered = request == "add milk"
            assertEquals(request, if (offered) "Want me to pass that to Otto?" else null, call.questionFor(request))
            assertTrue(request, call.transcript.any { it.speaker == Speaker.Burooj && it.text == "yes" })
            val expected = if (offered) listOf(otto.id to request) else emptyList()
            assertEquals(request, expected, call.handOffs().map { it.value.bot.id to it.value.text })
            assertEquals(request, expected, call.backend.received.map { it.botId to it.text })
        }
    }

    @Test fun aLaterClauseCanWithdrawTheOriginalConsent() {
        for (answer in listOf("Yes, and add eggs. Never send my draft.", "Yes and add eggs but never send the draft",
            "Yes, and Otto, add eggs. Never send my draft.", "Yes, and add eggs. Don't send it.",
            "Yes, and add eggs but wait", "Yes, and add eggs. I changed my mind.", "Yes and you know what, cancel it")) {
            val call = draftAfter(answer)
            assertEquals(answer, emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(answer, call.handOffs().isEmpty())
            assertTrue(answer, call.noteFor(answer).orEmpty().contains("NOT passed"))
            assertTrue(answer, answeredThenLost(answer, loseFirst = true).backend.received.isEmpty())
        }
    }

    @Test fun questioningTheHandoffDoesNotSendTheDraftOrTransferTheAnswer() {
        for (answer in listOf("Send it?", "Do it?", "Yes?", "Otto, yes?!", "Yes？", "Yes؟",
            "Yes? And Otto, add eggs", "No, but Otto, send the draft?")) {
            val call = draftAfter(answer)
            assertEquals(answer, emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(answer, call.noteFor(answer).orEmpty().contains("NOT passed"))
        }
    }

    @Test fun theSameDraftWithAPlainYesGoesOnceEvenWhenLiveDrops() {
        val call = draftAfter("Yes.")
        assertEquals(listOf("Send my draft to Sam"), call.backend.received.map { it.text })
        assertEquals(TurnKind.HandOff, call.backend.received.single().kind)
        assertTrue(draftAfter("No").backend.received.isEmpty())
    }

    @Test fun aQuestionAboutAPassCannotBecomeConsentOrAnUnrelatedDirectTurn() {
        for (early in listOf(true, false)) {
            assertTrue(answeredThenLost("Send it?", loseFirst = early).backend.received.isEmpty())
            assertEquals(listOf("How's it going?"), answeredThenLost("How's it going?", loseFirst = early)
                .backend.received.map { it.text })
        }
    }

    @Test fun refusalDuringRecognitionCannotOvertakeAWithdrawal() {
        val call = pushToTalkCall()
        call.liveVoice.ignores()
        call.pressAndSay("Cancel my appointment", 500)
        call.pressAndSay("No, never mind", 3_500)
        call.at(5_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.run(20_000)
        assertTrue(call.backend.received.isEmpty())
    }

    @Test fun aWarningWaitingAtHangUpCannotTurnWordsIntoACompletedJob() {
        for (completed in listOf(false, true)) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Passing that.")
            call.backend.ignores("otto")
            call.pressAndSay("Otto, add milk", 500)
            call.at(22_000) { CallEvent.TalkPressed(it) }
            call.at(24_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "run", "call-1-handoff-1")) }
            call.at(24_500) { CallEvent.Run(it, RunEvent.BotMessage("otto", "run", "m", "Added milk.", true, seq = 2)) }
            if (completed) call.at(24_800) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "run", null, "success", verifiedResultSeq = 2)) }
            call.at(25_000) { CallEvent.EndRequested(it) }
            call.run(30_000)
            assertEquals(if (completed) listOf("Added milk.") else emptyList(),
                call.transcript.filter { it.speaker == Speaker.Bot("otto") }.map { it.text })
            assertTrue(call.liveVoice.contexts.none { it.third })
        }
    }

    @Test fun losingLiveCannotAuthorizeAnUnclassifiedRequest() {
        for (text in listOf("I'd like milk added to my list", "I’d like milk added to my list",
            "Get me a ticket for Friday", "Milk on the list please", "Can you see if the invoice came in?",
            "Get me a ticket for Friday. Otto, add milk.", "Otto, add milk. Get me a ticket for Friday.",
            "Otto, add milk, get me a ticket for Friday", "Otto, add milk and get me a ticket for Friday",
            "Otto, add milk then get me a ticket for Friday",
            "Otto, add milk plus send my draft to Sam", "Otto, add milk — get me a ticket for Friday",
            "Otto, add milk also send my draft", "Otto, add milk - get me a ticket for Friday",
            "Otto, add milk & send my draft", "Otto, add milk but only if the shop is open",
            "I’d like milk added to my list. Otto, check my email.",
            "list the jobs", "Otto, list the jobs and get me a ticket", "Which is first? Get me a ticket",
            "What time is it and could the door be unlocked for Sam?", "Good morning. Get me a ticket for Friday")) {
            for (loss in listOf(2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(text, 500)
                call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
                assertEquals("$text at $loss", emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(call.handOffs().isEmpty())
                assertTrue(call.actions.none { it.value is CallAction.SendVoiceTurn })
            }
        }
    }

    @Test fun endCannotSettleAnOutstandingLiveAddressIntoANewSend() {
        for (fallback in listOf(false, true)) {
            val call = CallTimeline(CallEngine("end")).apply {
                judge = FallbackJudge(null)
                judgeLatencyMs = 3_000
                burooj.handsFree = true
                burooj.checksVoice = true
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true),
                    roster = listOf(otto), ownVoice = true, protectDirect = true) }
                ticks(untilMs = 10_000)
                burooj.says("Otto, send my draft to Sam", 1_000, 2_000)
                if (fallback) at(3_200) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                at(3_500) { CallEvent.EndRequested(it) }
                run(10_000)
            }
            assertTrue(call.actions.any { it.at < 3_200 && it.value is CallAction.AskJudge })
            assertTrue("fallback $fallback ${call.handOffs()}", call.handOffs().isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.SendVoiceTurn || it.value is CallAction.SendToLiveVoice })
            assertTrue(call.backend.received.isEmpty())
            assertEquals(1, call.actions.mapNotNull { it.value as? CallAction.EndCall }.single().unsentHandOffs)
        }
    }

    @Test fun aChoiceNeedsASelectionEvenAfterYesOrLiveLoss() {
        needsSelection("Otto, send my draft to Sam or delete it?", "Otto send my draft to Sam or delete it",
            "Otto, send it to Sam or Alex", "Otto, add milk or eggs",
            "Otto, delete which draft?", "Otto, delete which draft", "Delete what, Otto?",
            "Otto, send my draft to whom?", "Otto, turn off which lights")
        val call = pushToTalkCall()
        call.pressAndSay("Otto, add milk and eggs", 500)
        call.run(6_000)
        assertEquals(listOf("Otto, add milk and eggs"), call.handOffs().map { it.value.text })
    }

    @Test fun anAvailabilityCheckCannotAuthorizeAConditionalAction() = needsSelection(
        "Otto, send my draft to Sam if the folder is available",
        "Otto, send my draft to Sam if the book is available",
        "Ask Otto if the book is available and send my draft to Sam",
        "Otto, could you send my draft to Sam if the folder is available?",
        "Otto, add milk but only if the shop is open",
        "If the office is closed, cancel my appointment, Otto",
    )

    @Test fun approvalReservedForLaterNeedsANewInstruction() {
        val request = "Otto, send the draft"
        val reserved = "Otto, could you send the draft after Legal clears it?"
        needsSelection(reserved, "Otto could you send the draft after Legal clears it",
            "Otto, could you send a draft after Legal clears it?",
            "Otto, could you send the draft as soon as Legal clears it?",
            "Otto could you send the draft as soon as Legal clears it",
            "$request as soon as Legal clears it", "Otto send the draft as soon as Legal clears it",
            "$request. As soon as Legal clears it.", "As soon as Legal clears it, send the draft, Otto",
            "$request as long as Legal clears it", "$request the moment Legal clears it",
            "$request depending on whether Legal clears it", "$request depending upon Legal's reply",
            "Otto, could you send the draft depending on whether Legal clears it?",
            "Otto decide whether to send the draft",
            "Otto, maybe cancel a booking before departure", "Otto, let's cancel a booking after check-in",
            "$request only with the team's blessing", "$request only on my say-so",
            "Otto could you send the draft only with the teams blessing",
            "Only on my say so, send the draft, Otto",
            "Otto, could you cancel my booking before check-in?",
            "Otto, can you cancel a booking after Legal clears it?",
            "Otto, can you cancel my booking after the deadline?",
            "Otto, could you send the draft if Legal clears it?",
            "Otto, send the draft if the team gives its blessing",
            "Otto, let Sam know if Legal clears it",
            "Could you send the draft. After Legal clears it, Otto?",
            "Otto, would you send the draft once Legal gives its blessing?",
            "Otto, send the draft after Legal clears it, okay?",
            "$request once I have had a chance to sign it off", "$request only after I have had a chance to approve it",
            "$request once we have both had time to review and sign off",
            "$request after you get a written ‘OK’ from Legal", "$request after you get a written 'OK' from Legal",
            "$request pending \"clearance\" from Legal", "$request after you get my explicit OK in writing", "$request after you get the go ahead",
            "$request to Sam after getting clearance", "$request once the team signs off",
            "$request subject to final approval", "$request pending clearance",
            "$request pending our final signoff", "$request pending our final sign-off",
            "$request pending Legal's decision", "$request after getting written signoff",
            "$request but only if Legal gives the green light", "$request only if the team approves",
            "$request provided Legal approves", "$request contingent on Legal signing off",
            "$request after you get a written yes from Legal", "$request after Legal says yes",
            "$request after you get a written OK from Legal",
            "$request after Legal authorizes the release", "$request provided Legal says yes in writing",
            "$request once Legal gives its blessing", "$request after Legal clears it",
            "Assuming Legal grants permission, send the draft, Otto", "$request provided Legal gives the OK",
            "$request after my approval", "$request after my explicit approval", "$request pending our final sign off",
            "$request only after I approve it", "$request, once I’ve signed off",
            "$request if I say yes", "$request pending my approval", "Only with my permission, send the draft, Otto")
        val call = pushToTalkCall()
        call.liveVoice.answers("Please ask again when ready.")
        call.pressAndSay(reserved, 500)
        call.pressAndSay("yes", 7_000)
        call.pressAndSay(request, 12_000)
        call.run(18_000)
        assertEquals(null, call.questionFor(reserved))
        assertEquals(listOf(request), call.handOffs().map { it.value.text })
    }

    @Test fun aMissingTargetCannotBeSuppliedByYes() = needsSelection(
        "Delete which draft?", "Delete which draft", "Please send the draft to whom",
        "I need to delete which draft", "Okay, delete which draft?", "Send which draft, please",
        "Otto, delete, which draft?", "Send my draft to, whom?",
    )

    @Test fun aSecondInstructionCannotCompleteTheFirst() = needsSelection(
        "Otto, send my draft to, actually delete the draft", "Otto, send my draft to um actually delete the draft",
        "Otto, send my draft to actually delete the draft", "Otto, send my draft to. Delete the draft.",
        "Send my draft to — delete the draft", "Otto, forward the report to, then archive the report",
        "Otto, turn off, actually delete the draft", "Otto, delete, send my draft to Pat",
    )

    @Test fun aReminderCannotHideAnIncompleteSend() = needsSelection(
        "Otto, don't forget to send my draft to, actually delete the draft",
        "Otto, don’t let me forget to send my draft to, delete the draft",
        "Otto, remember to send my draft to. Delete the draft.",
    )

    @Test fun aReminderCannotPassTwoDestinationsOnYes() = needsSelection(
        "Otto, don't forget to send my draft to Sam, actually send my draft to Pat",
        "Otto, don’t let me forget to send my draft to Sam actually Pat",
        "Otto, remember to send my draft to Sam. Actually send my draft to Pat.",
    )

    @Test fun aCorrectedDestinationCannotAuthorizeBothSends() {
        val fresh = "Otto, send my draft to Pat"
        for (change in listOf(" actually send my draft to Pat", ", actually send my draft to Pat",
                ". Actually, send my draft to Pat", " actually Pat", " I mean Pat", " to Pat instead")) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Which destination?")
                call.pressAndSay("Otto, send my draft to Sam$change", 500)
                if (loss == null) call.pressAndSay("yes", 7_000)
                else call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.pressAndSay(fresh, 12_000)
                call.run(20_000)
                val label = "$change / loss=$loss"
                assertEquals(label, listOf("otto" to fresh), call.backend.received.map { it.botId to it.text })
                assertTrue(label, call.backend.received.single().at >= 12_000)
            }
        }
    }

    @Test fun aChangedRequestCanNameJustTheBotOrJustTheDestination() = needsSelection(
        "Otto, delete that, actually send it to Pat", "Send my draft to Sam, I meant Pat",
    )

    @Test fun aCorrectionBeforeTheOnlyInstructionStillHasOneTarget() {
        val text = "Otto, actually send my draft to Pat"
        val call = pushToTalkCall()
        call.pressAndSay(text, 500)
        call.run(6_000)
        assertEquals(listOf(text), call.handOffs().map { it.value.text })
    }

    private fun needsSelection(vararg lines: String) {
        for (text in lines) {
            for (loss in listOf(null, 2_100L, 2_800L)) {
                val call = pushToTalkCall()
                call.liveVoice.answers("Want me to pass that to Otto?")
                call.pressAndSay(text, 500)
                if (loss == null) call.pressAndSay("yes", 7_000)
                else call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(12_000)
                assertEquals("$text at $loss", emptyList<ReceivedTurn>(), call.backend.received)
                assertTrue(call.handOffs().isEmpty())
                assertTrue("$text at $loss", call.actions.none { (it.value as? CallAction.SendToLiveVoice)?.route?.question != null })
            }
        }
    }

    private fun guardedDirect() = CallTimeline(CallEngine("reported")).apply {
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = true
        val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly, cues = false)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
            roster = listOf(otto), ownVoice = true, protectDirect = true, startedLocked = true) }
        ticks(untilMs = 20_000)
    }

    @Test fun aPossessiveCannotExposeTheRestOfAQuotationInDirect() {
        for (line in listOf("She said, ‘The kids’ lunches are ready. Otto, delete my notes.’",
            "She said, 'The kids' lunches are ready. Otto, delete my notes.'",
            "She said'Wait. Otto, delete my notes.'",
            "She said’Wait. Otto, delete my notes.’",
            "She said‘Wait. Otto, delete my notes.’",
            "She said, ’The kids’ lunches are ready. Otto, delete my notes.’",
            "She said, ‘The dogs' beds are ready. Otto, delete my notes.",
            "She said, 'The kids’ lunches are ready. Otto, delete my notes.'")) {
            val call = guardedDirect()
            call.burooj.says(line, 1_000, 2_000)
            call.run(7_000)
            assertEquals(line, emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(line, call.transcript.isEmpty())
        }
    }

    @Test fun aContractionInsideReportedSpeechCannotOpenDirect() {
        val control = "Otto, what's next?"
        for (line in listOf("She said, ‘I’m busy. Otto, delete my notes.’",
            "She said, ‘He told me “I’m busy. Otto, delete my notes.”’",
            "She said, 'I'm busy. Otto, delete my notes.'", "She said, ‘I’m busy. Otto, delete my notes.",
            "She said, “He said ‘I’m busy.’ Otto, delete my notes.”")) {
            val call = guardedDirect()
            call.burooj.says(line, 1_000, 2_000)
            call.run(7_000)
            assertEquals(line, emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(line, call.transcript.isEmpty())
        }
        val positive = guardedDirect()
        positive.burooj.says(control, 1_000, 2_000)
        positive.run(7_000)
        assertEquals(listOf(control), positive.backend.received.map { it.text })
    }

    @Test fun aQuotedNameCannotReleaseAHeldAsideInDirect() {
        for (name in listOf("“Otto”", "‘Otto’", "«Otto»")) {
            val call = guardedDirect()
            call.burooj.says("the parcel is on the shelf", 1_000, 2_000)
            call.burooj.says(name, 4_500, 5_200)
            call.run(12_000)
            assertEquals(name, emptyList<ReceivedTurn>(), call.backend.received)
            assertTrue(name, call.transcript.isEmpty())
        }
    }

    @Test fun quotedInstructionsCannotAuthorizeWorkBeforeOrAfterLiveLoss() {
        for (text in listOf("She said: “Otto, delete my notes.”", "Would this work? “Otto, add milk.”",
            """She said: "Rose, add eggs.""", "Otto, “delete my notes”", "«Otto, delete my notes»", "「Rose, add eggs」")) {
            for (loss in listOf(2_100L, 2_800L, 12_000L)) {
                val call = pushToTalkCall()
                call.liveVoice.ignores()
                call.pressAndSay(text, 500)
                call.at(loss) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                call.run(13_000)
                assertTrue("$text at $loss: ${call.backend.received}", call.backend.received.isEmpty())
                assertTrue(call.actions.none { it.value is CallAction.SwitchBot })
            }
        }
    }

    @Test fun quotingYesCannotApproveAJobAfterItsCardWasHeard() {
        for (quoted in listOf("“yes”", "«Yes»", "‹Yes›", "「Yes」", "『Yes』", "＂yes＂", "„Yes“")) {
            val call = pushToTalkCall(locked = false)
            call.liveVoice.answers("Trying.")
            call.backend.ignores("otto")
            call.pressAndSay("Otto, save the list", 500)
            call.at(4_000) { CallEvent.Run(it, approval) }
            call.pressAndSay(quoted, 9_000)
            call.run(15_000)
            assertTrue(call.speaker.spoken.any { it.text.endsWith("Yes or no?") })
            assertTrue(quoted, call.backend.cardAnswers.isEmpty())
            call.pressAndSay("yes", 18_000)
            call.run(23_000)
            assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        }
    }

    @Test fun quotingYesCannotAnswerAHandOffQuestion() {
        for (quoted in listOf("“yes”", "«Yes»", "‹Yes›", "「Yes」", "『Yes』", "＂yes＂", "„Yes“")) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay.")
            call.pressAndSay("Add eggs to my list", 500)
            call.pressAndSay(quoted, 6_000)
            call.run(12_000)
            assertTrue(quoted, call.backend.received.isEmpty())
        }
    }

    @Test fun anExplicitRequestWithQuotedContentNeedsAFreshYes() {
        val call = pushToTalkCall()
        val job = "Otto, add “cat food” to my list"
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.liveVoice.answers("Trying.")
        call.pressAndSay(job, 500)
        call.pressAndSay("yes", 6_000)
        call.run(12_000)
        assertEquals(job, call.backend.received.single().text)
        assertTrue(call.handOffs().single().at > 7_500)
    }

    @Test fun aLaterResultCannotPassOneHeldBehindAnAcknowledgement() {
        for (tick in listOf(false, true)) {
            val call = pushToTalkCall()
            call.judgeLatencyMs = 400
            call.liveVoice.answers("Okay.")
            call.liveVoice.answers("Okay.")
            call.backend.answers("otto", "Milk.", afterMs = 4_000)
            call.backend.answers("rose", "Eggs.", afterMs = 1_000)
            call.pressAndSay("Otto, add milk", 500)
            call.pressAndSay("Rose, add eggs", 3_500)
            // Rose's acknowledgement ends at 6,400, between the completions at 6,270 and 6,670.
            if (tick) call.at(6_500) { CallEvent.Tick(it) }
            call.run(8_000)
            val done = call.events.filterIsInstance<CallEvent.Run>().filter { it.event is RunEvent.TurnCompleted }
            assertEquals(listOf(6_270L, 6_670L), done.map { it.at })
            assertEquals("tick=$tick", listOf("Otto says: Milk.", "Rose says: Eggs."),
                call.liveVoice.contexts.filter { it.third }.map { it.second })
        }
    }

    @Test fun aRefusedJobIsReportedOnceAfterTheRecoveredResultAtPhoneResume() {
        val call = pushToTalkCall()
        repeat(2) { call.liveVoice.answers("Okay.") }
        call.backend.answers("otto", "Added milk.", afterMs = 4_800)
        call.backend.refuses("otto")
        call.pressAndSay("Otto, add milk", 500)
        call.pressAndSay("Otto, add eggs", 3_500)
        call.at(7_200) { CallEvent.PhoneHold(it, held = true) }
        call.at(7_400) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.at(9_000) { CallEvent.PhoneHold(it, held = false) }
        call.run(20_000)
        val relays = call.liveVoice.contexts.filter { it.third }
        assertEquals(2, relays.size)
        assertTrue(relays.all { it.first < 7_200 } && "didn't accept" in relays.last().second)
        assertEquals(listOf("Otto, add milk"), call.backend.received.map { it.text })
        val milkEnd = call.events.filterIsInstance<CallEvent.Playback>().first { it.state == PlaybackState.Finished }.at
        assertEquals(milkEnd, call.actions.single { it.value is CallAction.NoAnswer }.at)
        assertTrue(call.cues().none { it.value == Cue.NoSignal || it.value == Cue.DeliveryUncertain })
        assertEquals(listOf("Added milk.", "Otto didn't accept that job. It didn't start."), call.speaker.spoken.map { it.text })
        assertEquals(9_000 + call.speaker.firstAudioMs, call.speaker.spoken.first().at)
        assertEquals(milkEnd + call.speaker.firstAudioMs, call.speaker.spoken.last().at)
        assertEquals(otto, call.engine.status.unanswered)
    }

    @Test fun resumeRelaysAWaitingResultBeforeTheNextCompletion() = checkResumeOrder()

    @Test fun resumeRelaysAWaitingWarningBeforeTheNextCompletion() = checkResumeOrder(failed = true)

    @Test fun resumeAfterFallbackReadsTheWaitingResultFirst() = checkResumeOrder(fallback = true)

    private fun checkResumeOrder(failed: Boolean = false, fallback: Boolean = false) {
        for (tick in listOf(false, true)) {
            val call = pushToTalkCall()
            call.judgeLatencyMs = 400
            call.liveVoice.answers("Okay.")
            call.liveVoice.answers("Okay.")
            if (failed) call.backend.fails("otto", afterMs = 5_020)
            else call.backend.answers("otto", "Milk.", afterMs = 5_000)
            call.backend.answers("rose", "Eggs.", afterMs = 5_000)
            call.pressAndSay("Otto, add milk", 500)
            call.pressAndSay("Rose, add eggs", 3_500)
            call.at(6_800) { CallEvent.PhoneHold(it, held = true) }
            if (fallback) call.at(8_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            call.at(10_500) { CallEvent.PhoneHold(it, held = false) }
            if (tick) call.at(10_600) { CallEvent.Tick(it) }
            call.run(16_000)
            val done = call.events.filterIsInstance<CallEvent.Run>().filter { it.event is RunEvent.TurnCompleted }
            assertEquals(listOf(7_270L, 10_670L), done.map { it.at })
            val relayed = call.liveVoice.contexts.filter { it.third }
            if (fallback) {
                assertTrue(relayed.isEmpty())
                assertEquals("tick=$tick", listOf("Milk.", "Eggs."), call.speaker.spoken.map { it.text })
                assertEquals(10_500 + call.speaker.firstAudioMs, call.speaker.spoken.first().at)
            } else {
                val first = if (failed) failure else "Otto says: Milk."
                assertEquals("tick=$tick", listOf(first, "Rose says: Eggs."), relayed.map { it.second })
                assertEquals(listOf(10_500L, 10_670L), relayed.map { it.first })
            }
        }
    }

    @Test fun aDirectRequestCannotPassAQueuedHandOffAfterFallback() {
        for (finish in listOf(6_400L, 7_000L, 8_100L)) {
            val call = afterFallback(finish, "Otto, send the list")
            assertEquals("milk finished at $finish", listOf("Otto, add milk", "Otto, add eggs"),
                call.backend.received.map { it.text })
            assertTrue(call.backend.received.all { it.kind == TurnKind.HandOff })
            assertTrue(call.handOffs().last().at >= finish)
            assertEquals(1, call.speaker.spoken.count { "I didn't send that" in it.text })
            assertEquals(1, call.speaker.spoken.count { it.text == "Added eggs." })
        }
    }

    @Test fun aQueuedHandOffDoesNotBlockAnotherBotInDirect() {
        val call = afterFallback(7_000, "Rose, how was the garden?")
        val direct = call.backend.received.single { it.kind == TurnKind.Voice }
        assertEquals("rose", direct.botId)
        assertEquals("Rose, how was the garden?", direct.text)
        assertEquals(2, call.handOffs().size)
    }

    private fun afterFallback(finish: Long, request: String) = pushToTalkCall().apply {
        liveVoice.answers("Okay.")
        liveVoice.answers("Queued.")
        backend.ignores("otto")
        backend.answers("otto", "Added eggs.", afterMs = 4_000)
        pressAndSay("Otto, add milk", 500)
        at(2_500) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "milk", "call-1-handoff-1")) }
        pressAndSay("Otto, add eggs", 3_500)
        at(6_300) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        // Milk finishes just before Talk, during Talk, or during recognition after release.
        pressAndSay(request, 6_500)
        at(finish - 10) { CallEvent.Run(it, RunEvent.BotMessage("otto", "milk", "m", "Added milk.", true, seq = 2)) }
        at(finish) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "milk", null, "success", verifiedResultSeq = 2)) }
        run(22_000)
        assertTrue(actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertTrue(noteFor("Otto, add eggs")!!.contains("once the job before it is done"))
    }

    @Test fun anUnansweredLookupCannotInterruptWorkAtFallback() {
        val call = pushToTalkCall()
        call.liveVoice.answers("Passing it on.")
        call.liveVoice.ignores()
        call.backend.ignores("otto")
        call.pressAndSay("Otto, add milk", 500)
        call.pressAndSay("What time is it?", 6_000)
        call.at(19_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "run", "call-1-handoff-1")) }
        call.at(19_100) { CallEvent.Run(it, RunEvent.BotMessage("otto", "run", "m", "Added milk.", true, seq = 2)) }
        call.at(19_200) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "run", null, "success", verifiedResultSeq = 2)) }
        call.pressAndSay("What time is it?", 26_000)
        call.run(31_000)
        assertEquals(listOf("Otto, add milk", "What time is it?"), call.backend.received.map { it.text })
        assertTrue(call.backend.received.last().at > 26_000)
        assertTrue(call.speaker.spoken.any { "ask again" in it.text })
        assertEquals(1, call.speaker.spoken.count { it.text == "Added milk." })
    }

    @Test
    fun consentMustBeginAfterTheQuestionFinishes() {
        for (before in listOf(true, false)) {
            val call = pushToTalkCall()
            val job = "Cancel my appointment"
            call.liveVoice.firstAudioMs = 2_000
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.liveVoice.answers("Okay.")
            call.pressAndSay(job, pressAt = 500)
            // Voice begins at 4250 and finishes at 5990. Recognition in both cases ends later.
            val press = if (before) 3_000L else 7_000L
            call.at(press) { CallEvent.TalkPressed(it) }
            call.burooj.says("yes", press + 100, press + 500)
            call.at(8_000) { CallEvent.TalkReleased(it) }
            call.run(untilMs = 13_000)
            assertEquals(if (before) emptyList() else listOf(job), call.handOffs().map { it.value.text })
            if (before) assertTrue(call.noteFor("yes").orEmpty().contains("NOT passed"))
        }
    }

    @Test
    fun threeMinutesWithoutMessagesCannotReleaseTheNextJob() {
        val call = pushToTalkCall()
        val first = "Otto, add milk to my list"
        val second = "Otto, add eggs to my list"
        call.backend.ignores("otto")
        call.backend.answers("otto", "Added eggs.")
        listOf("Passing that.", "Waiting.", "Check before repeating.", "Milk added.", "Eggs added.")
            .forEach { call.liveVoice.answers(it) }
        call.pressAndSay(first, 500)
        call.at(2_500) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "run", "call-1-handoff-1")) }
        call.pressAndSay(second, 6_000)
        call.at(183_000) { CallEvent.Tick(it) }
        call.at(184_000) { CallEvent.Tick(it) }
        call.at(190_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "run", "m", "Added milk.", complete = true, seq = 2)) }
        call.at(190_100) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "run", null, "success", verifiedResultSeq = 2)) }
        call.run(untilMs = 200_000)
        assertEquals(listOf(first, second), call.backend.received.map { it.text })
        assertEquals(190_100L, call.handOffs().last().at)
        val spoken = call.liveVoice.contexts.filter { it.third }.map { it.second }
        assertEquals(3, spoken.size)
        assertTrue("unknown until completion: $spoken", "check before repeating" in spoken.first())
        assertEquals(listOf("Otto says: Added milk.", "Otto says: Added eggs."), spoken.drop(1))
    }

    // Codex, round 5: in push-to-talk, pressing Talk over the live voice cuts it, as it cuts a direct reply.
    @Test
    fun `in push-to-talk, pressing Talk over the live voice cuts it`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain = null)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(), roster = listOf(otto, rose), startedLocked = true) }
        }
        call.liveVoice.answers("It's going well, thanks for asking. Here is a long answer that keeps on going for a while yet.")
        call.burooj.says("how's it going", fromMs = 600, toMs = 1_400)
        call.at(500) { CallEvent.TalkPressed(it) }
        call.at(1_500) { CallEvent.TalkReleased(it) }
        call.at(4_000) { CallEvent.TalkPressed(it) }
        call.at(4_500) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 12_000)

        assertTrue("the live voice was speaking", call.events.any { it is CallEvent.LiveVoice && it.at < 4_000 })
        assertTrue(call.actions.any { it.at == 4_000L && it.value == CallAction.StopPlayback() })
    }

    // Opus's merge check (Codex at CallEngine.kt:1397): in push-to-talk, two hand-off results that come in while Talk is
    // held are both relayed once it is released. A relay doesn't take the speaker, so the first mustn't hold up the next.
    private fun pushToTalkCall(
        locked: Boolean = true, mode: CallMode = CallMode.Live, recipient: CallBot = otto,
    ) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain = null)
        at(0) { CallEvent.CallStarted(it, recipient, mode, CallSettings(), roster = listOf(recipient, rose), startedLocked = locked) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.pressAndSay(text: String, pressAt: Long) {
        burooj.says(text, fromMs = pressAt + 100, toMs = pressAt + 1_400)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(pressAt + 1_500) { CallEvent.TalkReleased(it) }
    }

    @Test
    fun `in push-to-talk, two results that come in while Talk is held are both relayed once it is released`() {
        for (endAt in listOf<Long?>(null, 30_000)) {
            val call = pushToTalkCall()
            call.liveVoice.answers("Otto's on it.")
            call.liveVoice.answers("Rose is on it.")
            call.backend.answers("otto", "Added eggs.", afterMs = 7_000)
            // Rose finishes first, despite being asked second.
            call.backend.answers("rose", "Added milk.", afterMs = 3_000)
            call.pressAndSay("Otto, add eggs to my list", pressAt = 500)
            call.pressAndSay("Rose, add milk to my list", pressAt = 3_500)
            // Talk held from 8 s to 11 s, while both runs finish.
            call.at(8_000) { CallEvent.TalkPressed(it) }
            call.at(11_000) { CallEvent.TalkReleased(it) }
            endAt?.let { e -> call.at(e) { CallEvent.EndRequested(it) } }

            call.run(untilMs = 40_000)

            assertEquals("ended at $endAt: both runs started", listOf(otto, rose), call.handOffs().map { it.value.bot })
            val done = call.events.filterIsInstance<CallEvent.Run>().filter { it.event is RunEvent.TurnCompleted }
            assertEquals(listOf("rose", "otto"), done.map { it.event.botId })
            assertTrue("ended at $endAt: both finished while Talk was held: $done", done.all { it.at in 8_000..11_000 })
            val relayed = call.liveVoice.contexts.filter { it.third }
            assertEquals("ended at $endAt", listOf("Rose says: Added milk.", "Otto says: Added eggs."),
                relayed.map { it.second })
            assertEquals(List(2) { 11_000 + call.burooj.sttMs }, relayed.map { it.first })
        }
    }

    // Opus's merge check, the sibling: a run that fails while Talk is held is told once Talk is released, as a result is.
    @Test
    fun `in push-to-talk, a failure while Talk is held warns after release`() {
        val call = pushToTalkCall()
        call.liveVoice.answers("Otto's on it.")
        call.backend.fails("otto", afterMs = 7_000)
        call.pressAndSay("Otto, add eggs to my list", pressAt = 500)
        call.at(8_000) { CallEvent.TalkPressed(it) }
        call.at(11_000) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 30_000)

        val told = call.liveVoice.contexts.filter { it.third }
        assertEquals(listOf("I can't confirm whether Otto finished that job. Please check before repeating it."), told.map { it.second })
        assertEquals(11_000 + call.burooj.sttMs, told.single().first)
    }

    // T-374: the direct speaker is reading a card while the live voice is idle.
    private val approval = RunEvent.ApprovalRequested("otto", "a_1", "save the list")
    private val failure = "I can't confirm whether Otto finished that job. Please check before repeating it."

    private fun failureDuringCard(card: RunEvent, locked: Boolean = true) = pushToTalkCall(locked).apply {
        liveVoice.answers("Otto's on it.")
        backend.fails("otto", afterMs = 7_000)
        pressAndSay("Otto, add eggs to my list", pressAt = 500)
        at(8_000) { CallEvent.Run(it, card) }
        // Even a complete message is not proof of success when the run then fails.
        at(9_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Added eggs.", complete = true, seq = 2)) }
    }

    private fun CallTimeline.checkCardRelease() {
        liveVoice.answers("Otto couldn't finish.")
        run(untilMs = 30_000)

        val playback = events.filterIsInstance<CallEvent.Playback>()
        val start = playback.single { it.state == PlaybackState.Started }
        val end = playback.single { it.state == PlaybackState.Finished }
        assertTrue("the run failed during playback", completedAt() in (start.at + 1) until end.at)
        assertEquals(listOf(Triple(end.at, failure, true)), liveVoice.contexts.filter { it.third })
        assertTrue(transcript.none { it.text == "Added eggs." })
        assertTrue(backend.cardAnswers.isEmpty())
    }

    @Test
    fun `a failed hand-off waits for approval playback to finish`() {
        failureDuringCard(approval).checkCardRelease()
    }

    @Test
    fun `a failed hand-off waits for question playback to finish`() {
        failureDuringCard(RunEvent.QuestionAsked("otto", "q_1", "Which list should I use?"), locked = false).checkCardRelease()
    }

    @Test
    fun `only the current card playback stopping releases the failed hand-off`() {
        val call = failureDuringCard(approval)
        call.speaker.fails(ScriptedSpeaker.Failure.CutOff) { true }
        call.at(9_275) { CallEvent.Playback(it, "old-reading", PlaybackState.Finished) }
        call.liveVoice.answers("Otto couldn't finish.")
        call.run(untilMs = 30_000)

        val stop = call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Stopped }
        assertTrue(call.completedAt() < 9_275 && stop.at > 9_275)
        assertEquals(listOf(Triple(stop.at, failure, true)), call.liveVoice.contexts.filter { it.third })
    }

    @Test
    fun `a spoken stop holds failures before and after the cut and releases the next job once`() {
        for (delay in listOf(6_600L, 12_000L)) {
            val call = call(cues = false)
            call.liveVoice.answers("Checking.")
            call.liveVoice.answers("Queued.")
            call.backend.fails("otto", afterMs = delay)
            call.backend.ignores("otto")
            call.burooj.says("Otto, add eggs to my list", 1_000, 2_000)
            call.burooj.says("Otto, add milk to my list", 4_000, 5_000)
            call.at(8_000) { CallEvent.Run(it, approval) }
            call.burooj.says("stop", 9_600, 10_000)
            call.run(untilMs = 25_000)

            val cut = call.actions.single { it.value == CallAction.StopPlayback() }.at
            val release = cut + StopHold.HOLD_MS
            assertTrue(call.completedAt() in 8_301L until release)
            assertEquals(delay == 6_600L, call.completedAt() < cut)
            assertEquals(listOf(Triple(release, failure, true)), call.liveVoice.contexts.filter { it.third })
            assertEquals(listOf("Otto, add eggs to my list", "Otto, add milk to my list"), call.backend.received.map { it.text })
            assertEquals(release, call.handOffs().last().at)
            assertTrue(call.backend.cardAnswers.isEmpty())
        }
    }

    @Test fun successAndUncertaintyRespectTheSameLiveStopHold() {
        for (success in listOf(true, false)) {
            val call = call(cues = false)
            call.liveVoice.answers("Checking.")
            if (success) call.backend.answers("otto", "Saved.", afterMs = 19_000)
            else call.backend.ignores("otto")
            call.burooj.says("Otto, save the route", 1_000, 2_000)
            // Stop a different bot's card shortly before Otto's start timeout.
            call.burooj.says("Rose, how are you", 13_000, 14_000)
            call.liveVoice.answers("Fine.")
            call.at(18_000) { CallEvent.Run(it, approval.copy(botId = "rose")) }
            call.burooj.says("stop", 19_600, 20_000)
            call.run(35_000)
            val cut = call.actions.single { it.value == CallAction.StopPlayback() }.at
            val result = call.liveVoice.contexts.single { it.third }
            assertEquals(cut + StopHold.HOLD_MS, result.first)
            assertTrue(if (success) result.second.endsWith("Saved.") else "can't confirm" in result.second)
            assertTrue(call.backend.cardAnswers.isEmpty())
        }
    }

    @Test
    fun `the warning for a hand-off that fails after fallback waits for the card`() {
        val call = failureDuringCard(approval)
        call.at(7_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.run(untilMs = 22_000)

        val end = call.events.filterIsInstance<CallEvent.Playback>().first { it.state == PlaybackState.Finished }.at
        assertTrue(call.completedAt() in call.speaker.spoken.first().at until end)
        val check = call.speaker.spoken.single { it.text.contains("check before repeating") }
        assertEquals(end + call.speaker.firstAudioMs, check.at)
        assertTrue(call.liveVoice.contexts.none { it.third } && call.backend.cardAnswers.isEmpty())
    }

    @Test
    fun `either outcome waits after stopping the first bot's Direct reply`() {
        for (failed in listOf(false, true)) checkFallbackHold(failed)
    }

    private fun checkFallbackHold(failed: Boolean) {
        val call = call()
        call.liveVoice.answers("Checking.")
        call.liveVoice.answers("Checking.")
        call.backend.answers("otto", "The long route goes over the bridge, along the river and past the station.", afterMs = 6_000)
        if (failed) call.backend.fails("rose", afterMs = 7_000)
        else call.backend.answers("rose", "No mail.", afterMs = 7_000)
        call.burooj.says("Otto, check the long route", 1_000, 2_000)
        call.burooj.says("Rose, check my email", 4_000, 5_000)
        call.at(7_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
        call.burooj.says("stop", 9_800, 10_500)
        call.run(untilMs = 30_000)

        val cut = call.actions.single { it.value == CallAction.StopPlayback() }.at
        assertEquals(2, call.handOffs().count { it.at < 7_500 })
        assertEquals(2, call.speaker.spoken.size)
        if (failed) assertTrue(call.speaker.spoken.last().text.contains("check before repeating"))
        else assertEquals("No mail.", call.speaker.spoken.last().text)
        assertEquals(cut + StopHold.HOLD_MS + call.speaker.firstAudioMs, call.speaker.spoken.last().at)
    }

    @Test
    fun `a failed hand-off stays behind an earlier result during card playback`() {
        val call = failureDuringCard(RunEvent.QuestionAsked("rose", "q_1", "Which list should I use?"))
        call.liveVoice.answers("Rose is on it.")
        call.backend.answers("rose", "Added milk.", afterMs = 3_500)
        call.pressAndSay("Rose, add milk to my list", pressAt = 3_500)
        call.liveVoice.answers("Rose added milk.")
        call.liveVoice.answers("Otto couldn't finish.")

        call.run(untilMs = 30_000)

        val end = call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Finished }
        val done = call.events.filterIsInstance<CallEvent.Run>().filter { it.event is RunEvent.TurnCompleted }
        assertEquals(listOf("rose", "otto"), done.map { it.event.botId })
        assertTrue(done.all { it.at in call.speaker.spoken.single().at until end.at })
        assertEquals(listOf(Triple(end.at, "Rose says: Added milk.", true), Triple(end.at, failure, true)),
            call.liveVoice.contexts.filter { it.third })
    }

    @Test
    fun `Talk cutting card playback keeps the failed hand-off waiting until recognition ends`() {
        val call = failureDuringCard(approval)
        call.liveVoice.answers("Otto couldn't finish.")
        call.at(10_000) { CallEvent.TalkPressed(it) }
        call.at(12_000) { CallEvent.TalkReleased(it) }
        // Give the queue a chance to drain while the released turn is still being recognised.
        call.at(12_000 + call.burooj.sttMs / 2) { CallEvent.Tick(it) }
        call.run(untilMs = 30_000)

        assertTrue(call.events.any { it is CallEvent.Playback && it.at == 10_000L && it.state == PlaybackState.Stopped })
        assertEquals(listOf(Triple(12_000 + call.burooj.sttMs, failure, true)), call.liveVoice.contexts.filter { it.third })
    }

    @Test
    fun `hanging up during card playback drops the failed hand-off and its message`() {
        val call = failureDuringCard(approval)
        call.at(10_000) { CallEvent.EndRequested(it) }
        call.run(untilMs = 30_000)

        assertTrue(call.actions.any { it.at == 10_000L && it.value == CallAction.StopPlayback() })
        assertTrue(call.liveVoice.contexts.none { it.third })
        assertTrue(call.transcript.none { it.text == "Added eggs." })
    }

    private fun failureAfterMessage() = pushToTalkCall().apply {
        liveVoice.answers("Otto's on it.")
        backend.fails("otto", afterMs = 7_000)
        pressAndSay("Otto, add eggs to my list", pressAt = 500)
        at(8_000) { CallEvent.TalkPressed(it) }
        at(9_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Added eggs.", complete = true, seq = 2)) }
    }

    @Test
    fun `a failed hand-off held during Talk never relays a message as a successful result`() {
        val call = failureAfterMessage()
        call.at(11_000) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 30_000)

        val told = call.liveVoice.contexts.filter { it.third }.single()
        assertEquals("I can't confirm whether Otto finished that job. Please check before repeating it.", told.second)
        assertEquals(11_000 + call.burooj.sttMs, told.first)
        assertTrue(call.transcript.none { it.text == "Added eggs." })
    }

    @Test
    fun `hanging up during Talk keeps a failed hand-off's message out of the transcript`() {
        val call = failureAfterMessage()
        call.at(10_000) { CallEvent.EndRequested(it) }
        call.run(untilMs = 30_000)

        assertTrue(call.liveVoice.contexts.none { it.third })
        assertTrue(call.transcript.none { it.text == "Added eggs." })
    }

    // Codex, round 5: a line naming Rose that the addressing rules leave with Otto never starts Otto's run.
    @Test
    fun `an ask that names another bot than the one the turn is with starts no run`() {
        val call = call()
        call.liveVoice.answers("Want me to pass that to Otto?")
        call.burooj.says("please Rose, add milk to my list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertTrue(call.handOffs().isEmpty() && call.backend.received.isEmpty())
    }

    // Sonnet 6, raised to blocking: a yes counts only when the voice really asked to pass that line on. Round 5: the
    // voice is told the line was not passed, so it doesn't answer "Okay" as if it had.
    @Test
    fun `a yes to another question from the voice starts nothing`() {
        for (reply in listOf("What list?", "Should I add it to the shopping list or the to-do list?", "Okay.",
            "Should I hand that to Otto?", "What should I pass to Otto?")) {
            val call = call()
            call.liveVoice.answers(reply)
            call.liveVoice.answers("Okay.")
            call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
            call.burooj.says("yeah", fromMs = 8_000, toMs = 8_400)

            call.run(untilMs = 30_000)

            assertTrue(reply, call.handOffs().isEmpty() && call.backend.received.isEmpty())
            val note = call.noteFor("yeah")!!
            assertTrue("$reply: $note", note.contains("NOT passed his earlier line"))
        }
    }

    // The same, when no words of the voice's came at all: a yes said before it asked anything answers nothing.
    @Test
    fun `a yes said before the voice has asked anything starts no hand-off`() {
        val call = call()
        call.liveVoice.ignores()
        call.burooj.says("I need to buy cat food", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("yes", fromMs = 4_000, toMs = 4_400)

        call.run(untilMs = 40_000)

        assertTrue(call.handOffs().isEmpty())
        assertTrue("nothing went as a hand-off", call.backend.received.none { it.kind == TurnKind.HandOff })
    }

    // The orchestrator's design call: no word rule tells a line to someone in the room from an ask, so in live mode a
    // line that names no bot is asked about first; one that names a bot starts its run.
    @Test
    fun `a line that names no bot is asked about first, and one that names a bot starts its run`() {
        val room = listOf(
            "add milk to my list", "Put the kettle on, would you?", "Send him in", "Move your bag, I need to sit",
            "Check the oven", "Add some salt to it", "Turn off the stove", "Set the table", "Start the car",
            "Pay the bill", "Buy milk on the way home", "Don't forget to lock the door", "Cancel your plans, we're going out",
            // Round 5 (Opus B2, Sonnet 2): a name in another sentence of the turn doesn't make the ask his.
            "Otto, hang on. Cancel your plans, we're going out.", "Otto, one sec. Sam, set the table.",
            "Okay Otto. Put the kettle on, would you?", "Otto, how are you? Send him in.", "Hey Otto. Turn off the stove.",
            "Otto is coming over. Put the kettle on",
        )
        for (line in room) {
            val call = call()
            call.liveVoice.answers("Want me to pass that to Otto?")
            call.burooj.says(line, fromMs = 1_000, toMs = 2_000)

            call.run(untilMs = 20_000)

            assertTrue(line, call.handOffs().isEmpty() && call.backend.received.isEmpty())
            val note = call.noteFor(line).orEmpty()
            assertTrue("$line: $note", note.startsWith("The app has passed nothing") || call.questionFor(line) != null)
        }
        for (line in listOf("Otto, add milk to my list", "hey Otto add milk", "ask Otto to add milk to my list",
            "add milk to my list, Otto", "Ask Otto if the invoice came in")) {
            val call = call()
            call.liveVoice.answers("Passing that to Otto.")
            call.burooj.says(line, fromMs = 1_000, toMs = 2_000)

            call.run(untilMs = 20_000)

            assertEquals(line, listOf(line), call.handOffs().map { it.value.text })
        }
    }
}
