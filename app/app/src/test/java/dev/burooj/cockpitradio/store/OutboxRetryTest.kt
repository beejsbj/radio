package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * T-267: one message to a busy Otto reached it five times. The cause was in the plugin (it answered
 * "not accepted" for a message the gateway had in fact acted on, and the phone did as told: send again,
 * same id). These pin the phone's half of the bargain: a send the backend has answered is not sent again,
 * however slowly it was answered, and a send that truly failed still is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxRetryTest {
    /** A backend that answers each send after [answerAfterMs], or fails the first [failures] attempts. */
    private class ScriptedBackend(var answerAfterMs: Long = 0, var failures: List<BackendException> = emptyList()) : Backend {
        val attempts = mutableListOf<String>()

        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt {
            attempts += clientMessageId
            delay(answerAfterMs)
            failures.getOrNull(attempts.size - 1)?.let { throw it }
            return SendReceipt(botId, clientMessageId, clientMessageId)
        }

        override suspend fun listBots(): List<Bot> = emptyList()
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) =
            SendReceipt(botId, clientMessageId, clientMessageId)
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = emptyFlow()
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
    }

    private fun TestScopeStore(scope: kotlinx.coroutines.test.TestScope) =
        ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(scope.testScheduler), clock = { "2026-12-14T04:43:00.000Z" })

    @Test fun `a send the gateway is slow to answer is sent once, and the runner doesn't send it again while it waits`() = runTest {
        val backend = ScriptedBackend(answerAfterMs = 50_000) // slower than the runner's longest wait (30 s)
        val store = TestScopeStore(this)
        val outbox = Outbox(store, backend)
        store.queueSend("otto", "maybe ask librarian?", "c_ce081a86c84f4059")

        val runner = launch { OutboxRunner(outbox).run() }
        val worker = launch { outbox.drainAll() }
        repeat(5) { testScheduler.advanceTimeBy(10_000) } // the runner's kicks and waits pass while the answer is awaited
        advanceUntilIdle()
        runner.cancel()
        worker.cancel()

        assertEquals("one send, not one per retry tick", listOf("c_ce081a86c84f4059"), backend.attempts)
        assertEquals("answered, so no longer queued", null, store.nextPending("otto"))
    }

    @Test fun `a send that failed on a dropped connection is tried again under the same id, and nothing is lost`() = runTest {
        val backend = ScriptedBackend(failures = listOf(BackendException.Unreachable(IOException("connection reset"))))
        val store = TestScopeStore(this)
        val outbox = Outbox(store, backend)
        store.queueSend("otto", "maybe ask librarian?", "c_1")

        val first = outbox.drainAll()
        assertTrue("a dropped connection is a retry, not a loss: $first", first is Drain.WillRetry)
        assertEquals("still queued", "c_1", store.nextPending("otto")?.id)

        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals("both attempts carried the same id", listOf("c_1", "c_1"), backend.attempts)
        assertEquals(null, store.nextPending("otto"))
    }

    @Test fun `a 503 saying the gateway did not take the message is retried under the same id`() = runTest {
        val backend = ScriptedBackend(failures = listOf(BackendException.Http(503, "The gateway did not take the message; send it again.")))
        val store = TestScopeStore(this)
        val outbox = Outbox(store, backend)
        store.queueSend("otto", "hello", "c_1")

        assertTrue(outbox.drainAll() is Drain.WillRetry)
        assertEquals(Drain.Done, outbox.drainAll())
        assertEquals(listOf("c_1", "c_1"), backend.attempts)
    }
}
