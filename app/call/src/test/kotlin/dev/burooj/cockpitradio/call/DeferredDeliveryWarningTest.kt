package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A started Direct request falls silent while another bot's answer has the speaker. */
class DeferredDeliveryWarningTest {
    private val otto = CallBot("otto", "Otto", voice = "synthetic")
    private val rose = CallBot("rose", "Rose", voice = "synthetic")
    private val started = 4_000L
    private val deadline = started + CallEngine.TURN_QUIET_TIMEOUT_MS
    private val answer = "The ferry is painted blue, with a wide yellow stripe along the side and a white roof."

    private fun CallTimeline.requests() = actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }
    private fun CallTimeline.tones() = actions.filter { (it.value as? CallAction.PlayCue)?.cue == Cue.DeliveryUncertain }

    private fun call(
        cues: Boolean = true, style: BargeInStyle = BargeInStyle.DuckThenJudge, handsFree: Boolean = true,
    ) = CallTimeline(CallEngine("deferred")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = handsFree
        burooj.checksVoice = true
        val settings = CallSettings(handsFree = handsFree, cues = cues, bargeIn = style, withoutJudge = WithoutJudge.NameOnly)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto, rose),
            ownVoice = true, startedLocked = true, protectDirect = true) }
        backend.ignores(otto.id)
        burooj.says("Otto, what is the forecast", 1_000, 2_000)
        at(started) { CallEvent.Run(it, RunEvent.TurnStarted(otto.id, "forecast", requests().single().clientTurnId)) }
        backend.answers(rose.id, answer)
        burooj.says("Rose, what colour is the ferry", deadline - 6_000, deadline - 5_000)
        if (!handsFree) {
            at(900) { CallEvent.TalkPressed(it) }
            at(2_100) { CallEvent.TalkReleased(it) }
            at(deadline - 6_100) { CallEvent.TalkPressed(it) }
            at(deadline - 4_900) { CallEvent.TalkReleased(it) }
        }
        ticks(untilMs = deadline + 12_000)
    }

    private fun CallTimeline.checkRows() {
        val requests = requests()
        assertEquals(listOf(otto, rose), requests.map { it.bot })
        assertEquals(requests.map { it.clientTurnId }, transcript.mapNotNull { it.directRequestId })
        assertEquals(requests.last().clientTurnId, transcript.single { it.text == answer }.turnId)
        val lost = requests.first().clientTurnId
        assertEquals(listOf(CallAction.NoAnswer(otto, lost)), actions.mapNotNull { it.value as? CallAction.NoAnswer })
        assertEquals(listOf(CallAction.CheckBeforeRepeating(lost)),
            actions.mapNotNull { it.value as? CallAction.CheckBeforeRepeating })
        assertEquals(null, engine.status.unanswered)
    }

    private fun missing(cues: Boolean) {
        val call = call(cues).run(untilMs = deadline)
        call.checkRows()
        assertTrue(call.engine.status.speaking)
        assertTrue(call.tones().isEmpty())
        val reply = call.actions.mapNotNull { it.value as? CallAction.Speak }.single()
        val start = call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Started }
        val end = start.at + answer.length * call.speaker.msPerChar
        assertTrue(start.at < deadline && deadline < end)
        call.at(end + 100) { CallEvent.Playback(it, reply.utteranceId, PlaybackState.Finished) }
        call.run(untilMs = end - 1)
        assertTrue(call.tones().isEmpty())
        call.run(untilMs = deadline + 12_000)
        assertEquals(listOf(end, end + 100), call.events.filterIsInstance<CallEvent.Playback>()
            .filter { it.state == PlaybackState.Finished }.map { it.at })
        call.checkRows()
        assertEquals(listOf(otto.id, rose.id), call.backend.received.map { it.botId })
        assertEquals(listOf(answer), call.speaker.spoken.map { it.text })
        assertEquals(if (cues) 1 else 0, call.tones().size)
        if (cues) {
            val tone = call.tones().single()
            assertTrue(tone.at in end..(end + 1_000))
            assertEquals(call.requests().first().clientTurnId, (tone.value as CallAction.PlayCue).warningFor)
        }
        assertEquals(call.tones().size, call.events.filterIsInstance<CallEvent.CueSounding>().count { it.tone && it.sounding })
    }

    @Test fun anOlderTimeoutWaitsForTheOtherReplyAndSoundsOnlyOnce() = missing(cues = true)

    private fun CallTimeline.replyEnd(): Long {
        val start = events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Started }
        return start.at + answer.length * speaker.msPerChar
    }

    @Test fun aReplyEndingMidAcknowledgementIsNotYetAQuietBreak() {
        for (style in BargeInStyle.entries) {
            val call = call(style = style).run(untilMs = deadline)
            call.checkRows()
            val end = call.replyEnd()
            // Rose finishes naturally while the caller is still speaking. Off never ducks.
            val words = if (style == BargeInStyle.StopAtOnce) "stop" else "mm-hm"
            call.burooj.stretch(words, end - 200, end + 400, voice = OwnVoice.Burooj)
                .forEach { (time, make) -> call.at(time, make) }
            call.run(untilMs = end + 350)
            if (style == BargeInStyle.Off) assertTrue(call.speaker.volume.isEmpty())
            else assertEquals((end - 200) to true, call.speaker.volume.first())
            assertEquals(end, call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Finished }.at)
            assertTrue("$style played over the caller", call.tones().isEmpty())
            call.run(untilMs = deadline + 12_000)
            assertTrue(call.tones().single().at in (end + 400)..(end + 2_500))
            assertEquals(listOf(otto.id, rose.id), call.backend.received.map { it.botId })
        }
    }

    @Test fun anOlderVoiceVerdictCannotReleaseTheToneAcrossANewerStretch() {
        for (style in BargeInStyle.entries) {
            val call = call(style = style).run(untilMs = deadline)
            val end = call.replyEnd()
            call.at(end - 1_450) { CallEvent.SpeechStarted(it) }
            call.at(end + 100) { CallEvent.SpeechSegment(it, end - 1_450, end - 950, "yes", OwnVoice.SomeoneElse) }
            call.burooj.stretch("mm-hm", end - 200, end + 400, voice = OwnVoice.Burooj)
                .forEach { (time, make) -> call.at(time, make) }
            call.run(untilMs = end + 350)
            assertTrue("$style released on the older segment", call.tones().isEmpty())
            call.run(untilMs = end + 2_500)
            assertTrue(call.tones().single().at >= end + 400)
        }
    }

    @Test fun aMissingSegmentWaitsOnlyForTheSpeechWatchdog() {
        for (style in BargeInStyle.entries) {
            val call = call(style = style).run(untilMs = deadline)
            val onset = call.replyEnd() - 200
            val limit = onset + BargeIn.DUCK_WATCHDOG_MS
            call.at(onset) { CallEvent.SpeechStarted(it) }
            call.at(limit) { CallEvent.Tick(it) }
            call.run(untilMs = limit - 1)
            assertTrue("$style ignored unresolved speech", call.tones().isEmpty())
            call.run(untilMs = limit + 1_000)
            assertTrue(call.tones().single().at >= limit)
        }
    }

    @Test fun pressingTalkCutsRoseButDefersTheToneThroughRecognition() {
        val call = call(handsFree = false).run(untilMs = deadline)
        call.checkRows()
        call.at(deadline + 100) { CallEvent.TalkPressed(it) }
        call.at(deadline + 900) { CallEvent.TalkReleased(it) }
        call.run(untilMs = deadline + 1_100)
        assertEquals(listOf(deadline + 100), call.speaker.stoppedAt)
        assertTrue(call.tones().isEmpty())
        call.run(untilMs = deadline + 3_000)
        assertTrue(call.tones().single().at >= deadline + 900 + call.burooj.sttMs)
        assertEquals(listOf(otto.id, rose.id), call.backend.received.map { it.botId })
    }

    @Test fun aMutedTimeoutKeepsOnlyTheOriginalRowNotice() = missing(cues = false)

    @Test fun switchingOffAfterReleaseAlsoStopsThePlayerQueue() {
        val call = call().run(untilMs = deadline)
        val end = call.replyEnd()
        call.cuePlaybackDelayMs = 2_000
        val muted = CallSettings(handsFree = true, cues = false, withoutJudge = WithoutJudge.NameOnly)
        call.at(end + 100) { CallEvent.SettingsChanged(it, muted) }
        call.at(end + 200) { CallEvent.SettingsChanged(it, muted.copy(cues = true)) }
        call.run(untilMs = end + 500)
        assertEquals(end, call.tones().single().at)
        assertEquals(listOf(end + 100), call.actions.filter { it.value == CallAction.StopCues }.map { it.at })
        call.checkRows()
    }

    @Test fun turningCuesOffOrEndingWhileTheSpeakerIsBusyDiscardsTheSound() {
        for (end in listOf(false, true)) {
            val call = call().run(untilMs = deadline)
            call.checkRows()
            assertTrue(call.engine.status.speaking)
            if (end) {
                call.at(deadline + 100) { CallEvent.EndRequested(it) }
            } else {
                val muted = CallSettings(handsFree = true, cues = false, withoutJudge = WithoutJudge.NameOnly)
                call.at(deadline + 100) { CallEvent.SettingsChanged(it, muted) }
                call.at(deadline + 200) { CallEvent.SettingsChanged(it, muted.copy(cues = true)) }
            }
            call.run(untilMs = deadline + 12_000)
            assertTrue(call.tones().isEmpty())
        }
    }

    // Otto started at 4 s and actually timed out. A late result can settle the warning,
    // but cannot take the speaker back from Rose or reopen the request.
    private fun late(resolved: Boolean, beforeTimeout: Boolean = false, evidence: (String) -> List<RunEvent>) {
        val call = call().apply {
            if (beforeTimeout) at(started) {
                CallEvent.Run(it, RunEvent.BotMessage(otto.id, "forecast", "rain", "Rain.", true, seq = 3))
            }
        }.run(untilMs = deadline)
        call.checkRows()
        val client = call.requests().first().clientTurnId
        val end = call.replyEnd()
        evidence(client).forEachIndexed { i, event ->
            val at = deadline + (i + 1) * 50L
            assertTrue(at < end)
            call.at(at) { CallEvent.Run(it, event) }
        }
        call.run(untilMs = end - 1)
        assertTrue(call.engine.status.speaking && call.tones().isEmpty())
        call.run(untilMs = deadline + 12_000)
        call.checkRows()
        assertEquals(listOf(otto.id, rose.id), call.backend.received.map { it.botId })
        assertEquals(listOf(answer), call.speaker.spoken.map { it.text })
        assertTrue(call.speaker.stoppedAt.isEmpty() && call.backend.stopped.isEmpty())
        assertEquals(if (resolved) listOf(client) else emptyList(),
            call.actions.mapNotNull { (it.value as? CallAction.LateDirectReply)?.clientTurnId })
        assertEquals(if (resolved) emptyList() else listOf(client),
            call.tones().map { (it.value as CallAction.PlayCue).warningFor })
        assertEquals(call.tones().size, call.events.filterIsInstance<CallEvent.CueSounding>().count { it.tone && it.sounding })
    }

    private fun forecastResult(client: String, run: String = "forecast") = listOf(
        RunEvent.BotMessage(otto.id, run, "rain", "Rain.", true, seq = 3),
        RunEvent.TurnCompleted(otto.id, run, client, "success", verifiedResultSeq = 3, seq = 4),
    )

    @Test fun aVerifiedLateAnswerRetiresOnlyItsWaitingTone() =
        late(resolved = true) { forecastResult(it) }

    @Test fun aReplayedVerifiedLateAnswerNeverSpeaksOrIssuesMoreWork() =
        late(resolved = true) { forecastResult(it) + forecastResult(it) }

    @Test fun anUnrelatedLateAnswerCannotRetireOttosWarning() =
        late(resolved = false) { forecastResult("other-client", "other-run") }

    @Test fun anUnrelatedRunStartingAfterTheDeadlineCannotRetireOttosWarning() =
        late(resolved = false) {
            listOf(RunEvent.TurnStarted(otto.id, "other-run", "other-client")) +
                forecastResult("other-client", "other-run")
        }

    @Test fun aLateFailureOrAnUnverifiedFinishStillLeavesTheWarning() {
        late(resolved = false) { listOf(RunEvent.TurnCompleted(otto.id, "forecast", it, "failure", seq = 4)) }
        late(resolved = false) { forecastResult(it).take(1) }
        late(resolved = false) { forecastResult(it).take(1) +
            RunEvent.TurnCompleted(otto.id, "forecast", it, "success", verifiedResultSeq = 2, seq = 4) }
    }

    @Test fun aLateDirectAnswerDoesNotRequireAHandOffReceipt() =
        late(resolved = true) {
            forecastResult(it).take(1) + RunEvent.TurnCompleted(otto.id, "forecast", it, "success", seq = 4)
        }

    @Test fun aProvisionalDirectReplyCanSettleItsNoticeWithoutConfirmingAnEffect() {
        late(resolved = true) {
            forecastResult(it).take(1) + RunEvent.TurnCompleted(otto.id, "forecast", it, "provisional", seq = 4)
        }
        for (outcome in listOf("unknown", "failure", "interrupted")) late(resolved = false) {
            forecastResult(it).take(1) + RunEvent.TurnCompleted(otto.id, "forecast", it, outcome, seq = 4)
        }
    }

    @Test fun withdrawalAndContestedOwnershipLeaveTheWarningAlone() {
        late(resolved = false) {
            val result = forecastResult(it)
            listOf(result.first(), RunEvent.MessageDeleted(otto.id, "rain"), result.last())
        }
        late(resolved = false) { listOf(RunEvent.TurnStarted(otto.id, "forecast", "someone-else")) + forecastResult(it) }
        late(resolved = false) { listOf(RunEvent.TurnStarted(otto.id, "different", it)) + forecastResult(it) }
        late(resolved = false) { forecastResult(it).take(1) +
            RunEvent.TurnCompleted(otto.id, "forecast", "someone-else", "success", verifiedResultSeq = 3, seq = 4) }
    }

    @Test fun aFinalMessageCanPrecedeTheTimeoutButMustKeepItsOwner() {
        late(resolved = true, beforeTimeout = true) { forecastResult(it).takeLast(1) }
        for (moved in listOf(null, "other-run")) {
            late(resolved = false, beforeTimeout = true) {
                listOf(RunEvent.BotMessage(otto.id, moved, "rain", "Sun.", true, seq = 4),
                    RunEvent.TurnCompleted(otto.id, "forecast", it, "success", verifiedResultSeq = 3, seq = 5))
            }
        }
    }

    @Test fun aStreamBreakCannotTurnAnOldStartIntoFreshEvidence() {
        for (breakInStream in listOf(RunEvent.ReplayGap(otto.id), RunEvent.BackendRestarted(otto.id))) {
            late(resolved = false) { listOf(breakInStream) + forecastResult(it) }
        }
    }

    @Test fun aMatchingResultWhileTheOtherBotSpeaksBeatsTheDeadline() {
        val call = call().apply {
            at(deadline - 400) { CallEvent.Run(it, RunEvent.BotMessage(otto.id, "forecast", "rain", "Rain.", true, seq = 3)) }
            at(deadline - 300) { CallEvent.Run(it, RunEvent.TurnCompleted(otto.id, "forecast",
                requests().first().clientTurnId, "success", verifiedResultSeq = 3)) }
            run(untilMs = deadline)
        }
        assertTrue(call.engine.status.speaking)
        assertEquals(listOf(answer), call.speaker.spoken.map { it.text })
        call.run(untilMs = deadline + 12_000)
        assertEquals(listOf(answer, "Rain."), call.speaker.spoken.map { it.text })
        assertTrue(call.actions.none { it.value is CallAction.NoAnswer || it.value is CallAction.CheckBeforeRepeating })
        assertTrue(call.tones().isEmpty())
    }
}
