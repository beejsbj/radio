package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.SseParser
import dev.burooj.cockpitradio.call.RunEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** The plugin's recorded reply stream, as the call engine sees it. */
class RunEventsTest {
    @Test fun `a recorded reply becomes a started turn, the growing message and its completion`() {
        val run = SseParser.parseAll(Fixtures.read("stream-otto-reply.sse"))
            .map { ContractCodec.decodeEvent(it.data) }
            .mapNotNull { it.toRunEvent() }

        val started = run.first() as RunEvent.TurnStarted
        assertEquals("c1", started.clientTurnId)
        val messages = run.filterIsInstance<RunEvent.BotMessage>()
        assertEquals(listOf(false, false, false, true), messages.map { it.complete })
        assertEquals("Hi there, Burooj!", messages.last().text)
        assertEquals(setOf(started.turnId), messages.map { it.turnId }.toSet())
        val completed = run.last() as RunEvent.TurnCompleted
        assertEquals(started.turnId to "success", completed.turnId to completed.outcome)
    }

    @Test fun `a stream that reopens after a backend restart tells the engine the turn was lost`() {
        assertEquals(RunEvent.BackendRestarted("otto"), ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true).toRunEvent())
        assertEquals(null, ConversationEvent.StreamOpened(41, "otto", "e1", restarted = false).toRunEvent())
    }
}
