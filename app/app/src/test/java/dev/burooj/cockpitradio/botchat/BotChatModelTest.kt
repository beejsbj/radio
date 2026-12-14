package dev.burooj.cockpitradio.botchat

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.BotChatCodec
import dev.burooj.cockpitradio.backend.BotChatEvent
import dev.burooj.cockpitradio.backend.BotChatMessage
import dev.burooj.cockpitradio.backend.BotChatPage
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** T-268: a Bot Chat on screen follows its session, and Burooj's sends show once each. */
@OptIn(ExperimentalCoroutinesApi::class)
class BotChatModelTest {
    private val backend = BotChatTestBackend().apply { page = BotChatCodec.decodePage(Fixtures.read("bot-chat-history.json")) }
    private val sends = BotChatSends(JdbcSqlDatabase(null), Dispatchers.Unconfined)
    private var ids = 0
    private val model = BotChatModel("otto", backend, sends, BotChatOutbox(sends, backend), newId = { "c${++ids}" })

    // The model runs in backgroundScope, which advanceUntilIdle() doesn't wait for: runCurrent() and
    // advanceTimeBy() run it, and runCurrent() alone shows what happens with no time passing (no backoff).
    private fun TestScope.started() {
        backgroundScope.launch { model.run() }
        backend.events.trySend(BotChatEvent.Opened(0, "ep1", false))
        runCurrent()
    }

    private fun lines() = model.state.value.lines.map { it.sender.name to it.text }

    private fun message(seq: Long, id: String, sender: Sender, text: String, position: Long?, logId: String = "botchat-sess_root_0001") =
        BotChatEvent.Message(seq, BotChatMessage(id, if (sender == Sender.Burooj) id else null, sender, text, position, ""), logId, complete = true)

    @Test fun `it opens the stream first, then reads history, each message labelled`() = runTest {
        started()
        assertEquals(listOf(null), backend.streamRequests)
        assertEquals(1, backend.historyReads)
        assertEquals(
            listOf("Burooj", "Otto", "Librarian", "Hermes Agent", "Burooj", "Otto"),
            model.state.value.lines.map { it.sender.name },
        )
        assertEquals(false, model.state.value.loading)
    }

    @Test fun `a message on the stream shows once, and a replaced Bot Chat is read afresh`() = runTest {
        started()
        val librarian = Sender(Sender.Kind.BOT, "librarian", "Librarian")
        backend.events.trySend(message(2, "bc_110", librarian, "The map is in the annex.", 110))
        backend.events.trySend(message(3, "bc_110", librarian, "The map is in the annex.", 110))
        runCurrent()
        assertEquals(1, lines().count { it.second == "The map is in the annex." })

        backend.page = BotChatPage("otto", "botchat-new", listOf(BotChatMessage("bc_5", null, librarian, "Fresh start.", 5, "")), null)
        backend.events.trySend(message(4, "bc_6", librarian, "In the new one.", 6, logId = "botchat-new"))
        runCurrent()
        assertEquals(listOf("Librarian" to "Fresh start."), lines())
    }

    @Test fun `Burooj's send shows as sending, then once when the session has it`() = runTest {
        started()
        backend.sendResults += BackendException.Http(503, "draining")
        model.send("Ask Librarian about the map.", this)
        runCurrent()
        val pending = model.state.value.lines.last()
        assertEquals(Sender.Burooj to BotChatLine.Delivery.Sending, pending.sender to pending.delivery)
        backend.events.trySend(message(2, "c1", Sender.Burooj, "Ask Librarian about the map.", 111))
        runCurrent()
        assertEquals(1, lines().count { it.second == "Ask Librarian about the map." })
        assertEquals(BotChatLine.Delivery.Stored, model.state.value.lines.last().delivery)
    }

    @Test fun `a refusal for good shows why, and trying again sends it under the same id`() = runTest {
        started()
        backend.sendResults += BackendException.Http(422, "Hermes Agent refused this message (invalid_params).")
        model.send("Hello.", this)
        runCurrent()
        val refused = model.state.value.lines.last()
        assertEquals(BotChatLine.Delivery.NotSent("Hermes Agent refused this message (invalid_params)."), refused.delivery)
        model.retry(refused.id, this)
        runCurrent()
        assertEquals(listOf("c1", "c1"), backend.sent.map { it.third })
        assertEquals(BotChatLine.Delivery.Sending, model.state.value.lines.last().delivery)
    }

    @Test fun `a bot without a Bot Chat says so and stops`() = runTest {
        backend.events.close(BackendException.NoBotChat("otto"))
        backgroundScope.launch { model.run() }
        runCurrent()
        assertEquals("\"otto\" has no Bot Chat.", model.state.value.problem)
        assertEquals(1, backend.streamRequests.size)
    }

    @Test fun `a stream told to resync reconnects from nothing at once and reads history afresh`() = runTest {
        started()
        val librarian = Sender(Sender.Kind.BOT, "librarian", "Librarian")
        backend.events.trySend(message(2, "bc_200", librarian, "Seen before the resync.", 200))
        runCurrent()
        backend.page = BotChatPage("otto", "botchat-sess_root_0001", listOf(BotChatMessage("bc_5", null, librarian, "From history.", 5, "")), null)
        val old = backend.events
        backend.events = Channel(Channel.UNLIMITED)
        backend.events.trySend(BotChatEvent.Opened(0, "ep1", false))
        old.trySend(BotChatEvent.Resync(2))
        old.close()
        runCurrent()
        // With no time passing: no backoff before the reconnect, and no after (the buffer lost what it missed).
        assertEquals(listOf(null, null), backend.streamRequests)
        assertEquals(2, backend.historyReads)
        assertEquals(listOf("Librarian" to "From history."), lines())
    }

    @Test fun `a dropped stream reconnects from the last event it saw`() = runTest {
        started()
        backend.events.trySend(BotChatEvent.Working(5, true))
        runCurrent()
        // The stream ends; the model reconnects with its cursor and reads history again on opening.
        val old = backend.events
        backend.events = Channel(Channel.UNLIMITED)
        old.close()
        advanceTimeBy(1_001)  // the first backoff
        runCurrent()
        assertEquals(2, backend.streamRequests.size)
        assertEquals(5L, backend.streamRequests.last()?.seq)
        assertNull(model.state.value.problem)
    }
}
