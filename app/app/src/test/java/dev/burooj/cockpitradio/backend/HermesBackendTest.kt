package dev.burooj.cockpitradio.backend

import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.calling.toRunEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.TimeUnit

/** The backend client against a server that answers with the plugin's recorded responses. */
class HermesBackendTest {
    // A stream test that waits on a socket must fail, not hang the build.
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String, contentType: String = "application/json") =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", contentType).body(body).build())

    private fun stream(body: String, epoch: String = "e1") =
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .addHeader("X-Cockpit-Epoch", epoch).body(body).build(),
        )

    private fun frame(seq: Long, type: String, data: String = "{}") =
        "id: $seq\nevent: $type\ndata: {\"v\":0,\"seq\":$seq,\"type\":\"$type\",\"bot\":\"otto\",\"at\":\"x\",\"data\":$data}\n\n"

    @Test fun `lists the bots the backend recorded, with the key as a bearer token`() = runTest {
        respond(200, Fixtures.read("bots.json"))

        val bots = backend.listBots()

        assertEquals(listOf("cook", "hermes", "otto", "rose"), bots.map { it.id })
        val otto = bots.single { it.id == "otto" }
        assertEquals("Otto", otto.name)
        assertTrue(otto.isDefault)
        assertEquals("hsl(184 68% 58%)", otto.color)
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/bots", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
    }

    @Test fun `sends text as the contract's JSON and reads the receipt`() = runTest {
        respond(202, Fixtures.read("message-accepted.json"))

        val receipt = backend.sendText("otto", "say hi in five words", "c1")

        assertEquals(SendReceipt("otto", "c1", "c1"), receipt)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/bots/otto/messages", request.url.encodedPath)
        assertEquals("""{"text":"say hi in five words","client_message_id":"c1"}""", request.body!!.utf8())
    }

    @Test fun `sends a call turn as a voice turn holding only its transcript`() = runTest {
        respond(202, Fixtures.read("voice-turn-accepted.json"))

        val receipt = backend.sendVoiceTurn("otto", "what time is it", "v1")

        assertEquals(SendReceipt("otto", "v1", "v1"), receipt)
        val request = server.takeRequest()
        assertEquals("/cockpit/v0/bots/otto/messages", request.url.encodedPath)
        assertEquals(
            """{"text":"what time is it","client_message_id":"v1","kind":"voice_turn"}""",
            request.body!!.utf8(),
        )
    }

    @Test fun `a Direct turn is never posted twice even when a drain requests an immediate retry`() = runTest {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0")
            .body(Fixtures.read("not-accepted.json")).build())
        respond(503, Fixtures.read("not-accepted.json"))

        val failure = expect<BackendException.Http> { backend.sendVoiceTurn("otto", "test", "v1") }

        assertEquals(503, failure.status)
        assertEquals("the first request may already have reached the bot", 1, server.requestCount)
        assertEquals("POST", server.takeRequest().method)
    }

    @Test fun `a lost Direct receipt never repeats the request`() = runTest {
        server.enqueue(MockResponse.Builder().code(202).body(Fixtures.read("voice-turn-accepted.json"))
            .onResponseBody(SocketEffect.ShutdownConnection).build())
        respond(202, Fixtures.read("voice-turn-accepted.json"))

        expect<BackendException.Unreachable> { backend.sendVoiceTurn("otto", "test", "v1") }

        assertEquals(1, server.requestCount)
        assertEquals("POST", server.takeRequest().method)
    }

    @Test fun `reads the recorded stream into conversation events`() = runTest {
        respond(200, Fixtures.read("stream-otto-reply.sse"), "text/event-stream")

        val events = backend.events("otto", StreamCursor(null, 0)).toList()
            .filterNot { it is ConversationEvent.StreamOpened }

        assertEquals("/cockpit/v0/bots/otto/events?after=0", server.takeRequest().target)
        assertEquals(
            listOf("UserMessage", "TurnStarted", "Working", "BotText", "BotText", "BotText", "Working", "BotText", "TurnCompleted"),
            events.map { it::class.simpleName },
        )
        val texts = events.filterIsInstance<ConversationEvent.BotText>()
        assertEquals(listOf("Hi", "Hi there,", "Hi there, Burooj!", "Hi there, Burooj!"), texts.map { it.text })
        assertEquals(listOf(false, false, false, true), texts.map { it.complete })
        assertEquals(1, texts.map { it.messageId }.distinct().size)
        assertEquals((1L..9L).toList(), events.map { it.seq })
        // Both ends of the turn name the message it was for, so a failed turn's Retry can ask that one again (T-269).
        assertEquals("c1", events.filterIsInstance<ConversationEvent.TurnStarted>().single().clientMessageId)
        assertEquals("c1", events.filterIsInstance<ConversationEvent.TurnCompleted>().single().clientMessageId)
    }

    @Test fun `a quiet stream shows as open before any event arrives`() = runTest {
        stream(": cockpit contract v0\n\n: ping\n\n", epoch = "e1")

        val events = backend.events("otto", StreamCursor(null, 0)).toList()

        assertEquals(listOf(ConversationEvent.StreamOpened(0, "otto", "e1", restarted = false, replayGap = true)), events)
    }

    @Test fun `each bot keeps its own epoch, so a restart can't make one skip events`() = runTest {
        // Otto was last seen at seq 7 in epoch e1. The backend restarts (e2); Rose opens first.
        stream(": cockpit contract v0\n\n", epoch = "e2") // rose
        stream(": cockpit contract v0\n\n", epoch = "e2") // otto, asked after 7
        stream(frame(1, "status", """{"state":"working"}""") + frame(2, "status", """{"state":"idle"}"""), epoch = "e2")

        backend.events("rose", StreamCursor(null, 0)).toList()
        val otto = backend.events("otto", StreamCursor("e1", 7)).toList()

        assertEquals(
            listOf("/cockpit/v0/bots/rose/events?after=0", "/cockpit/v0/bots/otto/events?after=7", "/cockpit/v0/bots/otto/events?after=0"),
            List(3) { server.takeRequest(2, TimeUnit.SECONDS)?.target },
        )
        assertEquals(ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true, replayGap = true), otto.first())
        assertEquals(listOf(1L, 2L), otto.drop(1).map { it.seq })
    }

    @Test fun aQuietRestartCannotBindADirectReplyWithoutItsStart() = quietRestart(freshStart = false)
    @Test fun aQuietRestartCanDeliverADirectReplyWithItsStart() = quietRestart(freshStart = true)

    private fun quietRestart(freshStart: Boolean) = runTest {
        val engine = CallEngine("quiet")
        engine.handle(CallEvent.CallStarted(0, CallBot("otto", "Otto"), CallMode.Direct))
        engine.handle(CallEvent.TalkPressed(100))
        engine.handle(CallEvent.TalkReleased(900))
        engine.handle(CallEvent.SpeechSegment(950, 100, 900, "what time is it"))
        val send = engine.handle(CallEvent.EndOfTurn(1_000)).filterIsInstance<CallAction.SendVoiceTurn>().single()
        val ids = """"turn_id":"run","client_message_id":"${send.clientTurnId}""""
        val start = if (freshStart) frame(1, "turn.started", "{$ids}")
            else "id: 1\nevent: turn.started\ndata: {broken\n\n"
        val text = frame(2, "message.completed", """{"turn_id":"run","message_id":"m","text":"Noon.","role":"assistant"}""")
        val end = frame(3, "turn.completed", """{$ids,"outcome":"success","outcome_confirmed":true,"verified_result_seq":2}""")
        fun replay(body: String) = server.enqueue(MockResponse.Builder().addHeader("X-Cockpit-Epoch", "new")
            .addHeader("X-Cockpit-Replay", "complete").body(body).build())
        replay(start + text + end)
        val events = backend.events("otto", StreamCursor("old", 0)).toList()
        val actions = events.flatMapIndexed { i, event ->
            event.toRunEvent()?.let { engine.handle(CallEvent.Run(2_000L + i, it)) }.orEmpty()
        }
        assertEquals(if (freshStart) listOf("Noon.") else emptyList(), actions.filterIsInstance<CallAction.Speak>().map { it.text })
        assertEquals(ConversationEvent.StreamOpened(0, "otto", "new", restarted = true), events.first())
        assertEquals(1, server.requestCount)
        assertTrue(server.takeRequest().target.endsWith("?after=0"))
        replay("")
        assertEquals(ConversationEvent.StreamOpened(0, "otto", "new", restarted = false),
            backend.events("otto", StreamCursor("new", 0)).toList().single())
    }

    @Test fun `a malformed frame leaves the cursor at its last trusted position`() = runTest {
        stream("id: 5\nevent: message.delta\ndata: {not json\n\n" + frame(6, "status", """{"state":"idle"}"""))

        val events = backend.events("otto", StreamCursor("e1", 4)).toList()

        assertEquals(listOf(4L, 0L, 6L), events.map { it.seq })
        assertTrue(events[1] is ConversationEvent.Unknown)
        assertEquals(ConversationEvent.Working(6, "otto", working = false, at = "x"), events[2])
    }

    @Test fun `cancelling the collector closes a stream that is waiting for data`() = runBlocking {
        // Headers arrive, then the body trickles one byte every 30 s: a reader blocks mid-line.
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .addHeader("X-Cockpit-Epoch", "e1").body(": cockpit contract v0\n\n")
                .throttleBody(1, 30, TimeUnit.SECONDS).build(),
        )
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            backend.events("otto", StreamCursor(null, 0)).collect { }
        }
        server.takeRequest()
        Thread.sleep(300)

        withTimeout(3_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }

    @Test fun `a bot list that is given up on stops waiting for the backend at once`() = runBlocking<Unit> {
        // T-244: the call's 3 s voice lookup gives up through the coroutine, but the blocking request
        // under it used to run to its own timeout (up to 70 s), and withContext waited for it.
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(Fixtures.read("bots.json")).headersDelay(8, TimeUnit.SECONDS).build(),
        )
        val started = System.nanoTime()

        val bots = withTimeoutOrNull(300) { backend.listBots() }

        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertNull(bots)
        assertTrue("gave up after ${tookMs} ms, not at the backend's pace", tookMs < 3_000)
    }

    // PR #32 round 2: the key (SharedPreferences, keystore) and the call's cancellation must not run on
    // the caller's thread, which for the bot list is the main thread.
    @Test fun `the bot list is requested, key and all, off the caller's thread`() {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(Fixtures.read("bots.json")).build())
        val keyReadOn = java.util.concurrent.atomic.AtomicReference<String>()
        val onIo = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { keyReadOn.set(Thread.currentThread().name); "cpr_test" })
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pretend-main") }
        try {
            runBlocking(main.asCoroutineDispatcher()) { onIo.listBots() }
        } finally {
            main.shutdown()
        }

        assertTrue("the key was read on ${keyReadOn.get()}", !keyReadOn.get().startsWith("pretend-main"))
    }

    @Test fun `giving up on the bot list doesn't run its cancellation on the caller's thread either`() {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(Fixtures.read("bots.json")).headersDelay(8, TimeUnit.SECONDS).build(),
        )
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pretend-main") }
        val cancelledOn = java.util.concurrent.atomic.AtomicReference<String>()
        // The listener sees the call end: OkHttp reports a cancelled call on the thread that cancelled it.
        val client = okhttp3.OkHttpClient.Builder().eventListener(object : okhttp3.EventListener() {
            override fun canceled(call: okhttp3.Call) { cancelledOn.set(Thread.currentThread().name) }
        }).build()
        val observed = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" }, client = client)
        try {
            runBlocking(main.asCoroutineDispatcher()) { withTimeoutOrNull(300) { observed.listBots() } }
        } finally {
            main.shutdown()
        }

        assertTrue("cancelled on ${cancelledOn.get()}", cancelledOn.get() != null && !cancelledOn.get().startsWith("pretend-main"))
    }

    @Test fun `a connection dropped mid-stream is reported as unreachable`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .addHeader("X-Cockpit-Epoch", "e1").body(frame(1, "status", """{"state":"working"}""").repeat(50))
                .onResponseBody(SocketEffect.ShutdownConnection).build(),
        )

        expect<BackendException.Unreachable> { backend.events("otto", StreamCursor(null, 0)).toList() }
    }

    @Test fun `the backend's own error message reaches the screen`() = runTest {
        respond(500, """{"error":{"code":"internal_error","message":"The backend failed; see its log."}}""")

        try {
            backend.listBots()
            fail("expected an error")
        } catch (e: BackendException.Http) {
            assertEquals(500, e.status)
            assertEquals("The backend failed; see its log.", e.message)
        }
    }

    @Test fun `a bot id is sent as one path segment`() = runTest {
        respond(404, Fixtures.read("unknown-bot.json"))

        expect<BackendException.UnknownBot> { backend.sendText("a/b?c", "hi", "c4") }
        assertEquals("/cockpit/v0/bots/a%2Fb%3Fc/messages", server.takeRequest().url.encodedPath)
    }

    @Test fun `a refused key, an unknown bot and an unrouted bot are told apart`() = runTest {
        respond(401, Fixtures.read("unauthorized.json"))
        respond(404, Fixtures.read("unknown-bot.json"))
        respond(503, Fixtures.read("bot-not-routed.json"))

        expect<BackendException.Unauthorized> { backend.listBots() }
        expect<BackendException.UnknownBot> { backend.sendText("nobody", "hi", "c2") }
        expect<BackendException.NotRouted> { backend.sendText("cook", "hi", "c3") }
    }

    @Test fun `with no key nothing is sent`() = runTest {
        val keyless = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { null })
        expect<BackendException.NoKey> { keyless.listBots() }
        assertEquals(0, server.requestCount)
    }

    private suspend inline fun <reified T : Throwable> expect(block: suspend () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e !is T) throw AssertionError("expected ${T::class.simpleName}, got $e", e)
            return e
        }
        throw AssertionError("expected ${T::class.simpleName}, but nothing was thrown")
    }

    @Test fun `reads the recorded history pages, newest page first and then the older one`() = runTest {
        respond(200, Fixtures.read("history-newest-page.json"))
        respond(200, Fixtures.read("history-oldest-page.json"))

        val newest = backend.history("otto", before = null, limit = 3)
        val older = backend.history("otto", before = newest.nextBefore, limit = 3)

        assertEquals(listOf("first answer", "second question", "second answer"), newest.messages.map { it.text })
        assertEquals(listOf(false, true, false), newest.messages.map { it.fromBurooj })
        assertTrue(newest.messages.all { it.complete })
        assertEquals(2L, newest.nextBefore)
        assertEquals(listOf("first question"), older.messages.map { it.text })
        assertEquals(null, older.nextBefore)
        val first = server.takeRequest()
        assertEquals("/cockpit/v0/bots/otto/history", first.url.encodedPath)
        assertEquals("3", first.url.queryParameter("limit"))
        assertEquals(null, first.url.queryParameter("before"))
        assertEquals("2", server.takeRequest().url.queryParameter("before"))
    }

    @Test fun `a history page names the log it came from, and a page from a backend that names none reads as no log`() = runTest {
        respond(200, Fixtures.read("history-newest-page.json"))
        respond(200, """{"bot":"otto","messages":[],"next_before":null}""")

        assertEquals("testlog00000", backend.history("otto").logId)
        assertEquals(null, backend.history("otto").logId)
    }

    @Test fun `a repeated send is answered like the first, and a conflicting one is a permanent refusal`() = runTest {
        respond(202, Fixtures.read("message-accepted-duplicate.json"))
        assertEquals(SendReceipt("otto", "c1", "c1"), backend.sendText("otto", "say hi in five words", "c1"))

        respond(409, Fixtures.read("idempotency-conflict.json"))
        try {
            backend.sendText("otto", "something else", "c1")
            fail("expected a conflict")
        } catch (e: BackendException.Http) {
            assertEquals(409, e.status)
            assertEquals("a conflict can never be delivered, so it is not retried", false, e.retryable)
        }
    }

    @Test fun `an answer that is not what the contract promises is a retryable BadAnswer, not a decoder's exception`() = runTest {
        // A captive portal's page on a 202: the message may or may not have been handled, so it is retried.
        respond(202, "<html>Sign in to the airport WiFi</html>", "text/html")

        val failure = expect<BackendException.BadAnswer> { backend.sendText("otto", "hi", "c1") }

        assertTrue(failure.retryable)

        respond(200, """{"bot":"otto"}""") // JSON, but not a history page
        expect<BackendException.BadAnswer> { backend.history("otto") }
    }

    @Test fun `a connection that breaks while the answer's body is being read is unreachable`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(202).addHeader("Content-Type", "application/json")
                .addHeader("Content-Length", "500").body("""{"accepted":true,""")
                .onResponseBody(SocketEffect.ShutdownConnection).build(),
        )

        expect<BackendException.Unreachable> { backend.sendText("otto", "hi", "c1") }
    }

    @Test fun `a message the gateway did not take is refused with a retryable 503`() = runTest {
        respond(503, Fixtures.read("not-accepted.json"))

        val failure = expect<BackendException.Http> { backend.sendText("otto", "hi", "c1") }

        assertEquals(503, failure.status)
        assertTrue("the same message is sent again later", failure.retryable)
        assertEquals("The gateway did not take the message; send it again.", failure.message)
    }

    @Test fun `registers the push address with its encryption keys on PUT push, with the key`() = runTest {
        respond(200, """{"registered":true}""")

        backend.registerPush("https://ntfy.burooj.dev/upAbCdEfGh123456?up=1", "BPublicKey_-", "AuthSecret_-")

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/cockpit/v0/push", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertEquals(
            """{"endpoint":"https://ntfy.burooj.dev/upAbCdEfGh123456?up=1","p256dh":"BPublicKey_-","auth":"AuthSecret_-"}""",
            request.body!!.utf8(),
        )
    }

    @Test fun `a refused push address is a permanent refusal carrying the plugin's words`() = runTest {
        respond(400, """{"v":0,"error":{"code":"bad_request","message":"push endpoint must be on https://ntfy.burooj.dev"}}""")

        val failure = expect<BackendException.Http> { backend.registerPush("https://ntfy.sh/upX", "k", "a") }

        assertEquals(400, failure.status)
        assertTrue(failure.message!!.contains("ntfy.burooj.dev"))
        assertTrue("asking again would be refused again", !failure.retryable)
    }

    @Test fun `unregisters with DELETE push`() = runTest {
        respond(200, """{"registered":true}""")

        backend.unregisterPush()

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/cockpit/v0/push", request.url.encodedPath)
    }

    @Test fun `asks the judge whom a line was addressed to, with the line and the call's bot`() = runTest {
        respond(200, Fixtures.read("judge-addressed.json"))

        val answer = backend.judgeAddressed("Rose, what's for dinner", "otto")

        assertEquals(Addressing(toABot = true, botId = "rose", confidence = 0.81, provider = "jev"), answer)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/judge/addressed", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        assertEquals("""{"transcript":"Rose, what's for dinner","current_bot":"otto"}""", request.body!!.utf8())
    }

    @Test fun `a backend whose judge chain is off says there is no judge`() = runTest {
        respond(503, Fixtures.read("no-judge.json"))

        try {
            backend.judgeAddressed("Rose, what's for dinner", "otto")
            fail("expected NoJudge")
        } catch (e: BackendException.NoJudge) {
            assertFalse(e.retryable)
        }
    }

    @Test fun `a backend whose judge failed this time says so, and it may be asked again`() = runTest {
        respond(503, Fixtures.read("judge-failed.json"))

        try {
            backend.judgeAddressed("Rose, what's for dinner", "otto")
            fail("expected JudgeFailed")
        } catch (e: BackendException.JudgeFailed) {
            assertTrue(e.retryable)
        }
    }

    @Test fun `fetches a bot's face as bytes, and a bot with none as null`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(okio.Buffer().write(byteArrayOf(1, 2, 3))).build())
        respond(404, """{"v":0,"error":{"code":"not_found","message":"no face"}}""")

        assertEquals(listOf<Byte>(1, 2, 3), backend.face("otto")!!.toList())
        assertEquals("/cockpit/v0/bots/otto/face", server.takeRequest().url.encodedPath)
        assertNull(backend.face("rose"))
    }
}
