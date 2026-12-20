package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.feel.FeelSettings
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The real [LiveSession] joined to the real [CallEngine] (PR #36 round 3): what the session emits, in the order it
 * emits it, is what the engine decides on. The engine's own timelines script that order; this test keeps the script
 * honest. A scripted provider (MockWebServer), synthetic text; no provider is called.
 */
class LiveSessionEngineTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val server = MockWebServer()
    private val provider = Provider()
    private val heard = LinkedBlockingQueue<LiveVoiceEvent>()
    private val engine = CallEngine("call-1")
    private val sentToBot = mutableListOf<String>()
    private var now = 0L
    private lateinit var session: LiveSession

    @Before fun setUp() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(provider).build())
        server.start()
        val credential = LiveCredential("test-credential", "2027-01-15T08:10:00Z", server.url("/v1/realtime").toString(), "m", "Radio")
        session = LiveSession(credential, NullPlayer(), object : LiveSession.Listener {
            override fun onSpeaking(started: Boolean) = heard.put(LiveVoiceEvent.Speaking(started))
            override fun onSaid(text: String) = heard.put(LiveVoiceEvent.Said(text))
            override fun onRefused(reason: LiveRefusal) = heard.put(LiveVoiceEvent.Refused(reason))
        }, OkHttpClient())
        handle(CallEvent.CallStarted(0, otto, CallMode.Live, CallSettings(handsFree = false)))
        session.open()
    }

    @After fun tearDown() {
        session.close()
        server.close()
    }

    /** The engine's actions, done as the runtime does: live turns to the session, voice turns noted. */
    private fun handle(event: CallEvent) {
        for (action in engine.handle(event)) when (action) {
            is CallAction.SendToLiveVoice -> session.say(action.text)
            is CallAction.SendVoiceTurn -> sentToBot += action.text
            else -> Unit
        }
    }

    /** One push-to-talk turn. */
    private fun says(text: String) {
        val at = (now + 1_000).also { now = it }
        handle(CallEvent.TalkPressed(at))
        handle(CallEvent.SpeechSegment(at + 100, at + 10, at + 90, text))
        handle(CallEvent.TalkReleased(at + 200))
        handle(CallEvent.EndOfTurn(at + 300))
    }

    /** Feed the engine the next [n] things the session reported, as they came. */
    private fun relay(n: Int) = repeat(n) {
        val event = heard.poll(5, TimeUnit.SECONDS) ?: error("the session reported nothing")
        now += 100
        handle(CallEvent.LiveVoice(now, event))
    }

    private fun audio() = """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(byteArrayOf(1, 2))}"}"""

    private fun reply(words: String) {
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$words"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
    }

    private fun threeTurnsThenTheSecondIsCut(cut: () -> Unit) {
        says("first")
        says("second")
        says("third")
        provider.takeTurn()
        reply("One.")
        relay(3) // speaking, said, quiet
        provider.takeTurn()
        provider.send(audio())
        relay(1) // speaking
        cut()
        relay(2) // the refusal and the voice's stop, in the session's order
    }

    @Test fun `a dropped connection mid-reply loses no turn`() {
        threeTurnsThenTheSecondIsCut { provider.socket.close(1011, null) }

        assertEquals("the cut turn and the one behind it go to the bot", listOf("second", "third"), sentToBot)
    }

    @Test fun `credit running out mid-reply loses no turn`() {
        threeTurnsThenTheSecondIsCut {
            provider.send(
                """{"type":"response.done","response":{"status":"failed","status_details":""" +
                    """{"error":{"type":"invalid_request_error","code":"insufficient_quota"}}}}""",
            )
        }

        assertEquals(listOf("second", "third"), sentToBot)
    }

    @Test fun `a reply the provider cuts short loses no turn, even with some of its words`() {
        // T-343 item 2: an incomplete reply read as a normal end, and its turn was released.
        threeTurnsThenTheSecondIsCut {
            provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Well, the"}""")
            provider.send(
                """{"type":"response.done","response":{"status":"incomplete","status_details":""" +
                    """{"type":"incomplete","reason":"content_filter"}}}""",
            )
        }

        assertEquals(listOf("second", "third"), sentToBot)
    }

    @Test fun delayedComplaintCannotStopTheFollowingLiveTurn() {
        val call = CallEngine("synthetic")
        val actions = mutableListOf<CallAction>()
        fun event(e: CallEvent) { actions += call.handle(e) }
        event(CallRuntime.callStarted(0, otto, CallMode.Live, FeelSettings().callSettings(), ownVoice = true, startedLocked = true))
        fun say(at: Long, text: String) {
            event(CallEvent.SpeechStarted(at))
            event(CallEvent.SpeechSegment(at + 600, at, at + 500, text, OwnVoice.Burooj))
            event(CallEvent.TurnModelVerdict(at + 600, at + 500, complete = true))
        }
        for ((i, text) in listOf("Otto, first", "Otto, second").withIndex()) {
            val at = 1_000L + i * 2_000L
            say(at, text)
            val question = actions.filterIsInstance<CallAction.AskJudge>().last()
            event(CallEvent.JudgeAnswered(at + 700, question.questionId, JudgeAnswer.Addressed("otto")))
            val turn = actions.filterIsInstance<CallAction.SendToLiveVoice>().last()
            session.say(turn.text, turn.clientTurnId)
        }
        provider.takeTurn()
        provider.send(audio())
        event(CallEvent.LiveVoice(5_000, heard.poll(5, TimeUnit.SECONDS)!!))
        say(6_000, "You keep cutting me off")
        val stop = actions.filterIsInstance<CallAction.StopPlayback>().single()

        // Delay the call thread after issuing the stop. The player drains A and sends B
        // before the call thread can handle A's quiet notification.
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        provider.takeTurn()
        assertEquals("synthetic-live-1", stop.liveTurnId)
        session.stop(stop.liveTurnId)
        assertEquals(null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        reply("Second answer.")
        repeat(4) { event(CallEvent.LiveVoice(7_000L + it, heard.poll(5, TimeUnit.SECONDS)!!)) }
        event(CallEvent.Tick(16_000))
        assertEquals("synthetic-live-1", actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark.turnId)
        assertEquals(1, actions.filterIsInstance<CallAction.AppendTranscript>().count { it.line.text == "Second answer." })
        assertEquals(0, actions.filterIsInstance<CallAction.SendVoiceTurn>().size)
    }

    private class Provider : WebSocketListener() {
        val received = LinkedBlockingQueue<String>()
        private val opened = LinkedBlockingQueue<WebSocket>()
        val socket: WebSocket by lazy { opened.poll(5, TimeUnit.SECONDS) ?: error("never opened") }

        fun send(frame: String) {
            socket.send(frame)
        }

        /** A turn's two frames: the words, then the request for a reply. */
        fun takeTurn() = repeat(2) { received.poll(5, TimeUnit.SECONDS) ?: error("no turn came") }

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

    private class NullPlayer : LivePlayer {
        override fun write(pcm16: ByteArray, current: () -> Boolean) = Unit
        override fun drain() = Unit
        override fun stop() = Unit
        override fun close() = Unit
    }
}
