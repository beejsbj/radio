package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-214: the spoken marker "Radio, that felt off" and each turn's timings, as timelines (seam 1).
 *
 * The marker saves the moment with the call's settings and the last [FeltOff.WINDOW_MS] of
 * transcript, and is never sent to the bot. Timings: how long a turn took to end after Burooj
 * stopped speaking, and how long until the reply's first audio.
 *
 * Scripted audio-front timings (see [ScriptedBurooj]): hands-free, a pause is confirmed 300 ms
 * after Burooj stops and its transcript is ready 250 ms after that; the speaker's first audio comes
 * 300 ms after it is asked to speak.
 */
class FeelTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val handsFree = CallSettings(handsFree = true)

    private fun handsFreeCall(settings: CallSettings = handsFree, roster: List<CallBot> = emptyList()) =
        CallTimeline(CallEngine("call-1")).apply {
            burooj.handsFree = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster) }
        }

    private val CallTimeline.marks get() = actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }
    private val CallTimeline.timings get() = actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }

    // Criterion 2: "Radio, that felt off" marks the moment with the settings and the last 30 s.
    @Test
    fun `"Radio, that felt off" marks the moment with the call's settings and the last 30 seconds of transcript`() {
        val settings = CallSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 900)
        val call = handsFreeCall(settings)
        call.backend.answers("otto", "Your first meeting is at nine.", afterMs = 1_000)
        call.backend.answers("otto", "It's sunny all day.", afterMs = 1_000)
        call.backend.answers("otto", "Done.", afterMs = 1_000)
        // An early exchange that falls out of the 30-second window.
        call.burooj.says("what's my first meeting", fromMs = 1_000, toMs = 2_000)
        // A later exchange inside it.
        call.burooj.says("what's the weather", fromMs = 40_000, toMs = 41_000)
        // The marker, on its own after the reply, then an ask the call carries on with.
        call.burooj.says("Radio, that felt off.", fromMs = 50_000, toMs = 51_200)
        call.burooj.says("add bread to my list", fromMs = 55_000, toMs = 56_000)

        call.run()

        val mark = call.marks.single()
        assertEquals("the moment the marker was heard", 51_750L, mark.at)
        assertEquals("otto", mark.botId)
        assertEquals("with the settings the call had then", settings, mark.settings)
        assertEquals("the transcript of the 30 seconds before it",
            listOf(Speaker.Burooj to "what's the weather", Speaker.Bot("otto") to "It's sunny all day."),
            mark.transcript.map { it.speaker to it.text })
        assertTrue("every line in the window is from its last 30 s", mark.transcript.all { it.at >= mark.at - FeltOff.WINDOW_MS })

        assertEquals("the marker never reaches the bot; the call carries on",
            listOf("what's my first meeting", "what's the weather", "add bread to my list"),
            call.backend.received.map { it.text })
        assertFalse("nor the call's transcript", call.transcript.any { it.text.contains("felt off", ignoreCase = true) })
    }

    @Test
    fun `the marker inside a turn is taken off the turn, and the rest of the turn still goes to the bot`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Shorter, got it.")
        call.burooj.says("that answer was too long. Radio, that felt off, keep them shorter", fromMs = 1_000, toMs = 4_000)

        call.run()

        assertEquals(listOf("that answer was too long. keep them shorter"), call.backend.received.map { it.text })
        val mark = call.marks.single()
        assertEquals("the words of the turn so far are in the marked moment",
            listOf(Speaker.Burooj to "that answer was too long. keep them shorter"),
            mark.transcript.map { it.speaker to it.text })
    }

    @Test
    fun `a marker said while the reply plays still marks the moment, and the reply being heard is in it`() {
        val call = handsFreeCall()
        // A reply long enough to still be playing 25 s after it started: 600 characters at 60 ms each.
        val longReply = "word ".repeat(120).trim()
        call.backend.answers("otto", longReply, afterMs = 1_000)
        call.burooj.says("tell me everything", fromMs = 1_000, toMs = 2_000)
        call.at(4_000 + 300 + 30_000) { CallEvent.SpeechStarted(it) }
        call.at(4_000 + 300 + 31_800) { CallEvent.SpeechSegment(it, 34_300, 35_500, "Radio, that felt off") }

        call.run()

        val mark = call.marks.single()
        assertEquals("the reply that was playing is in the moment, though it began over 30 s before",
            listOf(Speaker.Bot("otto") to longReply), mark.transcript.map { it.speaker to it.text })
        assertEquals("nothing reached Otto but the ask", listOf("tell me everything"), call.backend.received.map { it.text })
    }

    @Test
    fun `the keyword spotter's hit marks the moment, and its transcript does not mark it twice`() {
        val call = handsFreeCall()
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_200)
        call.at(2_000) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        assertEquals("one mark, at the spotter's hit", listOf(2_000L), call.marks.map { it.at })
        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
    }

    @Test
    fun `the marker works in a push-to-talk call too`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = false)) }
        }
        call.burooj.says("Radio that felt off", fromMs = 1_000, toMs = 2_000)
        call.at(900) { CallEvent.TalkPressed(it) }
        call.at(2_200) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(1, call.marks.size)
        assertEquals(CallSettings(handsFree = false), call.marks.single().settings)
        assertEquals("a turn that was only the marker sends nothing", emptyList<ReceivedTurn>(), call.backend.received)
    }

    @Test
    fun `"that felt off" without Radio is Burooj's words, for the bot`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Sorry to hear.")
        call.burooj.says("the meeting today really felt off", fromMs = 1_000, toMs = 3_000)

        call.run()

        assertEquals(emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("the meeting today really felt off"), call.backend.received.map { it.text })
    }

    // PR #29 round 2: a marker split by a pause, and the phrase said mid-sentence.
    private val byPause = CallSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_200)

    @Test
    fun `a marker split by a pause never reaches the bot, and marks the moment once`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Sunny.")
        call.burooj.says("what's the weather. Radio,", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("that felt off", fromMs = 3_100, toMs = 3_900)

        call.run()

        assertEquals("nothing of the phrase reached Otto", listOf("what's the weather."), call.backend.received.map { it.text })
        val mark = call.marks.single()
        assertEquals("marked when the phrase was whole", 3_900L + 550, mark.at)
        assertFalse("the mark's words hold no phrase", mark.transcript.any { it.text.contains("radio", ignoreCase = true) })
    }

    @Test
    fun `a marker split after "Radio, that" comes off both stretches, and the turn's next words still go`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Added.")
        call.burooj.says("Radio, that", fromMs = 1_000, toMs = 1_800)
        call.burooj.says("felt off. Add bread to my list", fromMs = 2_400, toMs = 4_000)

        call.run()

        assertEquals(listOf("Add bread to my list"), call.backend.received.map { it.text })
        assertEquals(1, call.marks.size)
    }

    @Test
    fun `the phrase said mid-sentence is Burooj's words, not the marker`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Which song?")
        call.burooj.says("I heard a song on the radio, that felt off", fromMs = 1_000, toMs = 3_000)
        // The keyword spotter hears the same words; the transcript overrules it.
        call.at(2_800) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        assertEquals(emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("I heard a song on the radio, that felt off"), call.backend.received.map { it.text })
    }

    @Test
    fun `the phrase mid-sentence across a pause is Burooj's words too`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Which song?")
        call.burooj.says("I heard a song on the radio", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("that felt off", fromMs = 3_100, toMs = 3_900)

        call.run()

        assertEquals(emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("I heard a song on the radio that felt off"), call.backend.received.map { it.text })
    }

    @Test
    fun `a pause split marker in a push-to-talk call never reaches the bot`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = false)) }
        }
        call.backend.answers("otto", "Sunny.")
        call.at(900) { CallEvent.TalkPressed(it) }
        call.burooj.says("what's the weather. Radio", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("that felt off", fromMs = 3_100, toMs = 3_900)
        call.at(4_000) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(listOf("what's the weather."), call.backend.received.map { it.text })
        assertEquals(1, call.marks.size)
    }

    // T-261 1: the natural ways to say it reach no bot.
    @Test
    fun `"Okay, Radio, that felt off" marks the moment and nothing reaches the bot`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Sunny.")
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Okay, Radio, that felt off", fromMs = 6_000, toMs = 7_200)

        call.run()

        assertEquals(1, call.marks.size)
        assertEquals(listOf("what's the weather"), call.backend.received.map { it.text })
    }

    @Test
    fun `"radio that felt off" straight after another word reaches the bot whole`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Shorter, then.")
        call.burooj.says("I returned the old radio that felt off", fromMs = 1_000, toMs = 3_500)

        call.run()

        assertEquals(emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("I returned the old radio that felt off"), call.backend.received.map { it.text })
    }

    // T-261 2: a spotter hit belongs to the stretch it was heard in.
    @Test
    fun `a spotter hit with no stretch of its own does not mark a later, unrelated one`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Added.")
        call.at(1_000) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.says("add bread to my list", fromMs = 60_000, toMs = 61_500)

        call.run()

        assertEquals("no mark carries words said a minute later", emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("add bread to my list"), call.backend.received.map { it.text })
    }

    @Test
    fun `a spotter hit just after its stretch's transcript still marks, when the recogniser garbled Radio`() {
        val call = handsFreeCall(byPause)
        call.burooj.says("rodeo that felt off", fromMs = 1_000, toMs = 2_000)
        // The transcript is in at 2_550; the spotter reports 100 ms later.
        call.at(2_650) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        assertEquals(listOf(2_650L), call.marks.map { it.at })
    }

    @Test
    fun `a spotter hit heard in a newer stretch waits for that stretch's transcript, not the last one in`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Added.")
        call.burooj.says("add bread", fromMs = 1_000, toMs = 1_800)
        // A newer stretch is under way when the hit comes; the last transcript in is "add bread".
        // The hit is within 2 s of the end of "add bread", but said in the newer stretch.
        call.burooj.says("I heard it on the radio, that felt off", fromMs = 2_300, toMs = 3_600)
        call.at(3_200) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }

        call.run()

        assertEquals("radio as a thing overrules the hit", emptyList<FeltOffMark>(), call.marks)
        assertEquals("I heard it on the radio, that felt off", call.backend.received.last().text)
    }

    @Test
    fun `words about a car radio reach the bot whole and mark nothing`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Noted.")
        call.burooj.says("the car radio that felt off yesterday was fine today", fromMs = 1_000, toMs = 4_000)

        call.run()

        assertEquals(emptyList<FeltOffMark>(), call.marks)
        assertEquals(listOf("the car radio that felt off yesterday was fine today"), call.backend.received.map { it.text })
    }

    // T-261 3: a split that spans a send. The pause after "Radio," (1.5 s) is longer than the
    // pause that ends a turn (1.2 s), so "Radio," has gone with the turn; the rest still comes off.
    @Test
    fun `a split marker whose first word went with a sent turn still marks, and the rest never reaches the bot`() {
        val call = handsFreeCall(byPause)
        call.backend.answers("otto", "Sunny.")
        call.burooj.says("what's the weather. Radio,", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("that felt off", fromMs = 3_500, toMs = 4_300)

        call.run()

        assertEquals("the turn was sent before the rest was said", listOf("what's the weather. Radio,"), call.backend.received.map { it.text })
        assertEquals(1, call.marks.size)
    }

    // Criterion 3: timings, from the end of Burooj's speech.
    @Test
    fun `each turn records its end-of-turn latency and time to first audio`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "It's twenty past three.", afterMs = 1_200)
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)

        call.run()

        val timing = call.timings.single()
        assertEquals("otto", timing.botId)
        assertEquals(2_000L, timing.speechEndedAt)
        // The turn ended when its transcript was in: 300 ms to confirm the pause, 250 ms to transcribe.
        assertEquals(2_550L, timing.turnEndedAt)
        assertEquals(2_550L, timing.sentAt)
        assertEquals(550L, timing.endOfTurnMs)
        // Reply complete 1.22 s after sending, first audio 300 ms after that.
        assertEquals(2_550L + 1_220 + 300, timing.firstAudioAt)
        assertEquals(2_070L, timing.firstAudioMs)
        assertEquals(TimingOutcome.Spoken, timing.outcome)
    }

    @Test
    fun `a turn the bot never answers records its timing with no first audio`() {
        val call = handsFreeCall()
        call.backend.fails("otto")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)

        call.run()

        val timing = call.timings.single()
        assertEquals(TimingOutcome.NoAnswer, timing.outcome)
        assertNull(timing.firstAudioAt)
        assertNull(timing.firstAudioMs)
        assertEquals(550L, timing.endOfTurnMs)
    }

    @Test
    fun `switching bots by name keeps every turn's timings, and the judge's wait counts in the turn's latency`() {
        val call = handsFreeCall(roster = listOf(otto, rose))
        call.judge = FallbackJudge(Judge { throw IllegalStateException("no_judge") })
        call.backend.answers("otto", "Noted.", afterMs = 800)
        call.backend.answers("rose", "Lentil soup.", afterMs = 800)
        call.burooj.says("remind me at five", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Rose, what's for dinner", fromMs = 8_000, toMs = 9_200)

        call.run()

        assertEquals("the call moved to Rose", listOf(rose), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
        val timings = call.timings
        assertEquals("both turns' timings are kept across the switch", listOf("otto", "rose"), timings.map { it.botId })
        assertTrue("both replies were heard", timings.all { it.outcome == TimingOutcome.Spoken && it.firstAudioMs != null })
        val roseTurn = timings[1]
        // The judge (the phone's rules here) answered 400 ms after the turn ended; the turn was sent then.
        assertEquals(roseTurn.turnEndedAt + 400, roseTurn.sentAt)
        assertEquals("the end-of-turn latency is the wait until the turn ended", roseTurn.turnEndedAt - 9_200, roseTurn.endOfTurnMs)
        assertEquals("the time to first audio counts from the end of speech, the judge's wait included",
            roseTurn.firstAudioAt!! - 9_200, roseTurn.firstAudioMs)
    }

    @Test
    fun `ending the call records the timings of turns still waiting for their reply`() {
        val call = handsFreeCall()
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.at(5_000) { CallEvent.EndRequested(it) }

        call.run()

        val timing = call.timings.single()
        assertEquals(TimingOutcome.CallEnded, timing.outcome)
        assertNull(timing.firstAudioAt)
        val order = call.actions.map { it.value }
        assertTrue("the timing comes before the call ends",
            order.indexOfFirst { it is CallAction.RecordTiming } < order.indexOfFirst { it is CallAction.EndCall })
    }

    @Test
    fun `push-to-talk timings count from the end of speech to the turn being sent`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) }
        }
        call.backend.answers("otto", "Three.", afterMs = 1_000)
        call.burooj.says("what time is it", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }

        call.run()

        val timing = call.timings.single()
        assertEquals(2_400L, timing.speechEndedAt)
        // Released at 2.6 s, transcript and end of turn 250 ms later.
        assertEquals(2_850L, timing.turnEndedAt)
        assertEquals(450L, timing.endOfTurnMs)
    }
}
