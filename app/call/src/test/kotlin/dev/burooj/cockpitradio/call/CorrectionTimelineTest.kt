package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-313: correcting Otto mid-reply, as timelines (T-309 stories 13 to 18).
 *
 * A hands-free call with Otto. His long reply plays from 4.57 s to about 11.4 s; Burooj corrects it. The judge is
 * the one a call uses with the plugin's chain off, so the phone's rules decide.
 */
class CorrectionTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val roster = listOf(otto)
    private val chainOff = Judge { throw IllegalStateException("no_judge") }

    private val long = "Monday is sunny and warm, Tuesday brings light rain in the afternoon, and the rest of the week stays mild and dry."

    private fun call(enrolled: Boolean = true, reply: String = long) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chainOff)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = enrolled) }
        ticks(untilMs = 60_000)
        backend.answers("otto", reply)
        // Sent at 3.05 s; the reply is in at 4.27 s and its audio starts at 4.57 s.
        burooj.says("what's the weather this week", fromMs = 1_000, toMs = 2_500)
    }

    private fun CallTimeline.sent(): List<String> = backend.received.map { it.text }
    private fun CallTimeline.interruptionsAsked(): List<String> =
        actions.mapNotNull { ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Interruption)?.transcript }

    // Criterion 1: the first word of the correction is kept.

    @Test
    fun `words after a stop are kept when he carries on before the verdict`() {
        // Opus's P3 on #42: the judge takes 400 ms; his next stretch begins over the still-ducked reply before it answers.
        val call = call()
        call.backend.answers("otto", "Understood, I won't.")
        call.burooj.says("stop, don't", fromMs = 6_000, toMs = 6_600)
        call.burooj.says("send that email", fromMs = 7_300, toMs = 8_300)

        call.run(untilMs = 30_000)

        assertEquals("cut at the verdict", listOf(7_550L), call.speaker.stoppedAt)
        assertEquals("his whole correction, first word included",
            listOf("what's the weather this week", "don't send that email"), call.sent())
    }

    @Test
    fun `speech over a reply whose words never come doesn't swallow a later line`() {
        // The #42 round 2 addendum: the turn rules' ignore was one flag, left set by a stretch with no transcript.
        val call = call()
        call.at(6_000) { CallEvent.SpeechStarted(it) }
        call.burooj.says("what about Friday", fromMs = 15_000, toMs = 16_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "what about Friday"), call.sent())
    }

    @Test
    fun `his own voice correcting the reply cuts it, and the correction goes whole`() {
        // Enrolled, the own-voice gate has passed the stretch as his: a correction needn't start with a stop word.
        val call = call()
        call.backend.answers("otto", "All right, the other one.")
        call.burooj.says("don't do that, use the other one", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 30_000)

        assertEquals("ducked as he spoke", 6_000L to true, call.speaker.volume.first())
        assertEquals("cut at the verdict", listOf(8_450L), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week", "don't do that, use the other one"), call.sent())
    }

    @Test
    fun `"mm-hm" in his own voice leaves the reply and the request alone`() {
        val call = call()
        call.burooj.says("mm-hm", fromMs = 6_000, toMs = 6_400)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf(6_000L to true, 7_350L to false), call.speaker.volume)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `another voice saying a correction leaves the reply and the request alone`() {
        val call = call()
        call.burooj.someoneElseSays("don't do that, use the other one", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals("never asked", emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `the reply's own words heard back leave the reply and the request alone`() {
        val call = call(enrolled = false)
        call.burooj.someoneElseSays("tuesday brings light rain in the afternoon", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `with no voice enrolled, only a stop phrase cuts, and a correction without one is lost as before`() {
        // Provisional, from T-217: unenrolled, a TV or a passenger can't be told from him, so only a stop phrase cuts.
        val call = call(enrolled = false)
        call.burooj.says("don't do that, use the other one", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `with no voice enrolled, a stop and his correction after it still go whole`() {
        val call = call(enrolled = false)
        call.backend.answers("otto", "All right, the other one.")
        call.burooj.says("wait, don't do that, use the other one", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 30_000)

        assertTrue(call.speaker.stoppedAt.isNotEmpty())
        assertEquals(listOf("what's the weather this week", "don't do that, use the other one"), call.sent())
    }

    @Test fun `a later completed stretch cannot overtake the stop while its judge is slow`() {
        val call = call(reply = "Sunny all week, with a light wind.")
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_900L else null }
        call.burooj.says("stop, what about Friday", fromMs = 4_800, toMs = 5_800)
        call.burooj.says("and Saturday too", fromMs = 7_000, toMs = 8_000)
        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "what about Friday and Saturday too"), call.sent())
        assertTrue("waited for the verdict", call.backend.received.last().at >= 10_250L)
    }

    @Test fun `a continuation already transcribed over the ducked reply keeps the negation`() {
        val call = call()
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 5_000L else null }
        call.burooj.says("stop, don't", fromMs = 6_000, toMs = 6_600)
        call.burooj.says("send that email", fromMs = 7_300, toMs = 8_300)
        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "don't send that email"), call.sent())
        assertEquals("cut once, at timeout", listOf(11_150L), call.speaker.stoppedAt)
    }

    @Test fun `a continuation that fails the own-voice check never joins the correction`() {
        val call = call()
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_000L else null }
        call.burooj.says("stop, don't send that email", fromMs = 6_000, toMs = 6_600)
        call.burooj.someoneElseSays("private words", fromMs = 7_300, toMs = 8_300)
        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "don't send that email"), call.sent())
        assertTrue(call.actions.none { "private words" in it.value.toString() })
    }

    @Test fun `every continuation pending at Stop keeps its order and passes its own voice check`() {
        for (other in listOf("neither", "first", "last")) {
            val call = call()
            call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 1_350L else null }
            call.burooj.says("stop, don't", fromMs = 6_000, toMs = 6_600)
            // Both stretches start before the verdict at 8.5 s. Neither transcript is in yet.
            if (other == "first") call.burooj.someoneElseSays("private", 7_300, 8_150)
            else call.burooj.says("send", 7_300, 8_150)
            if (other == "last") call.burooj.someoneElseSays("private", 8_400, 9_300)
            else call.burooj.says("that email", 8_400, 9_300)
            call.run(untilMs = 30_000)

            val words = when (other) {
                "first" -> "don't that email"
                "last" -> "don't send"
                else -> "don't send that email"
            }
            assertEquals(other, listOf("what's the weather this week", words), call.sent())
            assertEquals(listOf(8_500L), call.speaker.stoppedAt)
            assertTrue(call.actions.none { "private" in it.value.toString() })
        }
    }

    @Test fun `PlaysOn never promotes stretches that overlapped the same reply`() {
        val call = call()
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 1_350L else null }
        call.burooj.says("mm-hm", 6_000, 6_600)
        call.burooj.says("still", 7_300, 8_150)
        call.burooj.says("listening", 8_400, 9_300)
        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week"), call.sent())
        assertTrue(call.speaker.stoppedAt.isEmpty())
    }

    @Test fun `a standalone send now in replay splits turns without losing the next pause`() {
        for (reply in listOf(long, "Sunny all week, with a light wind.")) {
            val call = call(reply = reply)
            call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_900L else null }
            call.burooj.says("stop, what about Friday", 4_800, 5_800)
            call.burooj.says("send now", 7_000, 7_500)
            call.burooj.says("and Saturday", 8_200, 9_000)
            call.run(untilMs = 30_000)

            assertEquals(listOf("what's the weather this week", "what about Friday", "and Saturday"), call.sent())
            call.checkReplayBoundary()
        }
    }

    @Test fun `send now ends replay before a continuation still awaiting its transcript`() {
        val call = call()
        call.judgeLatencyFor = { if (it is JudgeQuestion.Interruption) 3_900L else null }
        call.burooj.says("stop, what about Friday", 4_800, 5_800)
        call.burooj.says("send now", 7_000, 7_500)
        call.burooj.says("and Saturday", 8_200, 10_100)
        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "what about Friday", "and Saturday"), call.sent())
        call.checkReplayBoundary()
        assertTrue(call.backend.received.last().at >= 10_650L)
    }

    @Test fun `a pending overlap on another reply stays ignored after Stop`() {
        val turns = HandsFreeTurns(CallSettings(handsFree = true))
        turns.awaitingInterruption("reply-a")
        turns.speechStarted(7_300, replyPlaying = true, reply = "reply-a")
        turns.speechStarted(8_400, replyPlaying = true, reply = "reply-b")
        val stopped = CallEvent.SpeechSegment(7_150, 6_000, 6_600, "stop, don't", OwnVoice.Burooj)
        val steps = turns.interruptionDecided(8_500, stopped, "don't") +
            turns.segment(CallEvent.SpeechSegment(8_700, 7_300, 8_150, "send", OwnVoice.Burooj)) +
            turns.segment(CallEvent.SpeechSegment(9_850, 8_400, 9_300, "private", OwnVoice.Burooj)) +
            turns.tick(15_000)
        assertEquals(listOf("don't send"), steps.mapNotNull { it.turn })
    }

    private fun CallTimeline.checkReplayBoundary() {
        // The command ends the first turn at the interruption verdict. Isolated admission
        // takes one further 400 ms decision before delivery to the backend.
        val friday = actions.single {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == "what about Friday"
        }
        assertEquals(10_250L, friday.at)
        assertEquals(10_650L, backend.received[1].at)
    }
}
