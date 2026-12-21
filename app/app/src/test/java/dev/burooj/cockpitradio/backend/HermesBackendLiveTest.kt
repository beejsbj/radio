package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Live mode's routes (T-225) against the plugin's recorded answers. */
class HermesBackendLiveTest {
    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    private suspend fun refusal(): LiveUnavailableReason {
        try {
            backend.liveCredential("otto")
        } catch (e: LiveUnavailable) {
            return e.reason
        }
        fail("expected LiveUnavailable")
        error("unreachable")
    }

    @Test fun `asks for a short-lived credential for one bot and reads it`() = runTest {
        respond(200, Fixtures.read("live-credential.json"))

        val credential = backend.liveCredential("otto")

        assertEquals("ek_…", credential.credential)
        assertEquals("wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1", credential.url)
        assertEquals("gpt-realtime-2.1", credential.model)
        assertEquals("Radio", credential.personaName)
        assertEquals(setOf("current_time", "weather"), credential.readTools)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/live/credential", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertEquals("""{"bot":"otto"}""", request.body!!.utf8())
    }

    @Test fun `a backend without live mode means direct mode`() = runTest {
        respond(503, Fixtures.read("live-off.json"))
        assertEquals(LiveUnavailableReason.Off, refusal())
    }

    @Test fun `the provider's refusal carries its reason`() = runTest {
        respond(503, Fixtures.read("live-refused.json"))
        assertEquals(LiveUnavailableReason.Credit, refusal())
    }

    @Test fun `an answer it can't read is a network refusal, not a crash`() = runTest {
        respond(502, "<html>bad gateway</html>")
        assertEquals(LiveUnavailableReason.Network, refusal())
    }

    @Test fun `a backend that predates live mode is off`() = runTest {
        // A pre-T-225 plugin has no such route; the call carries on in direct mode.
        respond(404, """{"error":{"code":"not_found","message":"no"}}""")
        assertEquals(LiveUnavailableReason.Off, refusal())
    }

    @Test fun `keeps a live exchange in Radio's own conversation, not a bot's`() = runTest {
        respond(202, Fixtures.read("transcript-appended.json"))

        backend.keepLiveExchange(
            "call1-live-1",
            listOf(LiveLine(LiveSpeaker.Burooj, "how's it going"), LiveLine(LiveSpeaker.LiveVoice, "all good here")),
        )

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/live/transcript", request.url.encodedPath)
        assertEquals(
            """{"client_message_id":"call1-live-1","lines":[{"speaker":"burooj","text":"how's it going"},""" +
                """{"speaker":"live_voice","text":"all good here"}]}""",
            request.body!!.utf8(),
        )
    }

    private val exchange = listOf(LiveLine(LiveSpeaker.Burooj, "hello"), LiveLine(LiveSpeaker.LiveVoice, "hi"))

    @Test fun onlyAnExplicitRetryCanReplayTheSameAppend() = runTest {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("{}").build())
        respond(202, Fixtures.read("transcript-appended.json").replace("false", "true"))
        try {
            backend.keepLiveExchange("call1-live-1", exchange)
            fail("HTTP replayed the append without engine permission")
        } catch (e: BackendException.Http) {
            assertEquals(503, e.status)
        }
        assertEquals(1, server.requestCount)
        backend.keepLiveExchange("call1-live-1", exchange)
        assertEquals(2, server.requestCount)
        val requests = List(2) { server.takeRequest() }
        assertTrue(requests.all { it.method == "POST" && it.url.encodedPath == "/cockpit/v0/live/transcript" })
        assertEquals(requests.first().body, requests.last().body)
    }

    @Test fun aSuccessfulStatusAloneCannotConfirmAnExchange() = runTest {
        val receipt = Fixtures.read("transcript-appended.json")
        for ((status, body) in listOf(
            200 to receipt, 202 to "{}", 202 to "not json", 202 to receipt.replace("radio", "otto"),
            202 to receipt.replace("call1-live-1", "another"), 202 to receipt.replace("2", "1"),
            202 to receipt.replace("true", "false"), 202 to receipt.replace("false", "\"false\""),
        )) {
            respond(status, body)
            try {
                backend.keepLiveExchange("call1-live-1", exchange)
                fail("unrelated or partial receipt accepted")
            } catch (_: BackendException.BadAnswer) {
                // Delivery is uncertain. Never infer a complete append from a prefix.
            }
        }
    }

    @Test fun `giving up on a credential closes its request, so the call starts within its limit`() = runBlocking {
        // PR #36 round 2 (Sonnet B3, Opus 3): the blocking read didn't see the cancellation, so a slow backend held
        // the call's start for its own timeouts, not the call's 4 s.
        server.enqueue(MockResponse.Builder().headersDelay(5, TimeUnit.SECONDS).code(200)
            .body(Fixtures.read("live-credential.json")).build())

        val started = System.nanoTime()
        val credential = withTimeoutOrNull(300) { backend.liveCredential("otto") }
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(null, credential)
        assertTrue("gave up in $tookMs ms", tookMs < 2_000)
    }

    @Test fun `the default backend has no live voice`() = runTest {
        val plain: Backend = FakeBackend(Fixtures.read("bots.json"), recordedStream = null)
        try {
            plain.liveCredential("otto")
            fail("expected LiveUnavailable")
        } catch (e: LiveUnavailable) {
            assertEquals(LiveUnavailableReason.Off, e.reason)
        }
    }
    // T-226: the live voice's read tools, and a bot's summary after a switch.

    @Test fun `a read tool's call goes to the plugin with its arguments, and its answer comes back whole`() = runTest {
        respond(200, Fixtures.read("live-tool.json"))

        val output = backend.liveTool("todays_plan", """{"date":"2026-12-15"}""")

        assertEquals(Fixtures.read("live-tool.json"), output)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/live/tools/todays_plan", request.url.encodedPath)
        assertEquals("""{"arguments":{"date":"2026-12-15"}}""", request.body!!.utf8())
    }

    @Test fun malformedArgumentsNeverSelectTheDefaultWeatherOrDate() = runTest {
        respond(200, Fixtures.read("live-tool.json"))
        for (arguments in listOf("not json", "[]", "null", "42", "")) {
            try {
                backend.liveTool("weather", arguments)
                fail("malformed arguments reached the plugin")
            } catch (_: IllegalArgumentException) {
                // The runtime returns tool_failed without making a request.
            }
        }
        assertEquals(0, server.requestCount)
        backend.liveTool("current_time", "{}")
        assertEquals("""{"arguments":{}}""", server.takeRequest().body!!.utf8())
    }

    @Test fun `a tool that fails is an error the runtime turns into "couldn't look"`() = runTest {
        respond(503, """{"error":{"code":"tool_unavailable","message":"weather couldn't be read just now."}}""")
        try {
            backend.liveTool("weather", "{}")
            fail("expected a failure")
        } catch (e: BackendException) {
            // CallRuntime.liveTool gives the live voice {"error":"tool_failed"} for any failure.
        }
    }

    @Test fun `a bot's memory summary is read for the live voice, and none is null`() = runTest {
        respond(200, Fixtures.read("bot-summary.json"))
        respond(404, """{"error":{"code":"not_found","message":"This backend keeps no bot summaries."}}""")

        assertTrue(backend.memorySummary("hermes")!!.startsWith("Notes:\n- Custodian of Cockpit."))
        assertEquals("/cockpit/v0/bots/hermes/summary", server.takeRequest().url.encodedPath)
        assertEquals(null, backend.memorySummary("rose"))
    }

    @Test fun `after a switch the live voice hears who the call is with, and what that bot knows`() {
        assertEquals("The call is now with Rose. Asks and changes go to Rose from here on.\n\nWhat Rose knows:\n- Likes tea.",
            LiveCodec.switchedTo("Rose", "- Likes tea.\n"))
        assertEquals("The call is now with Rose. Asks and changes go to Rose from here on.", LiveCodec.switchedTo("Rose", null))
    }
}
