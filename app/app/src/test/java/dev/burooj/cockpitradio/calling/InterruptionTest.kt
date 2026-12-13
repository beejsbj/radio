package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What [CallRuntime] tells the engine when a phone call, another app's audio or a dead microphone
 * interrupts a call (T-213 review, Hydrogen 2). The engine's half is in the call module's
 * hands-free timelines.
 */
class InterruptionTest {
    @Test fun `a hands-free call is released whatever the status says, so the microphone stops`() {
        for (status in listOf(CallStatus(talking = true), CallStatus(asking = true), CallStatus(speaking = true), CallStatus())) {
            assertEquals("while $status", CallEvent.TalkReleased(7), CallRuntime.interruption(handsFree = true, status = status, at = 7))
        }
    }

    @Test fun `a push-to-talk call is released only while Burooj is talking`() {
        assertEquals(CallEvent.TalkReleased(7), CallRuntime.interruption(handsFree = false, status = CallStatus(talking = true), at = 7))
        assertEquals(null, CallRuntime.interruption(handsFree = false, status = CallStatus(asking = true), at = 7))
        assertEquals(null, CallRuntime.interruption(handsFree = false, status = CallStatus(), at = 7))
    }
}
