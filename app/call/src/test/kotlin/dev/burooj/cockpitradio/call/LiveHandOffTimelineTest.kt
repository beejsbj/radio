package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-226: hand-offs from live mode, as timelines (seam 1).
 *
 * In a live call the live voice chats, and the call engine decides when there is work: each turn the live
 * voice gets is also put to the judge ("an ask or a change, or just talk?"). An ask starts exactly one run of
 * the bot, from the engine (ADR 0002), through a hand-off target (today a bot). The run's progress reaches the
 * live voice silently; its result is given to the live voice to say only once the run has finished. Whatever the
 * live voice says on its own, with no run behind it, is never reported as done.
 */
class LiveHandOffTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")

    /** Answers "to whom" by the phone's rules, and "an ask?" from [asks]: the lines it hears as work. */
    private class AskJudge(private val asks: Set<String>) : Judge {
        val askedAsk = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer = when (question) {
            is JudgeQuestion.Addressed -> AddressingRules.addressed(question.transcript, question.currentBotId, question.bots)
            is JudgeQuestion.AskOrChange -> {
                askedAsk += question.transcript
                JudgeAnswer.AskOrChange(question.transcript in asks)
            }
            else -> error("unexpected question $question")
        }
    }

    private fun call(judge: Judge, cues: Boolean = true, locked: Boolean = true) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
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
        val call = call(AskJudge(setOf("add buy cat food to my list")))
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
        val call = call(AskJudge(emptySet()))
        call.liveVoice.answers("Pretty good, thanks.")
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 15_000)

        assertTrue(call.handOffs().isEmpty())
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `the result is given to the live voice to say only after the run has finished`() {
        val call = call(AskJudge(setOf("move the dentist to thursday")))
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
        val call = call(AskJudge(setOf("move the dentist to thursday")), cues = true)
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
        val call = call(AskJudge(emptySet()))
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
    fun `a turn that falls back to direct mode is sent once, not also handed off`() {
        val call = call(AskJudge(setOf("add milk to the list")))
        call.liveVoice.refuses(LiveRefusal.Credit)
        call.backend.answers("otto", "Added milk.")
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        assertEquals("one run: the direct turn", listOf(TurnKind.Voice), call.backend.received.map { it.kind })
        assertTrue(call.handOffs().isEmpty())
        assertEquals(listOf("Added milk."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `live mode lost while the bot works, so the result is spoken in the bot's own voice`() {
        val call = call(AskJudge(setOf("add milk to the list")))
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
    fun `a judge that doesn't answer in time leaves it to the phone's rules`() {
        val call = call(AskJudge(emptySet()))
        call.judgeLatencyMs = 60_000
        call.liveVoice.answers("Otto will add it.")
        call.backend.answers("otto", "Added milk.")
        call.liveVoice.answers("Milk's on the list.")
        call.burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 20_000)

        val handOff = call.handOffs().single()
        assertTrue("after the judge's time limit (${handOff.at} ms)", handOff.at >= 2_000 + CallEngine.JUDGE_TIMEOUT_MS - 1_000)
        assertEquals(listOf(TurnKind.HandOff), call.backend.received.map { it.kind })
    }

    @Test
    fun `a hand-off that needs an approval asks it aloud once the live voice is quiet, and the yes goes to the card`() {
        // The ticket's "with the approval spoken if one is needed", on #35's spoken cards (T-218).
        val call = call(AskJudge(setOf("add buy cat food to my list")), locked = false)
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
}
