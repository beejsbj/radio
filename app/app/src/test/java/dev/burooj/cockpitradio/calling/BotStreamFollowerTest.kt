package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-230: the call's follow of a bot's stream keeps the cursor a reconnect sends. */
@OptIn(ExperimentalCoroutinesApi::class)
class BotStreamFollowerTest {
    private val bots = """{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}"""

    @Test fun aDropBeforeDirectAdmissionWaitsOnlyUntilTheOriginalDeadline() = runTest {
        for (firstOpen in listOf(500L, 4_500L)) {
            val stream = FakeBackend(bots, null, stayOpen = true, epoch = "e1")
            val follower = BotStreamFollower(stream, "otto", { false }, {}, {}, {}, {})
            val deadline = testScheduler.currentTime + 5_000
            var dropped = false
            val send = async(start = CoroutineStart.UNDISPATCHED) {
                val ready = follower.awaitDirect(deadline) {
                    // Disconnect between observing the first baseline and admitting the POST.
                    if (!dropped && follower.readyForDirect) {
                        dropped = true
                        stream.dropConnection()
                        runCurrent()
                        assertFalse(follower.readyForDirect)
                    }
                    testScheduler.currentTime
                }
                if (ready) CallRuntime.sendDirect(stream, CallAction.SendVoiceTurn(CallBot("otto", "Otto"), "Hi", "one"))
            }
            advanceTimeBy(firstOpen)
            val reader = backgroundScope.launch { follower.run() }
            advanceTimeBy(1_001) // one-second reconnect backoff
            send.await()
            assertTrue(dropped)
            assertEquals(2, stream.streamRequests.size)
            assertEquals(if (firstOpen == 500L) listOf("one") else emptyList(), stream.voiceTurns.map { it.third })
            reader.cancel()
        }
    }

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
                        assertTrue(checkNotNull(follower.correctionPermit()).awaitAdmission())
                    }
                } finally {
                    release.countDown()
                }
                val sent = loss == "none" || loss == "rose"
                assertEquals(loss, sent, send.await())
                assertEquals(loss, if (sent) 1 else 0, server.requestCount)
                assertFalse(permit.awaitAdmission())
            }
            job.cancel()
        }
    }

    @Test fun aStoppedEngineQueueCannotKeepOrReviveTheSend() = runTest {
        val stream = FakeBackend(bots, null, stayOpen = true, epoch = "e1")
        val queue = ArrayDeque<() -> Unit>()
        val follower = BotStreamFollower(stream, "otto", { false }, {}, {}, {}, { error(it) },
            dispatch = { queue.addLast(it) })
        backgroundScope.launch { follower.run() }
        runCurrent()
        queue.removeFirst().invoke()
        val permit = checkNotNull(follower.correctionPermit())
        stream.turnStarted("otto", "other", "first")
        runCurrent()
        val send = async { permit.awaitAdmission() }
        advanceTimeBy(4_999)
        assertFalse(send.isCompleted)
        advanceTimeBy(2)
        assertFalse(send.await())
        queue.removeFirst().invoke()
        assertFalse(permit.awaitAdmission())
    }

    // Hold the SSE body open. Reaching the next read proves the real Hermes
    // reader decoded and published the preceding frame into its channel.
    private class StreamBody : Source {
        val opened = CountDownLatch(1)
        val frame = CompletableFuture<String>()
        val published = CountDownLatch(1)
        private val end = CountDownLatch(1)
        private var first = true

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (first) {
                first = false
                opened.countDown()
                val bytes = frame.get(10, TimeUnit.SECONDS).toByteArray()
                check(bytes.size <= byteCount)
                sink.write(bytes)
                return bytes.size.toLong()
            }
            published.countDown()
            check(end.await(10, TimeUnit.SECONDS))
            return -1L
        }

        override fun close() {
            frame.complete("")
            end.countDown()
        }

        override fun timeout() = Timeout.NONE

        fun backend(): HermesBackend {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("X-Cockpit-After", "100").header("X-Cockpit-Epoch", "e1")
                    .body(buffer().asResponseBody()).build()
            }.build()
            return HermesBackend("https://fixture.invalid/cockpit/v0", deviceKey = { "fixture" }, client = client)
        }
    }

    @Test fun receivedOwnershipEvidenceMustReachTheEngineBeforeTheCorrectionPost() = runTest {
        for (case in listOf("rival", "contradiction", "replay", "rose")) StreamBody().use { body ->
            val stream: Backend = if (case == "rose") FakeBackend(bots, null, stayOpen = true, epoch = "e1")
                else body.backend()
            val queue = ArrayDeque<() -> Unit>()
            lateinit var engine: CallEngine
            var reduced: ConversationEvent? = null
            val actions = mutableListOf<CallAction>()
            val follower = BotStreamFollower(stream, "otto", { false }, {}, { event ->
                event.toRunEvent()?.let {
                    reduced = event
                    actions += engine.handle(CallEvent.Run(15_000, it))
                }
            }, {}, { error(it) }, dispatch = { queue.addLast(it) })
            engine = CallEngine("call") { follower.correctionPermit() }
            val job = backgroundScope.launch { follower.run() }
            runCurrent()
            if (stream is HermesBackend) {
                assertTrue(body.opened.await(10, TimeUnit.SECONDS))
                runCurrent()
            }
            queue.removeFirst().invoke() // stream opened
            val otto = CallBot("otto", "Otto")
            val judge = FallbackJudge(null)
            suspend fun post(event: CallEvent) {
                for (action in engine.handle(event)) {
                    actions += action
                    if (action is CallAction.AskJudge)
                        post(CallEvent.JudgeAnswered(event.at, action.questionId, judge.answer(action.question)))
                }
            }
            suspend fun say(at: Long, text: String) {
                post(CallEvent.SpeechStarted(at))
                post(CallEvent.TurnModelVerdict(at + 900, at + 500, complete = true))
                post(CallEvent.SpeechSegment(at + 1_050, at, at + 500, text, OwnVoice.Burooj))
            }
            post(CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true))
            say(1_000, "Otto, email Sam the report")
            val client = actions.filterIsInstance<CallAction.SendVoiceTurn>().single().clientTurnId
            val start = ConversationEvent.TurnStarted(101, "otto", "email", client)
            val finish = ConversationEvent.TurnCompleted(102, "otto", "email", "success", clientMessageId = client)
            post(CallEvent.Run(2_500, checkNotNull(start.toRunEvent())))
            say(3_000, "Otto, actually, email Alex the report instead")
            post(CallEvent.Run(4_500, checkNotNull(finish.toRunEvent())))
            val report = actions.filterIsInstance<CallAction.Speak>().single()
            assertTrue(report.text, "use my correction" in report.text)
            assertTrue(report.beginPlayback())
            post(CallEvent.Playback(5_000, report.utteranceId, PlaybackState.Started))
            post(CallEvent.Playback(10_000, report.utteranceId, PlaybackState.Finished))
            say(12_000, "Otto, I checked, use my correction")
            val change = actions.filterIsInstance<CallAction.SendVoiceTurn>().last()
            assertTrue(change.correction != null)
            MockWebServer().use { server ->
                server.start()
                fun receipt(id: String) = server.enqueue(MockResponse.Builder().code(202)
                    .body("""{"bot":"otto","client_message_id":"$id","message_id":"m"}""").build())
                val http = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" })
                val ready = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val waiting = CompletableFuture<Boolean>()
                val backend = object : Backend by http {
                    override suspend fun sendCorrection(botId: String, transcript: String, clientMessageId: String,
                        admit: suspend () -> Boolean): SendReceipt? =
                        http.sendCorrection(botId, transcript, clientMessageId) {
                            ready.complete(Unit)
                            release.await()
                            coroutineScope {
                                val check = async(start = CoroutineStart.UNDISPATCHED) { admit() }
                                waiting.complete(!check.isCompleted)
                                check.await()
                            }
                        }
                }
                val send = async { CallRuntime.sendDirect(backend, change) }
                ready.await()
                if (stream is FakeBackend) {
                    stream.publish(start.copy(botId = "rose"))
                    runCurrent()
                } else {
                    val seq = if (case == "replay") 102 else 103
                    val type = if (case == "rival") "turn.started" else "turn.completed"
                    val run = if (case == "rival") "other" else "email"
                    val outcome = if (case == "contradiction") "interrupted" else "success"
                    val data = """{"turn_id":"$run","client_message_id":"$client","outcome":"$outcome","outcome_confirmed":true}"""
                    val json = """{"v":0,"seq":$seq,"bot":"otto","type":"$type","data":$data}"""
                    body.frame.complete("id: $seq\nevent: $type\ndata: $json\n\n")
                    assertTrue(body.published.await(10, TimeUnit.SECONDS))
                }
                val ordinary = CallAction.SendVoiceTurn(otto, "Set a timer", "timer")
                if (case != "rose") receipt("timer")
                receipt(change.clientTurnId)
                release.complete(Unit)
                // Keep the test dispatcher (and therefore the collector) paused
                // while the IO worker reaches its admission decision.
                assertEquals(case, case != "rose", waiting.get(10, TimeUnit.SECONDS))
                assertTrue(queue.isEmpty())
                if (case != "rose") {
                    runCurrent()
                    assertEquals(1, queue.size)
                    assertFalse(send.isCompleted)
                    assertTrue(CallRuntime.sendDirect(backend, ordinary))
                    assertEquals(ContractCodec.encodeSend(ordinary.text, "timer", ContractCodec.VOICE_TURN),
                        server.takeRequest().body!!.utf8())
                    queue.removeFirst().invoke()
                    val expected = when (case) {
                        "rival" -> start.copy(seq = 103, turnId = "other")
                        "contradiction" -> finish.copy(seq = 103, outcome = "interrupted")
                        else -> finish
                    }
                    assertEquals(expected.toRunEvent(), reduced?.toRunEvent())
                }
                val allowed = case == "replay" || case == "rose"
                assertEquals(case, allowed, send.await())
                assertEquals(case, if (case == "replay") 2 else 1, server.requestCount)
                if (allowed) assertEquals(ContractCodec.encodeSend(change.text, change.clientTurnId, ContractCodec.VOICE_TURN),
                    server.takeRequest().body!!.utf8())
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
