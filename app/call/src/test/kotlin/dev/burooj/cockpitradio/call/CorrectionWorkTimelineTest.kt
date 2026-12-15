package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-313: changing work, not only stopping speech, as timelines. Burooj asks Otto for a job, then corrects it while it
 * runs. The scripted backend counts each job's synthetic effect itself ([ScriptedBackend.effects]), so what happened
 * is checked apart from what the call says. Push-to-talk, no voice enrolled, the judge chain off.
 */
class CorrectionWorkTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_bella")

    private fun call(locked: Boolean = false) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain = null)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(), roster = listOf(otto, rose), startedLocked = locked) }
        ticks(untilMs = 60_000)
    }

    /** One push-to-talk turn, pressed at [pressAt]: it reaches the call 1.25 s later. */
    private fun CallTimeline.says(text: String, pressAt: Long) {
        burooj.says(text, fromMs = pressAt + 100, toMs = pressAt + 900)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(pressAt + 1_000) { CallEvent.TalkReleased(it) }
    }

    private fun CallTimeline.sent() = backend.received.map { it.text }
    private fun CallTimeline.spoken() = speaker.spoken.map { it.text }
    private fun CallTimeline.stoppedTurns() = backend.stopped.map { it.second }

    private val stopped = "Stopped that one. Anything already done stays done."
    private val finished = "That one had already finished before I could stop it."
    private val unknown = "I couldn't stop that one, so it may still go through."
    private val changed = "That request changed, so I didn't approve anything."

    /** Otto emails Sam the report: sent at 2.25 s, its effect at 8.25 s unless stopped first, its reply a second later. */
    private fun CallTimeline.emailSam(streamLagMs: Long = 0, effectAfterMs: Long = 6_000, finishesAnyway: Boolean = false) {
        backend.works("otto", "email Sam", reply = "Sent the report to Sam.", effectAfterMs = effectAfterMs,
            streamLagMs = streamLagMs, finishesAnyway = finishesAnyway)
        says("email Sam the report", pressAt = 1_000)
    }

    // Criterion 2: only the matching request is stopped, and the replacement goes once.

    @Test
    fun `a correction stops the running job it changes, and its replacement goes once`() {
        val call = call()
        call.emailSam()
        call.backend.answers("otto", "Sending it to Alex instead.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals("the job, stopped by its id as the correction came", listOf(5_250L to "call-1-turn-1"), call.backend.stopped)
        assertEquals("the stopped job did nothing", null, call.backend.effects["email Sam"])
        assertEquals(listOf("email Sam the report", "actually, send it to Alex instead"), call.sent())
        assertEquals("the replacement went once the stop was answered", 5_350L, call.backend.received[1].at)
        assertTrue(call.spoken().toString(), stopped in call.spoken())
        assertTrue(call.spoken().toString(), "Sending it to Alex instead." in call.spoken())
        assertFalse("its stopped run says nothing", call.actions.any { it.value is CallAction.NoAnswer })
    }

    @Test
    fun `a new request while a job runs is not a correction, nothing is stopped`() {
        val call = call()
        call.emailSam()
        call.backend.answers("otto", "Milk and eggs.")
        call.says("what's on my list", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<String>(), call.stoppedTurns())
        assertEquals(1, call.backend.effects["email Sam"])
        assertEquals(listOf("email Sam the report", "what's on my list"), call.sent())
        assertTrue("Sent the report to Sam." in call.spoken())
    }

    @Test
    fun `correcting Otto's job leaves Rose's job running`() {
        val call = call()
        call.emailSam()
        call.backend.works("rose", "timer", reply = "Timer set.", effectAfterMs = 6_000)
        call.says("Rose, set a timer for ten minutes", pressAt = 2_500)
        call.backend.answers("otto", "Sending it to Alex instead.")
        call.says("Otto, actually, send it to Alex instead", pressAt = 5_000)

        call.run(untilMs = 30_000)

        assertEquals("Otto's job only", listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(null, call.backend.effects["email Sam"])
        assertEquals("Rose's job went on", 1, call.backend.effects["timer"])
        assertEquals(
            listOf("email Sam the report", "Rose, set a timer for ten minutes", "Otto, actually, send it to Alex instead"),
            call.sent(),
        )
        assertTrue("Timer set." in call.spoken())
    }

    @Test
    fun `a job that had already finished, said so, its stale reply never plays, and the replacement goes`() {
        // Its run ended at 5.25 s; the stream carries its reply only at 10.25 s.
        val call = call()
        call.emailSam(effectAfterMs = 2_000, streamLagMs = 5_000)
        call.backend.answers("otto", "Sending it to Alex too.")
        call.says("actually, send it to Alex instead", pressAt = 5_000)

        call.run(untilMs = 30_000)

        assertEquals("it happened", 1, call.backend.effects["email Sam"])
        assertTrue(call.spoken().toString(), finished in call.spoken())
        assertFalse("no claim it was stopped", stopped in call.spoken())
        assertFalse("its reply is stale", "Sent the report to Sam." in call.spoken())
        assertEquals(listOf("email Sam the report", "actually, send it to Alex instead"), call.sent())
    }

    @Test
    fun `a stop whose outcome is unknown, said so, and nothing else goes until the job ends`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.emailSam()
        call.backend.answers("otto", "Sending it to Alex as well.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals("it went through", 1, call.backend.effects["email Sam"])
        assertEquals(listOf("email Sam the report", "actually, send it to Alex instead"), call.sent())
        assertEquals("the replacement waited for the job's end", 9_270L, call.backend.received[1].at)
        val said = call.spoken()
        assertTrue(said.toString(), said.indexOf(unknown) in 0 until said.indexOf("Sent the report to Sam."))
        assertFalse(stopped in said)
    }

    @Test
    fun `a stop that is never answered counts as unknown`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.backend.stopAnswerLost = true
        call.emailSam()
        call.backend.answers("otto", "Sending it to Alex as well.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertTrue(call.spoken().toString(), unknown in call.spoken())
        assertEquals(1, call.backend.effects["email Sam"])
        assertEquals(9_270L, call.backend.received[1].at)
    }

    @Test
    fun `a job that ends stopped before the stop's answer comes is taken as stopped`() {
        val call = call()
        call.backend.stopAnswerLost = true
        call.emailSam()
        call.backend.answers("otto", "Sending it to Alex instead.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals(null, call.backend.effects["email Sam"])
        assertTrue(call.spoken().toString(), stopped in call.spoken())
        assertEquals("sent at the job's end", 5_400L, call.backend.received[1].at)
    }

    @Test
    fun `late words from a stopped job never play`() {
        // "Stopping", but the run had got past its last check: its effect, reply and success still come.
        val call = call()
        call.emailSam(finishesAnyway = true)
        call.backend.answers("otto", "Sending it to Alex instead.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals("counted apart from speech", 1, call.backend.effects["email Sam"])
        assertFalse("Sent the report to Sam." in call.spoken())
        assertTrue("Sending it to Alex instead." in call.spoken())
        assertEquals(listOf("email Sam the report", "actually, send it to Alex instead"), call.sent())
    }

    @Test
    fun `"scratch that" stops the job and sends nothing`() {
        val call = call()
        call.emailSam()
        call.says("scratch that", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(null, call.backend.effects["email Sam"])
        assertEquals(listOf("email Sam the report"), call.sent())
        assertTrue(call.spoken().toString(), stopped in call.spoken())
    }

    // Criterion 3: a pending approval, replaced before it is answered.

    /** Otto asks to send the report to Sam (read from about 3 s, heard by 6.5 s); his correction replaces it at 9.25 s,
     *  and the replacement asks about Alex. */
    private fun CallTimeline.approvalReplaced() {
        backend.works("otto", "email Sam", reply = "Sent the report to Sam.", asks = "send the report to Sam")
        backend.works("otto", "email Alex", reply = "Sent the report to Alex.", asks = "send the report to Alex")
        says("email Sam the report", pressAt = 1_000)
        says("no, send it to Alex instead", pressAt = 8_000)
    }

    @Test
    fun `a late yes approves neither version, and a fresh clear yes approves the new one once`() {
        val call = call()
        call.approvalReplaced()
        call.says("yes", pressAt = 9_500) // meant for Sam's card, which the correction replaced
        call.says("yes", pressAt = 25_000) // after Alex's card was read out

        call.run(untilMs = 40_000)

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", approved = true)), call.backend.cardAnswers)
        assertEquals(null, call.backend.effects["email Sam"])
        assertEquals(1, call.backend.effects["email Alex"])
        assertEquals("no yes reached Otto", listOf("email Sam the report", "no, send it to Alex instead"), call.sent())
        val said = call.spoken()
        assertEquals(said.toString(), 1, said.count { it == "Otto wants to send the report to Sam. Yes or no?" })
        assertTrue(said.toString(), changed in said)
        assertTrue(said.toString(), "Otto wants to send the report to Alex. Yes or no?" in said)
        assertFalse(said.toString(), said.any { it.startsWith("Sorry") })
    }

    @Test
    fun `on the new card a mumble asks again, and a no denies it`() {
        val call = call()
        call.approvalReplaced()
        call.says("um", pressAt = 25_000)
        call.says("no", pressAt = 40_000)

        call.run(untilMs = 60_000)

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", approved = false)), call.backend.cardAnswers)
        assertEquals(emptyMap<String, Int>(), call.backend.effects)
        assertTrue(call.spoken().toString(), "Sorry, was that a yes or a no? Otto wants to send the report to Alex." in call.spoken())
    }

    @Test
    fun `a call started on a locked phone stops the replaced job but approves nothing by voice`() {
        val call = call(locked = true)
        call.approvalReplaced()
        call.says("yes", pressAt = 25_000)

        call.run(untilMs = 40_000)

        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(emptyMap<String, Int>(), call.backend.effects)
    }

    @Test fun `a card arriving late for the stopped run can never take a fresh yes`() {
        val call = call()
        call.emailSam()
        call.backend.works("otto", "email Alex", reply = "Sent.", asks = "send the report to Alex")
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        // Between the stop answer and the new card. This old card was never announced before.
        call.at(5_600) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "old", "send to Sam", turnId = "t_1")) }
        call.says("yes", pressAt = 20_000)
        call.run(untilMs = 40_000)

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", true)), call.backend.cardAnswers)
        assertTrue(call.spoken().none { "send to Sam" in it })
        assertEquals(mapOf("email Alex" to 1), call.backend.effects)
    }

    @Test fun `a retry during an unknown stop cannot start a conflicting action`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.emailSam(effectAfterMs = 12_000)
        val change = "actually, send it to Alex instead"
        call.says(change, pressAt = 4_000)
        call.says(change, pressAt = 7_000)
        call.run(untilMs = 30_000)

        assertEquals(listOf("email Sam the report", change), call.sent())
        assertEquals(15_270L, call.backend.received.last().at)
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
    }
}
