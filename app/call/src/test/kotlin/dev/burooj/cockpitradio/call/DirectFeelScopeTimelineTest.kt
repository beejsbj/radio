package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Feel supplies the admission choices for Direct, including fallback. All voices here are scripted. */
class DirectFeelScopeTimelineTest {
    private val otto = CallBot("otto", "Otto", "synthetic")
    private val strict = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)
    private val first = "Otto, read the list"
    private val aside = "send the list"

    private fun call(settings: CallSettings = strict, mode: CallMode = CallMode.Live) = CallTimeline(CallEngine("scope")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, mode, settings, roster = listOf(otto), ownVoice = true) }
        ticks(untilMs = 15_000)
    }

    private fun CallTimeline.prompts() = actions.count { it.value == CallAction.PlayCue(Cue.WhoFor) }

    @Test fun `Direct choices cannot introduce a name prompt during Live playback`() {
        for (choice in listOf(WithoutJudge.NameOnly, WithoutJudge.NameWhileBusy)) {
            val selected = strict.copy(withoutJudge = choice)
            val call = call(selected)
            call.liveVoice.firstAudioMs = 1_500
            call.liveVoice.msPerChar = 100
            call.liveVoice.answers("Here is the list.")
            call.burooj.says(first, 1_000, 2_000)
            call.burooj.says(aside, 3_200, 4_600)
            call.burooj.says("Radio, that felt off", 6_500, 7_300)
            call.run(untilMs = 9_000)
            assertEquals(listOf(2_650L to first, 5_250L to aside), call.liveVoice.received)
            assertEquals(0, call.prompts())
            assertTrue(call.backend.received.isEmpty())
            assertEquals(selected, call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark?.settings }.single())
        }
    }

    @Test fun `a Direct Fast choice cannot remove the existing Live wait on chain failure`() {
        val call = call(strict.copy(admission = Admission.Fast, withoutJudge = WithoutJudge.Open))
        call.judge = Judge { JudgeAnswer.Addressed(null, fallback = Fallback.ChainFailed) }
        call.burooj.says(aside, 1_000, 2_000)
        call.run(untilMs = 5_000)
        assertTrue(call.liveVoice.received.isEmpty() && call.backend.received.isEmpty())
        assertEquals(1, call.prompts())
    }

    private fun claimAcrossFallback(delay: Long) {
        val fast = strict.copy(admission = Admission.Fast, withoutJudge = WithoutJudge.Open)
        val call = call(fast)
        call.judgeLatencyMs = delay
        call.judge = Judge {
            val q = it as JudgeQuestion.Addressed
            if (q.transcript == aside) JudgeAnswer.Addressed(null, fallback = Fallback.ChainFailed)
            else AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
        call.burooj.says(aside, 1_000, 2_000)
        call.at(3_000) { CallEvent.Credit(it, liveAvailable = false) }
        call.at(3_100) { CallEvent.SettingsChanged(it, fast.copy(cues = false)) }
        call.burooj.says("Otto", 3_500, 4_000)
        call.run(untilMs = 9_000)
        assertEquals(1, call.actions.count { it.value == CallAction.SwitchMode(CallMode.Direct) })
        assertTrue(call.liveVoice.received.isEmpty())
        assertEquals(listOf(aside), call.backend.received.map { it.text })
        assertEquals(1, call.actions.count { it.value is CallAction.AskJudge })
        assertEquals(if (delay == 100L) 1 else 0, call.prompts())
    }

    @Test fun livePromptStillTakesANameAfterFallbackWithFastSaved() = claimAcrossFallback(100)

    @Test fun nameQueuedBehindALiveVerdictStillClaimsOnlyThatRequest() = claimAcrossFallback(2_500)

    @Test fun `a busy line still needs a name if its verdict falls after the switch`() {
        val call = call(strict.copy(withoutJudge = WithoutJudge.NameWhileBusy))
        call.liveVoice.firstAudioMs = 1_500
        call.liveVoice.msPerChar = 100
        call.liveVoice.answers("Here is the list.")
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) 2_000L else null }
        call.burooj.says(first, 1_000, 2_000)
        call.burooj.says(aside, 3_200, 4_600)
        call.at(5_400) { CallEvent.Credit(it, liveAvailable = false) }
        call.run(untilMs = 9_000)
        assertEquals(5_850L, call.actions.single { it.value == CallAction.SwitchMode(CallMode.Direct) }.at)
        assertEquals(listOf(2_650L to first), call.liveVoice.received)
        assertTrue(call.backend.received.isEmpty() && call.transcript.none { it.text == aside })
        assertEquals(1, call.prompts())
    }

    @Test fun `a turn finishing on the fallback tick uses Direct admission immediately`() {
        val call = call()
        call.liveVoice.ignores()
        call.burooj.says(first, 1_000, 2_000)
        // Live times out at 10.65 s. The same tick ends the second line's 3 s incomplete pause.
        call.burooj.says(aside, 6_600, 7_650, TurnModelSays.Incomplete)
        call.run(untilMs = 13_000)
        assertEquals(10_650L, call.actions.single { it.value == CallAction.SwitchMode(CallMode.Direct) }.at)
        assertEquals(10_650L, call.actions.single {
            ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript == aside
        }.at)
        assertEquals(listOf(first), call.backend.received.map { it.text })
        assertTrue(call.transcript.none { it.text == aside })
        assertEquals(1, call.prompts())
    }

    @Test fun `Direct and immediate fallback require a name even after changing cues`() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode = mode)
            if (mode == CallMode.Live) call.at(1) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Key)) }
            call.at(500) { CallEvent.SettingsChanged(it, strict.copy(cues = false)) }
            call.burooj.says(aside, 1_000, 2_000)
            call.burooj.says("Otto", 4_000, 4_500)
            call.run(untilMs = 3_500)
            assertTrue(call.backend.received.isEmpty() && call.liveVoice.received.isEmpty())
            call.run(untilMs = 8_000)
            assertEquals(listOf(aside), call.backend.received.map { it.text })
            assertEquals(0, call.prompts())
        }
    }
}
