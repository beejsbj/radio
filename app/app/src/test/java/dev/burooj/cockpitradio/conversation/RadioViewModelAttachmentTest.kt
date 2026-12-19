package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.attachments.AttachmentPolicy
import dev.burooj.cockpitradio.attachments.AttachmentStager
import dev.burooj.cockpitradio.attachments.SharedContent
import dev.burooj.cockpitradio.attachments.StageResult
import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** T-223: Burooj attaches files to a draft, sees why one is refused, and sends; a share fills the composer. */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelAttachmentTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Never reachable, so a sent message stays queued where the test can look at it. */
    private class OfflineBackend : Backend {
        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true))
        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
            throw BackendException.Unreachable(IOException("no route"))
        override suspend fun sendMessage(botId: String, text: String, clientMessageId: String, attachments: List<OutgoingAttachment>): SendReceipt =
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

    /** Stages `source` as a file of that name in the temp folder; a source named "refuse-*" is refused, "big-*" is 30 MB claimed. */
    private val stager = AttachmentStager { source ->
        when {
            source.startsWith("refuse") -> StageResult.Refused("Radio can send photos, PDFs and plain text files.")
            else -> {
                val file = File(tmp.root, "staged-" + source.replace('/', '_')).apply { writeText("bytes of $source") }
                val size = if (source.startsWith("big")) 30L * 1024 * 1024 else file.length()
                StageResult.Staged(StagedAttachment(source.substringAfterLast('/'), if (source.endsWith(".pdf")) "application/pdf" else "image/jpeg", size, file.path))
            }
        }
    }

    private fun model() = RadioViewModel(OfflineBackend(), store, Outbox(store, OfflineBackend()), stager = stager, io = UnconfinedTestDispatcher())

    @Test fun `attached files wait in the draft, in order`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.jpg", "content://a/two.pdf"))

        val draft = runBlocking { model.draft("otto").first() }
        assertEquals(listOf("one.jpg", "two.pdf"), draft.attachments.map { it.name })
        assertNull(draft.notice)
    }

    @Test fun `a file radio doesn't send is left out and the notice says why, the rest stay`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.jpg", "refuse-movie.mp4"))

        val draft = runBlocking { model.draft("otto").first() }
        assertEquals(listOf("one.jpg"), draft.attachments.map { it.name })
        assertEquals("Radio can send photos, PDFs and plain text files.", draft.notice)
        model.dismissNotice("otto")
        assertNull(runBlocking { model.draft("otto").first() }.notice)
    }

    @Test fun `a sixth file is refused`() {
        val model = model()
        model.attach("otto", (1..6).map { "content://a/$it.jpg" })

        val draft = runBlocking { model.draft("otto").first() }
        assertEquals(AttachmentPolicy.MAX_COUNT, draft.attachments.size)
        assertEquals(AttachmentPolicy.tooMany(), draft.notice)
    }

    @Test fun `files past 40 MB together are refused and their copy deleted`() {
        val model = model()
        model.attach("otto", listOf("big-1.pdf", "big-2.pdf"))

        val draft = runBlocking { model.draft("otto").first() }
        assertEquals(1, draft.attachments.size)
        assertEquals("That would make the message over 40 MB.", draft.notice)
        assertFalse("the refused copy is gone", File(tmp.root, "staged-big-2.pdf").exists())
    }

    @Test fun `removing an attachment takes it from the draft and deletes the phone's copy`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.jpg", "content://a/two.jpg"))
        val first = runBlocking { model.draft("otto").first() }.attachments.first()

        model.removeAttachment("otto", first.path)

        assertEquals(listOf("two.jpg"), runBlocking { model.draft("otto").first() }.attachments.map { it.name })
        assertFalse(File(first.path).exists())
    }

    @Test fun `a camera shot's cache copy is deleted once radio has its own`() {
        val cache = tmp.newFile("camera.jpg")
        model().attach("otto", listOf("content://a/shot.jpg"), deleteAfter = cache.path)
        assertFalse(cache.exists())
    }

    @Test fun `sending takes the draft's files with the message and empties the draft`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.jpg"))

        model.send("otto", "what is this?")

        val queued = runBlocking { store.nextPending("otto")!! }
        assertEquals("what is this?", queued.text)
        assertEquals(listOf("one.jpg"), queued.attachments.map { it.name })
        assertTrue(runBlocking { model.draft("otto").first() }.attachments.isEmpty())
    }

    @Test fun `a message may be only a file`() {
        val model = model()
        model.attach("otto", listOf("content://a/one.pdf"))

        model.send("otto", "   ")

        val queued = runBlocking { store.nextPending("otto") }!!
        assertEquals("", queued.text)
        assertEquals(1, queued.attachments.size)
    }

    @Test fun `nothing to say and nothing attached sends nothing`() {
        val model = model()
        model.send("otto", "  ")
        assertNull(runBlocking { store.nextPending("otto") })
    }

    @Test fun `a share is held until a bot takes it, then fills that bot's composer and attaches its files, sending nothing`() {
        val model = model()
        model.offerShare(SharedContent("Look at this\nhttps://example.com/a", listOf("content://a/one.jpg")))
        assertNotNull(model.pendingShare.value)

        model.shareTo("otto")

        assertNull(model.pendingShare.value)
        val draft = runBlocking { model.draft("otto").first() }
        assertEquals("Look at this\nhttps://example.com/a", draft.prefill)
        assertEquals(listOf("one.jpg"), draft.attachments.map { it.name })
        assertNull("nothing reaches the bot until Burooj sends it", runBlocking { store.nextPending("otto") })
        model.consumeDraftText("otto")
        assertNull(runBlocking { model.draft("otto").first() }.prefill)
    }

    @Test fun `leaving a share without a bot drops it`() {
        val model = model()
        model.offerShare(SharedContent("hi", emptyList()))
        model.cancelShare()
        assertNull(model.pendingShare.value)
    }
}
