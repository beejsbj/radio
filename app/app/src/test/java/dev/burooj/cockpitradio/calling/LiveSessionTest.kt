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

    @Test fun `a write that a stop interrupts, and that then fails, does not end live mode`() {
        // T-343 round 1 (Sonnet on #47): the player's write blocks outside its lock, and a stop word or a barge-in stops
        // the track from another thread. If the audio output answers that write with an error, the failure belongs to the
        // reply Burooj cut, not to live mode: the session must carry on, with no refusal and no fall back to direct.
        player.failWriteWhenStopped = true
        session.open()
        session.say("tell me a long story")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(1, 2))
        while (player.waiting == 0) Thread.sleep(5)

        session.stop()
        assertEquals("""{"type":"response.cancel"}""", provider.received.poll(5, TimeUnit.SECONDS))
        player.writeFailures.await(5, TimeUnit.SECONDS)
        provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"type":"cancelled","reason":"client_cancelled"}}}""")

        // The next turn is answered live, in full: live mode was not lost.
        player.failWriteWhenStopped = false
        session.say("and then?")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        reply("it ended", byteArrayOf(3, 4))
        assertEquals(listOf("speaking", "said: it ended", "quiet"), List(3) { next() })
        assertEquals("no refusal, so no fall back to direct", null, heard.poll(300, TimeUnit.MILLISECONDS))
        assertFalse(logs.any { it.startsWith("live: the player failed") || it.startsWith("live: refused") })
    }

    @Test fun `a dropped connection, then a player that fails on the last audio, still reports the refusal first`() {
        // T-343 item 1 (Opus on #36 r3): the double fault reported quiet before the refusal, so a reply cut before its
        // words lost its turn. Here the player is held on the reply's second chunk while the connection drops.
        session.open()
        session.say("what's the weather")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        val held = java.util.concurrent.CountDownLatch(1)
        player.gate = held
        provider.send(audio(3, 4))
        while (player.waiting == 0) Thread.sleep(5)

        provider.socket.close(1011, null)
        while (logs.none { it.startsWith("live: refused") }) Thread.sleep(5)
        player.failing = true
        held.countDown()

        assertEquals(listOf("refused: network", "quiet"), List(2) { next() })
        assertEquals("the refusal is reported once", null, heard.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `a reply the provider cuts is a refusal, and its words are not taken as the answer`() {
        // T-343 item 2 (Sonnet on #36 r3): an incomplete reply read as a normal end, so its turn was released.
        session.open()
        session.say("tell me something")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"well, the"}""")
        provider.send(
            """{"type":"response.done","response":{"status":"incomplete","status_details":{"type":"incomplete","reason":"content_filter"}}}""",
        )

        assertEquals(listOf("speaking", "refused: network", "quiet"), List(3) { next() })
        assertEquals("no words, so the turn goes to the bot", null, heard.poll(300, TimeUnit.MILLISECONDS))
        assertTrue("the cut is named in the log", logs.any { it == "live: reply cut by the provider reason=content_filter" })
    }

    @Test fun `a cut reason the log doesn't know is logged as other, never as it came`() {
        // T-343 round 1 (Sonnet on #47): the allowlist had no test of its own; logging the raw reason passed every test.
        session.open()
        session.say("tell me something")
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.received.poll(5, TimeUnit.SECONDS)
        provider.send(
            """{"type":"response.done","response":{"status":"incomplete","status_details":{"type":"incomplete","reason":"see my words"}}}""",
        )

        assertEquals("refused: network", next())
        assertTrue(logs.any { it == "live: reply cut by the provider reason=other" })
        assertFalse("the raw reason is never logged", logs.any { "see my words" in it })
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

    @Test fun stoppingDuringDrainCannotCancelTheNextTurn() {
        val drain = java.util.concurrent.CountDownLatch(1)
        player.drainGate = drain
        session.open()
        session.say("first", "turn-1")
        session.say("second", "turn-2")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        reply("first answer", byteArrayOf(1, 2))
        assertEquals("speaking", next())
        try {
            assertTrue(player.draining.await(5, TimeUnit.SECONDS))
            session.stop("turn-1")
            assertEquals(null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        } finally { drain.countDown() }
        assertEquals("quiet", next())
        assertTrue(provider.received.poll(5, TimeUnit.SECONDS)!!.contains("second"))
        assertEquals("""{"type":"response.create"}""", provider.received.poll(5, TimeUnit.SECONDS))
        reply("second answer", byteArrayOf(5, 6))
        assertEquals(listOf("speaking", "said: second answer", "quiet"), List(3) { next() })
        assertEquals(listOf<Byte>(1, 2, 5, 6), player.played.toList())
        assertTrue(provider.received.isEmpty())
    }

    @Test fun stoppingBetweenDequeueAndTrackStartKeepsTheStoppedFrameSilent() {
        session.open()
        session.say("first", "turn-1")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        val barrier = java.util.concurrent.CountDownLatch(1)
        player.gate = barrier
        provider.send(audio(3, 4))
        try {
            assertTrue(player.atWrite.await(5, TimeUnit.SECONDS))
            session.stop("turn-1")
        } finally { barrier.countDown() }
        assertEquals("quiet", next())
        assertEquals("""{"type":"response.cancel"}""", provider.received.poll(5, TimeUnit.SECONDS))
        provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"reason":"client_cancelled"}}}""")
        session.say("second", "turn-2")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        reply("next", byteArrayOf(5, 6))
        assertEquals(listOf("speaking", "said: next", "quiet"), List(3) { next() })
        assertEquals(listOf<Byte>(1, 2, 5, 6), player.played.toList())
    }

    @Test fun cancelledReplyCannotResumeOnLateAudioOrSupplyWordsForTheNextTurn() {
        session.open()
        session.say("first", "turn-1")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        session.stop()
        assertEquals("quiet", next())
        assertEquals("""{"type":"response.cancel"}""", provider.received.poll(5, TimeUnit.SECONDS))
        session.say("second", "turn-2")
        provider.send(audio(3, 4))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"late"}""")
        provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"reason":"client_cancelled"}}}""")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        reply("next", byteArrayOf(5, 6))
        assertEquals(listOf("speaking", "said: next", "quiet"), List(3) { next() })
        assertEquals(listOf<Byte>(1, 2, 5, 6), player.played.toList())
        assertEquals(null, session.currentWords())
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

    @Test fun duringPlaybackAnExplicitRequestCanReadOnlyTheActiveReply() {
        val gate = java.util.concurrent.CountDownLatch(1)
        player.drainGate = gate
        val write = java.util.concurrent.CountDownLatch(1)
        val arrived = java.util.concurrent.CountDownLatch(1)
        player.gate = write
        session.clock = { arrived.countDown(); 4_000L }
        session.open()
        session.say("synthetic", "turn-1")
        provider.received.poll(5, TimeUnit.SECONDS)
        reply("synthetic answer", byteArrayOf(1, 2))
        try {
            // The socket has the timestamp even while the player is blocked on the first chunk.
            assertTrue(arrived.await(4, TimeUnit.SECONDS))
            assertEquals(null, session.currentWords())
            write.countDown()
            assertEquals("speaking", next())
            assertTrue(player.draining.await(5, TimeUnit.SECONDS))
            val current = requireNotNull(session.currentWords())
            assertEquals("turn-1", current.turnId)
            assertEquals(4_000L, current.readyAt)
            assertEquals("synthetic answer", current.text)
            assertTrue(heard.isEmpty())
            assertFalse(logs.any { "synthetic" in it })
        } finally { write.countDown(); gate.countDown() }
        assertEquals("said: synthetic answer", next())
        assertEquals("quiet", next())
        assertEquals(null, session.currentWords())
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
        /** When set, the next write waits for it. */
        @Volatile var gate: java.util.concurrent.CountDownLatch? = null
        val atWrite = java.util.concurrent.CountDownLatch(1)
        @Volatile var waiting = 0
        /** When set, the next write blocks until [stop] is called from another thread, then fails, as an output stopped mid-write may. */
        @Volatile var failWriteWhenStopped = false
        private val stoppedLatch = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(1))
        val writeFailures = java.util.concurrent.CountDownLatch(1)

        override fun write(pcm16: ByteArray, current: () -> Boolean) {
            if (failWriteWhenStopped) {
                waiting++
                stoppedLatch.get().await(5, TimeUnit.SECONDS)
                writeFailures.countDown()
                throw IllegalStateException("the live voice's audio write failed (-6)")
            }
            gate?.let { gate = null; waiting++; atWrite.countDown(); it.await(5, TimeUnit.SECONDS) }
            if (!current()) return
            if (failing) throw IllegalStateException("no audio track")
            played.addAll(pcm16.toList())
        }
        val draining = java.util.concurrent.CountDownLatch(1)
        @Volatile var drainGate: java.util.concurrent.CountDownLatch? = null
        override fun drain() {
            draining.countDown()
            drainGate?.await(5, TimeUnit.SECONDS)
        }
        override fun stop() { stopped = true; stoppedLatch.get().countDown() }
        override fun close() = Unit
    }
}
