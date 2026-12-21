package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-310: the wait Burooj hears, from his last word to the answer's first audio, as timelines through
 * the real call engine (seam 1). Cues and progress are recorded beside the wait and never start it; a
 * value the call didn't see is missing with its cause, never 0; a mark says which turn it is about.
 *
 * Scripted timings (see [CallTimeline]): a pause is confirmed 300 ms after Burooj stops and its
 * transcript is ready 250 ms after that; the backend starts a turn 80 ms after it is sent; a cue sounds
 * 40 ms after it is asked for; the reply's first audio comes 300 ms after it is asked to play.
 */
class WaitTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val handsFree = CallSettings(handsFree = true)

    private fun handsFreeCall(settings: CallSettings = handsFree) = CallTimeline(CallEngine("call-1")).apply {
        burooj.handsFree = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings) }
    }

    private fun pushToTalkCall() = CallTimeline(CallEngine("call-1")).apply {
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) }
    }

    private val CallTimeline.timings get() = actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }
    private val CallTimeline.timedAt get() = actions.filter { it.value is CallAction.RecordTiming }.map { it.at }
    private val CallTimeline.marks get() = actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }

    private val reply = "It's eighteen degrees and sunny in Lisbon until the evening."

    /** A live call asks the judge about each turn: here the phone's own rules answer, as with the chain off. */
    private val rulesJudge = object : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            return AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    @Test fun `a warning tone cannot lend its start time to an earlier unplayed cue`() {
        val clock = WaitClock()
        clock.saw(CallEvent.Tick(1_000), listOf(
            CallAction.SendVoiceTurn(otto, "what time is it", "request"),
            CallAction.PlayCue(Cue.HeardYou),
        ))
        clock.saw(CallEvent.Tick(1_300), listOf(CallAction.PlayCue(Cue.DeliveryUncertain)))
        clock.saw(CallEvent.CueSounding(1_340, true, tone = true), emptyList())
        val turn = TurnTiming("request", "otto", 900, 1_000, 1_000, null, TimingOutcome.NoAnswer)
        val action = clock.saw(CallEvent.Tick(2_000), listOf(CallAction.RecordTiming(turn))).single()
        val timing = (action as CallAction.RecordTiming).timing
        assertEquals(listOf(HeardCue(Cue.HeardYou, 1_000, null), HeardCue(Cue.DeliveryUncertain, 1_300, 1_340)), timing.cues)
        assertNull(timing.firstAudioAt)
    }

    // Criterion 1: a pause, a cue, spoken progress, a delayed answer and a playback stall.
    @Test
    fun `the wait runs from the last spoken word to the answer's own first audio, with cues, progress and a stall beside it`() {
        val call = handsFreeCall()
        // A thinking pause: the turn model hears "what's the weather" as unfinished, and the turn stays open.
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("in Lisbon today", fromMs = 3_000, toMs = 4_000)
        // A slow answer: the bot runs a tool (Burooj hears "working on it") and answers 6 s after the turn went.
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.at(6_000) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "web_search", finished = false)) }
        // The reply runs dry 1 s in, for 1.5 s.
        call.speaker.stallAfterMs = 1_000
        call.speaker.stallMs = 1_500

        call.run()

        val timing = call.timings.single()
        assertEquals("the wait counts from his last word, not the pause inside the turn", 4_000L, timing.speechEndedAt)
        assertEquals(4_550L, timing.turnEndedAt)
        assertEquals(4_550L, timing.sentAt)
        assertEquals(4_630L, timing.botStartedAt)
        assertEquals("the bot finished 6.02 s after the turn went", 10_570L, timing.botDoneAt)
        assertEquals(10_570L, timing.speakAt)
        assertEquals("the answer's first audio, 300 ms after it was asked to play", 10_870L, timing.firstAudioAt)
        assertEquals("the wait he heard", 6_870L, timing.firstAudioMs)
        assertEquals(WaitFrom.SpeechEnd, timing.waitFrom)
        assertEquals(
            "the cue and the progress are kept beside the wait, each when asked and when it sounded",
            listOf(
                HeardCue(Cue.HeardYou, askedAt = 4_550, soundedAt = 4_590),
                HeardCue(Cue.Working, askedAt = 6_000, soundedAt = 6_040),
                HeardCue(Cue.Done, askedAt = 10_570, soundedAt = 10_610),
            ),
            timing.cues,
        )
        assertTrue("no cue starts the answer clock: the first sound came 6 s before the answer",
            timing.cues.minOf { it.soundedAt!! } < timing.firstAudioAt!! - 6_000)
        val ended = 10_870L + reply.length * 60 + 1_500
        assertEquals(ended, timing.playbackEndedAt)
        assertEquals(PlaybackEnd.Finished, timing.playbackEnd)
        assertEquals(Stalls(1, 1_500), timing.stalls)
        assertEquals("everything was observed", emptyMap<Measure, MissingCause>(), timing.missing)
        assertEquals("the turn is recorded once, when its reply stopped playing", listOf(ended), call.timedAt)
    }

    @Test
    fun `a mark says whether Burooj was waiting for the answer or hearing it, and which turn it was`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.speaker.stallAfterMs = 1_000
        call.speaker.stallMs = 1_500
        // Sent at 2.55 s, answer at 8.87 s. One mark in the silence before it, one in the stall.
        call.burooj.says("Radio, that felt off", fromMs = 4_000, toMs = 5_000)
        call.burooj.says("Radio, that felt off", fromMs = 9_900, toMs = 10_900)
        // One more after the reply, when nothing waits or plays.
        call.burooj.says("Radio, that felt off", fromMs = 20_000, toMs = 21_000)

        call.run()

        assertEquals(listOf(5_550L, 11_450L, 21_550L), call.marks.map { it.at })
        assertEquals(listOf(MarkMoment.Waiting, MarkMoment.Playing, MarkMoment.Listening), call.marks.map { it.during })
        assertEquals(List(3) { "call-1-turn-1" }, call.marks.map { it.turnId })
        assertEquals(List(3) { CallMode.Direct }, call.marks.map { it.mode })
        assertEquals("only the ask reached Otto", listOf("what's the weather in Lisbon"), call.backend.received.map { it.text })
    }

    // T-351 (Codex and CodeRabbit on #43): a live turn goes to the live voice, not a bot, and is still a turn a mark
    // can be about: waiting for the live voice's reply, hearing it, or after it.
    @Test
    fun `a mark in a live call says whether Burooj was waiting for the live voice or hearing it`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = rulesJudge
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, handsFree, roster = listOf(otto), ownVoice = true) }
        }
        call.liveVoice.ignores()
        call.burooj.says("how's it going", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Radio, that felt off", fromMs = 3_500, toMs = 4_300)
        call.at(3_900) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.at(6_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(started = true)) }
        call.burooj.says("Radio, that felt off", fromMs = 9_100, toMs = 9_900)
        call.at(9_500) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.at(12_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Said("Not bad at all. Busy route today?")) }
        call.at(13_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(started = false)) }
        call.burooj.says("Radio, that felt off", fromMs = 16_000, toMs = 16_800)
        call.at(16_400) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run(untilMs = 25_000)

        assertEquals(listOf(3_900L, 9_500L, 16_400L), call.marks.map { it.at })
        assertEquals(listOf(MarkMoment.Waiting, MarkMoment.Playing, MarkMoment.Listening), call.marks.map { it.during })
        assertEquals(List(3) { "call-1-live-1" }, call.marks.map { it.turnId })
        assertEquals(List(3) { CallMode.Live }, call.marks.map { it.mode })
        assertEquals("only the turn reached the live voice", listOf("how's it going"), call.liveVoice.received.map { it.second })
    }

    // Merge of main into #45 (Opus on #57): a live turn the call hands off, or asks about handing off (T-226), is still
    // the live turn a mark is about, as a plain one is.
    @Test
    fun `a mark while waiting on a live turn that starts or asks about a hand-off names that live turn`() {
        for (said in listOf("Otto, add milk to the list", "add milk to the list")) {
            val call = CallTimeline(CallEngine("call-1")).apply {
                judge = rulesJudge
                burooj.handsFree = true
                burooj.checksVoice = true
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, handsFree, roster = listOf(otto), ownVoice = true) }
            }
            call.liveVoice.ignores()
            call.burooj.says(said, fromMs = 1_000, toMs = 2_000)
            call.burooj.says("Radio, that felt off", fromMs = 3_500, toMs = 4_300)
            call.at(3_900) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

            call.run(untilMs = 8_000)

            assertEquals(said, listOf(said), call.liveVoice.received.map { it.second })
            assertEquals(said, listOf("call-1-live-1"), call.marks.map { it.turnId })
            assertEquals(said, listOf(MarkMoment.Waiting), call.marks.map { it.during })
        }
    }

    // T-351 (CodeRabbit on #43): the mode is the one the call was in when the marker was said, not when its
    // transcript arrived. Here the live voice is refused between the two, and the call goes direct.
    @Test
    fun `a mark said in live mode keeps live mode, though the call went direct before its transcript came`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = rulesJudge
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Live, handsFree, roster = listOf(otto), ownVoice = true) }
        }
        call.burooj.says("Radio, that felt off", fromMs = 3_000, toMs = 3_800)
        call.at(3_900) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Credit)) }
        call.burooj.says("Radio, that felt off", fromMs = 8_000, toMs = 8_800)

        call.run(untilMs = 15_000)

        assertTrue("the transcript came after the switch", call.marks.first().at > 3_900)
        assertEquals(listOf(CallMode.Live, CallMode.Direct), call.marks.map { it.mode })
    }

    @Test
    fun `a mark before any turn names no turn`() {
        val call = handsFreeCall()
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)

        call.run()

        val mark = call.marks.single()
        assertNull(mark.turnId)
        assertEquals(MarkMoment.Listening, mark.during)
    }

    // Criterion 2: missing values, no reply, interrupted turns.
    @Test
    fun `a turn with cues but no answer has no wait and no first audio, never a fast one`() {
        val call = handsFreeCall()
        call.backend.ignores("otto")
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000)
        call.ticks(untilMs = 30_000)

        call.run(untilMs = 30_000)

        val timing = call.timings.single()
        assertEquals(TimingOutcome.NoAnswer, timing.outcome)
        assertEquals("the cue sounded", 2_590L, timing.cues.single().soundedAt)
        assertNull("a cue is not the answer", timing.firstAudioAt)
        assertNull(timing.firstAudioMs)
        assertNull(timing.waitFrom)
        assertEquals(MissingCause.NoAnswer, timing.missing[Measure.Answer])
        assertEquals(MissingCause.NoAnswer, timing.missing[Measure.BotStart])
        assertEquals(MissingCause.NoAnswer, timing.missing[Measure.Stalls])
        assertNull(timing.stalls)
    }

    // T-351: the runtime posts a failed send as a completed turn with no backend turn id; the bot never ran it.
    @Test
    fun `a turn the phone couldn't send has no bot done time, since the bot never had it`() {
        val call = pushToTalkCall()
        call.backend.refuses("otto")
        call.burooj.says("what's the weather", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 10_000)

        val timing = call.timings.single()
        assertNull("the send failed on the phone: that is not the bot finishing", timing.botDoneAt)
        assertNull(timing.botStartedAt)
        assertEquals(MissingCause.NoAnswer, timing.missing[Measure.BotDone])
    }

    @Test
    fun `a reply cut short in a stall is recorded as stopped, with the stall heard so far`() {
        val call = pushToTalkCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }
        call.speaker.stallAfterMs = 1_000
        call.speaker.stallMs = 3_000
        // Sent at 2.85 s, first audio at 4.17 s, dry from 5.17 s. Burooj presses Talk 1.2 s into the stall.
        call.at(6_370) { CallEvent.TalkPressed(it) }

        call.run(untilMs = 7_000)

        val timing = call.timings.single()
        assertEquals(TimingOutcome.Spoken, timing.outcome)
        assertEquals(4_170L, timing.firstAudioAt)
        assertEquals(PlaybackEnd.Stopped, timing.playbackEnd)
        assertEquals(6_370L, timing.playbackEndedAt)
        assertEquals(Stalls(1, 1_200), timing.stalls)
        assertEquals(listOf(6_370L), call.timedAt)
    }

    @Test
    fun `a reply stopped before its first audio is unspoken, and says so`() {
        val call = pushToTalkCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }
        // Asked to play at 3.87 s; its audio would begin at 4.17 s.
        call.at(4_000) { CallEvent.TalkPressed(it) }

        call.run(untilMs = 5_000)

        val timing = call.timings.single()
        assertEquals(TimingOutcome.Unspoken, timing.outcome)
        assertEquals(3_870L, timing.speakAt)
        assertNull(timing.firstAudioAt)
        assertEquals(MissingCause.Unspoken, timing.missing[Measure.Answer])
    }

    // T-351 (CodeRabbit on #43): the stop the phone saw is kept, when and how, though no audio had played.
    @Test
    fun `a reply stopped before its first audio says it was stopped, and when`() {
        val call = pushToTalkCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }
        call.at(4_000) { CallEvent.TalkPressed(it) }

        call.run(untilMs = 5_000)

        val timing = call.timings.single()
        assertEquals(TimingOutcome.Unspoken, timing.outcome)
        assertEquals(PlaybackEnd.Stopped, timing.playbackEnd)
        assertEquals(4_000L, timing.playbackEndedAt)
        assertNull("nothing played, so nothing was counted", timing.stalls)
        assertEquals(MissingCause.Unspoken, timing.missing[Measure.Stalls])
        assertNull(timing.missing[Measure.PlaybackEnd])
    }

    @Test
    fun `a call that ends while the reply plays records it as cut short by the end, before the end`() {
        val call = handsFreeCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000)
        call.at(5_000) { CallEvent.EndRequested(it) }

        call.run()

        val timing = call.timings.single()
        assertEquals(TimingOutcome.Spoken, timing.outcome)
        assertEquals(PlaybackEnd.CallEnded, timing.playbackEnd)
        assertEquals(5_000L, timing.playbackEndedAt)
        assertNull("the speaker never said how it went", timing.stalls)
        assertEquals("the end of the call is why", MissingCause.CallEnded, timing.missing[Measure.Stalls])
        val order = call.actions.map { it.value }
        assertTrue(order.indexOfFirst { it is CallAction.RecordTiming } < order.indexOfFirst { it is CallAction.EndCall })
    }

    @Test
    fun `a speaker that doesn't count stalls leaves them missing, never none`() {
        val call = handsFreeCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000)
        call.speaker.countsStalls = false

        call.run()

        val timing = call.timings.single()
        assertEquals(PlaybackEnd.Finished, timing.playbackEnd)
        assertNull(timing.stalls)
        assertNotEquals(Stalls(0, 0), timing.stalls)
        assertEquals(mapOf(Measure.Stalls to MissingCause.NotReported), timing.missing)
    }

    @Test
    fun `with cues off the wait is the same and no cue is recorded`() {
        val call = handsFreeCall(handsFree.copy(cues = false))
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000)

        call.run()

        val timing = call.timings.single()
        assertEquals(emptyList<HeardCue>(), timing.cues)
        assertEquals(2_550L + 6_020 + 300 - 2_000, timing.firstAudioMs)
    }

    // PR #43 round 2 (Opus 1): a mark is placed by when it was said, not by when its transcript arrived.
    @Test
    fun `a mark said wholly before the answer began is about the wait, though its transcript came after`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        // Sent at 2.55 s, first audio at 8.87 s. The marker ends at 8.6 s; its transcript is ready at 9.15 s.
        call.burooj.says("Radio, that felt off", fromMs = 7_600, toMs = 8_600)

        call.run()

        val mark = call.marks.single()
        assertEquals(9_150L, mark.at)
        assertEquals(8_870L, call.timings.single().firstAudioAt)
        assertEquals(MarkMoment.Waiting, mark.during)
        assertEquals("call-1-turn-1", mark.turnId)
    }

    @Test
    fun `a mark the spotter heard before the answer began is about the wait`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.burooj.says("Radio, that felt off", fromMs = 7_600, toMs = 8_600)
        call.at(8_400) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        val mark = call.marks.single()
        assertEquals(8_400L, mark.at)
        assertTrue("the mark's own time is before the answer", mark.at < call.timings.single().firstAudioAt!!)
        assertEquals(MarkMoment.Waiting, mark.during)
        assertEquals("call-1-turn-1", mark.turnId)
    }

    // PR #43 round 3 (Opus 3, Sonnet): with no spotter hit, a marker that opens a long stretch was said at its start.
    @Test
    fun `a marker that opens a stretch running past the answer's start is about the wait`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.backend.answers("otto", "Sorry about that.", afterMs = 1_000)
        // First audio at 8.87 s; he starts the marker at 7.6 s and is still talking at 9.6 s.
        call.burooj.says("Radio, that felt off, it is taking so long", fromMs = 7_600, toMs = 9_600)

        call.run()

        val mark = call.marks.single()
        assertEquals(8_870L, call.timings.first().firstAudioAt)
        assertEquals("call-1-turn-1", mark.turnId)
        assertEquals(MarkMoment.Waiting, mark.during)
    }

    // PR #43 round 4 (Opus r3 1, Codex): a hit the engine held for its transcript keeps its own time. The stretch's
    // start is only for a marker the transcript alone heard.
    @Test
    fun `a marker the spotter timed late in a stretch that began in the wait is about the answer playing`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        // First audio at 8.87 s. The stretch began in the wait; the marker closes it, after the answer began.
        call.burooj.says("hmm, I asked that ages ago and it is still so slow. Radio, that felt off", fromMs = 5_000, toMs = 10_500)
        call.at(10_200) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        val mark = call.marks.single()
        assertEquals(8_870L, call.timings.first().firstAudioAt)
        assertEquals("the spotter's own time", 10_200L, mark.at)
        assertEquals("call-1-turn-1", mark.turnId)
        assertEquals(MarkMoment.Playing, mark.during)
    }

    // T-351 (#43's shortcut): whether the spotter heard a marker is said by the mark, not guessed from its time. A
    // spotter hit that lands on the very millisecond its transcript arrives was taken for a transcript-only marker.
    @Test
    fun `a spotter's hit at the same moment as its transcript keeps its own time`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        // First audio at 8.87 s. The stretch began in the wait; its transcript arrives at 11.05 s, and so does the
        // spotter's hit (550 ms after the stretch ended, within its lag).
        call.burooj.says("hmm, I asked that ages ago and it is still so slow. Radio, that felt off", fromMs = 5_000, toMs = 10_500)
        call.at(11_050) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        val mark = call.marks.single()
        assertEquals(11_050L, mark.at)
        assertTrue("the spotter heard it", mark.spotted)
        assertEquals("placed by the spotter's time, after the answer began", MarkMoment.Playing, mark.during)
    }

    // PR #43 round 4 (T-298, #34): a turn the judge takes back was never a turn for the bot. A mark said after it is
    // not about it, though it never got an answer.
    @Test
    fun `a mark after a turn the judge took back is not about that turn`() {
        val door = "honey, can you grab the door"
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(object : Judge {
                override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
                    val q = question as JudgeQuestion.Addressed
                    return if (q.transcript == door) JudgeAnswer.Addressed(null, toABot = false)
                    else AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
                }
            })
            judgeLatencyFor = { 2_500 }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, gateQuietMs = 10_000, admission = Admission.Fast), roster = listOf(otto), ownVoice = true) }
            ticks(untilMs = 30_000)
        }
        call.backend.answers("otto", "Sure.", afterMs = 1_200)
        // Sent at once at 3.05 s, taken back when its verdict comes at 5.55 s: its reply never plays.
        call.burooj.says(door, fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Radio, that felt off", fromMs = 9_000, toMs = 10_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("call-1-turn-1"), call.actions.mapNotNull { (it.value as? CallAction.TakeBackTurn)?.clientTurnId })
        val mark = call.marks.single()
        assertNull("not the taken-back turn", mark.turnId)
        assertEquals(MarkMoment.Listening, mark.during)
        assertTrue("no timing for a turn that was never the bot's", call.timings.none { it.clientTurnId == "call-1-turn-1" })
    }

    // PR #43 round 2 (Opus 2): "that felt off. What about tomorrow?" in one breath.
    @Test
    fun `a mark said in one breath with a new question is about the last turn, not the question`() {
        val call = handsFreeCall()
        call.backend.answers("otto", reply, afterMs = 1_000)
        call.backend.answers("otto", "Tomorrow looks wet.", afterMs = 1_000)
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        // The reply has played out by 12 s.
        call.burooj.says("Radio, that felt off. What about tomorrow?", fromMs = 12_000, toMs = 14_000)

        call.run()

        assertEquals("the question still went", listOf("what's the weather in Lisbon", "What about tomorrow?"),
            call.backend.received.map { it.text })
        val mark = call.marks.single()
        assertEquals("call-1-turn-1", mark.turnId)
        assertEquals(MarkMoment.Listening, mark.during)
    }

    // PR #43 round 2 (Sonnet 1): a cue the player skipped never takes a later cue's sounding.
    @Test
    fun `a skipped cue is not credited with a later cue that has the same words`() {
        val call = handsFreeCall()
        call.backend.answers("otto", reply, afterMs = 10_000)
        call.backend.answers("otto", "Tomorrow looks wet.", afterMs = 1_000)
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("and tomorrow", fromMs = 5_000, toMs = 6_000)
        // The first turn's "heard you" (2.55 s) is skipped by the player; the second's sounds.
        call.skipCuesBeforeMs = 3_000

        call.run()

        val first = call.timings.single { it.clientTurnId == "call-1-turn-1" }
        val second = call.timings.single { it.clientTurnId == "call-1-turn-2" }
        val skipped = first.cues.first { it.cue == Cue.HeardYou }
        assertEquals(2_550L, skipped.askedAt)
        assertNull("it never sounded", skipped.soundedAt)
        val heard = second.cues.single { it.cue == Cue.HeardYou }
        assertEquals("the second turn's cue sounded 40 ms after it was asked", heard.askedAt + 40, heard.soundedAt)
    }

    // #35 (T-218) on main: a card read out while Otto works is the call's audio, not his answer.
    @Test
    fun `a card read out while the turn waits is not the answer's first audio`() {
        val call = handsFreeCall()
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 8_000)
        // Otto asks for an approval 1.5 s after the turn went; the call is quiet, so it is read out at once.
        call.at(4_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }
        // A mark while the card is read: Burooj is still waiting for Otto's answer.
        call.burooj.says("Radio, that felt off", fromMs = 5_000, toMs = 6_000)

        call.run()

        val card = call.speaker.spoken.first()
        assertTrue("the card was read while Otto worked", "buy cat food" in card.text && card.at == 4_300L)
        val timing = call.timings.single()
        assertEquals("the answer's own first audio, 300 ms after it was asked to play", timing.speakAt!! + 300, timing.firstAudioAt)
        assertTrue("not the card's", timing.firstAudioAt!! > 10_000)
        assertEquals(timing.firstAudioAt!! - 2_000, timing.firstAudioMs)
        val mark = call.marks.single()
        assertEquals("call-1-turn-1", mark.turnId)
        assertEquals(MarkMoment.Waiting, mark.during)
    }

    // An estimated start: the audio front didn't say when Burooj stopped speaking.
    @Test
    fun `a wait counted from the turn's end is marked as an estimate`() {
        val timing = TurnTiming("t1", "otto", speechEndedAt = null, turnEndedAt = 2_550, sentAt = 2_550,
            firstAudioAt = 4_000, outcome = TimingOutcome.Spoken, botStartedAt = 2_630, botDoneAt = 3_700, speakAt = 3_700,
            playbackEnd = PlaybackEnd.Finished, playbackEndedAt = 6_000, stalls = Stalls(0, 0))

        assertEquals(1_450L, timing.firstAudioMs)
        assertEquals(WaitFrom.TurnEnd, timing.waitFrom)
        assertEquals(mapOf(Measure.SpeechEnd to MissingCause.NotReported), timing.missing)
    }

    // T-351 item 9 (CodeRabbit on #43): the runtime stamps a reply's end before its serial queue, so the end can reach
    // the engine after a bot's event that came later. A reply parked behind that end is spoken as the end is handled,
    // which is after the bot finished, whatever the end's own stamp says.
    @Test
    fun `a reply parked behind another is asked to play no earlier than its bot finished`() {
        val call = handsFreeCall()
        call.speaker.endReportLagMs = 1_000
        call.burooj.says("what's the weather in Lisbon", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("and in Porto", fromMs = 3_000, toMs = 4_000)
        // The first answer plays from about 5.85 s for 3.6 s; the second comes in while that end is on its way.
        call.backend.answers("otto", reply, afterMs = 3_000)
        call.backend.answers("otto", "Porto is cloudy, fourteen degrees.", afterMs = 5_500)

        call.run(untilMs = 30_000)

        val first = call.timings.first { it.speakAt != null && it.firstAudioAt != null }
        val second = call.timings.last { it.speakAt != null }
        assertTrue("the two answers are two turns", first.clientTurnId != second.clientTurnId)
        val botDone = second.botDoneAt!!
        val firstEnded = first.playbackEndedAt!!
        assertTrue("the second answer was in before the first's end was handled ($botDone vs $firstEnded)",
            botDone > firstEnded && botDone < firstEnded + 1_000)
        assertTrue("asked to play at ${second.speakAt}, before its bot finished at $botDone", second.speakAt!! >= botDone)
    }

    @Test fun transcriptThenHitAcrossFirstAudioPlacesOneMarkInPlayback() {
        val call = handsFreeCall()
        call.burooj.says("Synthetic question", fromMs = 1_000, toMs = 2_000)
        call.backend.answers("otto", reply, afterMs = 6_000)
        call.burooj.says("Radio, that felt off", fromMs = 7_000, toMs = 8_000)
        // Transcript at 8,550. First audio at 8,870. The late hit changes which wait was marked.
        call.at(9_000) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.run()
        assertEquals(8_870L, call.timings.single().firstAudioAt)
        val mark = call.marks.single()
        assertEquals(9_000L, mark.at)
        assertEquals("call-1-turn-1", mark.turnId)
        assertEquals(MarkMoment.Playing, mark.during)
    }
}
