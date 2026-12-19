package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-211: a push-to-talk call with Otto in direct mode, as timelines (seam 1). */
class PushToTalkTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")

    private fun callWithOtto() = CallTimeline(CallEngine("call-1")).apply {
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) }
    }

    @Test
    fun `one push-to-talk turn reaches Otto as a voice turn and his reply is spoken`() {
        val call = callWithOtto()
        call.backend.answers("otto", "It's twenty past three.", afterMs = 1_200)
        call.burooj.says("what time is it", fromMs = 1_300, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_600) { CallEvent.TalkReleased(it) }

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received one voice turn holding the transcript",
            listOf("otto" to "what time is it"), sent.map { it.botId to it.text })
        assertEquals(TurnKind.Voice, sent.single().kind)
        assertTrue("the turn is sent once the talk control is released", sent.single().at >= 2_600)

        val heard = call.speaker.spoken
        assertEquals("Burooj hears Otto's reply, once", listOf("It's twenty past three."), heard.map { it.text })
        assertEquals("in Otto's voice", "af_heart", heard.single().voice)
        assertTrue("the reply plays after the turn was sent", heard.single().at > sent.single().at)

        assertEquals(
            listOf(Speaker.Burooj to "what time is it", Speaker.Bot("otto") to "It's twenty past three."),
            call.transcript.map { it.speaker to it.text },
        )
    }

    @Test
    fun `speech while the talk control is off never reaches Otto`() {
        val call = callWithOtto()
        // This audio front also reports what it heard before the press, with its real times; the
        // engine's window rule is what keeps the aside out.
        call.burooj.leakMs = 2_000
        call.backend.answers("otto", "Noted.")
        call.burooj.says("this is a private aside", fromMs = 200, toMs = 900)
        call.burooj.says("remind me at five", fromMs = 1_500, toMs = 2_300)
        call.at(1_400) { CallEvent.TalkPressed(it) }
        call.at(2_500) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(listOf("remind me at five"), call.backend.received.map { it.text })
        assertTrue(call.transcript.none { "private" in it.text })
    }

    @Test
    fun `a press with nothing said sends nothing`() {
        val call = callWithOtto()
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(1_800) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(emptyList<ReceivedTurn>(), call.backend.received)
        assertEquals(emptyList<SpokenLine>(), call.speaker.spoken)
    }

    @Test
    fun `pressing talk while Otto speaks stops him and the next turn is sent`() {
        val call = callWithOtto()
        call.backend.answers("otto", "Here is a long answer that keeps going for quite a while.", afterMs = 800)
        call.backend.answers("otto", "Okay.", afterMs = 600)
        call.burooj.says("tell me about the week", fromMs = 600, toMs = 1_400)
        call.burooj.says("actually never mind", fromMs = 3_100, toMs = 3_900)
        call.at(500) { CallEvent.TalkPressed(it) }
        call.at(1_500) { CallEvent.TalkReleased(it) }
        call.at(3_000) { CallEvent.TalkPressed(it) } // Otto is mid-reply by now
        call.at(4_000) { CallEvent.TalkReleased(it) }

        call.run()

        val stopped = call.events.filterIsInstance<CallEvent.Playback>().filter { it.state == PlaybackState.Stopped }
        assertEquals("Otto's first reply was cut when Burooj pressed talk", listOf(3_000L), stopped.map { it.at })
        assertEquals(listOf("tell me about the week", "actually never mind"), call.backend.received.map { it.text })
        assertEquals(listOf("Okay."), call.speaker.spoken.drop(1).map { it.text })
    }

    @Test
    fun `ending the call while Otto speaks stops him`() {
        val call = callWithOtto()
        call.backend.answers("otto", "Here is a long answer that keeps going for quite a while.", afterMs = 800)
        call.burooj.says("tell me about the week", fromMs = 600, toMs = 1_400)
        call.at(500) { CallEvent.TalkPressed(it) }
        call.at(1_500) { CallEvent.TalkReleased(it) }
        call.at(3_000) { CallEvent.EndRequested(it) } // Otto is mid-reply by now

        call.run()

        // The reply's timing is recorded as the call ends too, cut short by it (T-310).
        val atEnd = call.actions.filter { it.at == 3_000L }.map { it.value }.filterNot { it is CallAction.RecordTiming }
        assertEquals(listOf(CallAction.StopPlayback(), CallAction.EndCall(EndReason.Burooj)), atEnd)
    }

    @Test
    fun `a failed or cancelled turn says Otto did not answer, and the call carries on`() {
        for (outcome in listOf("failure", "cancelled")) {
            val call = callWithOtto()
            call.backend.fails("otto", outcome, afterMs = 900)
            call.backend.answers("otto", "Second time lucky.")
            call.burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
            call.burooj.says("what time is it now", fromMs = 4_100, toMs = 4_900)
            call.at(1_000) { CallEvent.TalkPressed(it) }
            call.at(2_000) { CallEvent.TalkReleased(it) }
            call.at(4_000) { CallEvent.TalkPressed(it) }
            call.at(5_000) { CallEvent.TalkReleased(it) }

            call.run(untilMs = 3_500)
            assertEquals(outcome, listOf("otto"), call.noAnswers().map { it.bot.id })
            assertEquals(outcome, CallStatus(unanswered = otto), call.engine.status)

            call.run()
            assertEquals(outcome, listOf("Second time lucky."), call.speaker.spoken.map { it.text })
        }
    }

    @Test
    fun `a turn whose send fails says Otto did not answer`() {
        val call = callWithOtto()
        call.backend.refuses("otto")
        call.burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_000) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(listOf("otto"), call.noAnswers().map { it.bot.id })
        assertEquals(CallStatus(unanswered = otto), call.engine.status)
    }

    @Test
    fun `a turn the backend never answers times out as no answer`() {
        val call = callWithOtto()
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_000) { CallEvent.TalkReleased(it) }
        call.ticks(untilMs = 60_000)

        call.run(untilMs = 15_000)
        assertEquals("still asking after 13 s", CallStatus(asking = true), call.engine.status)

        call.run(untilMs = 60_000)
        val noAnswer = call.actions.filter { it.value is CallAction.NoAnswer }
        assertEquals("one no-answer, about 20 s after the send", 1, noAnswer.size)
        assertTrue(noAnswer.single().at in 22_000L..23_000L)
        assertEquals(CallStatus(unanswered = otto), call.engine.status)
    }

    @Test
    fun `a reply that arrives before its turn-started is still spoken`() {
        val call = callWithOtto()
        call.backend.answers("otto", "It's twenty past three.", afterMs = 1_200, messageFirst = true)
        call.burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_000) { CallEvent.TalkReleased(it) }

        call.run()

        assertEquals(listOf("It's twenty past three."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `pressing talk while the last turn is still being recognised does not lose it`() {
        val call = callWithOtto()
        call.burooj.sttMs = 2_000 // recognition is slow this time
        call.backend.answers("otto", "Done.")
        call.burooj.says("add milk to the list", fromMs = 1_100, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_500) { CallEvent.TalkReleased(it) }
        call.at(2_900) { CallEvent.TalkPressed(it) } // a quick re-tap before the transcript is ready

        call.run(untilMs = 3_000)
        assertEquals(CallStatus(recognising = true), call.engine.status)

        call.run()
        assertEquals("the re-tap opened nothing", 1, call.actions.count { it.value == CallAction.OpenGate })
        assertEquals(listOf("add milk to the list"), call.backend.received.map { it.text })
        assertEquals(listOf("Done."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `if the audio front never signals the end of the turn, what was heard is still sent`() {
        val call = callWithOtto()
        call.burooj.losesEndOfTurn = true
        call.backend.answers("otto", "Done.")
        call.burooj.says("add milk to the list", fromMs = 1_100, toMs = 2_400)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_500) { CallEvent.TalkReleased(it) }
        call.ticks(untilMs = 30_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("add milk to the list"), call.backend.received.map { it.text })
        assertTrue("sent about 10 s after the release", call.backend.received.single().at in 12_000L..13_500L)
        assertEquals(listOf("Done."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `a backend restart mid-turn says Otto did not answer`() {
        val call = callWithOtto()
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_000) { CallEvent.TalkReleased(it) }
        call.at(4_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }

        call.run()

        assertEquals(listOf(4_000L), call.actions.filter { it.value is CallAction.NoAnswer }.map { it.at })
    }

    @Test
    fun `the call's status follows the turn`() {
        val call = callWithOtto()
        call.backend.answers("otto", "Yes.", afterMs = 1_200)
        call.burooj.says("are you there", fromMs = 1_100, toMs = 1_900)
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(2_000) { CallEvent.TalkReleased(it) }

        assertEquals(CallStatus(), call.run(untilMs = 500).engine.status)
        assertEquals(CallStatus(talking = true), call.run(untilMs = 1_500).engine.status)
        assertEquals(CallStatus(recognising = true), call.run(untilMs = 2_100).engine.status)
        assertEquals(CallStatus(asking = true), call.run(untilMs = 3_000).engine.status)
        assertEquals(CallStatus(speaking = true), call.run(untilMs = 3_600).engine.status)
        assertEquals(CallStatus(), call.run().engine.status)
    }

    private fun CallTimeline.noAnswers() = actions.mapNotNull { it.value as? CallAction.NoAnswer }

    @Test
    fun `ending the call shuts the gate, stops playback and ends`() {
        val call = callWithOtto()
        call.at(1_000) { CallEvent.TalkPressed(it) }
        call.at(1_500) { CallEvent.EndRequested(it) }

        call.run()

        val atEnd = call.actions.filter { it.at == 1_500L }.map { it.value }
        assertEquals(listOf(CallAction.CloseGate, CallAction.EndCall(EndReason.Burooj)), atEnd)
    }
}
