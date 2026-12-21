package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-298: the judge stays out of the way while a conversation flows (spec story 15), as timelines (seam 1).
 *
 * A hands-free call with Burooj's voice enrolled, so the own-voice gate is in force. While the gate is open,
 * his turn that names no other bot is sent the moment it ends; the judge is asked about it at the same time
 * and only watches. It is waited on where waiting buys something: a turn that names another bot, and a turn
 * that would reopen a closed gate. A "meant for the room" answer that comes after the turn went takes it back:
 * its run is stopped, its reply never plays, its line leaves the transcript, and the gate closes.
 *
 * The judge's chain answers [JUDGE_MS] after it is asked, the 2.5 s the plugin's chain may take.
 */
class FlowingTurnsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    /** The judge's chain: scripted lines get their answer; any other line is for a bot, the one it calls by
     *  name if any (as the phone's rules hear names). */
    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        val asked = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            asked += q.transcript
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    private fun call(judge: Judge = LineJudge(), judgeMs: Long = JUDGE_MS) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        judgeLatencyMs = judgeMs
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, gateQuietMs = 10_000, admission = Admission.Fast), roster = roster, ownVoice = true) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.sentAt(): List<Long> = actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
    private fun CallTimeline.answeredAt(): List<Long> = events.filterIsInstance<CallEvent.JudgeAnswered>().map { it.at }

    // Burooj says a line from 1.0 s to 2.5 s: the turn model's verdict comes at 2.9 s and the transcript at
    // 3.05 s, so a turn that waits for nothing is sent at 3.05 s.
    private val endsAt = 3_050L

    @Test
    fun `a flowing turn that names no bot is sent before the judge answers`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 4_000)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)

        // The reply plays from 7.4 s to 8.9 s; the gate's quiet would close it near 19 s.
        call.run(untilMs = 12_000)

        assertEquals("sent the moment the turn ends", listOf(endsAt), call.sentAt())
        assertTrue("before any judge answer (answers at ${call.answeredAt()})", call.sentAt().single() < call.answeredAt().first())
        assertEquals("the judge still watches it", listOf("set a timer for ten minutes"), judge.asked)
        assertEquals(listOf("Ten minutes, starting now."), call.speaker.spoken.map { it.text })
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `follow-ups in a flowing conversation are each sent at once`() {
        val call = call()
        call.backend.answers("otto", "Two meetings and the dentist.", afterMs = 3_000)
        call.backend.answers("otto", "Tomorrow is clear.", afterMs = 3_000)
        call.burooj.says("what's on my calendar today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and tomorrow", fromMs = 12_000, toMs = 12_800)

        call.run(untilMs = 30_000)

        assertEquals("each as its turn ends (12.8 s + 0.55 s for the second)", listOf(endsAt, 13_350L), call.sentAt())
        assertTrue(call.backend.received.all { it.botId == "otto" })
        assertEquals(2, call.speaker.spoken.size)
    }

    @Test
    fun `a turn that names another bot still waits for the judge`() {
        val call = call()
        call.backend.answers("rose", "Lentil soup.")
        call.burooj.says("Rose, what's for dinner", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals("sent when the judge answers, 2.5 s after the turn ended", listOf(endsAt + JUDGE_MS), call.sentAt())
        assertEquals(call.answeredAt().first(), call.sentAt().single())
        assertEquals(listOf("rose" to "Rose, what's for dinner"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf(rose), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
    }

    @Test
    fun `a turn that names another bot goes by the phone's rules when the judge is too slow`() {
        val call = call(judgeMs = 6_000)
        call.backend.answers("rose", "Lentil soup.")
        call.burooj.says("Rose, what's for dinner", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals("the judge's time limit, then the rules", listOf(endsAt + CallEngine.JUDGE_TIMEOUT_MS), call.sentAt())
        assertEquals(listOf("rose"), call.backend.received.map { it.botId })
    }

    @Test
    fun `a turn that reopens a closed gate waits for the judge`() {
        val call = call()
        call.backend.answers("otto", "It's half past four.")
        call.backend.answers("otto", "Sunny.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_500)
        // The reply ends near 5.8 s; ten seconds of quiet close the gate near 16 s.
        call.burooj.says("Otto, what's the weather", fromMs = 25_000, toMs = 26_500)

        call.run(untilMs = 40_000)

        assertEquals(listOf(endsAt, 27_050L + JUDGE_MS), call.sentAt())
        assertEquals(listOf("what time is it", "Otto, what's the weather"), call.backend.received.map { it.text })
    }

    @Test
    fun `turning away to the room after the turn went takes it back and closes the gate`() {
        val judge = LineJudge(mapOf("honey, can you grab the door" to toTheRoom))
        val call = call(judge)
        // Otto is quicker than the judge: his reply is ready at 4.3 s, the judge's answer comes at 5.55 s.
        call.backend.answers("otto", "Sure, opening it.", afterMs = 1_200)
        call.burooj.says("honey, can you grab the door", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 7_000)

        val clientTurnId = (call.actions.single { it.value is CallAction.SendVoiceTurn }.value as CallAction.SendVoiceTurn).clientTurnId
        assertEquals("its run is stopped when the judge answers", listOf(endsAt + JUDGE_MS to clientTurnId), call.backend.stopped)
        assertEquals("no reply for it is played", emptyList<SpokenLine>(), call.speaker.spoken)
        assertTrue("its line leaves the transcript", call.transcript.none { it.text == "honey, can you grab the door" })
        assertEquals("the gate is closed", CallStatus(gateClosed = true), call.engine.status)
        assertTrue("no timing for a line that wasn't for a bot", call.actions.none { it.value is CallAction.RecordTiming })
    }

    @Test
    fun `turning away is taken back even when the judge answers before the bot`() {
        val judge = LineJudge(mapOf("honey, can you grab the door" to toTheRoom))
        val call = call(judge, judgeMs = 400)
        call.backend.answers("otto", "Sure, opening it.", afterMs = 1_200)
        call.burooj.says("honey, can you grab the door", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(listOf(endsAt + 400), call.backend.stopped.map { it.first })
        assertEquals(emptyList<SpokenLine>(), call.speaker.spoken)
        assertTrue(call.transcript.isEmpty())
    }

    @Test
    fun `an unnamed line sent after turning away, before the judge said so, is taken back too`() {
        val judge = LineJudge(mapOf("honey, can you grab the door" to toTheRoom))
        val call = call(judge)
        call.backend.answers("otto", "Sure.", afterMs = 1_200)
        call.backend.answers("otto", "Noted.", afterMs = 1_200)
        call.burooj.says("honey, can you grab the door", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and the keys are on the table", fromMs = 3_200, toMs = 4_500)

        call.run(untilMs = 20_000)

        assertEquals("both went at once", 2, call.sentAt().size)
        assertEquals("both are stopped: the gate had closed before the second's answer", 2, call.backend.stopped.size)
        assertEquals(emptyList<SpokenLine>(), call.speaker.spoken)
        assertTrue(call.transcript.isEmpty())
        assertEquals(CallStatus(gateClosed = true), call.engine.status)
    }

    @Test
    fun `a reply waits for a slow judge's answer, and plays once it is for the bot`() {
        val call = call(judgeMs = 6_000)
        call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 1_200)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(listOf(endsAt), call.sentAt())
        // Its reply is ready at 4.27 s; the judge's time limit decides at 7.05 s, and the phone's rules say it was for Otto.
        val speakAt = call.actions.first { it.value is CallAction.Speak }.at
        assertEquals(endsAt + CallEngine.JUDGE_TIMEOUT_MS, speakAt)
        assertEquals(listOf("Ten minutes, starting now."), call.speaker.spoken.map { it.text })
        assertTrue(call.backend.stopped.isEmpty())
    }

    @Test
    fun `the own-voice check still applies to flowing turns`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "Sunny, about twenty degrees.", afterMs = 3_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.someoneElseSays("and order a pizza", fromMs = 4_000, toMs = 5_000)

        call.run(untilMs = 20_000)

        assertEquals(listOf("what's the weather"), call.backend.received.map { it.text })
        assertEquals("the judge only ever hears Burooj", listOf("what's the weather"), judge.asked)
        assertTrue(call.actions.none { it.value.toString().contains("pizza") })
    }

    @Test
    fun `measured - a flowing turn is sent no later with the judge's chain on than with it off`() {
        fun sentAt(judgeMs: Long): Long {
            val call = call(judgeMs = judgeMs)
            call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 4_000)
            call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
            call.run(untilMs = 20_000)
            return call.sentAt().single()
        }
        val on = sentAt(JUDGE_MS)
        val off = sentAt(0)
        val extra = on - off
        println("T-298 measured: flowing turn sent at ${on} ms with the chain on (2.5 s), ${off} ms with it off: extra ${extra} ms")
        assertTrue("extra latency $extra ms must stay under 50 ms", extra < 50)
    }

    companion object {
        const val JUDGE_MS = 2_500L
    }
}
