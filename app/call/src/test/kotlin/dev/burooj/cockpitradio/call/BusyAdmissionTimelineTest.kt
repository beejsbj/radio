package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ask while busy, enrolled and judge off. The first idle line establishes no_judge at 2,650 ms. */
class BusyAdmissionTimelineTest {
    private val first = "read the list"
    private val aside = "send the list"
    private val otto = CallBot("otto", "Otto", "am_michael")

    private fun call(mode: CallMode = CallMode.Live) = CallTimeline(CallEngine("busy")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) {
            CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameWhileBusy),
                roster = listOf(otto), ownVoice = true)
        }
        ticks(untilMs = 10_000)
        burooj.says(first, fromMs = 1_000, toMs = 2_000)
        liveVoice.firstAudioMs = 1_500
        liveVoice.msPerChar = 100
    }

    // Speech starts before playback (so it isn't ignored as echo). Said at 4,151 clears the pending
    // turn, but the voice still plays until 5,850. The aside reaches the judge at 5,150.
    private fun busy(audioAfter: Long = 1_500, reply: String = "Here is the list.", delay: Long = 100,
                     loseLiveAt: Long? = null, end: Boolean = false, offline: Boolean = false) {
        val call = call()
        if (offline) call.judge = FallbackJudge(Judge { error("offline") })
        call.liveVoice.firstAudioMs = audioAfter
        call.liveVoice.answers(reply)
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) delay else null }
        call.burooj.says(aside, fromMs = 3_200, toMs = 4_600)
        if (loseLiveAt != null) call.at(loseLiveAt) { CallEvent.Credit(it, liveAvailable = false) }
        if (end) call.at(6_100) { CallEvent.EndRequested(it) }
        call.run(untilMs = 9_000)

        assertTrue(call.backend.received.isEmpty())
        assertEquals(2, call.actions.count { it.value is CallAction.AskJudge })
        val prompts = call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) }
        if (loseLiveAt == null) {
            // Live still waits for the verdict, but the Direct name requirement is inactive.
            assertEquals(listOf(2_650L to first, 5_250L to aside), call.liveVoice.received)
            assertEquals(0, prompts)
        } else {
            assertTrue(call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals(listOf(2_650L to first), call.liveVoice.received)
            assertTrue(call.transcript.none { it.text == aside })
            if (!end) assertEquals(1, prompts)
        }
    }

    @Test fun duringPlayback() = busy()
    @Test fun awaitingFirstAudio() = busy(audioAfter = 5_000)
    @Test fun quietBeforeSpeechEnds() = busy(reply = "OK.", loseLiveAt = 4_300)
    @Test fun missingVerdictWhileBusy() = busy(offline = true, delay = 2_000, loseLiveAt = 5_400)
    @Test fun quietBeforeRecognition() = busy(reply = "Ready.", loseLiveAt = 4_300)
    @Test fun quietBeforeVerdict() = busy(delay = 2_000, loseLiveAt = 4_300)
    @Test fun switchedToDirectBeforeVerdict() = busy(delay = 2_000, loseLiveAt = 5_400)
    @Test fun endedBeforeVerdict() = busy(delay = 2_000, loseLiveAt = 5_400, end = true)

    @Test fun namedDuringPlaybackAndUnnamedAfterwardsStillGoAfterTheirVerdicts() {
        val call = call()
        call.liveVoice.answers("Here is the list.")
        call.liveVoice.answers("OK.")
        call.burooj.says("Otto, $aside", fromMs = 3_200, toMs = 4_600)
        call.burooj.says("read it again", fromMs = 7_500, toMs = 8_500)
        call.run(untilMs = 10_000)
        assertEquals(listOf(2_650L to first, 5_250L to "Otto, $aside", 9_150L to "read it again"), call.liveVoice.received)
    }

    @Test fun liveAudioAfterTheReplyTextIsStillBusy() {
        val call = call()
        call.at(3_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Said("Here is the list.")) }
        call.burooj.says(aside, fromMs = 3_200, toMs = 4_600)
        call.at(4_150) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) 2_000L else null }
        call.at(5_400) { CallEvent.Credit(it, liveAvailable = false) }
        call.at(5_850) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
        call.run(untilMs = 9_000)
        assertEquals(listOf(first), call.liveVoice.received.map { it.second })
        assertTrue(call.backend.received.isEmpty() && call.transcript.none { it.text == aside })
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) })
    }

    @Test fun ignoredLiveEchoDoesNotMakeTheNextIdleLineBusy() {
        val call = call()
        call.liveVoice.answers("Here is the list.")
        call.burooj.says("the list", fromMs = 4_300, toMs = 5_000)
        call.burooj.says(aside, fromMs = 6_500, toMs = 7_500)
        call.run(untilMs = 9_000)
        assertEquals(listOf(first, aside), call.liveVoice.received.map { it.second })
    }

    private fun interrupt(words: String): CallTimeline {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "Here is the first item on that long list.", afterMs = 500)
        call.burooj.says("stop, $words", fromMs = 4_200, toMs = 5_000)
        call.run(untilMs = 9_000)
        assertTrue(call.actions.any { it.value == CallAction.StopPlayback })
        return call
    }

    @Test fun addressedRequestAfterStopStillGoes() {
        val named = "Otto, $aside"
        assertEquals(listOf(first, named), interrupt(named).backend.received.map { it.text })
    }

    @Test fun stoppingDirectPlaybackDoesNotMakeTheInterruptionIdle() {
        val call = interrupt(aside)
        assertEquals(listOf(first), call.backend.received.map { it.text })
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) })
    }
}
