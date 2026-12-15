package dev.burooj.cockpitradio.conversation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KClass

/**
 * T-238 F3: the window where Burooj sends and backs out within milliseconds. The message is
 * stored, then the screen's scope is cancelled before the system is asked to deliver it. Run
 * step by step on dispatchers the test controls, so the cancellation lands exactly there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelCancelTest {
    /** Runs nothing until told to, one task at a time. */
    private class Manual : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun step() = tasks.removeFirst().run()
    }

    private class Quiet : Backend {
        override suspend fun listBots() = emptyList<Bot>()
        override suspend fun sendText(botId: String, text: String, clientMessageId: String) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = emptyFlow()
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
    }

    private val main = Manual()
    private val io = Manual()
    private val backend = Quiet()
    private val db = JdbcSqlDatabase(null)
    private val store = ConversationStore(db, io)

    /** Reads the same database from the test's own thread, which the stepped dispatchers never serve. */
    private val reader = ConversationStore(db, Dispatchers.Unconfined)
    private var scheduled = 0

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `a message stored just before the screen is cancelled is still handed to the system`() {
        val owner = ViewModelStore()
        val model = ViewModelProvider.create(owner, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T =
                RadioViewModel(backend, store, Outbox(store, backend), OutboxScheduler { scheduled++ }) as T
        })[RadioViewModel::class]
        main.tasks.clear(); io.tasks.clear() // the model's own start-up work is not under test

        model.send("otto", "hello")
        main.step() // the send starts and asks the store to write, on its own thread
        io.step() // the write commits
        owner.clear() // Burooj backs out: the screen's scope is cancelled before the send resumes
        while (main.tasks.isNotEmpty()) main.step()
        while (io.tasks.isNotEmpty()) io.step()

        assertEquals("the message is stored", listOf("otto"), runBlocking { reader.botsWithPending() })
        assertEquals("and the system was asked to deliver it", 1, scheduled)
    }
}
