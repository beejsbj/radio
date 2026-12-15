package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.attachments.AttachmentStager
import dev.burooj.cockpitradio.attachments.StageResult
import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.OutgoingAttachment
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.JdbcSqlDatabase
import dev.burooj.cockpitradio.store.Outbox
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
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/** T-224: the conversation screen's one call for a voice message queues the transcript, in order, as a voice message. */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelVoiceMessageTest {
    /** Never reachable, so what is sent stays queued where the test can look at it. */
    private class OfflineBackend : Backend {
        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true))
        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
            throw BackendException.Unreachable(IOException("no route"))
        override suspend fun sendMessage(botId: String, text: String, clientMessageId: String, attachments: List<OutgoingAttachment>): SendReceipt =
            throw BackendException.Unreachable(IOException("no route"))
        override suspend fun sendVoiceMessage(botId: String, transcript: String, clientMessageId: String): SendReceipt =
            throw BackendException.Unreachable(IOException("no route"))
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?): SendReceipt =
            throw BackendException.Unreachable(IOException("no route"))
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow { awaitCancellation() }
    }

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private val store = ConversationStore(JdbcSqlDatabase(null), UnconfinedTestDispatcher())
    private val stager = AttachmentStager { source ->
        StageResult.Staged(StagedAttachment(source.substringAfterLast('/'), "image/jpeg", 3, File.createTempFile("staged", ".jpg").path))
    }
    private fun model() = RadioViewModel(OfflineBackend(), store, Outbox(store, OfflineBackend()), stager = stager, io = UnconfinedTestDispatcher())

    @Test fun `a voice message shows at once as waiting, as a voice message, with only the words`() {
        val model = model()
        model.sendVoiceMessage("otto", "  remind me about the dentist  ")

        val shown = runBlocking { store.conversation("otto").first().messages.single() }
        assertEquals("remind me about the dentist", shown.text)
        assertEquals(MessageKind.VoiceMessage, shown.kind)
        assertEquals(Delivery.Sending, shown.delivery)
        assertEquals(ContractCodec.VOICE_MESSAGE, runBlocking { store.nextPending("otto") }?.kind)
    }

    @Test fun `messages made one after another stay in that order, typed or spoken`() {
        val model = model()
        model.send("otto", "typed one")
        model.sendVoiceMessage("otto", "spoken two")
        model.sendVoiceMessage("otto", "spoken three")
        model.send("otto", "typed four")

        val shown = runBlocking { store.conversation("otto").first().messages }
        assertEquals(listOf("typed one", "spoken two", "spoken three", "typed four"), shown.map { it.text })
        assertEquals(
            listOf(MessageKind.Text, MessageKind.VoiceMessage, MessageKind.VoiceMessage, MessageKind.Text),
            shown.map { it.kind },
        )
    }

    @Test fun `an empty recording sends nothing`() {
        val model = model()
        model.sendVoiceMessage("otto", "   ")
        assertEquals(emptyList<ChatMessage>(), runBlocking { store.conversation("otto").first().messages })
    }

    @Test fun `files in the draft stay in the draft when a voice message goes`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.jpg"))
        model.sendVoiceMessage("otto", "look at this later")

        assertEquals(listOf("one.jpg"), runBlocking { model.draft("otto").first() }.attachments.map { it.name })
        assertEquals(emptyList<MessageAttachment>(), runBlocking { store.conversation("otto").first().messages.single().attachments })
    }
}
