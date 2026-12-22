package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.*
import dev.burooj.cockpitradio.voice.VoiceEngine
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
    private val reads = CopyOnWriteArrayList<String>()
    private val listener = object : LiveSession.Listener {
        override fun onSpeaking(stop: (() -> Unit)?) { heard.put(if (stop != null) "speaking" else "quiet") }
        override fun onReportUnread() = Unit
        override fun onInterruptedBeforeStart() = Unit
        override fun onSaid(text: String) { heard.put("said: $text") }
        override fun onRefused(reason: LiveRefusal) { heard.put("refused: ${reason.name.lowercase()}") }
        override fun onToolCall(callId: String, name: String, arguments: String) {
            reads.add(callId)
            heard.put("tool: $name $arguments")
            // A fast read makes an unwanted continuation observable on the wire, even before the test checks dispatch.
            if (name == "late-calendar") session.toolResult(callId, "{}")
        }
    }
    private val logs = CopyOnWriteArrayList<String>()

    /** Run on each log line, on the thread that logs it: a test holds a moment of the session with it. */
    @Volatile private var onLog: ((String) -> Unit)? = null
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
        session = LiveSession(credential, player, listener, OkHttpClient(), log = { logs += it; onLog?.invoke(it) })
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
        val drain = player.releaseDrain
        player.blockDrain = true
        session.open()
        session.say("first", turnId = "turn-1")
        session.say("second", turnId = "turn-2")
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
        session.say("first", turnId = "turn-1")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        val barrier = java.util.concurrent.CountDownLatch(1)
        player.gate = barrier
        provider.send(audio(3, 4))
        try {
            assertTrue(player.atWrite.await(5, TimeUnit.SECONDS))
            session.say("second", turnId = "turn-2")
            session.stop("turn-1")
            assertEquals("""{"type":"response.cancel"}""", sent())
            provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"reason":"client_cancelled"}}}""")
            // A fast server may cancel before write() returns. Keep the next response
            // behind this stopped frame, just like a stop during a natural drain.
            assertEquals(null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        } finally { barrier.countDown() }
        assertEquals("quiet", next())
        assertEquals(LiveProtocol.say("second"), List(2) { sent() })
        reply("next", byteArrayOf(5, 6))
        assertEquals(listOf("speaking", "said: next", "quiet"), List(3) { next() })
        assertEquals(listOf<Byte>(1, 2, 5, 6), player.played.toList())
    }

    @Test fun cancelledReplyCannotResumeOnLateAudioOrSupplyWordsForTheNextTurn() {
        session.open()
        session.say("first", turnId = "turn-1")
        repeat(2) { provider.received.poll(5, TimeUnit.SECONDS) }
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        session.stop()
        assertEquals("quiet", next())
        assertEquals("""{"type":"response.cancel"}""", provider.received.poll(5, TimeUnit.SECONDS))
        session.say("second", turnId = "turn-2")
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

    // T-226: the live voice's read tools, and the call's context.

    private fun sent(): String = provider.received.poll(5, TimeUnit.SECONDS) ?: error("nothing sent")

    private fun toolCall(callId: String, name: String) {
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"$callId","name":"$name","arguments":"{}"}""")
    }

    private fun preamble(turnId: String? = null) {
        session.open()
        session.say("what's on today", turnId = turnId)
        sent(); sent()
        provider.send(audio(1, 2))
        assertEquals("speaking", next())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me look."}""")
    }

    private fun stopPreamble() {
        session.stop()
        assertEquals("quiet", next())
        assertEquals("""{"type":"response.cancel"}""", sent())
    }

    @Test fun `Talk stops late tools until client cancellation and the next reply can use its own tool`() {
        preamble()
        toolCall("old", "calendar")
        assertEquals("tool: calendar {}", next())
        stopPreamble()
        session.say("and the weather?")
        session.toolResult(reads.first(), "{}")
        toolCall("late", "late-calendar")
        provider.send("""{"type":"response.output_audio.done"}""")
        assertEquals("only response.done releases the next turn", null, provider.received.poll(200, TimeUnit.MILLISECONDS))
        provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"reason":"client_cancelled"}}}""")

        assertEquals(LiveProtocol.say("and the weather?"), List(2) { sent() })
        toolCall("new", "weather")
        assertEquals("tool: weather {}", next())
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        session.toolResult(reads.first(), "{}")
        assertEquals(2, reads.size)
        session.toolResult(reads.last(), "{}")
        assertEquals(LiveProtocol.toolOutput("new", "{}"), sent())
        assertEquals(LiveProtocol.reply(), sent())
        reply("Sunny.", byteArrayOf(3, 4))
        assertEquals(listOf("speaking", "said: Sunny.", "quiet"), List(3) { next() })
        assertEquals(null, provider.received.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun aLateCalendarCannotAnswerWeatherUnderAReusedProviderId() {
        preamble()
        toolCall("same", "calendar")
        assertEquals("tool: calendar {}", next())
        stopPreamble()
        session.say("weather?")
        provider.send("""{"type":"response.done","response":{"status":"cancelled","status_details":{"reason":"client_cancelled"}}}""")
        assertEquals(LiveProtocol.say("weather?"), List(2) { sent() })
        val waiting = CountDownLatch(1)
        onLog = { if (it == "live: the reply waits on its tools") waiting.countDown() }
        toolCall("same", "weather")
        assertEquals("tool: weather {}", next())
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        session.toolResult(reads.first(), """{"event":"synthetic-calendar"}""")
        val current = """{"weather":"snow"}"""
        session.toolResult(reads.last(), current)
        assertEquals(LiveProtocol.toolOutput("same", current), sent())
        assertEquals(LiveProtocol.reply(), sent())
    }

    @Test fun aDuplicateIdInOneResponseCannotStartASecondRead() {
        preamble()
        toolCall("same", "calendar")
        assertEquals("tool: calendar {}", next())
        toolCall("same", "weather")
        assertEquals("refused: network", next())
        assertEquals("quiet", next())
        session.toolResult(reads.single(), """{"event":"synthetic-calendar"}""")
        assertTrue(provider.received.isEmpty())
    }

    @Test fun `Talk discards late audio and words even if completion beats cancellation`() {
        preamble()
        stopPreamble()
        session.say("next")
        reply("stale", byteArrayOf(5, 6))
        assertEquals(LiveProtocol.say("next"), List(2) { sent() })
        provider.send("""{"type":"error","error":{"code":"response_cancel_not_active"}}""")
        reply("fresh", byteArrayOf(3, 4))
        assertEquals(listOf("speaking", "said: fresh", "quiet"), List(3) { next() })
        assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
    }

    @Test fun `Talk cannot hide a real refusal in the stopped response`() {
        preamble()
        stopPreamble()
        session.say("next")
        provider.send("""{"type":"response.done","response":{"status":"failed","status_details":{"error":{"code":"insufficient_quota"}}}}""")
        assertEquals("refused: credit", next())
        assertEquals(null, provider.received.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun `Talk during drain suppresses words even after the provider has finished`() {
        player.blockDrain = true
        preamble()
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertTrue(player.draining.await(5, TimeUnit.SECONDS))
        session.stop()
        player.releaseDrain.countDown()
        assertEquals("quiet", next())
        session.say("next")
        assertEquals(LiveProtocol.say("next"), List(2) { sent() })
        reply("fresh", byteArrayOf(3, 4))
        assertEquals(listOf("speaking", "said: fresh", "quiet"), List(3) { next() })
    }

    private fun queuedDuringDrain(stop: Boolean) {
        player.blockDrain = true
        preamble()
        session.say("next")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertTrue(player.draining.await(5, TimeUnit.SECONDS))
        try {
            assertEquals(null, provider.received.poll(200, TimeUnit.MILLISECONDS))
            if (stop) session.stop()
        } finally {
            player.releaseDrain.countDown()
        }
        if (!stop) assertEquals("said: Let me look.", next())
        assertEquals("quiet", next())
        assertEquals(LiveProtocol.say("next"), List(2) { sent() })
        reply("fresh", byteArrayOf(3, 4))
        assertEquals(listOf("speaking", "said: fresh", "quiet"), List(3) { next() })
    }

    @Test fun stoppingAudibleAudioDoesNotCancelTheNextReply() = queuedDuringDrain(stop = true)

    @Test fun naturalDrainReleasesTheNextReply() = queuedDuringDrain(stop = false)

    @Test fun `a reply that calls a tool waits for its output, then carries on as one reply`() {
        session.open()
        session.say("what's the weather")
        sent(); sent()

        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me look."}""")
        toolCall("c1", "weather")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        // The tool call goes to the runtime as it arrives, not behind the audio (round 3, N5): either may come first.
        assertEquals(setOf("speaking", "tool: weather {}"), List(2) { next() }.toSet())
        // Nothing more goes until the output is back: the reply isn't over, so the engine hears no stop.
        assertEquals(null, provider.received.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(null, heard.poll(100, TimeUnit.MILLISECONDS))

        session.toolResult(reads.single(), """{"result":{"sky":"snow"}}""")
        assertTrue(sent().contains(""""type":"function_call_output""""))
        assertEquals("""{"type":"response.create"}""", sent())
        reply("It's snowing.", byteArrayOf(3, 4))

        // One reply for the one turn: its words are both parts, and the voice stops once.
        assertEquals(listOf("said: Let me look. It's snowing.", "quiet"), List(2) { next() })
        assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
    }

    @Test fun emptyToolContinuationDoesNotCountThePreambleAsAnAnswer() {
        preamble()
        toolCall("c1", "calendar")
        assertEquals("tool: calendar {}", next())
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        session.toolResult(reads.single(), "{}")
        assertEquals(LiveProtocol.toolOutput("c1", "{}"), sent())
        assertEquals(LiveProtocol.reply(), sent())
        session.say("next")

        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"  "}""")
        provider.send("""{"type":"response.done","response":{"status":"completed","output":[]}}""")

        assertEquals(listOf("refused: network", "quiet"), List(2) { next() })
        assertTrue(provider.received.isEmpty())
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
        session.toolResult(reads.single(), """{"result":{"events":[]}}""")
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

    @Test fun aLostResultRouteCannotAskTheProviderToSpeakForTheBot() {
        session.open()
        session.say("how's it going")
        sent(); sent()
        reply("Good, thanks.", byteArrayOf(1, 2))
        assertEquals(listOf("speaking", "said: Good, thanks.", "quiet"), List(3) { next() })
        session.context("Otto has finished, and says: added.", spoken = true)
        assertEquals("refused: network", next())
        assertTrue(provider.received.isEmpty())
        assertFalse(logs.any { it.contains("added") || it.contains("Otto") })
    }

    // PR #45 round 3, N5 (Opus): the tool call must reach the runtime while the preamble still plays, so the tool's
    // time runs under the preamble, not after it. Here the player's write is held: the call must not wait for it.
    @Test fun `a tool call reaches the runtime while the preamble's audio is still being written`() {
        session.open()
        session.say("what's the weather")
        sent(); sent()
        val held = java.util.concurrent.CountDownLatch(1)
        player.gate = held

        provider.send(audio(1, 2))
        while (player.waiting == 0) Thread.sleep(5)
        toolCall("c1", "weather")

        assertEquals("tool: weather {}", heard.poll(2, TimeUnit.SECONDS))
        held.countDown()
    }

    // PR #45 round 3, N4 (Opus): a reply that said only its preamble ("Let me check.") and then lost the connection
    // while waiting on its tool hasn't answered: its turn must go to the bot at the fallback, so no words are reported.
    @Test fun `a preamble before a tool wait the connection cut is not taken as the answer`() {
        session.open()
        session.say("what's on my calendar")
        sent(); sent()

        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me check."}""")
        toolCall("c1", "calendar")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(setOf("speaking", "tool: calendar {}"), List(2) { next() }.toSet())
        while (logs.none { it == "live: the reply waits on its tools" }) Thread.sleep(5)

        provider.socket.close(1011, null)

        assertEquals(listOf("refused: network", "quiet"), List(2) { next() })
        assertEquals(null, heard.poll(300, TimeUnit.MILLISECONDS))
    }

    // Codex on #45: the tool's output went back, and the connection was cut before the reply carried on. What it said
    // is still only its preamble, not the answer, so its turn goes to the bot at the fallback.
    @Test fun `a preamble whose tool came back, cut before the reply carried on, is not taken as the answer`() {
        session.open()
        session.say("what's on my calendar")
        sent(); sent()

        provider.send(audio(1, 2))
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me check."}""")
        toolCall("c1", "calendar")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(setOf("speaking", "tool: calendar {}"), List(2) { next() }.toSet())
        while (logs.none { it == "live: the reply waits on its tools" }) Thread.sleep(5)
        session.toolResult(reads.single(), """{"result":{"events":[]}}""")
        assertTrue(sent().contains(""""type":"function_call_output""""))
        assertEquals("""{"type":"response.create"}""", sent())

        provider.socket.close(1011, null)

        assertEquals(listOf("refused: network", "quiet"), List(2) { next() })
        assertEquals(null, heard.poll(300, TimeUnit.MILLISECONDS))
    }

    // Codex on #45: a stop from the runtime's queue that lands while the tool outputs go back must not slip its cancel
    // in before the reply carries on: that cancel would cancel nothing, and the reply would start after the stop.
    @Test fun `a stop as the tool outputs go back cancels the reply that carries on`() {
        session.open()
        session.say("what's the weather")
        sent(); sent()
        toolCall("c1", "weather")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals("tool: weather {}", next())
        while (logs.none { it == "live: the reply waits on its tools" }) Thread.sleep(5)
        // The stop comes from another thread just as the outputs are being sent, and is given time to finish there.
        onLog = { line ->
            if (line.startsWith("live: tool outputs sent")) {
                onLog = null
                Thread { session.stop() }.apply { start() }.join(300)
            }
        }

        session.toolResult(reads.single(), """{"result":{"sky":"snow"}}""")

        assertTrue(sent().contains(""""type":"function_call_output""""))
        assertEquals("""{"type":"response.create"}""", sent())
        assertEquals("""{"type":"response.cancel"}""", sent())
    }

    private fun playingSelector(clock: AtomicLong, turn: String): (Long) -> String? {
        val question = TranscriptLine(2_000, Speaker.Burooj, "what's on today", turn)
        val feel = CallFeedback("c_synthetic", VoiceEngine.Kokoro, 1_797_800_000_000L)
        // Independent marks on the same scripted timeline. Ask only through the real opt-in selector.
        fun selected(markAt: Long): String? {
            val target = FeedbackWords(feel) { CallMode.Live }
            val mark = feel.marker(FeltOffMark(markAt, "otto", CallSettings(), turn, MarkMoment.Playing, CallMode.Live))
            target.marked(mark, markAt, verified = true)
            val include = CallAction.IncludeFeedbackWords(true, turn, markAt + 2_000)
            return target.request(include, clock.get(), "otto", listOf(question)) {
                session.currentWords()?.let { TranscriptLine(it.readyAt, Speaker.Radio, it.text, it.turnId) }
            }?.transcript?.lastOrNull()?.text
        }
        return ::selected
    }

    private fun part(item: String, content: Int) =
        """"response_id":"one","item_id":"$item","content_index":$content"""

    @Test fun aSecondItemInOneReplyWaitsForItsOwnWrite() =
        checkParts(part("a", 0), part("b", 0))

    @Test fun aSecondContentIndexWaitsEvenWithoutAnAudioDoneBoundary() =
        checkParts(part("a", 0), part("a", 1), finishFirst = false)

    @Test fun anUnrelatedWriteCannotReleaseUnmatchedWords() =
        checkParts(part("a", 0), part("b", 1), written = part("c", 1), matched = false)

    @Test fun missingIdsCannotExtendAnAnonymousReply() =
        checkParts("", "", matched = false)

    @Test fun partialIdsCannotBorrowTheFirstWrite() =
        checkParts(part("a", 0), """"item_id":"a"""", matched = false)

    @Test fun aDuplicateTranscriptCannotReuseAWrittenPart() =
        checkParts(part("a", 0), part("a", 0), matched = false)

    @Test fun aNamedTranscriptCanStillFollowItsOwnAudioDone() {
        session.open()
        session.say("what's on today", turnId = "turn-1")
        sent(); sent()
        val key = part("a", 0)
        provider.send(audio(1, 2).dropLast(1) + ",$key}")
        provider.send("""{"type":"response.output_audio.done",$key}""")
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Morning.",$key}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(listOf("speaking", "said: Morning.", "quiet"), List(3) { next() })
    }

    @Test fun anUnidentifiedTranscriptAfterAudioDoneCannotCompleteAToolPreamble() {
        preamble("turn-1")
        toolCall("read", "calendar")
        assertEquals("tool: calendar {}", next())
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        session.toolResult(reads.single(), "{}")
        assertEquals(LiveProtocol.toolOutput("read", "{}"), sent())
        assertEquals(LiveProtocol.reply(), sent())
        provider.send(audio(3, 4))
        provider.send("""{"type":"response.output_audio.done"}""")
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Friday."}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals("quiet", next())
        assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
        assertEquals(null, session.currentWords())
    }

    private fun checkParts(
        first: String, second: String, written: String = second,
        finishFirst: Boolean = true, matched: Boolean = true,
    ) {
        fun frame(json: String, key: String) =
            provider.send(if (key.isEmpty()) json else json.dropLast(1) + ",$key}")
        val clock = AtomicLong(4_000)
        session.clock = clock::get
        val turn = "turn-1"
        val selected = playingSelector(clock, turn)
        session.open()
        session.say("what's on today", turnId = turn)
        assertEquals(LiveProtocol.say("what's on today"), List(2) { sent() })
        frame(audio(1, 2), first)
        assertEquals("speaking", next())
        frame("""{"type":"response.output_audio_transcript.done","transcript":"Morning."}""", first)
        if (finishFirst) frame("""{"type":"response.output_audio.done"}""", first)

        val write = CountDownLatch(1)
        player.gate = write
        player.blockDrain = true
        try {
            frame("""{"type":"response.output_audio_transcript.done","transcript":"Friday."}""", second)
            frame(audio(3, 4), written)
            assertTrue(player.atWrite.await(5, TimeUnit.SECONDS))
            assertEquals(listOf<Byte>(1, 2), player.played.toList())
            clock.set(11_000)
            assertEquals("only the first part was written", "Morning.", selected(6_000))
            write.countDown()
            provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
            assertTrue(player.draining.await(5, TimeUnit.SECONDS))
            assertEquals(listOf<Byte>(1, 2, 3, 4), player.played.toList())
            clock.set(18_000)
            assertEquals(if (matched) "Morning. Friday." else "Morning.", selected(13_000))
            assertEquals(if (matched) null else "Morning.", selected(6_000))
        } finally {
            write.countDown()
            player.releaseDrain.countDown()
        }
        assertEquals(if (matched) "said: Morning. Friday." else "said: Morning.", next())
        assertEquals("quiet", next())
        assertEquals(null, session.currentWords())
        assertTrue(provider.received.isEmpty())
    }

    @Test fun aPlayingPreambleCannotAuthorizeTheUnheardToolContinuation() {
        val clock = AtomicLong(4_000)
        session.clock = clock::get
        val turn = "turn-1"
        val selected = playingSelector(clock, turn)

        preamble(turn)
        toolCall("read", "calendar")
        assertEquals("tool: calendar {}", next())
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        session.toolResult(reads.single(), "{}")
        assertEquals(LiveProtocol.toolOutput("read", "{}"), sent())
        assertEquals(LiveProtocol.reply(), sent())

        val write = CountDownLatch(1)
        player.gate = write
        player.blockDrain = true
        try {
            provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Friday."}""")
            provider.send(audio(3, 4))
            provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
            assertTrue(player.atWrite.await(5, TimeUnit.SECONDS))
            assertEquals(listOf<Byte>(1, 2), player.played.toList())
            clock.set(11_000)
            val whileBlocked = selected(6_000)
            write.countDown()
            assertTrue(player.draining.await(5, TimeUnit.SECONDS))
            clock.set(18_000)
            assertEquals("Let me look. Friday.", selected(13_000))
            val afterWrite = selected(6_000)
            assertEquals("Let me look.", whileBlocked)
            assertEquals("later playback cannot extend an earlier mark", null, afterWrite)
        } finally {
            write.countDown()
            player.releaseDrain.countDown()
        }
        assertEquals("said: Let me look. Friday.", next())
        assertEquals("quiet", next())
    }

    @Test fun duringPlaybackAnExplicitRequestCanReadOnlyTheActiveReply() {
        val gate = player.releaseDrain
        player.blockDrain = true
        val write = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        player.gate = write
        val now = AtomicLong(4_000)
        session.clock = { now.get().also { arrived.countDown() } }
        session.open()
        session.say("synthetic", turnId = "turn-1")
        provider.received.poll(5, TimeUnit.SECONDS)
        reply("synthetic answer", byteArrayOf(1, 2))
        try {
            // The socket has the timestamp even while the player is blocked on the first chunk.
            assertTrue(arrived.await(4, TimeUnit.SECONDS))
            assertEquals(null, session.currentWords())
            now.set(7_000)
            write.countDown()
            assertEquals("speaking", next())
            assertTrue(player.draining.await(5, TimeUnit.SECONDS))
            val current = requireNotNull(session.currentWords())
            assertEquals("turn-1", current.turnId)
            // The text arrived at 4 s. No samples were accepted until 7 s.
            assertEquals(7_000L, current.readyAt)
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

        override fun write(pcm16: ByteArray, beforeWrite: () -> Unit, current: () -> Boolean) {
            beforeWrite()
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
        @Volatile var blockDrain = false
        val draining = CountDownLatch(1)
        val releaseDrain = CountDownLatch(1)
        override fun drain() {
            if (blockDrain) {
                draining.countDown()
                releaseDrain.await(5, TimeUnit.SECONDS)
            }
        }
        override fun stop() { stopped = true; stoppedLatch.get().countDown() }
        override fun close() = Unit
    }
}
