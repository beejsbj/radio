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
    private fun CallTimeline.tones() = actions.filter { it.value == CallAction.PlayCue(Cue.DeliveryUncertain) }

    private fun call(cues: Boolean = true) = CallTimeline(CallEngine("deferred")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = true
        val settings = CallSettings(handsFree = true, cues = cues, withoutJudge = WithoutJudge.NameOnly)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto, rose),
            ownVoice = true, startedLocked = true, protectDirect = true) }
        backend.ignores(otto.id)
        burooj.says("Otto, what is the forecast", 1_000, 2_000)
        at(started) { CallEvent.Run(it, RunEvent.TurnStarted(otto.id, "forecast", requests().single().clientTurnId)) }
        backend.answers(rose.id, answer)
        burooj.says("Rose, what colour is the ferry", deadline - 6_000, deadline - 5_000)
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
        if (cues) assertTrue(call.tones().single().at in end..(end + 1_000))
        assertEquals(call.tones().size, call.events.filterIsInstance<CallEvent.CueSounding>().count { it.tone && it.sounding })
    }

    @Test fun anOlderTimeoutWaitsForTheOtherReplyAndSoundsOnlyOnce() = missing(cues = true)

    @Test fun aReplyEndingMidAcknowledgementIsNotYetAQuietBreak() {
        val call = call().run(untilMs = deadline)
        call.checkRows()
        val start = call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Started }
        val end = start.at + answer.length * call.speaker.msPerChar
        // The caller ducks Rose. Her reply finishes naturally while he is still speaking.
        call.burooj.stretch("mm-hm", end - 200, end + 400, voice = OwnVoice.Burooj)
            .forEach { (time, make) -> call.at(time, make) }
        call.run(untilMs = end + 350)
        assertEquals((end - 200) to true, call.speaker.volume.first())
        assertEquals(end, call.events.filterIsInstance<CallEvent.Playback>().single { it.state == PlaybackState.Finished }.at)
        assertTrue("The notice played over the caller", call.tones().isEmpty())
        call.run(untilMs = deadline + 12_000)
        assertTrue(call.tones().single().at >= end + 400)
        assertEquals(listOf(otto.id, rose.id), call.backend.received.map { it.botId })
    }

    @Test fun aMutedTimeoutKeepsOnlyTheOriginalRowNotice() = missing(cues = false)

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
