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
 * when unsure, the live voice asks, and Burooj's yes makes the engine start it. The run's progress reaches the live
 * voice silently; its result is given to the live voice to say only once the run has finished. Whatever the live
 * voice says on its own, with no run behind it, is never reported as done.
 */
class LiveHandOffTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")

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
        call.burooj.says("add buy cat food to my list", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        val handOff = call.handOffs().single()
        assertEquals(HandOffTarget.Bot(otto), handOff.value.target)
        assertEquals("add buy cat food to my list", handOff.value.text)
        assertEquals("one run, and it is the hand-off the engine started",
            listOf(ReceivedTurn(handOff.at, "otto", "add buy cat food to my list", TurnKind.HandOff)), call.backend.received)
        assertEquals("the live voice still heard the turn", listOf("add buy cat food to my list"), call.liveVoice.received.map { it.second })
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
    fun `the result is given to the live voice to say only after the run has finished`() {
        val call = call()
        call.liveVoice.answers("Otto's on it.")
        call.backend.answers("otto", "Moved the dentist to Thursday at 3.", afterMs = 4_000, tools = listOf("calendar_update"))
        call.liveVoice.answers("All set: the dentist is Thursday at 3.")
        call.burooj.says("move the dentist to thursday", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        val finished = call.completedAt()
        val (spokenAt, said, _) = call.liveVoice.contexts.single { it.third }
        assertTrue("the result went to the live voice at the run's end ($spokenAt ms), not before ($finished ms)", spokenAt >= finished)
        assertTrue("with the bot's own result: $said", "Moved the dentist to Thursday at 3." in said)
        assertTrue("the live voice spoke only after that",
            call.events.filterIsInstance<CallEvent.LiveVoice>().filter { (it.event as? LiveVoiceEvent.Said)?.text?.startsWith("All set") == true }
                .all { it.at > finished })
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
        call.burooj.says("move the dentist to thursday", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        val finished = call.completedAt()
        val silent = call.liveVoice.contexts.filter { !it.third }
        assertTrue("progress was passed on before the end: $silent", silent.isNotEmpty() && silent.all { it.first < finished })
        assertTrue("no \"working\" over the live voice", call.cues().none { it.value == Cue.Working })
    }

    @Test
    fun `a claimed action with no run behind it is never reported as done`() {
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
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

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
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)
        call.at(5_000) { CallEvent.Credit(it, liveAvailable = false) }

        call.run(untilMs = 25_000)

        assertEquals(listOf(TurnKind.HandOff), call.backend.received.map { it.kind })
        assertEquals(listOf("Added milk."), call.speaker.spoken.map { it.text })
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
        call.burooj.says("add buy cat food to my list", fromMs = 1_000, toMs = 2_500)
        val run = "call-1-handoff-1"
        call.at(4_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", run)) }
        call.at(4_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        call.burooj.says("yes", fromMs = 12_000, toMs = 12_400)
        call.at(16_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Added buy cat food.", complete = true)) }
        call.at(16_020) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }

        call.run(untilMs = 30_000)

        val quietAt = call.events.filterIsInstance<CallEvent.LiveVoice>()
            .first { (it.event as? LiveVoiceEvent.Speaking)?.started == false }.at
        val card = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue("the card waited for the live voice: read at ${card.at}, quiet at $quietAt", card.at >= quietAt)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertEquals("the yes went to the card, not to the live voice or a bot",
            listOf("add buy cat food to my list"), call.liveVoice.received.map { it.second })
        assertEquals(1, call.backend.received.size)
        // The result reaches the live voice to say only after the run finished.
        val relay = call.actions.single { (it.value as? CallAction.PassContextToLiveVoice)?.spoken == true }
        assertTrue(relay.at >= 16_020)
        assertEquals("Otto has finished, and says: Added buy cat food.", (relay.value as CallAction.PassContextToLiveVoice).text)
    }

    // PR #45 round 2 (Opus 1, blocking): the engine decides before the turn reaches the live voice, and tells it.

    private fun CallTimeline.noteFor(line: String): String? =
        liveVoice.received.indexOfFirst { it.second == line }.let { liveVoice.notes.getOrNull(it) }

    @Test
    fun `the live voice is told the run started, before it answers the turn`() {
        // Opus's probe: speech-to-text split the filler off, and the old rules read only "okay".
        val call = call()
        call.liveVoice.answers("I'm passing that to Otto.")
        call.backend.answers("otto", "Added milk.", afterMs = 5_000)
        call.burooj.says("okay. add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        val handOff = call.handOffs().single()
        val (sentAt, _) = call.liveVoice.received.single()
        assertTrue("the run started no later than the turn went to the live voice", handOff.at <= sentAt)
        val note = call.noteFor("okay. add milk to the list")!!
        assertTrue(note, note.startsWith("The app has passed this line of Burooj's to Otto as a job"))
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

        assertTrue(call.noteFor("I need to buy cat food")!!.startsWith("The app isn't sure this line of Burooj's is a job for Otto"))
        val handOff = call.handOffs().single()
        assertEquals("the run is of the line he was asked about", "I need to buy cat food", handOff.value.text)
        assertTrue("started on his yes, not before", handOff.at >= 8_400)
        assertTrue(call.noteFor("yes")!!.startsWith("Burooj said yes: the app has passed his earlier line to Otto"))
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

    // Sonnet K6: a run that fails or never answers is told to the live voice as not done.

    @Test
    fun `a failed run is told to the live voice as not done, never as finished`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.fails("otto")
        call.liveVoice.answers("Sorry, Otto couldn't do that.")
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        val told = call.liveVoice.contexts.filter { it.third }.map { it.second }
        assertEquals(listOf("Otto could not finish that job. It is not done; tell Burooj so."), told)
        assertTrue(call.liveVoice.contexts.none { "has finished" in it.second })
    }

    @Test
    fun `a run that never answers is told to the live voice as not done`() {
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.ignores("otto")
        call.liveVoice.answers("Sorry, Otto didn't get to that.")
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 2_000 + CallEngine.TURN_START_TIMEOUT_MS + 5_000)

        val told = call.liveVoice.contexts.filter { it.third }
        assertEquals(listOf("Otto could not finish that job. It is not done; tell Burooj so."), told.map { it.second })
        assertTrue("only once the run's time was up", told.single().first >= 2_000 + CallEngine.TURN_START_TIMEOUT_MS)
    }

    @Test
    fun `a failed run whose word live mode lost before saying it is told in direct mode`() {
        // Opus 5: the voice never said "not done", then live mode was lost, and Burooj heard nothing of it.
        val call = call()
        call.liveVoice.answers("Passing that to Otto.")
        call.backend.fails("otto", afterMs = 3_000)
        call.liveVoice.ignores() // the "not done" is never said
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 30_000)

        assertTrue("live mode was lost", call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertTrue("Burooj hears the no-answer cue", call.cues().any { it.value == Cue.NoSignal })
        assertTrue("the call says Otto didn't answer", call.actions.any { (it.value as? CallAction.NoAnswer)?.bot == otto })
    }
}
