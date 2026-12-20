package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressedCorrectionTest {
    private val otto = CallBot("otto", "Otto")
    private val rose = CallBot("rose", "Rose")
    private val email = "Otto, email Sam"

    private fun call() = CallTimeline(CallEngine("address")).apply {
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
            listOf(otto, rose), ownVoice = true, startedLocked = false, protectDirect = true) }
        ticks(untilMs = 55_000)
        backend.works("otto", "email Sam", effectAfterMs = 20_000)
        burooj.says(email, 1_000, 1_800)
    }

    @Test fun aNameAfterActuallyDoesNotIdentifyTheNewerJob() {
        val timer = "Otto, set a timer"
        val call = call().apply {
            backend.works("otto", "timer", effectAfterMs = 20_000)
            burooj.says(timer, 3_000, 3_800)
            burooj.says("Actually, Otto, email Alex instead", 6_000, 6_800)
        }.run(untilMs = 35_000)

        assertEquals(listOf("address-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(listOf(email, timer), call.backend.received.map { it.text })
        assertEquals(mapOf("timer" to 1), call.backend.effects)
    }

    @Test fun aNameBeforeStopAddressesTheFreshRequestToOtto() = interrupt("what's on my list", send = true)
    @Test fun aNameBeforeStopDoesNotMakeYesANewRequest() = interrupt("yes", send = false)
    @Test fun aBareNameAfterStopIsNotARequest() = interrupt("Otto", send = false)

    private fun interrupt(words: String, send: Boolean) {
        val askRose = "Rose, explain the route"
        val route = "Take the train to the river, then walk along the water to the second bridge and cross it to reach the station."
        val call = call().apply {
            backend.answers("rose", route)
            backend.works("otto", "list", reply = "Milk and eggs.", effectAfterMs = 500)
            burooj.says("Otto, actually, email Alex instead", 4_000, 4_800)
            at(20_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "email Sam", turnId = "t_1")) }
            burooj.says("yes", 21_000, 21_600)
            burooj.says(askRose, 30_000, 30_800)
            burooj.says("Otto, stop, $words", 35_000, 35_800)
        }.run(untilMs = 55_000)

        val spoken = call.actions.mapNotNull { it.value as? CallAction.Speak }
        val report = spoken.single { it.text.startsWith("Stopped that one.") }
        val playback = call.events.filterIsInstance<CallEvent.Playback>()
        assertTrue(playback.any { it.utteranceId == report.utteranceId && it.state == PlaybackState.Finished && it.at < 20_000 })
        val roseReply = spoken.single { it.text == route }
        val cut = playback.filter { it.utteranceId == roseReply.utteranceId }
        assertEquals(listOf(PlaybackState.Started, PlaybackState.Stopped), cut.map { it.state })
        assertTrue(cut.first().at < 35_000 && cut.last().at >= 35_800)
        assertEquals(listOf("address-turn-1"), call.backend.stopped.map { it.second })
        assertTrue(call.backend.cardAnswers.isEmpty())
        val expected = listOf("otto" to email, "rose" to askRose) + listOfNotNull(if (send) "otto" to words else null)
        assertEquals(expected, call.backend.received.map { it.botId to it.text })
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.let { turn -> turn.bot.id to turn.text } })
        assertEquals(if (send) mapOf("list" to 1) else emptyMap(), call.backend.effects)
    }
}
