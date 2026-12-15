package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Stopping one turn (T-301): the client against the plugin's recorded answers. */
class HermesBackendStopTurnTest {
    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    @Test fun `posts to the turn's stop route with the key and reads that it is stopping`() = runTest {
        respond(200, Fixtures.read("turn-stop-stopping.json"))

        val result = backend.stopTurn("otto", "t_0123456789abcdef")

        assertEquals(TurnStop.Stopping, result)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/bots/otto/turns/t_0123456789abcdef/stop", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertEquals(0, request.body?.size ?: 0)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a finished turn is reported as already finished`() = runTest {
        respond(200, Fixtures.read("turn-stop-finished.json"))

        assertEquals(TurnStop.AlreadyFinished, backend.stopTurn("otto", "t_0123456789abcdef"))
    }

    @Test fun `an unknown turn is a 404 the caller can ignore`() = runTest {
        respond(404, Fixtures.read("turn-unknown.json"))

        try {
            backend.stopTurn("otto", "t_0000000000000000")
            fail("expected a refusal")
        } catch (e: BackendException.Http) {
            assertEquals(404, e.status)
            assertTrue(!e.retryable)
        }
    }

    @Test fun `a turn the backend could not signal is a 503 that says nothing was stopped`() = runTest {
        respond(503, Fixtures.read("turn-stop-unavailable.json"))

        try {
            backend.stopTurn("otto", "t_0123456789abcdef")
            fail("expected a refusal")
        } catch (e: BackendException.Http) {
            assertEquals(503, e.status)
        }
    }

    @Test fun `an answer with no known result is a bad answer, not a stop`() = runTest {
        respond(200, """{"turn_id":"t_1","result":"done"}""")

        try {
            backend.stopTurn("otto", "t_1")
            fail("expected a bad answer")
        } catch (e: BackendException.BadAnswer) {
            // the contract names two results; anything else is not read as either
        }
    }

    @Test fun `a backend that does not override it refuses with 501, so a caller can tell it cannot stop`() = runTest {
        val bare = object : Backend {
            override suspend fun listBots() = emptyList<Bot>()
            override suspend fun sendText(botId: String, text: String, clientMessageId: String) = error("unused")
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) = error("unused")
            override fun events(botId: String, after: StreamCursor?) = kotlinx.coroutines.flow.emptyFlow<ConversationEvent>()
            override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
            override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
            override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
            override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
        }
        try {
            bare.stopTurn("otto", "t_1")
            fail("expected 501")
        } catch (e: BackendException.Http) {
            assertEquals(501, e.status)
        }
    }

    @Test fun `the fake records each stop, once per call, for the tests of whatever calls it`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)

        assertEquals(TurnStop.Stopping, fake.stopTurn("otto", "t_9"))

        assertEquals(listOf("otto" to "t_9"), fake.turnStops)
    }
}
