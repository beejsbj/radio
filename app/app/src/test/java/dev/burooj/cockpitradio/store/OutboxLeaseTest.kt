package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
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

/**
 * T-228: the in-app runner and the background worker never deliver at the same time. If both read
 * the queue before either has marked a message sent, the backend gets the same message twice. The
 * plugin would answer the second copy as a duplicate, but the phone shouldn't send it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxLeaseTest {
    /** A backend whose sends take a while, so a second drain has time to start in the middle of one. */
    private class SlowBackend : Backend {
        val attempts = mutableListOf<String>()
        var inFlight = 0
        var mostInFlight = 0

        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt {
            attempts += clientMessageId
            inFlight++
            mostInFlight = maxOf(mostInFlight, inFlight)
            try {
                delay(100)
            } finally {
                inFlight--
            }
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

    private class CountingScheduler : OutboxScheduler {
        var scheduled = 0
        override fun schedule() { scheduled++ }
    }

    @Test fun `the in-app runner and the worker together send each message once, one at a time`() = runTest {
        val backend = SlowBackend()
        val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val outbox = Outbox(store, backend) // the one outbox of the process: the runner and the worker share it
        store.queueSend("otto", "first", "c_1")
        store.queueSend("otto", "second", "c_2")

        val runner = launch { OutboxRunner(outbox).run() }
        val worker = launch { outbox.drainAll() }
        advanceUntilIdle()
        runner.cancel()
        worker.cancel()

        assertEquals("never two sends in flight", 1, backend.mostInFlight)
        assertEquals("each message reaches the backend once", listOf("c_1", "c_2"), backend.attempts)
        assertEquals(null, store.nextPending("otto"))
    }

    @Test fun `a drain that is cancelled mid-send leaves the lease free and the message queued`() = runTest {
        val backend = SlowBackend()
        val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val outbox = Outbox(store, backend)
        store.queueSend("otto", "hello", "c_1")

        val interrupted = launch { outbox.drainAll() } // the screen goes away while the send is in flight
        testScheduler.runCurrent()
        interrupted.cancel()
        advanceUntilIdle()
        assertEquals("c_1", store.nextPending("otto")?.id)

        outbox.drainAll() // the worker picks it up, with the same id
        assertEquals(listOf("c_1", "c_1"), backend.attempts)
        assertEquals(null, store.nextPending("otto"))
    }

    @Test fun `stopping the app schedules a delivery only when something is queued`() = runTest {
        val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(testScheduler))
        val scheduler = CountingScheduler()

        scheduler.scheduleIfPending(store)
        assertEquals("nothing queued, nothing scheduled", 0, scheduler.scheduled)

        store.queueSend("otto", "hello", "c_1")
        scheduler.scheduleIfPending(store)
        assertTrue("something queued", scheduler.scheduled == 1)
    }

    @Test fun `stopping the app schedules a delivery for a Bot Chat send waiting on its own`() = runTest {
        val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(testScheduler))
        val botChats = dev.burooj.cockpitradio.botchat.BotChatSends(JdbcSqlDatabase(null), UnconfinedTestDispatcher(testScheduler))
        val scheduler = CountingScheduler()
        scheduler.scheduleIfPending(store, botChats)
        assertEquals(0, scheduler.scheduled)
        botChats.queue("otto", "bc-1", "Ask Librarian.")
        scheduler.scheduleIfPending(store, botChats)
        assertEquals("a Bot Chat send waits", 1, scheduler.scheduled)
    }
}
