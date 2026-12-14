package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-241 (Hydrogen's review of PR #12, finding 5): what the call screen shows in a hands-free call,
 * where the gate stays open for the whole call. The microphone being on is not the same as
 * "listening": the chip said "Mic off" while a reply was awaited, and a turn nobody answered was
 * never shown, because the open gate hid it.
 */
class HandsFreeStatusTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")

    private fun handsFreeCall() = CallTimeline(CallEngine("call-1")).apply {
        burooj.handsFree = true
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true)) }
        ticks(untilMs = 90_000)
    }

    @Test fun `a hands-free turn nobody answers shows as no answer`() {
        val call = handsFreeCall()
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)

        assertEquals(CallStatus(asking = true), call.run(untilMs = 10_000).engine.status)
        // The backend has 20 s to start a sent turn.
        assertEquals(CallStatus(unanswered = otto), call.run(untilMs = 40_000).engine.status)
    }

    @Test fun `speaking again clears the no answer`() {
        val call = handsFreeCall()
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("never mind, try again", fromMs = 40_000, toMs = 41_500)

        assertEquals(CallStatus(unanswered = otto), call.run(untilMs = 39_000).engine.status)
        assertEquals("Burooj is speaking again", CallStatus(talking = true), call.run(untilMs = 40_200).engine.status)
    }

    @Test fun `the microphone is on in a hands-free call while a reply is awaited and spoken`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Twenty past three.", afterMs = 1_200)
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)

        assertTrue("listening", call.run(untilMs = 1_500).engine.micOpen)
        assertEquals(CallStatus(asking = true), call.run(untilMs = 3_000).engine.status)
        assertTrue("on while asking", call.engine.micOpen)
        assertEquals(CallStatus(speaking = true), call.run(untilMs = 3_900).engine.status)
        assertTrue("on while the reply plays", call.engine.micOpen)
    }

    @Test fun `in push-to-talk the microphone is on only while talking`() {
        val call = CallTimeline(CallEngine("call-2")).apply {
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = false)) }
            backend.answers("otto", "Twenty past three.", afterMs = 1_200)
            burooj.says("what time is it", fromMs = 1_100, toMs = 1_900)
            at(1_000) { CallEvent.TalkPressed(it) }
            at(2_000) { CallEvent.TalkReleased(it) }
        }
        assertFalse("before the press", call.run(untilMs = 500).engine.micOpen)
        assertTrue("while talking", call.run(untilMs = 1_500).engine.micOpen)
        assertFalse("after the release", call.run(untilMs = 2_500).engine.micOpen)
    }
}
