package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** T-230: the call's follow of a bot's stream keeps the cursor a reconnect sends. */
@OptIn(ExperimentalCoroutinesApi::class)
class BotStreamFollowerTest {
    private val bots = """{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}"""

    @Test fun aSavedChangeNeedsTheOriginalStreamUntilThePostBegins() = runTest {
        for (loss in listOf("none", "rose", "otto", "drop", "reconnect")) {
            val stream = FakeBackend(bots, null, stayOpen = true, epoch = "e1")
            val follower = BotStreamFollower(stream, "otto", { false }, {}, {}, {}, { error(it) })
            val job = backgroundScope.launch { follower.run() }
            runCurrent()
            stream.turnStarted("otto", "original", "first")
            runCurrent()
            val permit = checkNotNull(follower.correctionPermit())
            val action = CallAction.SendVoiceTurn(CallBot("otto", "Otto"), "Send it tomorrow", "change", permit)
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().code(202)
                    .body("""{"bot":"otto","client_message_id":"change","message_id":"m"}""").build())
                // Pause inside the real worker after dispatch but before HTTP admission.
                val ready = CountDownLatch(1)
                val release = CountDownLatch(1)
                val backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = {
                    ready.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    "fixture"
                })
                val send = async(Dispatchers.IO) { CallRuntime.sendDirect(backend, action) }
                try {
                    assertTrue(ready.await(10, TimeUnit.SECONDS))
                    when (loss) {
                        "rose", "otto" -> stream.publish(ConversationEvent.Unknown(0, loss, "unreadable"))
                        "drop", "reconnect" -> stream.dropConnection()
                    }
                    runCurrent()
                    if (loss == "drop" || loss == "reconnect") assertNull(follower.correctionPermit())
                    if (loss == "reconnect") {
                        advanceTimeBy(1_001)
                        assertTrue(checkNotNull(follower.correctionPermit()).admit())
                    }
                } finally {
                    release.countDown()
                }
                val sent = loss == "none" || loss == "rose"
                assertEquals(loss, sent, send.await())
                assertEquals(loss, if (sent) 1 else 0, server.requestCount)
                assertFalse(permit.admit())
            }
            job.cancel()
        }
    }

    @Test fun unreadableFrameSignalsAGapWithoutMovingTheCursor() = runTest {
        val backend = object : Backend by FakeBackend(bots, null) {
            override fun events(botId: String, after: StreamCursor?) = flowOf(
                ConversationEvent.StreamOpened(7, botId, "e1", restarted = false),
                ConversationEvent.Unknown(0, botId, "unreadable"),
            )
        }
        val seen = mutableListOf<ConversationEvent>()
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {},
            onEvent = { seen += it }, onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        job.cancel()
        assertEquals(StreamCursor("e1", 7), follower.cursor)
        assertEquals(dev.burooj.cockpitradio.call.RunEvent.ReplayGap("otto"), seen.last().toRunEvent())
    }

    @Test fun firstDropResumesFromTheBotAtSubscriptionWithoutReadingEarlierCards() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        backend.userEcho("otto", "old", "Earlier message")
        backend.approvalRequested("otto", "old", "earlier command")
        backend.botSays("rose", "other", "Another conversation")
        val seen = mutableListOf<ConversationEvent>()
        val follower = BotStreamFollower(backend, "otto", { false }, {}, { seen += it }, {}, { error(it) })
        backgroundScope.launch { follower.run() }
        runCurrent()
        backend.dropConnection()
        runCurrent()
        backend.botSays("otto", "current", "New reply")
        advanceTimeBy(1_500)
        assertEquals(listOf(null, StreamCursor("e1", 102)), backend.streamRequests)
        assertEquals(listOf(104L), seen.filterNot { it is ConversationEvent.StreamOpened }.map { it.seq })
    }

    @Test fun `two drops in a row after a backend restart do not look like a second restart`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val seen = mutableListOf<ConversationEvent>()
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = { seen += it },
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        // An event in the first epoch, so the cursor has a seq to be stale with.
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        assertEquals(StreamCursor("e1", 101), follower.cursor)

        // The backend restarts; the stream reconnects and is told so, once.
        backend.restart("e2")
        advanceTimeBy(1_500); runCurrent()
        // And drops again before any event in the new epoch.
        backend.dropConnection()
        advanceTimeBy(2_500); runCurrent()
        backend.dropConnection()
        advanceTimeBy(5_000); runCurrent()

        val opened = seen.filterIsInstance<ConversationEvent.StreamOpened>()
        assertEquals(listOf(false, true, false, false), opened.map { it.restarted })
        job.cancel()
    }

    @Test fun `a restart moves the cursor to the new epoch at once`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {},
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        backend.restart("e2")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(StreamCursor("e2", 0), follower.cursor)
        job.cancel()
    }

    @Test fun `an ordinary drop resumes from the last seq of the same epoch`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {},
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        backend.dropConnection()
        advanceTimeBy(1_500); runCurrent()
        assertEquals(StreamCursor("e1", 101), backend.streamRequests.last())
        assertFalse(backend.streamRequests.isEmpty())
        job.cancel()
    }
}
