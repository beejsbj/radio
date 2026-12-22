package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-367 item 8. Only the engine's ScheduleTick actions advance timed rules. No periodic ticks. */
class RenewedStopHoldWakeTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val followUp = "Otto, what about Saturday"
    private val waitingReply = "Tuesday is wet."

    private fun call() = CallTimeline(CallEngine("stop-wake")).apply {
        judge = FallbackJudge(chain = null)
        burooj.handsFree = true
        burooj.checksVoice = true
        val settings = CallSettings(handsFree = true, cues = false)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, listOf(otto),
            ownVoice = true, startedLocked = true, protectDirect = true) }
    }

    // In this timeline the complete verdict precedes the words. The hold renews on the
    // completed turn even if a later addressing verdict delays its dispatch.
    private fun CallTimeline.renewedAt() =
        events.filterIsInstance<CallEvent.SpeechSegment>().single { it.transcript == followUp }.at

    private fun CallTimeline.expectRelease(due: Long, words: String) {
        run(untilMs = due - 1)
        assertTrue("nothing early", speaker.spoken.none { it.text == words })
        run(untilMs = due + speaker.firstAudioMs)
        assertEquals("play once at the quiet deadline without the one-second poll",
            listOf(due + speaker.firstAudioMs), speaker.spoken.filter { it.text == words }.map { it.at })
        assertTrue("an engine wake reached the deadline", events.any { it is CallEvent.Tick && it.at == due })
        assertTrue(backend.cardAnswers.isEmpty())
    }

    private fun heldReply(renew: Boolean) = call().apply {
        backend.answers("otto", "Monday is sunny and warm, Tuesday brings light rain in the afternoon, " +
            "and the rest of the week stays mild and dry.", afterMs = 5_000)
        backend.answers("otto", waitingReply, afterMs = 4_500)
        burooj.says("Otto, what about Monday", 1_000, 1_600)
        burooj.says("Otto, what about Tuesday", 3_000, 3_600)
        burooj.says("stop", 10_500, 10_850)
        if (renew) burooj.says(followUp, 20_000, 23_000)
    }.run(untilMs = 13_000)

    @Test fun originalStopWakesHeldReply() {
        val call = heldReply(renew = false)
        call.expectRelease(call.speaker.stoppedAt.single() + StopHold.HOLD_MS, waitingReply)
    }

    @Test fun turnCrossingOldWakeRenewsHeldReply() {
        val call = heldReply(renew = true)
        val cut = call.speaker.stoppedAt.single()
        assertEquals(2, call.events.filterIsInstance<CallEvent.Run>().count {
            it.at < cut && it.event is RunEvent.TurnCompleted
        })
        call.run(untilMs = 25_000)
        val ended = call.renewedAt()
        assertEquals(3, call.backend.received.size)
        assertTrue(20_000 < cut + StopHold.HOLD_MS && cut + StopHold.HOLD_MS < ended)
        call.expectRelease(ended + StopHold.HOLD_MS, waitingReply)
    }

    private fun secondCard(atMs: Long) {
        val call = call().apply {
            at(2_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "first", "add oats")) }
            at(atMs) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "second", "add milk")) }
            burooj.says("stop", 3_000, 3_300)
            burooj.says(followUp, 7_000, 8_200)
        }.run(untilMs = 10_000)
        val cut = call.speaker.stoppedAt.single()
        assertEquals(1, call.backend.received.size)
        val ended = call.renewedAt()
        assertTrue(cut in 3_300L..4_999L && ended in 8_200L until (cut + StopHold.HOLD_MS))
        call.expectRelease(ended + StopHold.HOLD_MS, "Otto wants to add milk. Approve it on the phone.")
    }

    @Test fun alreadyQueuedCardLineWakesOnRenewal() = secondCard(atMs = 2_100)

    @Test fun cardArrivingDuringHoldWakesOnRenewal() = secondCard(atMs = 5_000)
}
