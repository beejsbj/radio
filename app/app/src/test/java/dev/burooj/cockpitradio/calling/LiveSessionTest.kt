package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.LiveRefusal
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The live session (T-225) against a scripted provider: a MockWebServer WebSocket speaking the realtime wire
 * with synthetic frames. No provider is called and nothing is paid for.
 */
class LiveSessionTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()
    private val provider = ScriptedProvider()
    private val player = RecordingPlayer()
    private val heard = LinkedBlockingQueue<String>()
    private val listener = object : LiveSession.Listener {
        override fun onSpeaking(started: Boolean) { heard.put(if (started) "speaking" else "quiet") }
        override fun onSaid(text: String) { heard.put("said: $text") }
        override fun onRefused(reason: LiveRefusal) { heard.put("refused: ${reason.name.lowercase()}") }
        override fun onToolCall(callId: String, name: String, arguments: String) { heard.put("tool: $name $arguments") }
    }
    private val logs = CopyOnWriteArrayList<String>()
    private lateinit var session: LiveSession

    @Before fun setUp() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(provider).build())
        server.start()
        val credential = LiveCredential(
            credential = "test-credential",
            expiresAt = "2027-01-15T08:10:00Z",
            url = server.url("/v1/realtime").toString(),
            model = "gpt-realtime-2.1",
            personaName = "Radio",
        )
        session = LiveSession(credential, player, listener, OkHttpClient(), log = { logs += it })
    }

    @After fun tearDown() {
        session.close()
        server.close()
    }

    private fun next(): String = heard.poll(5, TimeUnit.SECONDS) ?: error("nothing heard")

    private fun audio(vararg bytes: Byte) =
        """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(bytes)}"}"""

    private fun reply(said: String, vararg chunks: ByteArray) {
        chunks.forEach { provider.send(audio(*it)) }
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$said"}""")
        provider.send("""{"type":"response.output_audio.done"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
    }

    @Test fun `opens with the short-lived credential, sends the turn as text, and plays the reply`() {
        session.open()
        session.say("how's your day")

        val request = server.takeRequest()
        assertEquals("Bearer test-credential", request.headers["Authorization"])
        assertTrue(provider.received.poll(5, TimeUnit.SECONDS)!!.contains(""""text":"how's your day""""))
        assertEquals("""{"type":"response.create"}""", provider.received.poll(5, TimeUnit.SECONDS))

        reply("pretty good", byteArrayOf(1, 2), byteArrayOf(3, 4))

        assertEquals("speaking", next())
        assertEquals("said: pretty good", next())
        assertEquals("quiet", next())
        assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
    }

    @Test fun `the engine hears a reply in order, whichever frame comes first`() {
        // PR #36 round 2 (Sonnet B2): the words came on the socket's thread and the audio on the player's, so the
        // engine sometimes heard the words before the voice began. The provider sends the words first here.
        session.open()
        session.say("how's your day")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)

        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"pretty good"}""")
        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio.done"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")

        assertEquals(listOf("speaking", "said: pretty good", "quiet"), List(3) { next() })
    }

    @Test fun `a reply cut by a dropped connection reports the refusal before the voice stops`() {
        // PR #36 round 3 (Opus 1, Sonnet 1): the engine must know live mode is lost before it hears the voice stop,
        // or it takes the cut reply's turn as finished and the fallback never sends it to the bot.
        session.open()
        session.say("what's the weather")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(1, 2))
        assertEquals("speaking", next())

        provider.socket.close(1011, null)

        assertEquals(listOf("refused: network", "quiet"), List(2) { next() })
    }

    @Test fun `a reply cut by running out of credit reports the refusal before the voice stops`() {
        session.open()
        session.say("what's the weather")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(1, 2))
        assertEquals("speaking", next())

        provider.send(
            """{"type":"response.done","response":{"status":"failed","status_details":""" +
                """{"error":{"type":"invalid_request_error","code":"insufficient_quota"}}}}""",
        )

        assertEquals(listOf("refused: credit", "quiet"), List(2) { next() })
    }

    @Test fun `a player that fails ends live mode instead of the call`() {
        // PR #36 round 2 (Sonnet N5): an exception on the player's thread took the process down.
        player.failing = true
        session.open()
        session.say("hello")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)

        reply("hi", byteArrayOf(1, 2))

        // Nothing played, so the voice never started: only the refusal, and the engine carries on in direct mode.
        assertEquals("refused: network", next())
        assertEquals(null, heard.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `a turn said while the voice answers waits for that reply to end`() {
        session.open()
        session.say("first")
        session.say("second")
        provider.received.poll(5, TimeUnit.SECONDS)
        assertEquals("""{"type":"response.create"}""", provider.received.poll(5, TimeUnit.SECONDS))
        // One reply at a time: the second turn isn't sent yet.
        assertEquals(null, provider.received.poll(300, TimeUnit.MILLISECONDS))

        reply("one", byteArrayOf(1, 1))

        assertTrue(provider.received.poll(5, TimeUnit.SECONDS)!!.contains(""""text":"second""""))
    }

    @Test fun `running out of credit is a refusal, and nothing more is sent`() {
        session.open()
        session.say("hello")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)

        provider.send(
            """{"type":"response.done","response":{"status":"failed","status_details":""" +
                """{"error":{"type":"invalid_request_error","code":"insufficient_quota"}}}}""",
        )

        assertEquals("refused: credit", next())
        session.say("anyone there")
        assertEquals(null, provider.received.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `a credential the provider won't take is a key refusal`() {
        server.close()
        val refusing = MockWebServer()
        refusing.enqueue(MockResponse.Builder().code(401).build())
        refusing.start()
        val credential = LiveCredential("ek_expired", "x", refusing.url("/v1/realtime").toString(), "m", "Radio")
        LiveSession(credential, player, listener, OkHttpClient()).open()

        assertEquals("refused: key", next())
        refusing.close()
    }

    @Test fun `a dropped connection is a network refusal`() {
        session.open()
        session.say("hello")
        provider.received.poll(5, TimeUnit.SECONDS)
        // The provider goes away mid-call (a server error closes the socket).
        provider.socket.close(1011, null)

        assertEquals("refused: network", next())
    }

    @Test fun `stopping a reply cuts it and says the voice is quiet`() {
        session.open()
        session.say("tell me a long story")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(9, 9))
        assertEquals("speaking", next())

        session.stop()

        assertEquals("quiet", next())
        assertTrue(player.stopped)
        assertEquals("""{"type":"response.cancel"}""", provider.received.poll(5, TimeUnit.SECONDS))
    }

    @Test fun `the log has counts and times, never the words or the credential`() {
        session.open()
        session.say("my secret plans")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        reply("noted", byteArrayOf(1, 2))
        repeat(3) { next() }

        assertTrue(logs.isNotEmpty())
        assertFalse(logs.any { "secret" in it || "noted" in it || "test-credential" in it })
    }

    // T-226: the live voice's read tools, and the call's context.

    private fun sent(): String = provider.received.poll(5, TimeUnit.SECONDS) ?: error("nothing sent")

    private fun toolCall(callId: String, name: String) {
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"$callId","name":"$name","arguments":"{}"}""")
    }

    @Test fun `a reply that calls a tool waits for its output, then carries on as one reply`() {
        session.open()
        session.say("what's the weather")
        sent(); sent()

        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me look."}""")
        toolCall("c1", "weather")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(listOf("speaking", "tool: weather {}"), List(2) { next() })
        // Nothing more goes until the output is back: the reply isn't over, so the engine hears no stop.
        assertEquals(null, provider.received.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(null, heard.poll(100, TimeUnit.MILLISECONDS))

        session.toolResult("c1", """{"result":{"sky":"snow"}}""")
        assertTrue(sent().contains(""""type":"function_call_output""""))
        assertEquals("""{"type":"response.create"}""", sent())
        reply("It's snowing.", byteArrayOf(3, 4))

        // One reply for the one turn: its words are both parts, and the voice stops once.
        assertEquals(listOf("said: Let me look. It's snowing.", "quiet"), List(2) { next() })
        assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
    }

    @Test fun `a stop while a reply waits on its tools drops them, and the next turn still goes`() {
        // PR #45 round 2 (Opus 3, Sonnet F1): the provider had ended the reply, so nothing came to free the session
        // after the stop, and every later turn waited for ever. The log line says the reply's end has been read.
        session.open()
        session.say("what's on today")
        sent(); sent()
        toolCall("c1", "calendar")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals("tool: calendar {}", next())
        while (logs.none { it == "live: the reply waits on its tools" }) Thread.sleep(5)

        session.stop()
        session.toolResult("c1", """{"result":{"events":[]}}""")
        session.say("and tomorrow?")

        val after = sent()
        assertTrue("the next turn is what goes, not a cancel or the dropped output: $after", after.contains("and tomorrow?"))
        assertEquals("""{"type":"response.create"}""", sent())
    }

    @Test fun `a turn's note goes in just before it, for the voice alone`() {
        session.open()
        session.say("add milk to my list", note = "The app has passed this line to Otto.")
        val note = sent()
        assertTrue(note.contains(""""role":"system"""") && note.contains("The app has passed this line to Otto."))
        assertTrue(sent().contains(""""text":"add milk to my list""""))
        assertEquals("""{"type":"response.create"}""", sent())
        assertFalse("never logged", logs.any { "passed" in it || "milk" in it })
    }

    @Test fun `silent context is known at once, even before the session opens, and asks for no reply`() {
        session.context("Otto is working: search.", spoken = false)
        session.open()
        assertTrue(sent().contains("Otto is working: search."))
        session.context("The call is now with Rose.", spoken = false)
        assertTrue(sent().contains("The call is now with Rose."))
        assertEquals("no reply asked for", null, provider.received.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `spoken context waits for the reply under way, then asks for its own`() {
        session.open()
        session.say("how's it going")
        sent(); sent()
        session.context("Otto has finished, and says: added.", spoken = true)
        assertEquals("not while the live voice answers", null, provider.received.poll(300, TimeUnit.MILLISECONDS))

        reply("Good, thanks.", byteArrayOf(1))
        assertTrue(sent().contains("Otto has finished, and says: added."))
        assertEquals("""{"type":"response.create"}""", sent())
        // The session never logs what the context said.
        assertFalse(logs.any { it.contains("added") || it.contains("Otto") })
    }

    /** The provider's side of the socket: records what the phone sent and sends what a test scripts. */
    private class ScriptedProvider : WebSocketListener() {
        val received = LinkedBlockingQueue<String>()
        private val opened = LinkedBlockingQueue<WebSocket>()
        val socket: WebSocket by lazy { opened.poll(5, TimeUnit.SECONDS) ?: error("never opened") }

        fun send(frame: String) {
            socket.send(frame)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.put(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.put(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private class RecordingPlayer : LivePlayer {
        val played = CopyOnWriteArrayList<Byte>()
        @Volatile var stopped = false
        @Volatile var failing = false

        override fun write(pcm16: ByteArray) {
            if (failing) throw IllegalStateException("no audio track")
            played.addAll(pcm16.toList())
        }
        override fun drain() = Unit
        override fun stop() { stopped = true }
        override fun close() = Unit
    }
}
