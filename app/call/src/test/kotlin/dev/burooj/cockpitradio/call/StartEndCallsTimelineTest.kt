package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-220: ending a call, as timelines (seam 1): "bye", and ten minutes with nothing said to a bot.
 * (The end button is T-211's `EndRequested`.) The runtime ticks the engine every second, as these
 * timelines do.
 */
class StartEndCallsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)
    private val tenMinutes = 600_000L

    private fun call(handsFree: Boolean) = CallTimeline(CallEngine("call-1")).apply {
        burooj.handsFree = handsFree
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = handsFree), roster = roster) }
    }

    private fun CallTimeline.endings() = actions.filter { it.value is CallAction.EndCall }

    private fun CallTimeline.turn(text: String, from: Long, to: Long) {
        burooj.says(text, fromMs = from, toMs = to)
        at(from - 100) { CallEvent.TalkPressed(it) }
        at(to + 200) { CallEvent.TalkReleased(it) }
    }

    // --- the idle end ---------------------------------------------------------------------------

    @Test
    fun `a call nobody says anything in ends after ten minutes`() {
        val call = call(handsFree = true)
        call.ticks(untilMs = 700_000)

        call.run(untilMs = 700_000)

        assertEquals(listOf(Timed(tenMinutes, CallAction.EndCall(EndReason.Idle))), call.endings())
    }

    @Test
    fun `ten minutes after the last thing said to a bot the call ends, not before`() {
        val call = call(handsFree = true)
        call.backend.answers("otto", "Half past three.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.ticks(untilMs = 800_000)

        call.run(untilMs = 800_000)

        val replyEnded = call.speaker.spoken.single().let { it.at + it.text.length * 60L }
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("the first tick at or after ten minutes of quiet from the end of the reply, not sooner (ended at ${ended.at}, reply over at $replyEnded)",
            ended.at in (replyEnded + tenMinutes)..(replyEnded + tenMinutes + 1_000))
    }

    @Test
    fun `a turn every few minutes keeps the call open`() {
        val call = call(handsFree = true)
        // One short turn every 5 minutes for 25 minutes: never ten minutes of quiet in between.
        for (i in 0 until 5) {
            val from = 60_000L + i * 300_000L
            call.backend.answers("otto", "Noted.")
            call.burooj.says("note number ${i + 1}", fromMs = from, toMs = from + 1_500)
        }
        call.ticks(untilMs = 2_400_000)

        call.run(untilMs = 2_400_000)

        assertEquals(5, call.backend.received.size)
        val lastReplyEnded = call.speaker.spoken.last().let { it.at + it.text.length * 60L }
        val ended = call.endings().single().at
        assertTrue("it ends ten minutes after the last exchange, and only then (ended at $ended, last reply over at $lastReplyEnded)",
            ended in (lastReplyEnded + tenMinutes)..(lastReplyEnded + tenMinutes + 1_000))
    }

    @Test
    fun `a bot still working keeps the call open past ten minutes, and the quiet counts from its reply`() {
        val call = call(handsFree = true)
        call.burooj.says("research this for me", fromMs = 1_000, toMs = 2_000)
        // The bot works for 11 minutes, sending a message every 2 minutes (a started turn that goes
        // quiet for 3 minutes counts as unanswered), and then answers.
        call.at(5_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }
        for (minute in 2..10 step 2) {
            call.at(minute * 60_000L) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Looking", complete = false)) }
        }
        call.at(660_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "t_1", "m_1", "Found three options.", complete = true)) }
        call.at(660_020) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
        call.ticks(untilMs = 1_500_000)

        call.run(untilMs = 1_500_000)

        val replyEnded = call.speaker.spoken.single().let { it.at + it.text.length * 60L }
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("it ended ${ended.at - replyEnded} ms after the reply, with ten minutes of quiet in between",
            ended.at in (replyEnded + tenMinutes)..(replyEnded + tenMinutes + 1_000))
    }

    // PR #37 round 2 (Opus, Hydrogen): a turn that begins just before the ten minutes are up must not be
    // dropped by the idle end, and the quiet counts again from its reply.
    @Test
    fun `a turn begun at 595 seconds reaches the bot, and the call stays open until its reply plus ten minutes`() {
        val call = call(handsFree = true)
        call.backend.answers("otto", "Done.")
        call.burooj.says("add milk to my list", fromMs = 595_000, toMs = 603_000)
        call.ticks(untilMs = 1_500_000)

        call.run(untilMs = 1_500_000)

        assertEquals("the bot got it", listOf("add milk to my list"), call.backend.received.map { it.text })
        val replyEnded = call.speaker.spoken.single().let { it.at + it.text.length * 60L }
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("ended at ${ended.at}; the reply was over at $replyEnded",
            ended.at in (replyEnded + tenMinutes)..(replyEnded + tenMinutes + 1_000))
    }

    @Test
    fun `a push-to-talk turn held down across ten minutes is not cut off`() {
        val call = call(handsFree = false)
        call.backend.answers("otto", "Done.")
        call.turn("add milk to my list", from = 595_000, to = 603_000)
        call.ticks(untilMs = 1_500_000)

        call.run(untilMs = 1_500_000)

        assertEquals(listOf("add milk to my list"), call.backend.received.map { it.text })
        val replyEnded = call.speaker.spoken.single().let { it.at + it.text.length * 60L }
        val ended = call.endings().single()
        assertTrue("ended at ${ended.at}; the reply was over at $replyEnded",
            ended.at in (replyEnded + tenMinutes)..(replyEnded + tenMinutes + 1_000))
    }

    @Test
    fun `a turn whose end is only found by a tick at ten minutes is sent first, not dropped`() {
        // Push-to-talk, released at 599.9 s: the audio front never says the turn is over, so the tick that
        // finds it (END_OF_TURN_TIMEOUT_MS after the release) lands after the ten minutes are up.
        val call = call(handsFree = false)
        call.backend.answers("otto", "Done.")
        call.burooj.says("add milk to my list", fromMs = 598_000, toMs = 599_500)
        call.at(597_900) { CallEvent.TalkPressed(it) }
        call.at(599_900) { CallEvent.TalkReleased(it) }
        call.ticks(untilMs = 1_500_000)

        call.run(untilMs = 1_500_000)

        assertEquals(listOf("add milk to my list"), call.backend.received.map { it.text })
    }

    // PR #8 round 3 (Opus finding 1): a phone call that holds the call is not ten minutes of nobody talking
    // to a bot. The idle end counts only the time the call is live.
    @Test
    fun `a fifteen-minute phone call that holds the call does not end it, and the quiet counts only live time`() {
        val call = call(handsFree = true)
        call.backend.answers("otto", "Half past three.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.at(60_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(60_000 + 900_000) { CallEvent.PhoneHold(it, held = false) }
        call.ticks(untilMs = 2_000_000)

        call.run(untilMs = 2_000_000)

        val replyEnded = call.speaker.spoken.single().let { it.at + it.text.length * 60L }
        val liveBefore = 60_000 - replyEnded
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("it ended at ${ended.at}: not during the phone call, and ten minutes of live quiet after the reply (${tenMinutes - liveBefore} ms after the call was back)",
            ended.at in (960_000 + tenMinutes - liveBefore)..(960_000 + tenMinutes - liveBefore + 1_000))
    }

    // PR #8 round 4 (Opus): a reply that finishes while the call is held is activity inside the hold. The quiet then
    // starts when the call is back, not later by the length of the hold.
    @Test
    fun `a reply that finishes during a phone call leaves exactly ten minutes of live quiet after the call`() {
        val call = call(handsFree = true)
        call.backend.answers("otto", "x".repeat(400))
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.at(4_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(4_000 + 900_000) { CallEvent.PhoneHold(it, held = false) }
        call.ticks(untilMs = 2_000_000)

        call.run(untilMs = 2_000_000)

        val spoke = call.speaker.spoken.single()
        assertTrue("the reply ends during the hold (it spoke ${spoke.text.length * 60L} ms from ${spoke.at})",
            spoke.at + spoke.text.length * 60L in 4_000..904_000)
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("it ended at ${ended.at}: ten minutes after the call was back at 904000",
            ended.at in (904_000 + tenMinutes)..(904_000 + tenMinutes + 1_000))
    }

    @Test
    fun `a call held at the ten-minute mark stays open`() {
        val call = call(handsFree = true)
        call.at(500_000) { CallEvent.PhoneHold(it, held = true) }
        call.ticks(untilMs = 700_000)

        call.run(untilMs = 700_000)

        assertEquals(emptyList<Timed<CallAction>>(), call.endings())
    }

    // --- forgotten calls (T-293 gap 6, a provisional ceiling) -------------------------------------

    /** A hands-free call with Burooj's voice enrolled: the own-voice gate turns other people away. */
    private fun enrolledCall() = CallTimeline(CallEngine("call-1")).apply {
        burooj.handsFree = true
        burooj.checksVoice = true
        // His lines call Otto by name.
        judge = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("otto")) }
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true), roster = roster, ownVoice = true) }
    }

    /** Someone in the room talks for 3 s every 30 s, from 20 s to [untilMs]. */
    private fun CallTimeline.roomTalks(untilMs: Long) {
        var from = 20_000L
        while (from < untilMs) {
            burooj.someoneElseSays("did you see the match last night", fromMs = from, toMs = from + 3_000)
            from += 30_000
        }
    }

    @Test
    fun `talk the own-voice gate turns away does not keep a forgotten call open`() {
        val call = enrolledCall()
        call.roomTalks(untilMs = 1_200_000)
        call.ticks(untilMs = 1_200_000)

        call.run(untilMs = 1_200_000)

        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("ten minutes after the start, not held open by the room (ended at ${ended.at})", ended.at in tenMinutes..(tenMinutes + 4_000))
    }

    @Test
    fun `with the room talking, Burooj's own turn at 595 seconds still reaches the bot and keeps the call`() {
        val call = enrolledCall()
        call.backend.answers("otto", "Done.")
        call.roomTalks(untilMs = 590_000)
        // By now the gate has closed with the quiet, so he calls the bot by name, as he would.
        call.burooj.says("Otto, add milk to my list", fromMs = 595_000, toMs = 603_000)
        call.ticks(untilMs = 900_000)

        call.run(untilMs = 900_000)

        assertEquals(listOf("Otto, add milk to my list"), call.backend.received.map { it.text })
        assertEquals("open until ten minutes after the reply", emptyList<Timed<CallAction>>(), call.endings())
    }

    // #27 round 2 (Opus probe): in push-to-talk the front sends nothing between the press and the release (no
    // SpeechStarted, no segment), and Talk is a toggle. So while Talk is on the call can't tell talk from a forgotten
    // Talk: it holds the end off, up to 30 minutes after the press (a provisional ceiling).
    @Test
    fun `a push-to-talk turn talked for over ten minutes is sent, and the call stays open`() {
        val call = call(handsFree = false)
        call.backend.answers("otto", "Done.")
        call.burooj.says("here is the long list for today", fromMs = 500_000, toMs = 699_800)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(700_000) { CallEvent.TalkReleased(it) }
        call.ticks(untilMs = 800_000)

        call.run(untilMs = 800_000)

        assertEquals(listOf("here is the long list for today"), call.backend.received.map { it.text })
        assertEquals(emptyList<Timed<CallAction>>(), call.endings())
    }

    @Test
    fun `a push-to-talk call left with Talk on ends thirty minutes after the press`() {
        val call = call(handsFree = false)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.ticks(untilMs = 2_000_000)

        call.run(untilMs = 2_000_000)

        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("thirty minutes after the press (ended at ${ended.at})", ended.at in 1_801_000..1_802_000)
    }

    // #27 round 3 (Opus): a phone call's hold doesn't count toward Talk-on's ceiling. Talk on at 1 s, six minutes of
    // talk, a 25-minute phone call, more talk, released at 2000 s: about 8 minutes of live Talk-on. Before the fix the
    // call ended 1 s after the phone call, and the turn was dropped.
    @Test
    fun `Talk left on across a phone call is not cut off when the phone call ends, and the whole turn is sent`() {
        val call = call(handsFree = false)
        call.backend.answers("otto", "Done.")
        call.burooj.says("pick up milk", fromMs = 2_000, toMs = 300_000)
        call.burooj.says("and eggs", fromMs = 1_900_000, toMs = 1_990_000)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(360_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(360_000 + 1_500_000) { CallEvent.PhoneHold(it, held = false) }
        call.at(2_000_000) { CallEvent.TalkReleased(it) }
        call.ticks(untilMs = 2_100_000)

        call.run(untilMs = 2_100_000)

        assertEquals(emptyList<Timed<CallAction>>(), call.endings())
        assertEquals(listOf("pick up milk and eggs"), call.backend.received.map { it.text })
    }

    // The ceiling counts live Talk-on time: a forgotten Talk with a phone call in it ends 30 live minutes after the press.
    @Test
    fun `Talk left on and forgotten across a phone call ends after thirty minutes of live time`() {
        val call = call(handsFree = false)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(360_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(360_000 + 1_500_000) { CallEvent.PhoneHold(it, held = false) }
        call.ticks(untilMs = 3_500_000)

        call.run(untilMs = 3_500_000)

        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("thirty live minutes: 1 s + 30 min + the 25-minute hold (ended at ${ended.at})", ended.at in 3_301_000..3_302_000)
    }

    // #27 round 2 (Opus 2): Burooj's own voice is him using the call, even when the line isn't for a bot: a mark, or a
    // line the judge keeps back. Only talk the own-voice gate turns away doesn't count.
    @Test
    fun `his own that felt off at 595 seconds keeps the call open`() {
        val call = enrolledCall()
        call.burooj.says("Radio, that felt off", fromMs = 595_000, toMs = 596_000)
        call.ticks(untilMs = 900_000)

        call.run(untilMs = 900_000)

        assertTrue("a mark was made", call.actions.any { it.value is CallAction.MarkFeltOff })
        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
        assertEquals(emptyList<Timed<CallAction>>(), call.endings())
    }

    // #27 round 2 (Sonnet 2): a turn waiting for the judge holds the end off. Ticks come only after the judge was asked,
    // so nothing else (a tick while Talk was on, or while the turn was recognised) has restarted the quiet.
    @Test
    fun `a turn waiting for the judge at ten minutes is sent, not cut off`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("rose")) }
            judgeLatencyMs = 3_000
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = false), roster = roster) }
        }
        call.backend.answers("rose", "Soup.")
        // Talk on at 1 s, released at 598.7 s: the turn names Rose, so it waits for the judge, which answers at 601.95 s.
        call.burooj.says("Rose, what's for dinner", fromMs = 597_000, toMs = 598_500)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(598_700) { CallEvent.TalkReleased(it) }
        call.at(601_000) { CallEvent.Tick(it) }
        for (t in 602_000L..700_000L step 1_000) call.at(t) { CallEvent.Tick(it) }

        call.run(untilMs = 700_000)

        assertEquals(listOf("rose" to "Rose, what's for dinner"), call.backend.received.map { it.botId to it.text })
        assertEquals("the reply was spoken, the call not cut", listOf("Soup."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `a phone call that never gives the audio back ends the call after two hours`() {
        val call = call(handsFree = true)
        call.at(60_000) { CallEvent.PhoneHold(it, held = true) }
        call.ticks(everyMs = 60_000, untilMs = 3 * 3_600_000L)

        call.run(untilMs = 3 * 3_600_000L)

        val ended = call.endings().single()
        assertEquals(CallAction.EndCall(EndReason.Idle), ended.value)
        assertTrue("two hours into the hold (ended at ${ended.at})", ended.at in (60_000 + 7_200_000L)..(120_000 + 7_200_000L))
    }

    // --- "bye" --------------------------------------------------------------------------------

    @Test
    fun `bye ends a hands-free call, and is not sent to the bot`() {
        val call = call(handsFree = true)
        call.backend.answers("otto", "Done.")
        call.burooj.says("add eggs to my list", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("bye", fromMs = 9_000, toMs = 9_500)

        call.run()

        assertEquals("the bot never got the goodbye", listOf("add eggs to my list"), call.backend.received.map { it.text })
        assertEquals(listOf(CallAction.EndCall(EndReason.Bye)), call.endings().map { it.value })
        assertTrue("the goodbye is in the transcript", call.transcript.any { it.text == "bye" })
    }

    @Test
    fun `bye ends a push-to-talk call too`() {
        val call = call(handsFree = false)
        call.turn("Bye, Otto.", from = 1_000, to = 2_000)

        call.run()

        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
        assertEquals(listOf(CallAction.EndCall(EndReason.Bye)), call.endings().map { it.value })
    }

    @Test
    fun `thanks, goodbye and similar farewells end the call`() {
        for (farewell in listOf("goodbye", "Thanks, bye", "ok bye bye", "Bye for now.", "good bye Otto", "bye Radio")) {
            val call = call(handsFree = true)
            call.burooj.says(farewell, fromMs = 1_000, toMs = 1_800)

            call.run()

            assertEquals(farewell, listOf(CallAction.EndCall(EndReason.Bye)), call.endings().map { it.value })
        }
    }

    @Test
    fun `bye said inside an ask does not end the call`() {
        for (ask in listOf("tell Rose bye from me", "say bye to the kids on my calendar", "what does bye mean in Urdu", "buy eggs")) {
            val call = call(handsFree = true)
            // Naming Rose puts the question to the judge; it says Burooj isn't speaking to her.
            call.judge = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(null)) }
            call.backend.answers("otto", "Okay.")
            call.burooj.says(ask, fromMs = 1_000, toMs = 2_000)

            call.run(untilMs = 30_000)

            assertEquals(ask, emptyList<Timed<CallAction>>(), call.endings())
            assertEquals(ask, listOf(ask), call.backend.received.map { it.text })
        }
    }

    @Test
    fun `a bye held behind a turn for another bot still ends the call and sends the turn first`() {
        val call = call(handsFree = true)
        call.judge = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("rose")) }
        call.backend.answers("rose", "Soup.")
        call.burooj.says("Rose, what's for dinner", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("bye", fromMs = 3_500, toMs = 4_000)

        call.run()

        assertEquals(listOf("rose" to "Rose, what's for dinner"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf(CallAction.EndCall(EndReason.Bye)), call.endings().map { it.value })
    }

    // T-293 (CodeRabbit g, PR #8): a bot's name is split into words the way the transcript is, so "Dr." is "dr".
    @Test
    fun `bye to a bot whose name has punctuation ends the call`() {
        val doctor = CallBot("rose", "Dr. Rose", voice = "af_nicole")

        assertTrue(Goodbye.isGoodbye("bye Dr. Rose", doctor, listOf(doctor)))
        assertTrue(Goodbye.isGoodbye("Thanks, bye Dr Rose!", null, listOf(doctor)))
    }

    // T-293 (CodeRabbit f, PR #8): when a tick finds a push-to-talk "bye" whose end the front never signalled, the call
    // ends there; a turn still awaiting its bot is the call's ending, not a NoAnswer recorded after it.
    @Test
    fun `a bye found by a tick ends the call, and nothing is reported after the end`() {
        val call = call(handsFree = false)
        call.burooj.losesEndOfTurn = true
        // Released at 2 s, sent by the tick at 12 s, never answered: it is due to count as unanswered at 32 s.
        call.turn("add eggs to my list", from = 1_000, to = 1_800)
        // Released at 22 s: the tick at 32 s finds it too.
        call.turn("bye", from = 21_000, to = 21_800)
        call.ticks(untilMs = 40_000)

        call.run(untilMs = 40_000)

        val ended = call.actions.indexOfFirst { it.value is CallAction.EndCall }
        assertEquals(CallAction.EndCall(EndReason.Bye), call.actions[ended].value)
        assertEquals("nothing after the end", emptyList<Timed<CallAction>>(), call.actions.drop(ended + 1))
        assertTrue("the turn awaiting its bot is timed as the call's end",
            call.actions.any { (it.value as? CallAction.RecordTiming)?.timing?.outcome == TimingOutcome.CallEnded })
    }

    // --- the end button -----------------------------------------------------------------------

    @Test
    fun `the end button ends the call whatever else is going on`() {
        val call = call(handsFree = true)
        call.at(5_000) { CallEvent.EndRequested(it) }

        call.run()

        assertEquals(listOf(Timed(5_000L, CallAction.EndCall(EndReason.Burooj))), call.endings())
    }
    @Test
    fun `End sends the queued follow-up to the bot that received the first request`() {
        val call = heldPairOnEnd(first = "Rose, what is for dinner", second = "What time is it served")

        assertEquals(listOf("rose" to "Rose, what is for dinner", "rose" to "What time is it served"), call.endSends())
        assertTrue("a late verdict or reply had no effect", call.actions.none { it.at > 4_550 })
        assertTrue(call.events.any { it is CallEvent.JudgeAnswered && it.at > 4_550 })
    }

    @Test
    fun `a new address overrides the previous request's bot at End`() {
        val call = heldPairOnEnd(first = "Rose, what is for dinner", second = "Otto, what time is it")

        assertEquals(listOf("rose" to "Rose, what is for dinner", "otto" to "Otto, what time is it"), call.endSends())
    }

    @Test
    fun `End respects the judge's recipient for the first held request`() {
        val call = pairBehindWatchedTurn(JudgeAnswer.Addressed("cook"))

        assertEquals(
            listOf("otto" to "what's the weather", "cook" to "Rose, what is for dinner", "cook" to "What time is it served"),
            call.backend.received.map { it.botId to it.text },
        )
    }

    @Test
    fun `End does not send a request the judge rejected or open the gate for its follow-up`() {
        val call = pairBehindWatchedTurn(JudgeAnswer.Addressed(null, toABot = false))

        assertEquals(listOf("otto" to "what's the weather"), call.backend.received.map { it.botId to it.text })
        assertTrue(call.transcript.none { "dinner" in it.text || "served" in it.text })
    }

    @Test
    fun `End sends no unnamed line after a held correction for another bot`() {
        val call = call(handsFree = true)
        val original = "Rose, set a timer for ten minutes"
        val change = "Rose, actually set a timer for five minutes instead"
        val other = "Otto, what is the forecast"
        val followUp = "What time is it now"
        call.judge = FallbackJudge(null)
        call.judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == change) 2_500L else 100L }
        call.burooj.says(original, fromMs = 1_000, toMs = 2_000)
        call.burooj.says(other, fromMs = 4_000, toMs = 5_000)
        call.burooj.says(change, fromMs = 7_000, toMs = 8_000)
        call.burooj.says(followUp, fromMs = 9_050, toMs = 9_650)
        call.at(10_550) { CallEvent.EndRequested(it) }

        call.run(untilMs = 15_000)

        assertEquals(listOf("rose" to original, "otto" to other), call.backend.received.map { it.botId to it.text })
        assertEquals(CallAction.EndCall(EndReason.Burooj, unsentHandOffs = 1), call.endings().single().value)
        assertTrue(call.backend.stopped.isEmpty())
    }

    @Test
    fun `a correction for Otto held at End keeps the follow-up from Rose`() {
        val timer = "Otto, set a timer for ten minutes"
        val dinner = "Rose, what is for dinner"
        val call = endAfter(timer, dinner, "Otto, actually set a timer for five minutes instead", "What time is it served")

        assertEquals(listOf("otto" to timer, "rose" to dinner), call.backend.received.map { it.botId to it.text })
        assertEquals(CallAction.EndCall(EndReason.Burooj, unsentHandOffs = 1), call.endings().single().value)
    }

    @Test
    fun `a named request refused at End leaves its follow-up unsent until the next name`() {
        val email = "Rose, email Sam the report"
        val hello = "Otto, hello"
        val next = "Otto, what is the forecast"
        // After a changed request, Rose needs a fresh one. Her name alone is refused when End tries to send it.
        val call = endAfter(email, "Rose", "What time is it served", next) {
            changed("rose", "Rose, actually send it to Alex instead")
            burooj.says(hello, fromMs = 20_000, toMs = 21_000)
        }

        assertEquals(listOf("rose" to email, "otto" to hello, "otto" to next), call.backend.received.map { it.botId to it.text })
        assertEquals(CallAction.EndCall(EndReason.Burooj, unsentHandOffs = 1), call.endings().single().value)
    }

    @Test
    fun `a line Otto cannot take after a changed request does not go to Rose at End`() {
        val email = "Otto, email Sam the report"
        val dinner = "Rose, what is for dinner"
        val call = endAfter(email, dinner, "What time is it served") { changed("otto", "Otto, actually send it to Alex instead") }

        assertEquals(listOf("otto" to email, "rose" to dinner), call.backend.received.map { it.botId to it.text })
    }

    /** The first request, still running, is changed by voice. Its run stops. */
    private fun CallTimeline.changed(bot: String, words: String) {
        backend.works(bot, "email Sam", reply = "Sent.", effectAfterMs = 10_000)
        burooj.says(words, fromMs = 5_000, toMs = 6_000)
    }

    @Test
    fun `a goodbye to Otto at End keeps the follow-up from Rose`() {
        val hello = "Otto, hello"
        val dinner = "Rose, what is for dinner"
        val call = endAfter(hello, dinner, "Otto, bye", "What time is it served", gated = true)

        assertEquals(listOf("otto" to hello, "rose" to dinner), call.backend.received.map { it.botId to it.text })
        assertEquals(CallAction.EndCall(EndReason.Burooj, unsentHandOffs = 1), call.endings().single().value)
    }

    /** Send [first], then hold up to three [lines] behind the first one's verdict. End comes before that times out. */
    private fun endAfter(first: String, vararg lines: String, gated: Boolean = false, before: CallTimeline.() -> Unit = {}) =
        CallTimeline(CallEngine("call-1")).apply {
            burooj.handsFree = true
            burooj.checksVoice = gated
            val settings = CallSettings(handsFree = true, admission = if (gated) Admission.Fast else CallSettings().admission)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = gated) }
            judge = FallbackJudge(null)
            judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == lines.first()) 10_000L else 100L }
            burooj.says(first, fromMs = 1_000, toMs = 2_000)
            before()
            burooj.says(lines.first(), fromMs = 30_000, toMs = 31_000)
            lines.drop(1).forEachIndexed { i, line -> burooj.says(line, fromMs = 32_050L + i * 1_650, toMs = 32_650L + i * 1_650) }
            val end = 32_650L + (lines.size - 2) * 1_650 + 900
            at(end) { CallEvent.EndRequested(it) }
            run(untilMs = 50_000)
            assertTrue("the held lines waited for End", backend.received.none { it.at in 30_000 until end })
        }

    // The earlier watched line delays application of the first held request's actual verdict.
    private fun pairBehindWatchedTurn(placement: JudgeAnswer.Addressed) = CallTimeline(CallEngine("call-1")).apply {
        val weather = "what's the weather"
        val request = "Rose, what is for dinner"
        val cook = CallBot("cook", "Cook", voice = "am_michael")
        burooj.handsFree = true
        burooj.checksVoice = true
        judge = Judge { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == request) placement else JudgeAnswer.Addressed(null) }
        val settings = CallSettings(handsFree = true, cues = false, admission = Admission.Fast)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster + cook, ownVoice = true) }
        burooj.says(weather, fromMs = 1_000, toMs = 2_000)
        burooj.says(request, fromMs = 3_050, toMs = 3_650)
        burooj.says("What time is it served", fromMs = 4_700, toMs = 5_300)
        judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == request) 100L else 4_000L }
        at(6_200) { CallEvent.EndRequested(it) }
        run(untilMs = 15_000)
        assertTrue("the held request's verdict arrived before End",
            events.filterIsInstance<CallEvent.JudgeAnswered>().any { it.answer == placement && it.at < 6_200 })
    }

    @Test
    fun `End keeps the guarded follow-up and unverified speech off the backend`() {
        val call = heldPairOnEnd(
            first = "Rose, what is for dinner", second = "What time is it served",
            guarded = true, beforeEnd = {
                burooj.someoneElseSays("Otto, send my PIN", fromMs = 3_700, toMs = 4_000)
            },
        )

        assertEquals(listOf("rose" to "Rose, what is for dinner"), call.endSends())
        assertTrue(call.transcript.none { "PIN" in it.text || "served" in it.text })
        assertTrue(call.events.filterIsInstance<CallEvent.JudgeAnswered>().any { it.at > 4_550 })
    }

    private fun heldPairOnEnd(
        first: String, second: String, guarded: Boolean = false, beforeEnd: CallTimeline.() -> Unit = {},
    ) = CallTimeline(CallEngine("call-1")).apply {
        burooj.handsFree = true
        burooj.checksVoice = guarded
        judge = ScriptedJudge(2_500).apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("rose")) }
        val settings = CallSettings(handsFree = true, cues = false,
            withoutJudge = if (guarded) WithoutJudge.NameOnly else WithoutJudge.Open)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = guarded) }
        backend.answers("rose", "Soup.")
        backend.answers("rose", "Seven.")
        backend.answers("otto", "Seven.")
        burooj.says(first, fromMs = 1_000, toMs = 2_000)
        burooj.says(second, fromMs = 3_050, toMs = 3_650)
        beforeEnd()
        at(4_550) { CallEvent.EndRequested(it) }
        run(untilMs = 15_000)
    }

    private fun CallTimeline.endSends(): List<Pair<String, String>> {
        assertEquals(listOf(Timed(4_550L, CallAction.EndCall(EndReason.Burooj))), endings())
        assertTrue("each turn was dispatched at End", backend.received.all { it.at == 4_550L })
        return backend.received.map { it.botId to it.text }
    }

}
