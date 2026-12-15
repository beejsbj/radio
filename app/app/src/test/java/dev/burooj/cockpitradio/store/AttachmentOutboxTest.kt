package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.OutgoingAttachment
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.burooj.cockpitradio.conversation.Delivery

/**
 * T-223: a message with an attachment, queued on bad signal, is delivered later, and the attachment is
 * not lost on the way (the app was closed, the backend was down), nor kept longer than the outbox needs it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentOutboxTest {
    @get:Rule val tmp = TemporaryFolder()

    /** What the backend was handed: the bytes are read at send time, as a real upload reads them. */
    private data class Delivered(val id: String, val text: String, val files: List<Triple<String, String, String>>)

    private class RecordingBackend : Backend {
        var failWith: BackendException? = null
        var refuseFiles: BackendException? = null
        val delivered = mutableListOf<Delivered>()
        val attempts = mutableListOf<String>()

        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt {
            attempts += clientMessageId
            failWith?.let { throw it }
            delivered += Delivered(clientMessageId, text, emptyList())
            return SendReceipt(botId, clientMessageId, clientMessageId)
        }

        override suspend fun sendMessage(botId: String, text: String, clientMessageId: String, attachments: List<OutgoingAttachment>): SendReceipt {
            if (attachments.isEmpty()) return sendText(botId, text, clientMessageId)
            attempts += clientMessageId
            failWith?.let { throw it }
            refuseFiles?.let { throw it }
            delivered += Delivered(clientMessageId, text, attachments.map { Triple(it.name, it.type, it.file.readText()) })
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

    private fun TestScopeStore(dbFile: java.io.File, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        ConversationStore(JdbcSqlDatabase(dbFile), UnconfinedTestDispatcher(scheduler), clock = { "2026-12-13T10:00:00.000Z" })

    private fun staged(name: String, type: String, body: String): StagedAttachment {
        val file = tmp.newFile("staged-$name")
        file.writeText(body)
        return StagedAttachment(name, type, file.length(), file.path)
    }

    @Test fun `a photo queued on bad signal is delivered later, after the app was closed, and then the phone's copy is deleted`() = runTest {
        val dbFile = tmp.newFile("radio.db")
        val photo = staged("IMG_0042.jpg", "image/jpeg", "pretend-jpeg-bytes")
        val backend = RecordingBackend().apply { failWith = BackendException.Unreachable(java.io.IOException("no signal")) }

        // Burooj sends a photo with a caption; there is no signal.
        val store = TestScopeStore(dbFile, testScheduler)
        store.queueSend("otto", "what is this?", "c_1", listOf(photo))
        assertTrue("the first pass can't reach the backend", Outbox(store, backend).drainAll() is Drain.WillRetry)
        assertEquals(listOf("c_1"), backend.attempts)
        assertTrue("the photo is still on the phone, waiting", java.io.File(photo.path).exists())
        assertEquals("the message is still queued", "c_1", store.nextPending("otto")?.id)
        val shown = store.conversation("otto").first().messages.single()
        assertEquals(Delivery.Sending, shown.delivery)
        assertEquals("IMG_0042.jpg", shown.attachments.single().name)

        // The app is closed. Later the background worker starts in a new process: a new store on the same file.
        val reopened = TestScopeStore(dbFile, testScheduler)
        backend.failWith = null
        assertEquals(Drain.Done, Outbox(reopened, backend).drainAll())

        assertEquals(
            "the backend got the message once, with the photo's bytes, under the same id",
            listOf(Delivered("c_1", "what is this?", listOf(Triple("IMG_0042.jpg", "image/jpeg", "pretend-jpeg-bytes")))),
            backend.delivered,
        )
        assertFalse("the phone keeps no copy once the backend has it", java.io.File(photo.path).exists())
        val after = reopened.conversation("otto").first().messages.single()
        assertEquals(Delivery.Sent, after.delivery)
        assertEquals("the conversation still names it", "IMG_0042.jpg", after.attachments.single().name)
        assertNull("but there is no local file any more", after.attachments.single().localPath)
    }

    @Test fun `an attachment with no words is delivered, and several attachments go in the order they were attached`() = runTest {
        val backend = RecordingBackend()
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "", "c_1", listOf(staged("a.pdf", "application/pdf", "A"), staged("b.txt", "text/plain", "B")))

        assertEquals(Drain.Done, Outbox(store, backend).drainAll())

        assertEquals(listOf(Triple("a.pdf", "application/pdf", "A"), Triple("b.txt", "text/plain", "B")), backend.delivered.single().files)
        assertEquals("", backend.delivered.single().text)
    }

    @Test fun `a message with no attachment still goes as plain text`() = runTest {
        val backend = RecordingBackend()
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "hello", "c_1")
        assertEquals(Drain.Done, Outbox(store, backend).drainAll())
        assertEquals(listOf(Delivered("c_1", "hello", emptyList())), backend.delivered)
    }

    @Test fun `a file the backend refuses is marked not sent with its reason, keeps the file for a retry, and does not block the next message`() = runTest {
        val backend = RecordingBackend()
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        val big = staged("huge.pdf", "application/pdf", "X")
        store.queueSend("otto", "see attached", "c_1", listOf(big))
        store.queueSend("otto", "and this", "c_2")
        backend.refuseFiles = BackendException.Http(413, "Each attachment can be up to 20 MB.")

        assertEquals(Drain.Done, Outbox(store, backend).drain("otto"))

        val messages = store.conversation("otto").first().messages
        assertEquals(Delivery.Failed, messages.first { it.id == "c_1" }.delivery)
        assertEquals("Each attachment can be up to 20 MB.", messages.first { it.id == "c_1" }.problem)
        assertEquals("the message behind it went through", Delivery.Sent, messages.first { it.id == "c_2" }.delivery)
        assertEquals(listOf("c_2"), backend.delivered.map { it.id })
        assertTrue("the file stays, so Retry can send it", java.io.File(big.path).exists())
    }

    @Test fun `a file that is no longer on the phone marks the message not sent instead of retrying for ever`() = runTest {
        val backend = RecordingBackend()
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        val gone = staged("gone.jpg", "image/jpeg", "X")
        store.queueSend("otto", "look", "c_1", listOf(gone))
        java.io.File(gone.path).delete()

        assertEquals(Drain.Done, Outbox(store, backend).drainAll())

        assertTrue("nothing was sent", backend.attempts.isEmpty())
        val shown = store.conversation("otto").first().messages.single()
        assertEquals(Delivery.Failed, shown.delivery)
        assertTrue(shown.problem!!.contains("no longer on this phone"))
    }

    @Test fun `the backend's echo or history saying it has the message also lets the phone's copy go`() = runTest {
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        val photo = staged("p.png", "image/png", "P")
        store.queueSend("otto", "hi", "c_1", listOf(photo))

        store.apply(ConversationEvent.UserMessage(
            1, "otto", "c_1", "c_1", "hi", "2026-12-13T10:00:01.000Z",
            attachments = listOf(dev.burooj.cockpitradio.backend.AttachmentInfo("a_000000000001", "p.png", "image/png", 1)),
        ))

        assertFalse(java.io.File(photo.path).exists())
        val shown = store.conversation("otto").first().messages.single()
        assertEquals("a_000000000001", shown.attachments.single().remoteId)
        assertNull(shown.attachments.single().localPath)
    }

    // T-251: a message refused for good can be let go, with its files, and the conversation says so.
    @Test fun `a message refused for good can be discarded with its files, and the conversation says so`() = runTest {
        val backend = RecordingBackend()
        val db = JdbcSqlDatabase(tmp.newFile("radio.db"))
        val store = ConversationStore(db, UnconfinedTestDispatcher(testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val big = staged("big.pdf", "application/pdf", "BIGBIGBIG")
        val photo = staged("secret-name.png", "image/png", "P")
        store.queueSend("otto", "the report", "c_1", listOf(big, photo))
        backend.refuseFiles = BackendException.Http(413, "Each attachment can be up to 20 MB.")
        Outbox(store, backend).drain("otto")
        assertTrue("held for a retry until Burooj decides", java.io.File(big.path).exists())

        assertTrue(store.discardFailed("otto", "c_1"))

        val shown = store.conversation("otto").first().messages
        assertNull("the message is gone", shown.firstOrNull { it.id == "c_1" })
        assertEquals(listOf("A message that couldn't be sent was discarded, with its files."), shown.map { it.text })
        assertFalse("its files are deleted from the phone", java.io.File(big.path).exists())
        assertFalse(java.io.File(photo.path).exists())
        assertEquals("nothing is held any more", emptySet<String>(), store.heldAttachmentPaths())
        // The file names go too: a row left behind would keep "secret-name.png" on the phone after Burooj let it go.
        assertEquals("no attachment row is left", emptyList<Any>(), db.query("SELECT name FROM attachment"))
    }

    @Test fun `a message with no files is discarded with a note that does not mention files`() = runTest {
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "just words", "c_1")
        store.markNotSent("otto", "c_1", "The backend no longer accepts this phone's key.")

        assertTrue(store.discardFailed("otto", "c_1"))

        assertEquals(listOf("A message that couldn't be sent was discarded."), store.conversation("otto").first().messages.map { it.text })
    }

    @Test fun `a single file is noted as its file`() = runTest {
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        store.queueSend("otto", "look", "c_1", listOf(staged("a.jpg", "image/jpeg", "X")))
        store.markNotSent("otto", "c_1", "too large")

        assertTrue(store.discardFailed("otto", "c_1"))

        assertEquals(listOf("A message that couldn't be sent was discarded, with its file."), store.conversation("otto").first().messages.map { it.text })
    }

    @Test fun `only a message marked not sent can be discarded, so a sending one is never lost this way`() = runTest {
        val store = TestScopeStore(tmp.newFile("radio.db"), testScheduler)
        val photo = staged("a.jpg", "image/jpeg", "X")
        store.queueSend("otto", "look", "c_1", listOf(photo))

        assertFalse(store.discardFailed("otto", "c_1"))
        assertFalse(store.discardFailed("otto", "no-such-message"))

        assertEquals(Delivery.Sending, store.conversation("otto").first().messages.single().delivery)
        assertTrue(java.io.File(photo.path).exists())
    }

    // T-251 (Opus's note on #23): the start-up sweep's one call had no direct test, and on a cold start it is what opens the database.
    @Test fun `the files held for undelivered messages are read from a fresh store, off the caller's thread`() = runTest {
        val dbFile = tmp.newFile("radio.db")
        val first = TestScopeStore(dbFile, testScheduler)
        val a = staged("a.jpg", "image/jpeg", "A")
        val b = staged("b.pdf", "application/pdf", "B")
        first.queueSend("otto", "two", "c_1", listOf(a, b))

        val fresh = TestScopeStore(dbFile, testScheduler) // a process start: nothing opened yet
        assertEquals(setOf(a.path, b.path), fresh.heldAttachmentPaths())

        fresh.markSent("otto", "c_1")
        assertEquals("a delivered message's files are no longer held", emptySet<String>(), fresh.heldAttachmentPaths())
    }
}
