package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredNetworkCueConditionTest {
    @Test fun anOlderRefusalCannotRemoveTheConditionFromTheNextNamedRequest() {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val rose = CallBot("rose", "Rose", voice = "synthetic")
        val words = "No signal? Rose, restart the router."
        val answer = "The ferry is painted blue, with a wide yellow stripe along the side and a white roof."
        for (refusal in listOf(4_250L, 10_800L)) {
            val call = CallTimeline(CallEngine("network")).apply {
                judge = FallbackJudge(null)
                judgeLatencyMs = 100
                burooj.handsFree = true
                burooj.checksVoice = true
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                    roster = listOf(otto, rose), ownVoice = true, protectDirect = true, startedLocked = true) }
                backend.ignores(otto.id)
                backend.answers(rose.id, answer)
                burooj.says("Otto, what is the forecast", 1_000, 2_000)
                burooj.says("Rose, what colour is the ferry", 6_000, 7_000)
                at(refusal) {
                    val first = actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }.first()
                    CallEvent.Run(it, RunEvent.TurnCompleted(otto.id, null, first.clientTurnId, "failure"))
                }
                ticks(untilMs = 20_000)
                run(untilMs = 10_800)
            }
            val spoken = call.speaker.spoken.single()
            assertEquals(answer, spoken.text)
            val end = spoken.at + answer.length * call.speaker.msPerChar
            assertTrue(10_800L in spoken.at until end)
            // Same verified speech, 200 ms after Rose finishes. Only Otto's refusal time changes.
            call.burooj.stretch(words, end + 200, end + 1_500, voice = OwnVoice.Burooj)
                .forEach { (at, make) -> call.at(at, make) }
            call.run(untilMs = 20_000)
            val cue = call.events.filterIsInstance<CallEvent.CueSounding>()
                .single { it.sounding && it.phrase == Cue.NoSignal.phrase() }
            val case = "refusal=$refusal, No signal at ${cue.at}, speech at ${end + 200}"
            val first = call.actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }.first()
            val refusalCue = call.actions.mapNotNull { it.value as? CallAction.PlayCue }.single { it.cue == Cue.NoSignal }
            assertEquals(case, first.clientTurnId, refusalCue.warningFor)
            assertEquals(case, listOf(otto.id, rose.id, rose.id), call.backend.received.map { it.botId })
            assertEquals(case, words, call.backend.received.last().text)
            assertEquals(case, words, call.transcript.last { it.speaker == Speaker.Burooj }.text)
        }
    }
}
