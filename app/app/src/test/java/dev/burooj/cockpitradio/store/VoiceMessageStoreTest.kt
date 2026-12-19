package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * T-224: voice messages queue while the bot is busy, go out in the order they were made, and the reply comes
 * back in the same form as the message. Only the transcript is stored or sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceMessageStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    /** What reached the backend, in order, with the form each arrived in. */
    private data class Sent(val id: String, val text: String, val kind: String)

    private class RecordingBackend : Backend {
        var failWith: BackendException? = null
        val sent = mutableListOf<Sent>()

        private fun take(botId: String, text: String, id: String, kind: String): SendReceipt {
            failWith?.let { throw it }
            sent += Sent(id, text, kind)
            return SendReceipt(botId, id, id)
        }

        override suspend fun sendText(botId: String, text: String, clientMessageId: String) = take(botId, text, clientMessageId, ContractCodec.TEXT)
        override suspend fun sendVoiceMessage(botId: String, transcript: String, clientMessageId: String) =
            take(botId, transcript, clientMessageId, ContractCodec.VOICE_MESSAGE)
        override suspend fun listBots(): List<Bot> = emptyList()
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) =
            take(botId, transcript, clientMessageId, ContractCodec.VOICE_TURN)
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = emptyFlow()
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
    }

    private fun storeOn(dbFile: java.io.File, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        ConversationStore(JdbcSqlDatabase(dbFile), UnconfinedTestDispatcher(scheduler), clock = { "2026-12-13T10:00:00.000Z" })

    private fun voice(id: String, text: String) = ConversationEvent.UserMessage(1, "otto", id, id, text, "2026-12-13T10:00:00.500Z", ContractCodec.VOICE_MESSAGE)

    @Test fun `messages made while the bot is busy or unreachable wait, and go out in the order they were made, each in its own form`() = runTest {
        val backend = RecordingBackend().apply { failWith = BackendException.Unreachable(IOException("no signal")) }
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "typed first", "c_1")
        store.queueSend("otto", "spoken second", "c_2", kind = ContractCodec.VOICE_MESSAGE)
        store.queueSend("otto", "spoken third", "c_3", kind = ContractCodec.VOICE_MESSAGE)
        store.queueSend("otto", "typed fourth", "c_4")

        assertTrue("nothing gets through while it can't be reached", Outbox(store, backend).drainAll() is Drain.WillRetry)
        assertEquals("and nothing is sent out of order past the one that failed", emptyList<Sent>(), backend.sent)
        assertEquals("c_1", store.nextPending("otto")?.id)

        backend.failWith = null
        assertEquals(Drain.Done, Outbox(store, backend).drainAll())

        assertEquals(
            listOf(
                Sent("c_1", "typed first", ContractCodec.TEXT),
                Sent("c_2", "spoken second", ContractCodec.VOICE_MESSAGE),
                Sent("c_3", "spoken third", ContractCodec.VOICE_MESSAGE),
                Sent("c_4", "typed fourth", ContractCodec.TEXT),
            ),
            backend.sent,
        )
    }

    @Test fun `a voice message that can't be delivered yet holds back the ones behind it`() = runTest {
        val backend = RecordingBackend()
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "spoken", "c_1", kind = ContractCodec.VOICE_MESSAGE)
        store.queueSend("otto", "typed", "c_2")
        backend.failWith = BackendException.Unreachable(IOException("no signal"))

        assertTrue(Outbox(store, backend).drainAll() is Drain.WillRetry)
        assertEquals(emptyList<Sent>(), backend.sent)
        assertEquals("the voice message is still first in line", "c_1", store.nextPending("otto")?.id)
    }

    @Test fun `a voice message stays one after the app is closed, whether it is waiting or sent`() = runTest {
        val dbFile = tmp.newFile("radio.db")
        val first = storeOn(dbFile, testScheduler)
        first.queueSend("otto", "remind me about the dentist", "c_1", kind = ContractCodec.VOICE_MESSAGE)
        first.queueSend("otto", "and a typed one", "c_2")

        val reopened = storeOn(dbFile, testScheduler)
        assertEquals(ContractCodec.VOICE_MESSAGE, reopened.nextPending("otto")?.kind)
        val shown = reopened.conversation("otto").first().messages
        assertEquals(listOf(MessageKind.VoiceMessage, MessageKind.Text), shown.map { it.kind })
        assertEquals("only the words are kept", "remind me about the dentist", shown.first().text)
        assertEquals(Delivery.Sending, shown.first().delivery)

        val backend = RecordingBackend()
        assertEquals(Drain.Done, Outbox(reopened, backend).drainAll())
        assertEquals(listOf(ContractCodec.VOICE_MESSAGE, ContractCodec.TEXT), backend.sent.map { it.kind })
        val after = storeOn(dbFile, testScheduler).conversation("otto").first().messages
        assertEquals(listOf(MessageKind.VoiceMessage, MessageKind.Text), after.map { it.kind })
        assertTrue(after.all { it.delivery == Delivery.Sent })
    }

    @Test fun `the bot's echo of a voice message does not turn it back into text`() = runTest {
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "hello there", "c_1", kind = ContractCodec.VOICE_MESSAGE)
        store.apply(voice("c_1", "hello there"))

        val shown = store.conversation("otto").first().messages.single()
        assertEquals(MessageKind.VoiceMessage, shown.kind)
        assertEquals(Delivery.Sent, shown.delivery)
    }

    @Test fun `a voice message that history brings in from another device is shown as one`() = runTest {
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.apply(
            HistoryPage(
                "otto",
                listOf(
                    HistoryMessage(1, "m1", true, "from the other phone", true, "2026-12-13T09:00:00.001Z", ContractCodec.VOICE_MESSAGE),
                    HistoryMessage(2, "m2", false, "Sure.", true, "2026-12-13T09:00:00.002Z", ContractCodec.VOICE_REPLY),
                    HistoryMessage(3, "m3", true, "typed", true, "2026-12-13T09:00:00.003Z"),
                    HistoryMessage(4, "m4", false, "ok", true, "2026-12-13T09:00:00.004Z"),
                ),
                null,
            ),
        )
        assertEquals(
            listOf(MessageKind.VoiceMessage, MessageKind.VoiceReply, MessageKind.Text, MessageKind.Text),
            store.conversation("otto").first().messages.map { it.kind },
        )
    }

    @Test fun `a reply marked as a voice reply is shown as one while it grows and when it is done, and a typed message's reply stays text`() = runTest {
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.apply(ConversationEvent.BotText(1, "otto", "r1", "t1", "Sur", complete = false, at = "2026-12-13T09:00:01.000Z", kind = ContractCodec.VOICE_REPLY))
        assertEquals(MessageKind.VoiceReply, store.conversation("otto").first().messages.single().kind)
        store.apply(ConversationEvent.BotText(2, "otto", "r1", "t1", "Sure thing.", complete = true, at = "2026-12-13T09:00:02.000Z", kind = ContractCodec.VOICE_REPLY))
        store.apply(ConversationEvent.BotText(3, "otto", "r2", "t2", "Typed answer.", complete = true, at = "2026-12-13T09:00:03.000Z"))

        val shown = store.conversation("otto").first().messages
        assertEquals(listOf("Sure thing.", "Typed answer."), shown.map { it.text })
        assertEquals(listOf(MessageKind.VoiceReply, MessageKind.Text), shown.map { it.kind })
    }

    @Test fun `with the backend in the loop the voice message arrives as a transcript of its own kind, and the reply comes back in the same form`() = runTest {
        val backend = FakeBackend.fromFixtures(withRecordedStream = false)
        val store = storeOn(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "what is on today", "c_1", kind = ContractCodec.VOICE_MESSAGE)
        store.queueSend("otto", "and a typed one", "c_2")
        assertEquals(Drain.Done, Outbox(store, backend).drainAll())

        assertEquals(
            listOf("c_1" to ContractCodec.VOICE_MESSAGE, "c_2" to ContractCodec.TEXT),
            backend.delivered.map { it.clientMessageId to it.kind },
        )
        // The bot answers the voice message in a voice reply and the typed one in text (what the plugin does).
        backend.botSays("otto", "r1", "Two meetings.", turnId = "t1", kind = ContractCodec.VOICE_REPLY)
        backend.botSays("otto", "r2", "Noted.", turnId = "t2")
        backend.events("otto", null).collect { store.apply(it) }

        assertEquals(
            listOf(MessageKind.VoiceMessage, MessageKind.Text, MessageKind.VoiceReply, MessageKind.Text),
            store.conversation("otto").first().messages.filter { !it.text.isBlank() }.map { it.kind },
        )
    }
}
