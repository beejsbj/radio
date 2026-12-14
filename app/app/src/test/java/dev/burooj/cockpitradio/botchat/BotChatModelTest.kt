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
import kotlinx.coroutines.runBlocking
import dev.burooj.cockpitradio.backend.StreamCursor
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
        // The plugin's echo of a Radio send carries no position: the backend never sends one with it.
        backend.events.trySend(message(2, "c1", Sender.Burooj, "Ask Librarian about the map.", null))
        runCurrent()
        assertEquals(1, lines().count { it.second == "Ask Librarian about the map." })
        assertEquals(BotChatLine.Delivery.Stored, model.state.value.lines.last().delivery)
    }

    @Test fun `Burooj's ask stays above the reply that answers it`() = runTest {
        started()
        model.send("Ask Librarian.", this)
        runCurrent()
        backend.events.trySend(message(2, "c1", Sender.Burooj, "Ask Librarian.", null))
        val librarian = Sender(Sender.Kind.BOT, "librarian", "Librarian")
        backend.events.trySend(message(3, "bc_900", librarian, "Librarian says Friday.", 900))
        runCurrent()
        assertEquals(listOf("Ask Librarian.", "Librarian says Friday."), lines().map { it.second }.takeLast(2))
    }

    @Test fun `sends cut from the session by a compaction never come back as sending`() = runTest {
        // Twenty taken before the screen opened, and two taken while it is open: none in the compacted session.
        runBlocking { (1..20).forEach { sends.queue("otto", "old$it", "Old $it."); sends.markSent("otto", "old$it") } }
        started()
        model.send("New 1.", this)
        model.send("New 2.", this)
        runCurrent()
        // Hermes Agent compacts the Bot Chat: a new segment, read afresh.
        backend.events.trySend(message(9, "bc_1", Sender(Sender.Kind.NOTICE, null, "Hermes Agent"), "Context compacted.", 1, logId = "botchat-compacted"))
        runCurrent()
        val fromOutbox = model.state.value.lines.filter { it.id.startsWith("old") || it.id in setOf("c1", "c2") }
        assertEquals(emptyList<BotChatLine>(), fromOutbox)
        assertEquals(0, model.state.value.lines.count { it.delivery == BotChatLine.Delivery.Sending })
    }

    @Test fun `a backend that stays down is handed to the system once per outage, not on every retry`() = runTest {
        var scheduled = 0
        val scheduling = BotChatModel("otto", backend, sends, BotChatOutbox(sends, backend), schedule = { scheduled++ }, newId = { "s${++ids}" })
        backgroundScope.launch { scheduling.run() }
        runCurrent()
        repeat(4) { backend.sendResults += BackendException.Http(503, "draining") }
        scheduling.send("Hello.", this)
        runCurrent()
        advanceTimeBy(1_001 + 2_001 + 4_001)
        runCurrent()
        assertEquals(4, backend.sent.size)
        assertEquals("once as it was queued, once for the outage", 2, scheduled)
    }

    @Test fun `following stops and starts again from the last event seen`() = runTest {
        val shown = backgroundScope.launch { model.deliverWhileShown() }
        var following = backgroundScope.launch { model.follow() }
        backend.events.trySend(BotChatEvent.Opened(0, "ep1", false))
        backend.events.trySend(BotChatEvent.Working(5, true))
        runCurrent()
        following.cancel()  // the app goes to the background
        runCurrent()
        assertEquals(0, backend.openStreams)
        assertEquals(false, model.state.value.connected)
        following = backgroundScope.launch { model.follow() }  // and comes back
        runCurrent()
        assertEquals(StreamCursor("ep1", 5), backend.streamRequests.last())
        following.cancel()
        shown.cancel()
    }

    @Test fun `a quick stop and start ends connected, not reconnecting`() = runTest {
        backend.closeDelayMs = 100
        val before = backgroundScope.launch { model.follow() }
        backend.events.trySend(BotChatEvent.Opened(0, "ep1", false))
        runCurrent()
        before.cancel()  // stopped; its stream takes a moment to close
        backend.events = Channel<BotChatEvent>(Channel.UNLIMITED).also { it.trySend(BotChatEvent.Opened(0, "ep1", false)) }
        backgroundScope.launch { model.follow() }  // and started again at once
        advanceTimeBy(200)
        runCurrent()
        assertEquals(true, model.state.value.connected)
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
        // Taken this time: it shows as said, not as on its way, and offers no Try again.
        assertEquals(BotChatLine.Delivery.Stored, model.state.value.lines.last().delivery)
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

    @Test fun `a send accepted before the screen opened never shows as sending, even outside the newest page`() = runTest {
        runBlocking { sends.queue("otto", "c_old", "Said long ago."); sends.markSent("otto", "c_old") }
        started()
        assertEquals(0, lines().count { it.second == "Said long ago." })
        assertEquals(0, model.state.value.lines.count { it.delivery == BotChatLine.Delivery.Sending })
    }

    @Test fun `a forwarded send stored under a row id shows once, as stored`() = runTest {
        runBlocking { sends.queue("otto", "c_fwd", "Forwarded words."); sends.markSent("otto", "c_fwd") }
        backend.page = backend.page.copy(messages = backend.page.messages +
            BotChatMessage("bc_200", null, Sender.Burooj, "Forwarded words.", 200, ""))
        started()
        assertEquals(listOf(BotChatLine.Delivery.Stored), model.state.value.lines.filter { it.text == "Forwarded words." }.map { it.delivery })
    }

    @Test fun `a send accepted while the screen is open shows without Sending until the session is read again`() = runTest {
        started()
        model.send("Hello there.", this)
        runCurrent()
        assertEquals(listOf(BotChatLine.Delivery.Stored), model.state.value.lines.filter { it.text == "Hello there." }.map { it.delivery })
        // A history read after it was accepted is the session's word on it: the outbox's copy is no longer shown.
        val old = backend.events
        backend.events = Channel(Channel.UNLIMITED)
        backend.events.trySend(BotChatEvent.Opened(0, "ep1", false))
        old.close()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(0, lines().count { it.second == "Hello there." })
    }

    @Test fun `a send the busy session's owner may have taken offers no retry, and its stored copy replaces it`() = runTest {
        started()
        backend.sendResults += BackendException.Http(422, "Hermes Agent refused this message (SESSION_OWNER_UNCONFIRMED); sending it again won't help.")
        model.send("Ask Librarian about the map.", this)
        runCurrent()
        val forwarded = model.state.value.lines.last()
        assertEquals(BotChatLine.Delivery.Forwarded, forwarded.delivery)
        model.retry(forwarded.id, this)
        runCurrent()
        assertEquals("never sent a second time", 1, backend.sent.size)
        // The owner stored it under an id of its own: the same words from Burooj, now in the session.
        backend.events.trySend(message(9, "bc_300", Sender.Burooj, "Ask Librarian about the map.", 300))
        runCurrent()
        assertEquals(listOf(BotChatLine.Delivery.Stored), model.state.value.lines.filter { it.text == "Ask Librarian about the map." }.map { it.delivery })
    }

    @Test fun `a send is handed to the system as it is queued`() = runTest {
        var scheduled = 0
        val scheduling = BotChatModel("otto", backend, sends, BotChatOutbox(sends, backend), schedule = { scheduled++ }, newId = { "s${++ids}" })
        backgroundScope.launch { scheduling.run() }
        runCurrent()
        scheduling.send("Hello.", this)
        runCurrent()
        assertEquals(1, scheduled)
    }

    @Test fun `a stream that drops before any event reconnects without after`() = runTest {
        started()
        val old = backend.events
        backend.events = Channel(Channel.UNLIMITED)
        old.close()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf(null, null), backend.streamRequests)
    }

    @Test fun `a second resync in a row waits before reconnecting`() = runTest {
        started()
        val first = backend.events
        val second = Channel<BotChatEvent>(Channel.UNLIMITED)
        backend.events = second
        first.trySend(BotChatEvent.Resync(1))
        first.close()
        runCurrent()
        assertEquals(2, backend.streamRequests.size)
        backend.events = Channel(Channel.UNLIMITED)
        second.trySend(BotChatEvent.Resync(2))
        second.close()
        runCurrent()
        assertEquals("no tight loop", 2, backend.streamRequests.size)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(3, backend.streamRequests.size)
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
