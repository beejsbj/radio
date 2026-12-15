package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.TurnStop
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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

    // T-301 (#37): the take-back stops the run, by the backend's turn id, once.

    @Test fun `a taken-back turn's run is stopped by its id, once`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)

        val log = CallRuntime.stopTakenBack(fake, CallAction.StopBotTurn(otto, "t_7"))

        assertEquals(listOf("otto" to "t_7"), fake.turnStops)
        assertEquals("taken back: run t_7 of otto stopping", log)
    }

    @Test fun `a run already over, unknown, or not stoppable is logged and left`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        fun answering(answer: () -> TurnStop): Pair<Backend, () -> Int> {
            var asked = 0
            return object : Backend by fake {
                override suspend fun stopTurn(botId: String, turnId: String): TurnStop { asked++; return answer() }
            } to { asked }
        }
        val cases: List<Pair<() -> TurnStop, String>> = listOf(
            { TurnStop.AlreadyFinished } to "already finished",
            { throw BackendException.Http(404, "unknown_turn") } to "not stopped (404)",
            { throw BackendException.Http(503, "stop_unavailable") } to "not stopped (503)",
            { throw BackendException.Http(501, "This backend can't stop a turn.") } to "not stopped (501)",
        )
        for ((answer, said) in cases) {
            val (backend, asked) = answering(answer)
            assertEquals("taken back: run t_7 of otto $said", CallRuntime.stopTakenBack(backend, CallAction.StopBotTurn(otto, "t_7")))
            assertEquals("asked once, never again: $said", 1, asked())
        }
    }

    // Round 5 (Opus N1): "Otto, bye" within the room line's verdict takes it back and ends the call in one batch, and
    // finish() cancels the call's scope right after. The stop must still leave the phone.
    @Test fun `a stop sent in the batch that ends the call still leaves the phone`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val callScope = CoroutineScope(SupervisorJob() + dispatcher)
        val sends = CoroutineScope(SupervisorJob() + dispatcher)
        val logged = mutableListOf<String>()

        CallRuntime.stopOutlivingTheCall(sends, fake, CallAction.StopBotTurn(otto, "t_7"), logged::add)
        callScope.cancel() // what finish() does next
        advanceUntilIdle()

        assertEquals(listOf("otto" to "t_7"), fake.turnStops)
        assertEquals(listOf("taken back: run t_7 of otto stopping"), logged)
    }
}
