package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * T-311: asking for a walkthrough gets the whole explanation, and the next ordinary question is short again. The
 * length is decided for each turn, from that turn's own words, as it is sent ([CallAction.SendVoiceTurn.replyLength]);
 * the plugin turns it into that turn's spoken style. A synthetic bot answers in the length asked.
 */
class ReplyLengthTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")

    private val walkthrough = "First, the kettle heats the water to boiling. Then the steam lifts the lid and the " +
        "switch clicks off. Finally the base cools, and that is the whole cycle, start to end."

    private fun styleBot(length: JudgeAnswer.ReplyLength) = when (length) {
        JudgeAnswer.ReplyLength.Long -> walkthrough
        JudgeAnswer.ReplyLength.Short -> "It boils water."
        JudgeAnswer.ReplyLength.Usual -> "It boils water, then switches off."
    }

    private fun call(judge: Judge = FallbackJudge(chain = null), handsFree: Boolean = false) =
        CallTimeline(CallEngine("call-1")).apply {
            this.judge = judge
            burooj.handsFree = handsFree
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = handsFree), roster = listOf(otto)) }
            backend.answersInStyle("otto", ::styleBot)
        }

    /** A push-to-talk turn, pressed at [pressAt] and released a second later. */
    private fun CallTimeline.says(text: String, pressAt: Long) {
        burooj.says(text, fromMs = pressAt + 100, toMs = pressAt + 900)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(pressAt + 1_000) { CallEvent.TalkReleased(it) }
    }

    private fun CallTimeline.lengths() = backend.received.map { it.text to it.replyLength }

    @Test
    fun `a walkthrough comes long, and the next question is short again`() {
        val call = call().apply {
            says("what does the kettle do", pressAt = 1_000)
            says("walk me through how it works, step by step", pressAt = 8_000)
            says("and is it on now", pressAt = 30_000)
            run()
        }

        assertEquals(
            listOf(
                "what does the kettle do" to JudgeAnswer.ReplyLength.Usual,
                "walk me through how it works, step by step" to JudgeAnswer.ReplyLength.Long,
                "and is it on now" to JudgeAnswer.ReplyLength.Usual,
            ),
            call.lengths(),
        )
        // All to the same bot, in order, and the whole explanation is spoken to its end.
        assertEquals(listOf("otto", "otto", "otto"), call.backend.received.map { it.botId })
        val spoken = call.speaker.spoken.map { it.text }
        assertEquals(listOf("It boils water, then switches off.", walkthrough, "It boils water, then switches off."), spoken)
        assertTrue(call.actions.none { it.value == CallAction.StopPlayback })
        val (explanation, after) = call.speaker.spoken[1] to call.speaker.spoken[2]
        assertTrue("the explanation plays to its end first", after.at >= explanation.at + walkthrough.length * 60)
        // The visible conversation: each question, then its answer.
        assertEquals(
            listOf(
                "what does the kettle do", "It boils water, then switches off.",
                "walk me through how it works, step by step", walkthrough,
                "and is it on now", "It boils water, then switches off.",
            ),
            call.transcript.map { it.text },
        )
    }

    @Test
    fun `asking for the short version gets the short version, for that turn only`() {
        val call = call().apply {
            says("give me the short version of how it works", pressAt = 1_000)
            says("what's the weather", pressAt = 8_000)
            run()
        }

        assertEquals(
            listOf(
                "give me the short version of how it works" to JudgeAnswer.ReplyLength.Short,
                "what's the weather" to JudgeAnswer.ReplyLength.Usual,
            ),
            call.lengths(),
        )
    }

    @Test
    fun `Talk during the explanation stops it, no rest of it is spoken, and the short version follows`() {
        val call = call().apply {
            says("explain how it works in detail", pressAt = 1_000)
            // The explanation starts playing about 3.5 s in and would run ~10 s; he cuts in at 6 s.
            says("just give me the short version", pressAt = 6_000)
            run()
        }

        assertEquals(
            listOf(
                "explain how it works in detail" to JudgeAnswer.ReplyLength.Long,
                "just give me the short version" to JudgeAnswer.ReplyLength.Short,
            ),
            call.lengths(),
        )
        assertTrue(call.actions.any { it.value == CallAction.StopPlayback })
        // The explanation was asked for once and stopped; nothing of it is spoken again, and the short answer follows.
        assertEquals(listOf(walkthrough, "It boils water."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `a quoted request for detail is not his request`() {
        val call = call().apply {
            says("my boss said explain the reasoning in detail, what should I tell her", pressAt = 1_000)
            run()
        }

        assertEquals(JudgeAnswer.ReplyLength.Usual, call.backend.received.single().replyLength)
    }

    @Test
    fun `an aside by someone else asking for detail sends nothing and changes no later turn`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain = null)
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true), roster = listOf(otto), ownVoice = true) }
            backend.answersInStyle("otto", ::styleBot)
            ticks(untilMs = 40_000)
            burooj.someoneElseSays("Otto, explain everything in detail", fromMs = 1_000, toMs = 2_500)
            burooj.says("Otto, what time is it", fromMs = 6_000, toMs = 7_000)
            run(untilMs = 40_000)
        }

        assertEquals(listOf("Otto, what time is it" to JudgeAnswer.ReplyLength.Usual), call.lengths())
    }

    @Test
    fun `no judge is asked about length, so a simple question waits no longer, and a dead or late judge changes nothing`() {
        val dead = FallbackJudge(chain = { error("the plugin can't be reached") })
        val call = call(judge = dead).apply {
            says("explain how it works in detail", pressAt = 1_000)
            // A late answer about length, for no question the call asked: it must not change the next turn.
            at(9_000) { CallEvent.JudgeAnswered(it, "call-1-length-1", JudgeAnswer.ReplyLength.Long) }
            says("what's the time", pressAt = 20_000)
            run()
        }

        assertEquals(
            listOf("explain how it works in detail" to JudgeAnswer.ReplyLength.Long, "what's the time" to JudgeAnswer.ReplyLength.Usual),
            call.lengths(),
        )
        assertTrue(call.actions.none { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.ReplyLength })
        // Sent when the turn ends (the release at 21 s, the front's end of turn just after), as before this ticket.
        val sentAt = call.actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
        val endsAt = call.actions.filter { it.value is CallAction.CloseGate }.map { it.at }
        assertEquals(2, sentAt.size)
        sentAt.zip(endsAt).forEach { (sent, closed) -> assertTrue("sent $sent, closed $closed", sent - closed < 1_000) }
    }

    @Test
    fun `the judge's fallback answers the length question by the same rules`() {
        var answer: JudgeAnswer? = null
        val ask: suspend () -> JudgeAnswer = { FallbackJudge(chain = null).answer(JudgeQuestion.ReplyLength("explain it step by step")) }
        ask.startCoroutineForTest { answer = it }
        assertEquals(JudgeAnswer.ReplyLength.Long, answer)
    }
}

private fun <T> (suspend () -> T).startCoroutineForTest(done: (T) -> Unit) {
    var result: Result<T>? = null
    startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
    done(result!!.getOrThrow())
}
