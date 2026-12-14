package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.push.VisibleConversation
import dev.burooj.cockpitradio.store.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * The home's bot list (T-269): an offline start comes back online by itself, and opening a conversation is
 * what marks it read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelBotsTest {
    /** A backend whose bot list fails while [reachable] is false. Streams open and stay quiet. */
    private class FlakyBackend : Backend {
        var reachable = false
        var asked = 0

        override suspend fun listBots(): List<Bot> {
            asked++
            if (!reachable) throw BackendException.Unreachable(IOException("no route to host"))
            return listOf(otto, rose)
        }

        override suspend fun sendText(botId: String, text: String, clientMessageId: String) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
            emit(ConversationEvent.StreamOpened(after?.seq ?: 0, botId, "e1", restarted = false))
            awaitCancellation()
        }
    }

    private val main = UnconfinedTestDispatcher()
    private val backend = FlakyBackend()
    private val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher(main.scheduler))

    @Before fun setUp() {
        Dispatchers.setMain(main)
        // Bots stored by an earlier run, so a start without signal has something to show.
        runBlocking { store.saveBots(listOf(otto, rose)) }
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun model() = RadioViewModel(backend, store, Outbox(store, backend))

    private fun RadioViewModel.offline() = (bots.value as BotsState.Loaded).offline

    private fun advanceSeconds(seconds: Long) {
        main.scheduler.advanceTimeBy(seconds * 1_000)
        main.scheduler.runCurrent()
    }

    @Test fun `an offline home comes back online by itself once the backend answers`() {
        val model = model()
        assertEquals(true, model.offline())

        backend.reachable = true
        advanceSeconds(RadioViewModel.BOT_RETRY_FIRST_SECONDS)

        assertEquals(BotsState.Loaded(listOf(otto, rose)), model.bots.value)
    }

    @Test fun `while the backend stays away, each retry waits longer than the last, and they stop`() {
        model()
        assertEquals(1, backend.asked)

        advanceSeconds(RadioViewModel.BOT_RETRY_FIRST_SECONDS - 1)
        assertEquals("nothing before the first wait is up", 1, backend.asked)
        advanceSeconds(1)
        assertEquals(2, backend.asked)
        advanceSeconds(RadioViewModel.BOT_RETRY_FIRST_SECONDS)
        assertEquals("the second wait is twice the first", 2, backend.asked)
        advanceSeconds(RadioViewModel.BOT_RETRY_FIRST_SECONDS)
        assertEquals(3, backend.asked)

        // An hour later the automatic retries have given up; a reconnect, the pill or coming back to the app asks again.
        advanceSeconds(3_600)
        val settled = backend.asked
        advanceSeconds(3_600)
        assertEquals(settled, backend.asked)
    }

    @Test fun `a reconnect, a tap on the offline pill, or coming back to the app asks again at once`() {
        val model = model()
        backend.reachable = true
        model.networkAvailable()
        assertEquals(false, model.offline())

        backend.reachable = false
        model.refreshBots() // from the pill
        assertEquals(true, model.offline())
        backend.reachable = true
        model.refreshBots()
        assertEquals(false, model.offline())
    }

    @Test fun `asking again while still offline keeps the offline pill, without a flash of online`() {
        val model = model()
        val seen = mutableListOf<BotsState>()
        val watch = CoroutineScope(main).launch { model.bots.collect { seen += it } }

        model.refreshBots()
        model.networkAvailable()

        watch.cancel()
        assertEquals(listOf(BotsState.Loaded(listOf(otto, rose), offline = true)), seen.distinct())
    }

    @Test fun `opening a conversation marks it read, and closing it marks what arrived while it was open`() {
        val model = model()
        runBlocking { store.apply(HistoryPage("otto", listOf(reply(1, "m1", "2026-12-14T09:00:00.000Z")), null)) }
        assertEquals(1, unread("otto"))

        model.open("otto")
        assertEquals(0, unread("otto"))

        runBlocking { store.apply(HistoryPage("otto", listOf(reply(2, "m2", "2026-12-14T09:01:00.000Z")), null)) }
        assertEquals(1, unread("otto"))
        model.close("otto")
        assertEquals(0, unread("otto"))
    }

    @Test fun `switching straight to another conversation reads the first one it leaves and opens the second read`() {
        val model = model()
        runBlocking {
            store.apply(HistoryPage("otto", listOf(reply(1, "o1", "2026-12-14T09:00:00.000Z")), null))
            store.apply(HistoryPage("rose", listOf(reply(1, "r1", "2026-12-14T09:00:00.000Z")), null))
        }
        model.open("otto")
        runBlocking { store.apply(HistoryPage("otto", listOf(reply(2, "o2", "2026-12-14T09:01:00.000Z")), null)) }
        assertEquals("a reply arrived while Otto's was open", 1, unread("otto"))

        // A tap on Rose's notification: her screen opens while Otto's is still fading out, so no close("otto") comes first.
        model.open("rose")
        assertEquals("Rose's opens read", 0, unread("rose"))
        assertEquals("what arrived in Otto's while he had it open was seen", 0, unread("otto"))

        // Otto's screen's own close comes late and must leave Rose's conversation open.
        model.close("otto")
        assertEquals("rose", VisibleConversation.botId)
        model.close("rose")
    }

    @Test fun `closing a conversation forgets its stream's status, so the next one opens clean`() {
        val model = model()
        model.open("otto")
        assertEquals(true, model.status.value.connected)

        model.close("otto")

        assertEquals(SyncStatus(), model.status.value)
    }

    private fun unread(bot: String) = runBlocking { store.summaries().first().getValue(bot).unread }

    private fun reply(position: Long, id: String, at: String) =
        HistoryMessage(position, id, false, "hello", complete = true, createdAt = at)

    private companion object {
        val otto = Bot("otto", "Otto", null, null, null, true)
        val rose = Bot("rose", "Rose", null, null, null, false)
    }
}
