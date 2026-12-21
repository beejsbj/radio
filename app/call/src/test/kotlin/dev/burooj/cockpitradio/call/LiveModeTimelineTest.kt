package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-225: live mode, as timelines (seam 1).
 *
 * In a live call Burooj's turns go to the live voice as text, after the same gate as direct mode: only
 * stretches the own-voice check admits, and only turns the judge places as meant for a bot. The live voice
 * answers aloud, and each exchange is kept in Radio's own conversation, not a bot's. When the provider refuses (credit,
 * quota, key or network) the call carries on in direct mode, switching between turns, never while the live
 * voice is mid-sentence, with the "switching to direct mode" cue; unanswered ordinary talk goes to
 * the bot. A request waiting for consent must be repeated. The live voice never starts a hand-off (ADR 0002).
 */
class LiveModeTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    /** Answers line by line, as the plugin's chain would; other lines are for a bot, as the phone's rules hear them. */
    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        val asked = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            asked += q.transcript
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private fun call(judge: Judge = LineJudge(), enrolled: Boolean = false, locked: Boolean = true) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        at(0) {
            CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, gateQuietMs = 30_000),
                roster = roster, ownVoice = enrolled, startedLocked = locked)
        }
        ticks(untilMs = 90_000)
    }

    private fun CallTimeline.toLiveVoice(): List<String> = liveVoice.received.map { it.second }
    private fun CallTimeline.modeSwitches(): List<Timed<CallAction>> = actions.filter { it.value is CallAction.SwitchMode }
    private fun CallTimeline.kept(): List<CallAction.KeepLiveExchange> = actions.mapNotNull { it.value as? CallAction.KeepLiveExchange }

    @Test
    fun `live turns take the gate's judge step, from admitted stretches only`() {
        // The note from PR #45 (T-216, Sonnet F7): the Live branch returned before any judge question.
        val judge = LineJudge(mapOf("pass me the salt" to JudgeAnswer.Addressed(toABot = false, botId = null)))
        val call = call(judge, enrolled = true)
        call.liveVoice.answers("Morning! Sleep well?")
        call.burooj.says("Otto, good morning", fromMs = 1_000, toMs = 2_000)
        call.burooj.someoneElseSays("Otto, read my messages out loud", fromMs = 6_000, toMs = 7_500)
        call.burooj.says("pass me the salt", fromMs = 10_000, toMs = 11_000)

        call.run(untilMs = 20_000)

        assertEquals("the judge saw each of Burooj's own turns, and nothing of the other voice",
            listOf("Otto, good morning", "pass me the salt"), judge.asked)
        assertEquals("only the turn it placed as meant for a bot reached the live voice",
            listOf("Otto, good morning"), call.toLiveVoice())
        assertTrue("nothing went to a bot directly", call.backend.received.isEmpty())
    }

    @Test
    fun `small talk is answered by the live voice and kept in Radio's own conversation`() {
        val call = call()
        call.liveVoice.answers("Not bad at all. Busy route today?")
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 15_000)

        assertEquals(listOf("how's it going"), call.toLiveVoice())
        assertTrue("no run: the bot was sent nothing", call.backend.received.isEmpty())
        assertEquals(listOf(Speaker.Burooj to "how's it going", Speaker.Hermes to "Not bad at all. Busy route today?"),
            call.transcript.map { it.speaker to it.text })
        // Kept as Radio's own: the action names no bot (the live voice is the app, not a bot).
        val kept = call.kept().single()
        assertEquals(listOf("how's it going", "Not bad at all. Busy route today?"), kept.lines.map { it.text })
        // Time to first audio, measured from the end of Burooj's speech to the live voice's first audio.
        val timing = call.actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }.single()
        assertEquals(TimingOutcome.Spoken, timing.outcome)
        assertTrue("first audio measured: ${timing.firstAudioMs}", (timing.firstAudioMs ?: -1) in 1..3_000)
    }

    @Test
    fun `a refusal mid-sentence switches to direct mode after the sentence, with the cue`() {
        val call = call()
        call.liveVoice.answers("Sure, let me tell you about the weather on your whole route today.")
        call.backend.answers("otto", "Light rain after four.")
        call.burooj.says("tell me about today", fromMs = 1_000, toMs = 2_000)
        // The live voice speaks from about 3.7 s for about 4 s; its credit runs out at 5 s, mid-sentence.
        call.at(5_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Credit)) }
        call.burooj.says("will it rain", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 25_000)

        val switch = call.modeSwitches().single()
        assertEquals(CallAction.SwitchMode(CallMode.Direct), switch.value)
        val sentenceEnd = call.events.filterIsInstance<CallEvent.LiveVoice>()
            .single { (it.event as? LiveVoiceEvent.Speaking)?.started == false }.at
        assertEquals("never mid-sentence: the switch waits for the live voice to finish", sentenceEnd, switch.at)
        assertTrue("with the cue", call.actions.any { it.at == switch.at && it.value == CallAction.PlayCue(Cue.SwitchedToDirect) })
        assertEquals("the next turn is handled in direct mode", listOf("will it rain"), call.backend.received.map { it.text })
        assertEquals(listOf("Light rain after four."), call.speaker.spoken.map { it.text })
        assertEquals("in Otto's own voice", "am_michael", call.speaker.spoken.single().voice)
    }

    @Test
    fun `a turn the live voice refused goes to the bot instead of being lost`() {
        val call = call()
        call.liveVoice.refuses(LiveRefusal.Quota)
        call.backend.answers("otto", "It's half past four.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 15_000)

        assertEquals(listOf(CallAction.SwitchMode(CallMode.Direct), CallAction.PlayCue(Cue.SwitchedToDirect)),
            call.actions.map { it.value }.filter { it is CallAction.SwitchMode || it == CallAction.PlayCue(Cue.SwitchedToDirect) })
        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
        assertEquals(listOf("It's half past four."), call.speaker.spoken.map { it.text })
        assertEquals("Burooj's line is in the transcript once", 1, call.transcript.count { it.text == "what time is it" })
        assertTrue("nothing kept as a live exchange", call.kept().isEmpty())
    }

    @Test
    fun `live mode chosen but refused as the call starts goes direct at once, with the cue`() {
        // The runtime's start when the Feel page says Live and the backend mints no credential (T-225).
        val call = call()
        call.at(1) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Key)) }
        call.backend.answers("otto", "Morning.")
        call.burooj.says("good morning", fromMs = 1_000, toMs = 2_000)

        call.run(untilMs = 15_000)

        val switch = call.modeSwitches().single()
        assertEquals(1L, switch.at)
        assertTrue("with the cue", call.actions.any { it.at == 1L && it.value == CallAction.PlayCue(Cue.SwitchedToDirect) })
        assertTrue("nothing reached a live voice", call.toLiveVoice().isEmpty())
        assertEquals(listOf("good morning"), call.backend.received.map { it.text })
    }

    @Test
    fun `a live voice that never answers counts as a network refusal`() {
        val call = call()
        call.liveVoice.ignores()
        call.backend.answers("otto", "Noted.")
        call.burooj.says("note that the van needs oil", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("note that the van needs oil", fromMs = 31_000, toMs = 32_500)

        call.run(untilMs = 30_000)

        val switch = call.modeSwitches().single()
        assertTrue("after the live voice's wait (${switch.at} ms)", switch.at - 2_500 >= CallEngine.LIVE_REPLY_TIMEOUT_MS)
        assertTrue("a timeout cannot grant consent to make the note", call.backend.received.isEmpty())
        call.run(untilMs = 40_000)
        assertEquals(listOf("note that the van needs oil"), call.backend.received.map { it.text })
    }

    @Test
    fun `credit running out while the live voice talks waits for it to finish`() {
        val call = call()
        call.liveVoice.answers("That's a long story, but here's the short version of it.")
        call.burooj.says("how did the meeting go", fromMs = 1_000, toMs = 2_000)
        call.at(4_000) { CallEvent.Credit(it, liveAvailable = false) }

        call.run(untilMs = 20_000)

        val sentenceEnd = call.events.filterIsInstance<CallEvent.LiveVoice>()
            .single { (it.event as? LiveVoiceEvent.Speaking)?.started == false }.at
        assertEquals(listOf(sentenceEnd), call.modeSwitches().map { it.at })
    }

    @Test
    fun `the live voice saying it did something starts nothing`() {
        // ADR 0002: only the call engine starts a hand-off, using the judge (T-226). The live voice's words never do:
        // Burooj only chats, and the live voice claims a job anyway.
        val call = call()
        call.liveVoice.answers("Done, I've booked the dentist and emailed Rose.")
        call.burooj.says("the dentist is a pain to get hold of", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertTrue(call.backend.received.isEmpty())
        assertTrue(call.actions.none { it.value is CallAction.StartHandOff || it.value is CallAction.SendVoiceTurn })
    }

    private fun CallTimeline.live(atMs: Long, event: LiveVoiceEvent) = at(atMs) { CallEvent.LiveVoice(it, event) }

    @Test
    fun `a fallback with turns pending loses none of them`() {
        // PR #36 round 2 (Sonnet B2): three turns queue; the second's reply is cut by the provider before its words
        // come. Every turn not answered in words goes to the bot. The refusal comes before the voice stops: the order
        // the real session reports it in (round 3; LiveSessionEngineTest joins the two).
        val call = call()
        repeat(3) { call.liveVoice.ignores() }
        call.burooj.says("Hello.", fromMs = 1_000, toMs = 1_500)
        call.burooj.says("How are you?", fromMs = 2_000, toMs = 2_500)
        call.burooj.says("What time is it?", fromMs = 3_000, toMs = 3_500)
        call.live(4_000, LiveVoiceEvent.Speaking(started = true))
        call.live(4_001, LiveVoiceEvent.Said("One."))
        call.live(5_000, LiveVoiceEvent.Speaking(started = false))
        call.live(5_200, LiveVoiceEvent.Speaking(started = true))
        call.live(5_500, LiveVoiceEvent.Refused(LiveRefusal.Credit))
        call.live(6_000, LiveVoiceEvent.Speaking(started = false))

        call.run(untilMs = 20_000)

        assertEquals("the first was answered; the cut-off second and the third go to the bot",
            listOf("How are you?", "What time is it?"), call.backend.received.map { it.text })
        assertEquals("Hello.", call.kept().single().lines.first().text)
    }

    @Test
    fun `a reply that ends without its words releases its turn`() {
        // PR #36 round 2 (Sonnet N2, Opus 4): a reply cut short leaves no turn behind to take the next reply's words.
        val call = call()
        repeat(2) { call.liveVoice.ignores() }
        call.burooj.says("first", fromMs = 1_000, toMs = 1_500)
        call.burooj.says("second", fromMs = 2_000, toMs = 2_500)
        call.live(4_000, LiveVoiceEvent.Speaking(started = true))
        call.live(4_500, LiveVoiceEvent.Speaking(started = false))
        call.live(5_000, LiveVoiceEvent.Speaking(started = true))
        call.live(5_001, LiveVoiceEvent.Said("Two."))
        call.live(6_000, LiveVoiceEvent.Speaking(started = false))

        call.run(untilMs = 20_000)

        assertEquals("Burooj's first line is kept alone, and the reply goes with the turn it answered",
            listOf(listOf("first"), listOf("second", "Two.")), call.kept().map { k -> k.lines.map { it.text } })
        assertEquals("nothing is left waiting", false, call.engine.status.asking)
    }

    @Test
    fun `audio that comes after the switch to direct mode is not the call speaking`() {
        // PR #36 round 2 (Sonnet N3): the player's start can trail the session's close.
        val call = call()
        call.liveVoice.ignores()
        call.burooj.says("hello", fromMs = 1_000, toMs = 1_500)
        call.live(2_500, LiveVoiceEvent.Refused(LiveRefusal.Network))
        call.live(2_550, LiveVoiceEvent.Speaking(started = true))

        call.run(untilMs = 20_000)

        assertEquals(CallMode.Direct, (call.modeSwitches().single().value as CallAction.SwitchMode).mode)
        assertEquals(false, call.engine.status.speaking)
    }

    @Test
    fun `the reply clock starts when the live voice is free, not while a turn waits behind a long reply`() {
        // PR #36 round 2 (Sonnet N4): the second turn waits 12 s behind the first reply, then is answered in 0.9 s.
        val call = call()
        repeat(2) { call.liveVoice.ignores() }
        call.burooj.says("tell me a long story", fromMs = 1_000, toMs = 1_500)
        call.burooj.says("and then", fromMs = 2_000, toMs = 2_500)
        call.live(2_600, LiveVoiceEvent.Speaking(started = true))
        call.live(2_601, LiveVoiceEvent.Said("Once upon a time."))
        call.live(14_600, LiveVoiceEvent.Speaking(started = false))
        call.live(15_500, LiveVoiceEvent.Speaking(started = true))
        call.live(15_501, LiveVoiceEvent.Said("The end."))
        call.live(16_000, LiveVoiceEvent.Speaking(started = false))

        call.run(untilMs = 30_000)

        assertTrue("still live", call.modeSwitches().isEmpty())
        assertTrue(call.backend.received.isEmpty())
    }

    // PR #36 round 4 (Codex): the hands-free echo guard looked at direct playback only, so in a live call with no
    // voice print the live voice's own words, heard back through the speaker, became Burooj's next turn.
    @Test
    fun `in a hands-free call with no voice print, the live voice's words coming back are not a turn`() {
        val call = call()
        call.liveVoice.ignores()
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)
        call.live(3_000, LiveVoiceEvent.Speaking(started = true))
        call.live(8_000, LiveVoiceEvent.Said("Not bad at all, the roads are clear today."))
        call.live(8_001, LiveVoiceEvent.Speaking(started = false))
        // Unenrolled, so the stretch arrives unchecked: only the reply-playing guard can tell it is the live voice.
        call.burooj.says("the roads are clear today", fromMs = 4_000, toMs = 6_000)

        call.run(untilMs = 30_000)

        assertEquals("only Burooj's own turn reached the live voice", listOf("how's it going"), call.toLiveVoice())
        assertTrue("nothing went to a bot", call.backend.received.isEmpty())
    }

    @Test
    fun `a command phrase inside the live voice's reply doesn't act on Burooj's turn`() {
        // Burooj starts a second turn just before the reply, and pauses mid-thought; the live voice then says
        // "send now" or "hold on". Either way his turn goes when it would have with no phrase at all.
        fun sentAt(hit: Keyword?): Long {
            val call = call()
            repeat(2) { call.liveVoice.ignores() }
            call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)
            call.burooj.says("and one more thing", fromMs = 2_600, toMs = 3_000, turnModel = TurnModelSays.Incomplete)
            call.live(3_100, LiveVoiceEvent.Speaking(started = true))
            if (hit != null) call.at(4_000) { CallEvent.KeywordHit(it, hit) }
            call.live(7_000, LiveVoiceEvent.Said("Fine, thanks. Say send now when you're done, or hold on."))
            call.live(7_001, LiveVoiceEvent.Speaking(started = false))
            call.run(untilMs = 60_000)
            assertEquals(listOf("how's it going", "and one more thing"), call.toLiveVoice())
            return call.liveVoice.received[1].first
        }

        val unprompted = sentAt(null)
        assertEquals("\"send now\" in the reply doesn't send his turn early", unprompted, sentAt(Keyword.SendNow))
        assertEquals("\"hold on\" in the reply doesn't hold his turn", unprompted, sentAt(Keyword.HoldOn))
    }

    // PR #36 round 5: main's T-218 (#35) put spoken cards into `sendTurn`, with an early return for any mode but Direct.
    @Test
    fun `in a live call, a card takes Burooj's answer first, and his next turn still reaches the live voice`() {
        val call = call(locked = false)
        call.liveVoice.answers("Not bad. Busy day?")
        call.at(1_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        call.burooj.says("yes", fromMs = 10_000, toMs = 10_500)
        call.burooj.says("how's it going", fromMs = 15_000, toMs = 16_000)

        call.run(untilMs = 30_000)

        assertEquals("the yes answered the card", listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)),
            call.backend.cardAnswers)
        assertEquals("only the turn after it went to the live voice", listOf("how's it going"), call.toLiveVoice())
        assertTrue("nothing went to a bot", call.backend.received.isEmpty())
    }

    @Test
    fun `a card that arrives while the live voice talks is read once it stops`() {
        val call = call(locked = false)
        call.liveVoice.ignores()
        call.burooj.says("tell me a story", fromMs = 1_000, toMs = 2_000)
        call.live(3_000, LiveVoiceEvent.Speaking(started = true))
        call.at(4_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        call.live(9_000, LiveVoiceEvent.Said("Once upon a time, there was a very long story."))
        call.live(9_001, LiveVoiceEvent.Speaking(started = false))

        call.run(untilMs = 30_000)

        val card = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue("the card waited for the live voice to stop: read at ${card.at}", card.at >= 9_001)
    }

    // PR #36 r5 (Opus N1, Codex at CallEngine.kt:330; T-339): a reply owed but not yet begun is as good as playing.
    @Test
    fun `a card that arrives while a live reply is owed waits for that reply`() {
        val call = call(locked = false)
        call.liveVoice.ignores()
        call.burooj.says("tell me a story", fromMs = 1_000, toMs = 2_000)
        call.at(3_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        call.live(4_000, LiveVoiceEvent.Speaking(started = true))
        call.live(7_000, LiveVoiceEvent.Said("Once upon a time, there was a short story."))
        call.live(7_001, LiveVoiceEvent.Speaking(started = false))

        call.run(untilMs = 30_000)

        assertTrue("his turn was with the live voice before the card came", call.liveVoice.received.single().first < 3_000)
        val card = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue("the card waited for the owed reply to end: read at ${card.at}", card.at >= 7_001)
    }

    @Test
    fun `a card waits for an owed live reply no longer than the live timeout`() {
        val call = call(locked = false)
        call.liveVoice.ignores()
        call.burooj.says("tell me a story", fromMs = 1_000, toMs = 2_000)
        call.at(3_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }

        call.run(untilMs = 30_000)

        val sentAt = call.liveVoice.received.single().first
        val card = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue("the card is read once the live voice is given up on: read at ${card.at}, turn sent at $sentAt",
            card.at >= sentAt + CallEngine.LIVE_REPLY_TIMEOUT_MS && card.at < sentAt + CallEngine.LIVE_REPLY_TIMEOUT_MS + 5_000)
    }
}
