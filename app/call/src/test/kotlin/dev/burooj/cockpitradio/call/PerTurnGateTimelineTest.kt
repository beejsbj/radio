package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-299: the gate's Feel switch, per turn or open for a conversation (spec story 64), as timelines.
 *
 * Open for a conversation ([GateScope.Conversation], the default) is T-216's gate, and its timelines
 * ([OwnVoiceGateTimelineTest]) run unchanged. Per turn ([GateScope.PerTurn]), every turn must address a bot:
 * call one by name, or follow the call's start (a wake phrase or the call button) or a Talk press. A line that
 * doesn't is dropped like a line meant for the room: no bot gets it, nothing replies, and it is not in the
 * transcript.
 */
class PerTurnGateTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    /** Per turn, with a quiet longer than any of these timelines, so only the switch closes the gate. */
    private val perTurn = CallSettings(handsFree = true, gateQuietMs = 60_000, gate = GateScope.PerTurn)

    private fun call(settings: CallSettings = perTurn, locked: Boolean = false) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain = null)
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true, startedLocked = locked) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.sent(): List<String> = backend.received.map { it.text }

    @Test
    fun `per turn, a line that names no bot reaches none, and one that calls Otto reaches him`() {
        val call = call()
        call.backend.answers("otto", "Ten minutes, starting now.")
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.burooj.says("Otto, set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        // Otto's reply has played by about 6.5 s; the conversation is nowhere near quiet.
        call.burooj.says("what's the weather", fromMs = 9_000, toMs = 10_200)
        call.burooj.says("Otto, what's the weather", fromMs = 16_000, toMs = 17_500)

        call.run(untilMs = 8_000)
        assertEquals("after a turn, the next must address a bot again", CallStatus(gateClosed = true), call.engine.status)
        call.run(untilMs = 30_000)

        assertEquals("the unnamed line never leaves the phone; the named one goes to Otto",
            listOf("Otto, set a timer for ten minutes", "Otto, what's the weather"), call.sent())
        assertTrue("both to Otto", call.backend.received.all { it.botId == "otto" })
        assertEquals("one reply for each line that went", listOf("Ten minutes, starting now.", "Sunny, about twenty degrees."),
            call.speaker.spoken.map { it.text })
        assertTrue("the dropped line isn't in the transcript", call.transcript.none { it.text == "what's the weather" })
    }

    @Test
    fun `per turn, the first line after the call starts needs no name`() {
        val call = call()
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_200)
        call.burooj.says("and tomorrow", fromMs = 9_000, toMs = 9_800)

        call.run(untilMs = 20_000)

        assertEquals("starting the call addressed Otto for one turn, and only one", listOf("what's the weather"), call.sent())
    }

    @Test
    fun `a fast reply with a pending verdict cannot lend the call start to a second line`() {
        val call = call()
        call.backend.answers("otto", "Sunny.", afterMs = 200)
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Addressed && q.transcript == "what's the weather") 3_600 else null }
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and tomorrow", fromMs = 3_900, toMs = 4_700)

        call.run(untilMs = 6_000)
        assertEquals("the first line went at once and the second has no address", listOf("what's the weather"), call.sent())
        assertTrue("the first reply still waits on the judge", call.speaker.spoken.isEmpty())
        call.run(untilMs = 20_000)
        assertEquals(listOf("what's the weather"), call.sent())
        assertEquals(listOf("Sunny."), call.speaker.spoken.map { it.text })
        assertTrue(call.transcript.none { it.text == "and tomorrow" })
    }

    @Test
    fun `per turn, a Talk press lets the next line through without a name`() {
        val call = call()
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.backend.answers("otto", "Rain in the afternoon.")
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.at(8_800) { CallEvent.TalkPressed(it) }
        call.burooj.says("and tomorrow", fromMs = 9_000, toMs = 9_800)
        call.burooj.says("and the day after", fromMs = 18_000, toMs = 19_000)

        call.run(untilMs = 30_000)

        assertEquals("the press addressed one turn; the line after it is dropped again",
            listOf("Otto, what's the weather", "and tomorrow"), call.sent())
    }

    @Test
    fun `a queued verdict cannot spend Talk on an older line`() {
        for (latency in listOf(2_200L, 10_000L)) {
            val call = call()
            call.backend.answers("otto", "Sunny.")
            call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Addressed && q.transcript == "this is for the room") latency else null }
            call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
            call.burooj.says("this is for the room", fromMs = 8_000, toMs = 9_000)
            call.at(11_000) { CallEvent.TalkPressed(it) }
            call.burooj.says("and tomorrow", fromMs = 12_000, toMs = 13_200)
            call.burooj.says("and the day after", fromMs = 18_000, toMs = 19_000)

            call.run(untilMs = 30_000)

            assertEquals("with judge latency of ${latency}ms, only the intended line gets the press",
                listOf("Otto, what's the weather", "and tomorrow"), call.sent())
            assertTrue(call.transcript.none { it.text == "this is for the room" })
        }
    }

    @Test
    fun `Talk can send the buffered line while an older verdict still waits`() {
        val call = call()
        call.backend.answers("otto", "Sunny.")
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Addressed && q.transcript == "an earlier line") 3_500 else null }
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("an earlier line", fromMs = 8_000, toMs = 9_000)
        call.burooj.says("and tomorrow", fromMs = 10_000, toMs = 11_000, turnModel = TurnModelSays.Incomplete)
        call.at(12_000) { CallEvent.TalkPressed(it) }

        call.run(untilMs = 25_000)

        assertEquals(listOf("Otto, what's the weather", "and tomorrow"), call.sent())
    }

    @Test
    fun `a stop verdict for older speech cannot spend a later Talk press`() {
        val call = call()
        call.backend.answers("otto", "There is a long stretch of sunny weather expected this week.")
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Interruption) 1_200 else null }
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("stop, a different question", fromMs = 5_000, toMs = 5_750)
        call.at(6_500) { CallEvent.TalkPressed(it) }
        call.burooj.says("and tomorrow", fromMs = 10_000, toMs = 11_000)

        call.run(untilMs = 25_000)

        assertEquals(1, call.speaker.stoppedAt.size)
        assertEquals(listOf("Otto, what's the weather", "and tomorrow"), call.sent())
    }

    @Test
    fun `a named stop routes only the follow-up to the bot it called`() {
        val call = call()
        call.backend.answers("otto", "There is a long stretch of sunny weather expected this week.")
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Rose, stop, what about the weekend", fromMs = 5_000, toMs = 5_900)
        call.burooj.says("and next week", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 25_000)

        assertEquals(1, call.speaker.stoppedAt.size)
        assertEquals(listOf("otto" to "Otto, what's the weather", "rose" to "what about the weekend"),
            call.backend.received.map { it.botId to it.text })
        assertTrue(call.transcript.any { it.text == "what about the weekend" })
    }

    @Test
    fun `someone else's named stop neither cuts the reply nor sends its follow-up`() {
        val call = call()
        call.backend.answers("otto", "There is a long stretch of sunny weather expected this week.")
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.someoneElseSays("Otto, stop, what about the weekend", fromMs = 5_000, toMs = 5_900)

        call.run(untilMs = 25_000)

        assertTrue(call.speaker.stoppedAt.isEmpty())
        assertEquals(listOf("Otto, what's the weather"), call.sent())
        assertTrue(call.actions.none { it.value is CallAction.AskJudge && it.at >= 5_000 })
    }

    @Test
    fun `a named stop and yes in a locked-start call is an ordinary turn and cannot approve`() {
        val call = call(locked = true)
        call.backend.answers("otto", "Sunny.")
        call.burooj.says("Otto, what's the weather", fromMs = 1_000, toMs = 2_500)
        call.at(8_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add a sample item")) }
        call.burooj.says("Otto, stop, yes", fromMs = 9_000, toMs = 9_600)

        call.run(untilMs = 25_000)

        assertEquals(1, call.speaker.stoppedAt.size)
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(listOf("Otto, what's the weather", "yes"), call.sent())
    }

    @Test
    fun `open for a conversation is the default, and lets the same unnamed line through`() {
        assertEquals(GateScope.Conversation, CallSettings().gate)
        val call = call(perTurn.copy(gate = GateScope.Conversation))
        call.backend.answers("otto", "Ten minutes, starting now.")
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.burooj.says("Otto, set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("what's the weather", fromMs = 9_000, toMs = 10_200)

        call.run(untilMs = 20_000)

        assertEquals(listOf("Otto, set a timer for ten minutes", "what's the weather"), call.sent())
    }

    @Test
    fun `the switch applies from the next call, not the one running`() {
        val call = call(perTurn.copy(gate = GateScope.Conversation))
        call.backend.answers("otto", "Ten minutes, starting now.")
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.at(500) { CallEvent.SettingsChanged(it, perTurn) }
        call.burooj.says("Otto, set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("what's the weather", fromMs = 9_000, toMs = 10_200)

        call.run(untilMs = 20_000)

        assertEquals("the call keeps the gate it started with", listOf("Otto, set a timer for ten minutes", "what's the weather"), call.sent())
    }
}
