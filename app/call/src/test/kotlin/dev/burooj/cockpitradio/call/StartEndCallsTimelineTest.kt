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
}
