package dev.burooj.cockpitradio.calling

import android.os.Looper
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.CallMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onStart
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** T-356. Stop the summary fetch while watching what actually crosses the scripted provider socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveSwitchTest {
    private val call = CallRuntimeHarness(backend = FakeBackend(
        """{"contract":"v0","bots":[{"id":"otto","name":"Otto"},{"id":"rose","name":"Rose"}]}""",
        null, stayOpen = true,
    ))
    private val server = MockWebServer()
    private val frames = LinkedBlockingQueue<String>()
    private val fetching = LinkedBlockingQueue<String>()
    private val rose = CompletableDeferred<String>()
    private val posts = LinkedBlockingQueue<String>()
    private val second = CompletableDeferred<Unit>()
    private val subscribed = CompletableDeferred<Unit>()
    private val gateway = object : Backend by call.backend {
        override fun events(botId: String, after: StreamCursor?) = call.backend.events(botId, after).onStart {
            if (botId == "rose") subscribed.await()
        }
        override suspend fun sendHandOff(botId: String, transcript: String, clientMessageId: String): SendReceipt {
            posts.add(transcript)
            if ("eggs" in transcript) second.await()
            return call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
        }
        override suspend fun liveCredential(botId: String) =
            LiveCredential("fixture", "2027-01-15T08:10:00Z", server.url("/live").toString(), "test", "Radio")
        override suspend fun memorySummary(botId: String): String {
            fetching.add(botId)
            return if (botId == "rose") rose.await() else "otto-fixture"
        }
    }
    private val player = object : LivePlayer {
        override fun write(pcm16: ByteArray, current: () -> Boolean) = Unit
        override fun drain() = Unit
        override fun stop() = Unit
        override fun close() = Unit
    }

    @Before fun start() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.add(text)
                if (text == LiveProtocol.reply()) {
                    webSocket.send("""{"type":"response.output_audio.delta","delta":"AQI="}""")
                    webSocket.send("""{"type":"response.output_audio_transcript.done","transcript":"Reply."}""")
                    webSocket.send("""{"type":"response.done","response":{"status":"completed"}}""")
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }).build())
        server.start()
        call.start(gateway = gateway, live = { credential, listener -> LiveSession(credential, player, listener) })
        call.waitFor("roster in Live") {
            call.runtime.state.value.let { it.mode == CallMode.Live && "rose" in it.botNames }
        }
        call.says("Rose, how are you")
        assertEquals("rose", fetching.poll(5, TimeUnit.SECONDS))
    }

    @After fun close() {
        subscribed.complete(Unit)
        second.complete(Unit)
        rose.complete("late")
        call.close()
        server.close()
    }

    private fun throughReply(): String = buildString {
        do {
            val frame = frames.poll(5, TimeUnit.SECONDS) ?: error("missing reply request")
            appendLine(frame)
        } while (frame != LiveProtocol.reply())
    }

    @Test fun endBeforeSubscriptionCountsTheAttemptAndPreventsALatePost() {
        rose.complete("rose-fixture")
        throughReply()
        call.says("Rose, add milk to my list")
        val note = throughReply()
        call.runtime.end()
        call.waitFor("End while Rose has no stream") { call.runtime.state.value.phase == CallPhase.Ended }
        subscribed.complete(Unit)
        assertEquals(null, posts.poll(500, TimeUnit.MILLISECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Call ended. 1 queued job was not sent.", ShadowToast.getTextOfLatestToast())
        assertTrue(note, "trying to pass" in note && "has passed" !in note)
    }

    @Test fun endCannotCountAnInFlightPostAsUnsentWhenItsReceiptIsLate() {
        subscribed.complete(Unit)
        rose.complete("rose-fixture")
        throughReply()
        call.says("Rose, add eggs to my list")
        assertEquals("Rose, add eggs to my list", posts.poll(5, TimeUnit.SECONDS))
        call.runtime.end()
        call.waitFor("End while the POST is in flight") { call.runtime.state.value.phase == CallPhase.Ended }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, ShadowToast.getTextOfLatestToast())
    }

    @Test fun endLeavesBothWaitingJobsUnsentAndShowsOnlyTheCount() {
        subscribed.complete(Unit)
        rose.complete("rose-fixture")
        throughReply()
        for (item in listOf("milk", "eggs", "bread")) {
            call.says("Rose, add $item to my list")
            assertTrue(item in throughReply())
        }
        assertEquals("Rose, add milk to my list", posts.poll(5, TimeUnit.SECONDS))
        call.runtime.end()
        call.waitFor("End does not wait for the first job") { call.runtime.state.value.phase == CallPhase.Ended }
        assertEquals("a queued job started on End", null, posts.poll(500, TimeUnit.MILLISECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Call ended. 2 queued jobs were not sent.", ShadowToast.getTextOfLatestToast())
    }

    @Test fun switchContextPrecedesTheTurnThatNeedsIt() {
        assertEquals("no turn or reply while summary is pending", null, frames.poll(100, TimeUnit.MILLISECONDS))
        rose.complete("rose-fixture")
        val turn = throughReply()
        assertTrue(turn, turn.indexOf("rose-fixture") in 0 until turn.indexOf("Rose, how are you"))
    }

    @Test fun aSupersededSummaryCannotChangeTheNewTarget() {
        call.says("Otto, how are you")
        assertEquals("otto", fetching.poll(5, TimeUnit.SECONDS))
        rose.complete("stale-rose")
        val first = throughReply()
        val second = throughReply()
        assertTrue(first, first.indexOf("now with Rose") in 0 until first.indexOf("Rose, how are you"))
        assertTrue(second, second.indexOf("otto-fixture") in 0 until second.indexOf("Otto, how are you"))
        assertTrue("stale summary reached the session", "stale-rose" !in first + second)
        assertEquals(null, frames.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun stalledSummaryFallsBackToNameBeforeTheTurn() {
        val turn = throughReply()
        assertTrue(turn, turn.indexOf("now with Rose") in 0 until turn.indexOf("Rose, how are you"))
        rose.complete("too-late")
        assertEquals(null, frames.poll(200, TimeUnit.MILLISECONDS))
    }
}
