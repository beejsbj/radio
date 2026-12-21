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

    private val originalEmail = "email Sam the report"
    private val freshEmail = "Otto, email Alex the report"

    /** Check dispatch and delivery separately. A refused send can otherwise disappear from the backend count. */
    private fun CallTimeline.onlySent(vararg words: String) {
        assertEquals(words.toList(), actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(words.toList(), sent())
    }

    /** A change gets one account of the old job plus a request for fresh words, never a claim of reversal. */
    private fun CallTimeline.changeReport(prefix: String, notBefore: Long = 0, offer: Boolean = false): String {
        val reports = speaker.spoken.filter { it.text.startsWith("$prefix ") }
        assertEquals(spoken().toString(), 1, reports.size)
        val report = reports.single()
        assertTrue("premature report at ${report.at}", report.at >= notBefore)
        val guidance = if (offer) "I didn't send the change. Check first. To send the change, say my name and, I checked, use my correction."
            else "I didn't send the change. Check first, then ask Otto again."
        assertEquals("$prefix $guidance", report.text)
        return report.text
    }

    private val signalled = "I asked that one to stop. It may still go through."
    private val stopped = "Stopped that one. Anything already done stays done."
    private val uncertain = "The original run finished. I can't tell which changes took effect."
    private val reported = "The original run finished. It reported, Sent the report to Sam."
    private val unknown = "I couldn't stop that one, so it may still go through."
    private val changed = "That request changed, so I didn't approve anything."

    /** Otto emails Sam the report: sent at 2.25 s, its effect at 8.25 s unless stopped first, its reply a second later. */
    private fun CallTimeline.emailSam(streamLagMs: Long = 0, effectAfterMs: Long = 6_000, finishesAnyway: Boolean = false) {
        backend.works("otto", "email Sam", reply = "Sent the report to Sam.", effectAfterMs = effectAfterMs,
            streamLagMs = streamLagMs, finishesAnyway = finishesAnyway)
        says("email Sam the report", pressAt = 1_000)
    }

    @Test fun stopAfterTimerCreation() = afterCreation("Otto, stop the timer")
    @Test fun cancelTheTimerAfterCreation() = afterCreation("Otto, cancel the timer")
    @Test fun cancelAfterTimerCreation() = afterCreation("Otto, cancel that timer")

    private fun afterCreation(command: String) {
        val create = "Otto, set a timer"
        val call = call().apply {
            backend.works("otto", "created", effectAfterMs = 200)
            backend.works("otto", "cancelled", effectAfterMs = 200)
            says(create, 1_000)
            says("Otto, scratch that", 10_000)
            says(command, 15_000)
        }.run(untilMs = 25_000)
        call.onlySent(create, command)
        assertEquals(listOf(create, command), call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        assertTrue(call.backend.stopped.isEmpty())
        assertEquals(mapOf("created" to 1, "cancelled" to 1), call.backend.effects)
    }

    // Criterion 2: stop only the matching request. Only fresh instructions can start new work.

    @Test
    fun `a correction stops the running job it changes, and its replacement goes once`() {
        val call = call()
        call.emailSam()
        call.backend.works("otto", "Alex", reply = "Sending it to Alex instead.", effectAfterMs = 200)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.says(freshEmail, 25_000)
        call.run(untilMs = 24_999)
        call.onlySent(originalEmail)
        assertTrue(call.backend.effects.isEmpty())
        call.changeReport(stopped, 5_400)
        call.run(untilMs = 30_000)

        assertEquals("the job, stopped by its id as the correction came", listOf(5_250L to "call-1-turn-1"), call.backend.stopped)
        assertEquals("the stopped job did nothing", null, call.backend.effects["email Sam"])
        call.onlySent(originalEmail, freshEmail)
        assertEquals(26_250L, call.backend.received[1].at)
        assertEquals(mapOf("Alex" to 1), call.backend.effects)
        assertTrue(call.spoken().toString(), signalled in call.spoken())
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
        call.says("Otto, actually, send it to Alex instead", pressAt = 5_000)

        call.run(untilMs = 30_000)

        assertEquals("Otto's job only", listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(null, call.backend.effects["email Sam"])
        assertEquals("Rose's job went on", 1, call.backend.effects["timer"])
        call.onlySent(originalEmail, "Rose, set a timer for ten minutes")
        call.changeReport(stopped)
        assertTrue("Timer set." in call.spoken())
    }

    @Test
    fun `a job that had already finished, said so, its stale reply never plays, and the replacement goes`() {
        // Its run ended at 5.25 s; the stream carries its reply only at 10.25 s.
        val call = call()
        call.emailSam(effectAfterMs = 2_000, streamLagMs = 5_000)
        call.backend.works("otto", "Alex", effectAfterMs = 200)
        call.says("actually, send it to Alex instead", pressAt = 5_000)
        call.says(freshEmail, 26_000)
        call.run(untilMs = 25_999)
        call.onlySent(originalEmail)
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        call.run(untilMs = 30_000)

        assertEquals("it happened", 1, call.backend.effects["email Sam"])
        call.changeReport(uncertain, 6_350)
        assertFalse("no claim it was stopped", call.spoken().any { it.startsWith(stopped) })
        assertFalse("its reply is stale", "Sent the report to Sam." in call.spoken())
        call.onlySent(originalEmail, freshEmail)
        assertEquals(27_250L, call.backend.received.last().at)
        assertEquals(mapOf("email Sam" to 1, "Alex" to 1), call.backend.effects)
    }

    @Test fun successBeforeStopResponse() {
        val call = call()
        call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
        call.backend.works("otto", "Alex", effectAfterMs = 200)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(5_500) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
        call.run(untilMs = 30_000)
        assertEquals(listOf(5_250L to "call-1-turn-1"), call.backend.stopped)
        call.onlySent(originalEmail)
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        call.changeReport(reported, 5_320)
        assertTrue(call.spoken().none { it == signalled || it.startsWith(stopped) || it == "Sent the report to Sam." })
    }

    @Test fun restartBetweenReplyAndFinishPreservesOnlyTheConfirmedEnd() {
        for (restart in listOf(false, true)) {
            val call = call()
            call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
            call.says("scratch that", 4_000)
            if (restart) call.at(5_305) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            call.at(5_310) { CallEvent.Run(it, RunEvent.BotMessage("rose", "t_1", "m", "Other bot.", true)) }
            call.run(untilMs = 30_000)
            assertEquals(listOf(if (restart) uncertain else reported), call.spoken())
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
            assertEquals(listOf("email Sam the report"), call.sent())
        }
    }

    @Test fun aGapBeforeTheCorrectionStillPrecludesAQuote() {
        val call = call()
        call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
        call.at(3_500) { CallEvent.Run(it, RunEvent.ReplayGap("otto")) }
        call.says("scratch that", 4_000)
        call.run(untilMs = 30_000)
        assertEquals(listOf(uncertain), call.spoken())
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        assertEquals(listOf(originalEmail), call.sent())
    }

    @Test fun queuedCorrectionKeepsItsGuidanceButDropsDisputedWords() {
        val updates = listOf(
            RunEvent.ReplayGap("rose"), RunEvent.ReplayGap("otto"),
            RunEvent.BackendRestarted("otto", replayGap = true),
            RunEvent.BackendRestarted("otto"), RunEvent.BackendRestarted("rose"),
            RunEvent.TurnStarted("otto", "t_1", "other"),
            RunEvent.TurnCompleted("otto", "t_1", "other", "success", seq = 81),
            RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", "success", seq = 81),
            RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", "failure", seq = 81),
            RunEvent.MessageDeleted("otto", "m_t_1"),
            RunEvent.BotMessage("otto", "t_1", "older", "I didn't send it.", true),
            RunEvent.BotMessage("otto", "t_1", "m_t_1", "I didn't send it.", true),
            RunEvent.BotMessage("otto", "t_2", "m_t_1", "Unrelated.", true),
        )
        for (update in updates) for (change in listOf(false, true)) {
            val call = call()
            call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
            call.says(if (change) "actually, email Alex instead" else "scratch that", 4_000)
            // The success at 5.32 s settles the correction while speech is held.
            call.at(5_290) { CallEvent.PhoneHold(it, true) }
            call.at(5_500) { CallEvent.Run(it, update) }
            call.at(6_000) { CallEvent.PhoneHold(it, false) }
            call.run(untilMs = 30_000)
            val intact = update.botId == "rose" ||
                (update is RunEvent.TurnCompleted && update.clientTurnId == "call-1-turn-1" && update.outcome == "success")
            val expected = when {
                intact -> reported
                update is RunEvent.TurnStarted || (update is RunEvent.TurnCompleted && update.clientTurnId == "other") -> unknown
                else -> uncertain
            }
            if (change) call.changeReport(expected, 6_000) else assertEquals(listOf(expected), call.spoken())
            assertTrue(call.speaker.spoken.all { it.at >= 6_000 })
            call.onlySent(originalEmail)
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        }
    }

    @Test fun aCorrectionCanLoseItsQuoteBetweenSynthesisAndFirstAudio() {
        val deletion = RunEvent.MessageDeleted("otto", "m_t_1")
        val updates = listOf(deletion, RunEvent.ReplayGap("otto"),
            RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", "failure"),
            RunEvent.BotMessage("otto", "other", "m_t_1", "Different job.", true),
            RunEvent.MessageDeleted("rose", "m_t_1"))
        for (update in updates) for (change in listOf(false, true)) {
            val call = call()
            call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
            call.says(if (change) "actually, email Alex instead" else "scratch that", 4_000)
            // Synthesis starts at 5.32 s. The scripted track starts 300 ms later.
            call.run(untilMs = 5_450)
            val original = call.actions.mapNotNull { it.value as? CallAction.Speak }.single()
            assertTrue(original.text.startsWith(reported))
            assertTrue(call.transcript.none { it.text == original.text })
            call.at(5_500) { CallEvent.Run(it, update) }
            call.run(untilMs = 5_510)
            val revoked = update.botId == "otto"
            assertEquals(!revoked, original.beginPlayback())
            if (revoked) call.at(5_550) { CallEvent.Playback(it, original.utteranceId, PlaybackState.Finished) }
            call.run(untilMs = 20_000)
            val started = call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Started }
            val reading = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { it.utteranceId == started.utteranceId }
            assertEquals(revoked, reading.utteranceId != original.utteranceId)
            val prefix = if (revoked) uncertain else reported
            assertEquals(prefix + if (change) " " + Corrections.askAgain(otto) else "", reading.text)
            assertEquals(listOf(reading.text), call.transcript.filter { it.speaker is Speaker.Bot }.map { it.text })
            call.onlySent(originalEmail)
        }
    }

    @Test fun aCorrectionWhoseTrackAlreadyStartedCannotBeReplacedByALateWithdrawal() {
        val call = call()
        call.emailSam(effectAfterMs = 2_050, finishesAnyway = true)
        call.says("scratch that", 4_000)
        call.run(untilMs = 5_450)
        // The audio thread wins the reservation before the engine gets Started.
        assertTrue(call.actions.mapNotNull { it.value as? CallAction.Speak }.single().beginPlayback())
        call.at(5_500) { CallEvent.Run(it, RunEvent.MessageDeleted("otto", "m_t_1")) }
        call.run(untilMs = 20_000)
        assertEquals(listOf(reported), call.spoken())
        assertEquals(listOf(reported), call.transcript.filter { it.speaker is Speaker.Bot }.map { it.text })
    }

    @Test fun resultBeforeAlreadyFinished() {
        // The complete message at 5.30 s beats the stop answer, which beats the 5.32 s stream event.
        for (result in listOf("I didn't send it.", "x".repeat(161), "")) {
            val call = call()
            call.backend.answers("otto", result, afterMs = 3_050)
            call.says("email Sam the report", 1_000)
            call.says("scratch that", 4_000)
            call.at(5_310) { CallEvent.TurnStopped(it, "otto", "t_1", TurnStopOutcome.AlreadyFinished) }
            call.run(untilMs = 30_000)
            val expected = if (result.startsWith("I")) "The original run finished. It reported, $result" else uncertain
            assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
            assertEquals(listOf("email Sam the report"), call.sent())
            assertTrue(call.backend.effects.isEmpty())
            assertEquals(listOf(expected), call.spoken())
        }
    }

    @Test
    fun `a stop whose outcome is unknown, said so, and nothing else goes until the job ends`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.emailSam()
        call.backend.works("otto", "unwanted", effectAfterMs = 200)
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        call.onlySent(originalEmail)
        val report = call.changeReport(reported, 9_270)
        val said = call.spoken()
        assertTrue(said.toString(), said.indexOf(unknown) in 0 until said.indexOf(report))
        assertFalse(said.any { it.startsWith(stopped) })
    }

    @Test
    fun `a stop that is never answered counts as unknown`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.backend.stopAnswerLost = true
        call.emailSam()
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertTrue(call.spoken().toString(), unknown in call.spoken())
        assertEquals(1, call.backend.effects["email Sam"])
        call.onlySent(originalEmail)
        call.changeReport(reported, 9_270)
    }

    @Test
    fun `a job that ends stopped before the stop's answer comes is taken as stopped`() {
        val call = call()
        call.backend.stopAnswerLost = true
        call.emailSam()
        call.says("actually, send it to Alex instead", pressAt = 4_000)

        call.run(untilMs = 30_000)

        assertEquals(null, call.backend.effects["email Sam"])
        call.changeReport(stopped, 5_400)
        call.onlySent(originalEmail)
    }

    @Test
    fun `late words from a stopped job never play`() {
        // The signal at 5.35 s cannot prevent an in-flight effect at 8.25 s. Success arrives at 9.27 s.
        val call = call()
        call.emailSam(finishesAnyway = true)
        call.backend.works("otto", "email Alex", reply = "Sending it to Alex instead.", effectAfterMs = 100)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(5_500) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "retired", "another", "cancelled")) }
        call.at(5_600) { CallEvent.Run(it, RunEvent.TurnCompleted("rose", "t_1", "another", "failure")) }
        call.at(9_500) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
        call.says(freshEmail, 30_000)
        call.run(untilMs = 29_999)
        call.onlySent(originalEmail)
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        call.run(untilMs = 40_000)
        call.onlySent(originalEmail, freshEmail)
        assertEquals(31_250L, call.backend.received.last().at)
        assertEquals(mapOf("email Sam" to 1, "email Alex" to 1), call.backend.effects)
        val said = call.spoken()
        assertFalse("never replay the stale reply as the new answer", "Sent the report to Sam." in said)
        val report = call.changeReport(reported, 9_270)
        assertTrue(said.toString(), said.indexOf(signalled) in 0 until said.indexOf(report))
        assertTrue(said.toString(), said.indexOf(report) < said.indexOf("Sending it to Alex instead."))
        assertFalse(said.any { it.startsWith(stopped) })
    }

    @Test fun aDisputeAfterTheStopSignalCannotReleaseTheChange() {
        for (event in listOf(RunEvent.TurnStarted("otto", "t_1", "another"),
            RunEvent.TurnCompleted("otto", "t_1", "another", "failure"),
            RunEvent.TurnCompleted("otto", "retired", "call-1-turn-1", "cancelled"))) {
            val call = call()
            call.emailSam(finishesAnyway = true)
            call.says("actually, send it to Alex instead", pressAt = 4_000)
            call.at(5_600) { CallEvent.Run(it, event) }
            // The job still acts. Its unaddressed success at 9.27 s cannot
            // settle the disputed stop, even if the stream replays it.
            call.at(9_500) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
            call.says(freshEmail, 30_000)
            call.run(untilMs = 50_000)
            assertEquals(listOf(5_250L to "call-1-turn-1"), call.backend.stopped)
            call.onlySent(originalEmail)
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
            assertTrue(signalled in call.spoken())
            assertEquals(1, call.spoken().count { it.startsWith(Corrections.RECOVERY) })
            assertTrue(call.spoken().none { it.startsWith(stopped) || it.startsWith("The original run finished.") ||
                "Sent the report to Sam." in it })
        }
    }

    @Test fun signalWithoutCompletionCannotReleaseWork() {
        val call = call()
        call.emailSam(finishesAnyway = true, streamLagMs = 500_000)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(184_000) { CallEvent.Tick(it) }
        call.says("try again", pressAt = 190_000)
        call.at(200_000) { CallEvent.EndRequested(it) }
        call.run(untilMs = 210_000)
        assertTrue(signalled in call.spoken())
        assertEquals(listOf("email Sam the report"), call.sent())
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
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
        assertTrue(call.spoken().toString(), signalled in call.spoken())
        assertTrue(stopped in call.spoken())
    }

    // Criterion 3: a pending approval, replaced before it is answered.

    /** The old card is retired at 9.25 s. Only the new request at 30 s can produce Alex's card. */
    private fun CallTimeline.approvalReplaced() {
        backend.works("otto", "email Sam", reply = "Sent the report to Sam.", asks = "send the report to Sam")
        backend.works("otto", "email Alex", reply = "Sent the report to Alex.", asks = "send the report to Alex")
        says("email Sam the report", pressAt = 1_000)
        says("no, send it to Alex instead", pressAt = 8_000)
        says(freshEmail, pressAt = 30_000)
    }

    @Test
    fun `a late yes approves neither version, and a fresh clear yes approves the new one once`() {
        val call = call()
        call.approvalReplaced()
        call.says("yes", pressAt = 9_500) // meant for Sam's card, which the correction replaced
        call.says("yes", pressAt = 42_000) // after Alex's card was read out
        call.run(untilMs = 29_999)
        call.onlySent(originalEmail)
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.backend.effects.isEmpty())

        call.run(untilMs = 60_000)

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", approved = true)), call.backend.cardAnswers)
        assertEquals(null, call.backend.effects["email Sam"])
        assertEquals(1, call.backend.effects["email Alex"])
        call.onlySent(originalEmail, freshEmail)
        assertEquals(31_250L, call.backend.received[1].at)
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
        call.says("um", pressAt = 42_000)
        call.says("no", pressAt = 54_000)

        call.run(untilMs = 60_000)

        call.onlySent(originalEmail, freshEmail)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", approved = false)), call.backend.cardAnswers)
        assertEquals(emptyMap<String, Int>(), call.backend.effects)
        assertTrue(call.spoken().toString(), "Sorry, was that a yes or a no? Otto wants to send the report to Alex." in call.spoken())
    }

    @Test
    fun `a call started on a locked phone stops the replaced job but approves nothing by voice`() {
        val call = call(locked = true)
        call.approvalReplaced()
        call.says("yes", pressAt = 42_000)

        call.run(untilMs = 60_000)
        call.onlySent(originalEmail, freshEmail)
        assertTrue(call.spoken().any { "send the report to Alex" in it && "on the phone" in it })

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
        call.says(freshEmail, pressAt = 25_000)
        call.says("yes", pressAt = 37_000)
        call.run(untilMs = 50_000)
        call.onlySent(originalEmail, freshEmail)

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

        call.onlySent(originalEmail)
        call.changeReport(reported, 15_270)
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
    }

    @Test fun `an enrolled correction waiting for the judge cannot be overtaken by a yes to the old card`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyFor = { if (it is JudgeQuestion.Addressed && it.transcript.startsWith("actually")) 3_800L else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto), ownVoice = true, startedLocked = false) }
            ticks(untilMs = 40_000)
            backend.works("otto", "Sam", asks = "send the report to Sam")
            backend.works("otto", "Alex", asks = "send the report to Alex")
            burooj.says("email Sam the report", fromMs = 1_000, toMs = 2_000)
            burooj.says("actually, send it to Alex instead", fromMs = 9_000, toMs = 10_000)
            burooj.says("yes", fromMs = 11_000, toMs = 11_600)
            burooj.says(freshEmail, fromMs = 34_000, toMs = 34_800)
        }
        call.run(untilMs = 33_999)
        call.onlySent(originalEmail)
        assertTrue(call.backend.cardAnswers.isEmpty())
        call.run(untilMs = 40_000)

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.backend.effects.isEmpty())
        call.onlySent(originalEmail, freshEmail)
        assertTrue(call.spoken().any { "to Alex" in it })
    }

    @Test fun `a delayed yes verdict has no card to approve after a correction`() {
        val call = call()
        call.judgeLatencyFor = { if (it is JudgeQuestion.YesOrNo) 3_900L else null }
        call.backend.works("otto", "Sam", asks = "send the report to Sam")
        call.backend.works("otto", "Alex", asks = "send the report to Alex")
        call.says("email Sam the report", pressAt = 1_000)
        call.says("yes", pressAt = 7_500)
        call.says("actually, send it to Alex instead", pressAt = 9_000)
        call.says(freshEmail, pressAt = 31_000)
        call.run(untilMs = 40_000)
        call.onlySent(originalEmail, freshEmail)

        assertTrue(call.actions.any { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.YesOrNo })
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.backend.effects.isEmpty())
        assertTrue(call.spoken().any { "to Alex" in it })
    }

    @Test fun `a stop answer for the wrong bot cannot release a replacement`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.backend.stopAnswerLost = true
        call.emailSam()
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(5_300) { CallEvent.TurnStopped(it, "rose", "t_1", TurnStopOutcome.Stopping) }
        call.run(untilMs = 30_000)

        call.onlySent(originalEmail)
        call.changeReport(reported, 9_270)
        assertTrue(unknown in call.spoken())
        assertFalse(call.spoken().any { it.startsWith(stopped) })
    }

    @Test fun `a queued reply corrected after it finished never resumes`() {
        val call = call()
        call.backend.answers("otto", "Stale reply.", afterMs = 2_700)
        call.says("email Sam the report", pressAt = 1_000)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.run(untilMs = 30_000)

        call.changeReport("The original run finished. It reported, Stale reply.")
        assertTrue("Stale reply." !in call.spoken())
        call.onlySent(originalEmail)
        assertTrue(call.stoppedTurns().isEmpty())
    }

    @Test fun `a failed send report without a run id is not proof the run stopped`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.emailSam()
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(5_300) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, "call-1-turn-1", "failure")) }
        call.run(untilMs = 30_000)

        call.onlySent(originalEmail)
        call.changeReport(reported, 9_270)
        assertTrue(unknown in call.spoken())
        assertFalse(call.spoken().any { it.startsWith(stopped) })
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
    }

    @Test fun `a replayed stop and completion cannot start a second replacement`() {
        // The scripted stop emits interrupted at 5.40 s. Exercise both a
        // matching replay and a different terminal outcome for the same job.
        replayStop("interrupted", stopped)
        replayStop("cancelled", uncertain)
    }

    private fun replayStop(outcome: String, expected: String) {
        val call = call()
        call.emailSam()
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(5_500) { CallEvent.TurnStopped(it, "otto", "t_1", TurnStopOutcome.Stopping) }
        call.at(5_600) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", outcome)) }
        call.says(freshEmail, 25_000)
        call.run(untilMs = 24_999)
        call.onlySent(originalEmail)
        call.run(untilMs = 30_000)

        call.onlySent(originalEmail, freshEmail)
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(1, call.spoken().count { it == signalled })
        call.changeReport(expected, 5_400)
        assertEquals(1, call.spoken().count { it.endsWith(Corrections.askAgain(otto)) })
    }

    @Test fun `correcting one job keeps the other job's pending approval with the same bot`() {
        val call = call()
        call.emailSam(effectAfterMs = 15_000)
        call.backend.works("otto", "timer", asks = "set a timer")
        call.says("set a timer", pressAt = 3_000)
        call.says("actually, email Alex instead", pressAt = 10_000)
        call.says("yes", pressAt = 32_000)
        call.run(untilMs = 40_000)

        call.onlySent(originalEmail, "set a timer")
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", true)), call.backend.cardAnswers)
        assertEquals(mapOf("timer" to 1), call.backend.effects)
        assertTrue(call.spoken().count { "set a timer" in it } >= 2)
    }

    @Test fun pendingApprovalSurvivesDelayedStart() = delayedStart(incoming = false, delay = 10_500)
    @Test fun incomingApprovalSurvivesStopTimeout() = delayedStart(incoming = true, delay = 14_000)
    @Test fun beforeStartAConflictingCompletionCannotConsumeTheOtherJobsReply() {
        val call = call()
        call.backend.ignores("otto")
        call.says("check the time", 1_000)
        call.at(3_000) { CallEvent.Run(it, RunEvent.BotMessage("otto", "clock", "m", "It's noon.", true)) }
        call.at(3_100) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "clock", "other", "success")) }
        call.at(3_200) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "clock", "call-1-turn-1", "success")) }
        call.at(3_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "clock", "call-1-turn-1")) }
        call.run(untilMs = 10_000)
        assertEquals(listOf("It's noon."), call.spoken())
        assertTrue(call.speaker.spoken.single().at >= 3_200L)
        assertTrue(call.stoppedTurns().isEmpty() && call.backend.effects.isEmpty())
    }

    @Test fun completionIdentifiesJobBeforeDelayedStart() = delayedStart(incoming = false, delay = 10_500, done = true)

    private fun delayedStart(incoming: Boolean, delay: Long, done: Boolean = false) {
        val call = call()
        if (done) {
            call.backend.ignores("otto")
            val end = RunEvent.TurnCompleted("otto", "t_1", "call-1-turn-1", "cancelled")
            call.at(2_250 + delay) { CallEvent.Run(it, end) }
            call.at(15_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }
            call.at(16_000) { CallEvent.Run(it, end) }
        } else call.backend.works("otto", "email", effectAfterMs = 24_000, startAfterMs = delay)
        call.backend.works("otto", "timer", effectAfterMs = 48_000, asks = if (incoming) null else "set a timer")
        call.says("email Sam the report", 1_000)
        call.says("set a timer", 3_000)
        call.says("actually, email Alex instead", 10_000)
        val timer = RunEvent.ApprovalRequested("otto", "a_t_2", "set a timer", turnId = "t_2")
        if (incoming) call.at(12_000) { CallEvent.Run(it, timer) }
        call.at(18_000) { CallEvent.Run(it, timer) } // replay
        call.says("yes", 35_000)
        call.run(untilMs = 40_000)

        assertEquals(if (done) emptyList() else listOf("call-1-turn-1"), call.stoppedTurns())
        call.onlySent(originalEmail, "set a timer")
        val reread = call.speaker.spoken.single { it.at > 11_000 && "set a timer" in it.text }
        assertTrue(reread.at >= 2_250 + delay)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_t_2", true)), call.backend.cardAnswers)
        assertEquals(if (incoming) emptyMap<String, Int>() else mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun `a failed job is not a confirmed cancellation`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.backend.fails("otto", outcome = "failure", afterMs = 6_000)
        call.says("email Sam the report", pressAt = 1_000)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.run(untilMs = 30_000)

        assertTrue(unknown in call.spoken())
        call.changeReport("That run failed. I can't tell what it already did.", 8_250)
        assertFalse(call.spoken().any { it.startsWith(stopped) })
        call.onlySent(originalEmail)
    }

    @Test fun `a late start cannot expose the old approval after the stop timed out`() {
        val call = call()
        // The stream lags. Its run id does not reach the call until 27.25 s.
        call.backend.answers("otto", "The run ended.", afterMs = 25_000, messageFirst = true)
        call.says("email Sam the report", pressAt = 1_000)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(8_600) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "early", "send to Sam", turnId = "t_1")) }
        call.says("yes", pressAt = 20_000)
        call.at(29_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send to Sam", turnId = "t_1")) }
        call.says("yes", pressAt = 39_000)
        call.run(untilMs = 45_000)

        call.onlySent(originalEmail)
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.spoken().none { "send to Sam" in it })
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertTrue(unknown in call.spoken())
    }

    @Test fun `a completion after the quiet timeout settles only its own correction`() {
        val call = call()
        call.backend.stopUnavailable = true
        call.emailSam(effectAfterMs = 200_000)
        call.backend.answers("otto", "Milk and eggs.")
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(184_000) { CallEvent.Tick(it) }
        call.at(185_000) { CallEvent.Run(it, RunEvent.TurnCompleted("rose", "t_1", null, "success")) }
        call.says("try again", pressAt = 190_000)
        call.at(205_000) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_1", null, "success")) }
        call.says("Otto, what's on my list", pressAt = 225_000)
        call.run(untilMs = 235_000)

        assertEquals(1, call.actions.count { it.value is CallAction.NoAnswer && it.at == 184_000L })
        call.onlySent(originalEmail, "Otto, what's on my list")
        assertEquals(226_250L, call.backend.received[1].at)
        call.changeReport(reported, 203_270)
        assertTrue("Milk and eggs." in call.spoken())
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
    }

    @Test fun `a start after the quiet timeout still identifies the job to stop`() {
        val call = call()
        call.backend.answers("otto", "The run ended.", afterMs = 200_000, messageFirst = true)
        call.says("email Sam the report", pressAt = 1_000)
        call.says("actually, send it to Alex instead", pressAt = 4_000)
        call.at(184_000) { CallEvent.Tick(it) }
        call.run(untilMs = 220_000)

        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        call.onlySent(originalEmail)
        call.changeReport("The original run finished. It reported, The run ended.", 202_270)
    }

    @Test fun originalOutcomePrecedesAFastAnswerQueuedDuringTheWarning() {
        val failed = "That run failed. I can't tell what it already did."
        val answer = "Sent the report to Alex."
        for ((outcome, notice) in listOf("failure" to failed, "cancelled" to stopped)) {
            val call = call()
            call.backend.fails("otto", outcome, afterMs = 4_000)
            call.says("email Sam the report", 1_000)
            call.backend.works("otto", "new", reply = answer, effectAfterMs = 250)
            call.says("actually, send it to Alex instead", 4_000)
            call.says(freshEmail, 26_000)
            call.run(untilMs = 25_999)
            call.onlySent(originalEmail)
            assertTrue(call.backend.effects.isEmpty())
            val report = call.changeReport(notice, 6_250)
            assertEquals(listOf(signalled, report), call.spoken())
            call.run(untilMs = 35_000)
            call.onlySent(originalEmail, freshEmail)
            assertEquals(listOf(2_250L, 27_250L), call.backend.received.map { it.at })
            assertEquals(mapOf("new" to 1), call.backend.effects)
            assertEquals(listOf(signalled, report, answer), call.spoken())
        }
    }

    @Test fun politeCancellationDoesNotGuessBetweenJobs() {
        val call = call()
        call.backend.works("otto", "older", effectAfterMs = 10_000)
        call.says("thank Sam for the report", 1_000)
        call.backend.works("otto", "latest")
        call.says("set a timer", 3_000)
        call.backend.works("otto", "unwanted")
        call.says("cancel that, thank you", 5_000)
        call.run(untilMs = 25_000)
        assertTrue(call.stoppedTurns().isEmpty())
        assertEquals(listOf("thank Sam for the report", "set a timer"), call.sent())
        assertEquals(mapOf("older" to 1, "latest" to 1), call.backend.effects)
        assertTrue(call.spoken().any { "Say which request" in it })
    }

    @Test fun politeReplacementStillNamesTheOlderJob() {
        val call = call()
        call.emailSam(effectAfterMs = 15_000)
        call.backend.works("otto", "thanks")
        call.says("thank Pat for dinner", 3_000)
        call.backend.works("otto", "replacement")
        val change = "cancel that, email Alex instead, thank you"
        call.says(change, 5_000)
        val fresh = "$freshEmail, thank you"
        call.says(fresh, 26_000)
        call.run(untilMs = 25_999)
        call.onlySent(originalEmail, "thank Pat for dinner")
        assertEquals(mapOf("thanks" to 1), call.backend.effects)
        call.run(untilMs = 40_000)
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        call.onlySent(originalEmail, "thank Pat for dinner", fresh)
        assertEquals(mapOf("thanks" to 1, "replacement" to 1), call.backend.effects)
    }

    @Test fun onlyTheMatchingLateFinishedAnswerCanReleaseTheChangeOnce() {
        val call = call()
        call.backend.stopAnswerLost = true
        call.emailSam(effectAfterMs = 1_000, streamLagMs = 25_000)
        call.backend.answers("otto", "Two o'clock.")
        call.says("actually, email Alex instead", 4_000)
        call.at(8_500) { CallEvent.TurnStopped(it, "rose", "t_1", TurnStopOutcome.AlreadyFinished) }
        call.at(8_600) { CallEvent.TurnStopped(it, "otto", "t_9", TurnStopOutcome.AlreadyFinished) }
        for (time in listOf(9_000L, 9_200L)) call.at(time) { CallEvent.TurnStopped(it, "otto", "t_1", TurnStopOutcome.AlreadyFinished) }
        val fresh = "Otto, what time is it"
        call.says(fresh, 27_500)
        // The true end is still missing from the stream. Its matching stop answer alone permits new work.
        call.run(untilMs = 27_499)
        call.onlySent(originalEmail)
        call.changeReport(uncertain, 9_000)
        call.run(untilMs = 42_000)
        call.onlySent(originalEmail, fresh)
        assertEquals(listOf(2_250L, 28_750L), call.backend.received.map { it.at })
        assertEquals(mapOf("email Sam" to 1), call.backend.effects)
        assertEquals(1, call.spoken().count { it == unknown })
        assertEquals(1, call.spoken().count { it.startsWith(uncertain) })
        assertTrue("Two o'clock." in call.spoken())
    }

    @Test fun lateSignalOrUnknownStillWaitsForCompletion() {
        for (answer in listOf(TurnStopOutcome.Unknown, TurnStopOutcome.Stopping)) {
            val call = call()
            call.backend.stopAnswerLost = true
            call.emailSam(finishesAnyway = true, effectAfterMs = 13_000)
            call.says("actually, email Alex instead", 4_000)
            call.at(9_000) { CallEvent.TurnStopped(it, "otto", "t_1", answer) }
            call.says("try again", 11_000)
            call.run(untilMs = 30_000)
            call.onlySent(originalEmail)
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
            assertEquals(1, call.spoken().count { it == unknown })
            call.changeReport(reported, 16_270)
        }
    }

    @Test fun cancelAfterNoWait() = cancelAfterPause("Otto, no wait, cancel")
    @Test fun stopAfterNoWait() = cancelAfterPause("Otto, no wait, stop")
    @Test fun refusalAfterWaitNo() = cancelAfterPause("Otto, wait no, don’t")

    private fun cancelAfterPause(words: String) {
        val call = call()
        call.emailSam()
        call.says(words, 4_000)
        call.run(untilMs = 20_000)
        assertEquals(words, emptyMap<String, Int>(), call.backend.effects)
        assertEquals(listOf("call-1-turn-1"), call.stoppedTurns())
        assertEquals(listOf("email Sam the report"), call.sent())
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun waitNoWithinOneTurn() = pause("Otto, wait no", handsFree = true, continuing = true)
    @Test fun noWaitOnRelease() = pause("Otto, no wait", handsFree = false)
    @Test fun waitNoOnRelease() = pause("wait no", handsFree = false)
    @Test fun noWaitBetweenHandsFreeTurns() = pause("Otto, no wait", handsFree = true)
    @Test fun waitNoBetweenHandsFreeTurns() = pause("Otto, wait no", handsFree = true)
    @Test fun noWaitWithinOneTurn() = pause("Otto, no wait", handsFree = true, continuing = true)

    private fun pause(words: String, handsFree: Boolean, continuing: Boolean = false) {
        val original = "Otto, email Sam the report"
        val next = if (continuing) "email Alex instead" else "Otto, set a timer"
        val call = if (!handsFree) call() else CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto), ownVoice = true, protectDirect = true) }
            ticks(untilMs = 40_000)
        }
        call.backend.works("otto", "original", effectAfterMs = 12_000)
        call.backend.works("otto", "next", effectAfterMs = 500)
        if (handsFree) {
            call.burooj.says(original, 1_000, 1_800)
            call.burooj.says(words, 4_000, 4_800, if (continuing) TurnModelSays.Incomplete else TurnModelSays.Complete)
            if (continuing) {
                call.burooj.says(next, 5_550, 6_350)
                call.burooj.says(freshEmail, 27_000, 27_800)
            } else call.burooj.says(next, 8_000, 8_800)
        } else {
            call.says(original, 1_000)
            call.says(words, 4_000)
            call.says(next, 8_000)
        }
        if (continuing) {
            call.run(untilMs = 26_999)
            call.onlySent(original)
            assertTrue(call.backend.effects.isEmpty())
            assertTrue(call.transcript.any { it.text == "$words $next" })
            call.changeReport(stopped, offer = true)
        }
        call.run(untilMs = 40_000)
        assertEquals(if (continuing) listOf("call-1-turn-1") else emptyList(), call.stoppedTurns())
        call.onlySent(original, if (continuing) freshEmail else next)
        assertEquals(if (continuing) mapOf("next" to 1) else mapOf("original" to 1, "next" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }
}
