package dev.burooj.cockpitradio.botchat

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.store.Drain
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** T-268: Burooj's Bot Chat sends go once each, and a refusal for good is never tried again. */
class BotChatOutboxTest {
    private val backend = BotChatTestBackend()
    private val sends = BotChatSends(JdbcSqlDatabase(null), Dispatchers.Unconfined)
    private val outbox = BotChatOutbox(sends, backend)

    private fun state(id: String) = runBlocking { sends.sends("otto").first().single { it.id == id } }

    @Test fun `a refusal for good is marked not sent at once and never sent again`() = runBlocking {
        backend.sendResults += BackendException.Http(422, "Hermes Agent refused this message (invalid_params).")
        sends.queue("otto", "c1", "Ask Librarian.")
        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals(1, backend.sent.size)
        assertEquals(BotChatSend.State.NOT_SENT, state("c1").state)
        assertTrue(state("c1").notSentReason!!.contains("invalid_params"))
    }

    @Test fun `a passing failure stays queued and goes again under the same id, once`() = runBlocking {
        backend.sendResults += BackendException.Http(503, "The gateway did not take the message; send it again.")
        backend.sendResults += BackendException.Unreachable(IOException("no signal"))
        sends.queue("otto", "c1", "Ask Librarian.")
        assertTrue(outbox.drainAll() is Drain.WillRetry)
        assertTrue(outbox.drainAll() is Drain.WillRetry)
        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals(listOf("c1", "c1", "c1"), backend.sent.map { it.third })
        assertEquals(BotChatSend.State.SENT, state("c1").state)
    }

    @Test fun `the same send queued five times goes once`() = runBlocking {
        repeat(5) { sends.queue("otto", "c1", "Ask Librarian.") }
        repeat(5) { outbox.drain("otto") }
        assertEquals(1, backend.sent.size)
    }

    @Test fun `trying again queues a message that was not sent, under its own id`() = runBlocking {
        backend.sendResults += BackendException.NoBotChat("otto")
        sends.queue("otto", "c1", "Hello.")
        outbox.drainAll()
        assertEquals(BotChatSend.State.NOT_SENT, state("c1").state)
        sends.retry("otto", "c1")
        outbox.drainAll()
        assertEquals(listOf("c1", "c1"), backend.sent.map { it.third })
        assertEquals(BotChatSend.State.SENT, state("c1").state)
    }

    @Test fun `a send the busy session's owner may have taken is marked forwarded and never sent again`() = runBlocking {
        backend.sendResults += BackendException.Http(422, "Hermes Agent refused this message (SESSION_OWNER_UNCONFIRMED); sending it again won't help.")
        sends.queue("otto", "c1", "Ask Librarian.")
        outbox.drainAll()
        assertEquals(BotChatSend.State.FORWARDED, state("c1").state)
        sends.retry("otto", "c1")  // nothing to try again: it may already be in the session
        outbox.drainAll()
        assertEquals(1, backend.sent.size)
        assertEquals(BotChatSend.State.FORWARDED, state("c1").state)
    }

    @Test fun `sends wait in order, one bot's apart from another's`() = runBlocking {
        sends.queue("otto", "c1", "one")
        sends.queue("librarian", "c2", "two")
        sends.queue("otto", "c3", "three")
        outbox.drainAll()
        assertEquals(listOf("librarian" to "c2", "otto" to "c1", "otto" to "c3"), backend.sent.map { it.first to it.third })
    }
}
