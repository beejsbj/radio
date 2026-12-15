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

    private fun call(settings: CallSettings = perTurn) = CallTimeline(CallEngine("call-1")).apply {
        // The judge's chain answers by the phone's own rules: a line is for a bot, the one it names if any.
        judge = FallbackJudge(Judge { q ->
            val question = q as JudgeQuestion.Addressed
            AddressingRules.addressed(question.transcript, question.currentBotId, question.bots)
        })
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true) }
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
