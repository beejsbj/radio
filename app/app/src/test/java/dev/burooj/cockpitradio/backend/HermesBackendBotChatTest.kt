package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** T-268: the Bot Chat routes over HTTP, behind the device key, and what a refusal means for a retry. */
class HermesBackendBotChatTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()
    private val logged = mutableListOf<String>()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" }, log = { logged += it })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String, type: String = "application/json") =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", type).body(body).build())

    private suspend fun refusal(code: Int, error: String): BackendException {
        respond(code, """{"error":{"code":"$error","message":"refused ($error)"}}""")
        return try {
            backend.sendBotChat("otto", "Ask Librarian.", "c1")
            fail("expected a refusal")
            error("unreachable")
        } catch (e: BackendException) {
            e
        }
    }

    @Test fun `history is read from the bot's Bot Chat with the device key`() = runTest {
        respond(200, Fixtures.read("bot-chat-history.json"))
        val page = backend.botChatHistory("otto", before = 120, limit = 20)
        assertEquals(6, page.messages.size)
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/bots/otto/bot-chat/history", request.url.encodedPath)
        assertEquals("20", request.url.queryParameter("limit"))
        assertEquals("120", request.url.queryParameter("before"))
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
    }

    @Test fun `a send goes to the Bot Chat as text, under its id`() = runTest {
        respond(202, Fixtures.read("bot-chat-message-accepted.json"))
        val receipt = backend.sendBotChat("otto", "Ask Librarian when the atlas is due.", "c_map")
        assertEquals(SendReceipt("otto", "c_map", "c_map"), receipt)  // as the fixture answers
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/bots/otto/bot-chat/messages", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertEquals("""{"text":"Ask Librarian when the atlas is due.","client_message_id":"c_map"}""", request.body!!.utf8())
    }

    @Test fun `a refusal for good is never retried, and only a passing failure is`() = runTest {
        val refused = refusal(422, "bot_chat_refused")
        assertTrue(refused is BackendException.Http && refused.status == 422)
        assertFalse("a 422 must not be retried", refused.retryable)
        assertFalse(refusal(409, "idempotency_key_conflict").retryable)
        assertTrue(refusal(404, "no_bot_chat") is BackendException.NoBotChat)
        assertFalse(refusal(404, "no_bot_chat").retryable)
        assertTrue("a 503 may pass", refusal(503, "not_accepted").retryable)
        respond(422, Fixtures.read("bot-chat-message-refused.json"))
        try {
            backend.sendBotChat("otto", "x", "c2")
        } catch (e: BackendException) {
            assertTrue(e.message!!.contains("invalid_params"))
        }
    }

    @Test fun `with no device key nothing is asked of the backend`() = runTest {
        val keyless = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { null })
        try {
            keyless.botChatHistory("otto")
            fail("expected NoKey")
        } catch (e: BackendException.NoKey) {
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `a stream that ends with a resync hands it on, then ends`() = runTest {
        val body = "event: stream.resync\ndata: {\"v\":0,\"seq\":42,\"type\":\"stream.resync\",\"bot\":\"otto\",\"at\":\"2026-12-13T00:00:00.000Z\",\"data\":{},\"conversation\":\"bot-chat\"}\n\n"
        server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/event-stream").addHeader("X-Cockpit-Epoch", "ep1").body(body).build())
        val events = backend.botChatEvents("otto", StreamCursor("ep1", 40)).toList()
        assertEquals(listOf(BotChatEvent.Opened(40, "ep1", false), BotChatEvent.Resync(42)), events)
    }

    @Test fun `the stream follows the Bot Chat, and an unreadable frame is skipped without its text in the log`() = runTest {
        val secret = "zebra-quartz-7731"
        val body = Fixtures.read("stream-bot-chat.sse") + "id: 8\nevent: message.completed\ndata: {not json $secret\n\n"
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .addHeader("X-Cockpit-Epoch", "ep1").body(body).build(),
        )
        val events = backend.botChatEvents("otto", StreamCursor("ep1", 0)).take(9).toList()
        assertEquals(BotChatEvent.Opened(0, "ep1", false), events.first())
        assertEquals(BotChatEvent.Other(8), events.last())
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/bots/otto/bot-chat/events", request.url.encodedPath)
        assertEquals("0", request.url.queryParameter("after"))
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertTrue(logged.isNotEmpty())
        assertTrue("no message text in the log", logged.none { secret in it })
    }
}
