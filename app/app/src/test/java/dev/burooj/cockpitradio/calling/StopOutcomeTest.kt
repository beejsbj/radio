package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.TurnStop
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.TurnStopOutcome
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-313: what a stop did goes back to the call engine, so a correction can say it and wait on it. Only the route's two
 * answers are known; anything else (a 404, a 503, a 501, no network) is [TurnStopOutcome.Unknown]: the run may go on.
 */
class StopOutcomeTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val stop = CallAction.StopBotTurn(otto, "t_7")

    private fun answering(answer: () -> TurnStop): Pair<Backend, () -> Int> {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        var asked = 0
        return object : Backend by fake {
            override suspend fun stopTurn(botId: String, turnId: String): TurnStop { asked++; return answer() }
        } to { asked }
    }

    @Test fun `each answer of the stop route is an outcome, and anything else is unknown`() = runTest {
        val cases: List<Pair<() -> TurnStop, TurnStopOutcome>> = listOf(
            { TurnStop.Stopping } to TurnStopOutcome.Stopping,
            { TurnStop.AlreadyFinished } to TurnStopOutcome.AlreadyFinished,
            { throw BackendException.Http(404, "unknown_turn") } to TurnStopOutcome.Unknown,
            { throw BackendException.Http(503, "stop_unavailable") } to TurnStopOutcome.Unknown,
            { throw BackendException.Http(501, "This backend can't stop a turn.") } to TurnStopOutcome.Unknown,
            { throw IOException("no network") } to TurnStopOutcome.Unknown,
        )
        for ((answer, outcome) in cases) {
            val (backend, asked) = answering(answer)
            assertEquals(outcome, CallRuntime.stopRun(backend, stop).first)
            assertEquals("asked once, never again: $outcome", 1, asked())
        }
    }

    @Test fun `the outcome is handed on once, after the log`() = runTest {
        val sends = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val seen = mutableListOf<String>()
        val (backend) = answering { throw BackendException.Http(503, "stop_unavailable") }

        CallRuntime.stopOutlivingTheCall(sends, backend, stop, { seen += "log: $it" }) { seen += "outcome: $it" }
        advanceUntilIdle()

        assertEquals(listOf("log: taken back: run t_7 of otto not stopped (503)", "outcome: Unknown"), seen)
    }
}
