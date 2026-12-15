package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * T-298 (Sonnet's review of PR #34): what the call does with a turn the judge took back. The engine's side is in
 * the call module's timelines; this is the screen's and the log's.
 */
class TakeBackTurnTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val said = "can you get the door"

    private val first = TranscriptLine(3_050, Speaker.Burooj, said)
    private val reply = TranscriptLine(4_570, Speaker.Bot("otto"), "Sure.")
    private val roomLine = TranscriptLine(9_050, Speaker.Burooj, said)
    private val after = TranscriptLine(10_050, Speaker.Burooj, "set a timer for ten minutes")
    private val state = CallUiState("otto", "Otto", lines = listOf(first, reply, roomLine, after))

    @Test fun `the taken-back line leaves the screen, and only that line`() {
        val shown = CallRuntime.takenBack(state, CallAction.TakeBackTurn(otto, "call-1-turn-2", roomLine))

        assertEquals("the same words said earlier, to Otto, stay", listOf(first, reply, after), shown.lines)
    }

    @Test fun `a take-back of a line no longer shown changes nothing`() {
        val gone = TranscriptLine(1_000, Speaker.Burooj, said)

        assertEquals(state, CallRuntime.takenBack(state, CallAction.TakeBackTurn(otto, "call-1-turn-1", gone)))
    }

    @Test fun `the log names the turn and the bot, never the line`() {
        val log = CallRuntime.takeBackLog(CallAction.TakeBackTurn(otto, "call-1-turn-2", roomLine))

        assertEquals("taken back: call-1-turn-2 to otto, meant for the room", log)
        assertFalse(log.contains(said))
    }
}
