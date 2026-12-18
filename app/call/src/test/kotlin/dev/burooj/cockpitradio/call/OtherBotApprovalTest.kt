package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bot currently addressed and the bot whose card was heard can differ. */
class OtherBotApprovalTest {
    @Test fun yesAfterCancellingOttoApprovesOnlyRose() = answer("yes")
    @Test fun noAfterCancellingOttoDeniesOnlyRose() = answer("no")
    @Test fun aLockedStartStillForbidsApproval() = answer("yes", locked = true)

    private fun answer(words: String, locked: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val rose = CallBot("rose", "Rose")
        val email = "Otto, email Sam the report"
        val timer = "Rose, set a timer"
        val call = CallTimeline(CallEngine("other")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                roster = listOf(otto, rose), ownVoice = true, startedLocked = locked) }
            ticks(untilMs = 36_000)
            backend.works("otto", "email", effectAfterMs = 25_000)
            backend.works("rose", "timer", asks = "set a timer")
            burooj.says(email, 1_000, 1_800)
            burooj.says(timer, 3_000, 3_800)
            burooj.says("Otto, scratch that", 11_000, 11_800)
            burooj.says(words, 23_000, 23_800)
            // A late card from Otto's cancelled run cannot take another yes.
            at(28_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send the email", turnId = "t_1")) }
            burooj.says("yes", 32_000, 32_800)
        }.run(untilMs = 22_000)

        val reading = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { "Rose wants to set a timer" in it.text }
        val heard = call.events.filterIsInstance<CallEvent.Playback>().filter { it.utteranceId == reading.utteranceId && it.at < 11_000 }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Finished), heard.map { it.state })
        assertEquals(listOf(rose, otto), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
        assertEquals(listOf(CallAction.StopBotTurn(otto, "t_1")), call.actions.mapNotNull { it.value as? CallAction.StopBotTurn })
        assertTrue(call.backend.cardAnswers.isEmpty())

        call.run(untilMs = 27_000)
        val expected = if (locked) emptyList() else listOf(CallAction.AnswerApproval("rose", "a_t_2", words == "yes"))
        assertEquals(expected, call.backend.cardAnswers)
        call.run(untilMs = 36_000)
        assertEquals(expected, call.backend.cardAnswers)
        val answers = call.events.filterIsInstance<CallEvent.SpeechSegment>().filter { it.at >= 23_000 }
        assertEquals(listOf(words, "yes"), answers.map { it.transcript })
        assertTrue(call.speaker.spoken.none { "send the email" in it.text })
        assertEquals(listOf("otto" to email, "rose" to timer), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf("other-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(if (!locked && words == "yes") mapOf("timer" to 1) else emptyMap(), call.backend.effects)
    }
}
