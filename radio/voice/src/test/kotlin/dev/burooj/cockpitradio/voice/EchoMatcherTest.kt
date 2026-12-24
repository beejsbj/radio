package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EchoMatcherTest {
    private val reply =
        "Sure, let me walk through that carefully. First, check the notebook on the desk next to the blue lamp."

    @Test
    fun `detects full and partial echoes of Radio reply`() {
        assertTrue(EchoMatcher.isTtsEcho(reply, reply))
        assertTrue(EchoMatcher.isTtsEcho("check the notebook on the desk", reply))
        assertTrue(EchoMatcher.isTtsEcho("walk through that carefull", reply))
    }

    @Test
    fun `never mistakes short real cut-ins for echo`() {
        assertFalse(EchoMatcher.isTtsEcho("stop", reply))
        assertFalse(EchoMatcher.isTtsEcho("yes", reply))
        assertFalse(EchoMatcher.isTtsEcho("hold on", reply))
        assertFalse(EchoMatcher.isTtsEcho("no", reply))
    }

    @Test
    fun `lets unrelated real requests through`() {
        assertFalse(EchoMatcher.isTtsEcho("what is the weather tomorrow morning", reply))
        assertFalse(EchoMatcher.isTtsEcho("set a timer for ten minutes", reply))
    }
}
