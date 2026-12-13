package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** T-223: the client's half of the contract's attachment upload, against the plugin's recorded answers. */
class HermesBackendAttachmentTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    private fun file(name: String, body: String) = tmp.newFile(name).also { it.writeText(body) }

    @Test fun `sends the text and each file as a form, with the key, and reads the receipt`() = runTest {
        respond(202, Fixtures.read("message-accepted-attachment.json"))

        val receipt = backend.sendMessage(
            "otto", "what is this?", "c1",
            listOf(OutgoingAttachment("IMG_0042.jpg", "image/jpeg", file("p.jpg", "JPEGBYTES")),
                OutgoingAttachment("notes.md", "text/markdown", file("n.md", "# notes"))),
        )

        assertEquals(SendReceipt("otto", "c1", "c1"), receipt)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/bots/otto/messages", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("multipart/form-data; boundary="))
        val body = request.body!!.utf8()
        assertTrue(body.contains("name=\"client_message_id\"\r\n\r\nc1\r\n"))
        assertTrue(body.contains("name=\"text\"\r\n\r\nwhat is this?\r\n"))
        assertTrue(body.contains("name=\"attachment\"; filename=\"IMG_0042.jpg\"\r\nContent-Type: image/jpeg"))
        assertTrue(body.contains("JPEGBYTES"))
        assertTrue(body.contains("name=\"attachment\"; filename=\"notes.md\"\r\nContent-Type: text/markdown"))
        assertTrue("the files go in the order they were attached", body.indexOf("IMG_0042.jpg") < body.indexOf("notes.md"))
    }

    @Test fun `a message with no words sends no text part`() = runTest {
        respond(202, Fixtures.read("message-accepted-attachment.json"))
        backend.sendMessage("otto", "", "c1", listOf(OutgoingAttachment("a.png", "image/png", file("a.png", "PNG"))))
        assertFalse(server.takeRequest().body!!.utf8().contains("name=\"text\""))
    }

    @Test fun `with no attachment it is the plain JSON send`() = runTest {
        respond(202, Fixtures.read("message-accepted.json"))
        backend.sendMessage("otto", "hello", "c1", emptyList())
        val request = server.takeRequest()
        assertEquals("application/json; charset=utf-8", request.headers["Content-Type"])
        assertEquals("""{"text":"hello","client_message_id":"c1"}""", request.body!!.utf8())
    }

    @Test fun `a file that is too large is refused for good, in the backend's words`() = runTest {
        respond(413, Fixtures.read("attachment-too-large.json"))
        try {
            backend.sendMessage("otto", "x", "c1", listOf(OutgoingAttachment("big.pdf", "application/pdf", file("b.pdf", "X"))))
            fail("expected a refusal")
        } catch (e: BackendException.Http) {
            assertEquals(413, e.status)
            assertFalse("retrying can't help", e.retryable)
            assertEquals("Each attachment can be up to 20 MB, and a message up to 40 MB in all.", e.message)
        }
    }

    @Test fun `a type the backend does not take is refused for good, in the backend's words`() = runTest {
        respond(415, Fixtures.read("attachment-unsupported.json"))
        try {
            backend.sendMessage("otto", "x", "c1", listOf(OutgoingAttachment("a.exe", "application/octet-stream", file("a.exe", "MZ"))))
            fail("expected a refusal")
        } catch (e: BackendException.Http) {
            assertEquals(415, e.status)
            assertFalse(e.retryable)
            assertTrue(e.message!!.startsWith("Radio can send photos"))
        }
    }

    @Test fun `fetches an attachment's bytes with the key, and a missing one is null`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body("PNGBYTES").build())
        assertEquals("PNGBYTES", String(backend.attachment("otto", "a_000000000001")!!))
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/bots/otto/attachments/a_000000000001", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])

        respond(404, """{"error":{"code":"not_found","message":"That attachment isn't kept here (any more)."}}""")
        assertNull(backend.attachment("otto", "a_000000000002"))
    }

    @Test fun `history and the stream carry what Burooj attached`() = runTest {
        respond(200, Fixtures.read("history-attachment.json"))
        val message = backend.history("otto").messages.single()
        assertEquals(listOf(AttachmentInfo("a_000000000001", "IMG_0042.jpg", "image/jpeg", 51)), message.attachments)

        val echo = ContractCodec.decodeEvent(Fixtures.read("message-user-attachment.json")) as ConversationEvent.UserMessage
        assertEquals("what is this?", echo.text)
        assertEquals(listOf(AttachmentInfo("a_000000000001", "IMG_0042.jpg", "image/jpeg", 51)), echo.attachments)
    }

    @Test fun `a message with no attachments reads as none`() {
        val echo = ContractCodec.decodeEvent(Fixtures.read("message-user-attachment.json").replace("\"attachments\"", "\"other\""))
            as ConversationEvent.UserMessage
        assertEquals(emptyList<AttachmentInfo>(), echo.attachments)
    }
}
