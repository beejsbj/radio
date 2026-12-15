package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.JudgeAnswer
import org.junit.Assert.assertEquals
import org.junit.Test

/** T-311: the call's reply length, as the contract's `reply_length`. No preference sends none. */
class ReplyLengthWireTest {
    @Test fun `each length maps to its contract value, and the usual style to none`() {
        assertEquals("long", CallRuntime.replyLengthOnWire(JudgeAnswer.ReplyLength.Long))
        assertEquals("short", CallRuntime.replyLengthOnWire(JudgeAnswer.ReplyLength.Short))
        assertEquals(null, CallRuntime.replyLengthOnWire(JudgeAnswer.ReplyLength.Usual))
    }
}
