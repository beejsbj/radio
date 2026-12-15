package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import kotlin.reflect.KClass
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import dev.burooj.cockpitradio.conversation.Delivery
import java.io.IOException

/** The screen-facing state: following the open conversation, and opening and closing it. */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelTest {
    /** Each bot's stream opens at once and then stays quiet until it is cancelled. */
    private class QuietBackend : Backend {
        val open = mutableSetOf<String>()

        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true), Bot("rose", "Rose", null, null, null, false))

        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
            if (botId == "rose") throw BackendException.Unreachable(IOException("no route to host"))
            else SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?): SendReceipt =
            SendReceipt(botId, clientMessageId, clientMessageId)

        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit

        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
            open += botId
            try {
                emit(ConversationEvent.StreamOpened(after?.seq ?: 0, botId, "e1", restarted = false))
                awaitCancellation()
            } finally {
                open -= botId
            }
        }
    }

    private val backend = QuietBackend()

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private class CountingScheduler : OutboxScheduler {
        var scheduled = 0
        override fun schedule() { scheduled++ }
    }

    private val scheduler = CountingScheduler()
    private val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher())

    private fun model() = RadioViewModel(backend, store, Outbox(store, backend), scheduler)

    @Test fun `a send that can't be delivered shows on its own bot, not on the open one`() {
        val model = model()
        model.open("otto")

        model.send("rose", "hello")

        // Otto's screen is untouched: still connected, no problem.
        assertTrue(model.status.value.connected)
        assertNull(model.status.value.problem)
        // Rose's message waits in her conversation, shown as not yet sent.
        val rose = runBlocking { model.conversation("rose").first().messages }
        assertEquals(listOf("hello"), rose.map { it.text })
        assertEquals(Delivery.Sending, rose.single().delivery)
    }

    @Test fun `a message sent just before backing out is handed to the background worker`() {
        val owner = ViewModelStore()
        val model = ViewModelProvider.create(owner, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T = model() as T
        })[RadioViewModel::class]

        model.send("rose", "hello") // Rose is unreachable, so it stays queued
        owner.clear() // Burooj backs out: the screen's runner stops with the view model

        assertEquals("the worker has been asked to deliver it", 1, scheduler.scheduled)
        assertEquals("rose", runBlocking { store.botsWithPending() }.single())
    }

    @Test fun `trying a failed message again also hands it to the background worker`() {
        val model = model()
        model.send("rose", "hello")
        val id = runBlocking { store.nextPending("rose")!!.id }
        scheduler.scheduled = 0

        model.retry("rose", id)

        assertEquals(1, scheduler.scheduled)
    }

    @Test fun `closing the open bot stops its stream, and closing another bot does not`() {
        val model = model()
        model.open("otto")

        model.close("rose") // a screen for another bot going away late
        assertEquals(setOf("otto"), backend.open)

        model.close("otto")
        assertEquals(emptySet<String>(), backend.open)
    }

    @Test fun `the open conversation is the one a reply needs no notification for`() {
        val model = model()

        model.open("otto")
        assertEquals("otto", dev.burooj.cockpitradio.push.VisibleConversation.botId)

        model.close("rose") // a late close of another bot changes nothing
        assertEquals("otto", dev.burooj.cockpitradio.push.VisibleConversation.botId)

        model.close("otto")
        assertNull(dev.burooj.cockpitradio.push.VisibleConversation.botId)
    }
}
