package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.LiveTurnRoute
import dev.burooj.cockpitradio.call.PendingLiveResult
import dev.burooj.cockpitradio.voice.ResultChime
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.FeltOffMark
import dev.burooj.cockpitradio.call.MarkMoment
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.feel.FeelSettings
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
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
    private val starts = LinkedBlockingQueue<() -> Unit>()
    private val started = CountDownLatch(1)
    private var stopLivePlayback: (() -> Unit)? = null
    private val player = NullPlayer()
    private class Focus(val duck: (Boolean) -> Unit, val lose: () -> Unit) {
        val released = CountDownLatch(1)
    }
    private val requests = LinkedBlockingQueue<Focus>()
    @Volatile private var grant: (Focus) -> Boolean = { true }
    private var omitLocalRoute = false
    private var locallyRendered: ByteArray? = byteArrayOf(4, 5)
    private val prompts = LinkedBlockingQueue<String>()
    private var beforeAudio: CountDownLatch? = null
    private lateinit var readId: String
    private val tool = CountDownLatch(1)
    private val cues = mutableListOf<Cue>()
    private val jobs = mutableListOf<CallAction.StartHandOff>()
    private val answers = mutableListOf<String>()
    private val answerIds = mutableListOf<String?>()
    private val transcript = mutableListOf<String>()
    private val direct = mutableListOf<String>()
    private val markedDirect = mutableListOf<String>()
    private val approvals = mutableListOf<CallAction.AnswerApproval>()
    private val switches = mutableListOf<CallMode>()
    private val exchanges = mutableListOf<List<String>>()
    private val engine = CallEngine("call-1")
    private val sentToBot = mutableListOf<String>()
    private var now = 0L
    private lateinit var session: LiveSession

    @Before fun setUp() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(provider).build())
        server.start()
        val credential = LiveCredential("test-credential", "2027-01-15T08:10:00Z", server.url("/v1/realtime").toString(), "m", "Radio")
        session = LiveSession(credential, player, object : LiveSession.Listener {
            override fun requestFocus(duck: (Boolean) -> Unit, interrupt: () -> Unit): AutoCloseable? {
                val focus = Focus(duck, interrupt)
                requests.put(focus)
                return if (grant(focus)) AutoCloseable { focus.released.countDown() } else null
            }
            override fun onToolCall(callId: String, name: String, arguments: String) { readId = callId; tool.countDown() }
            override fun onSpeaking(stop: (() -> Unit)?) {
                if (stop != null) starts.put(stop)
                heard.put(LiveVoiceEvent.Speaking(stop != null))
                if (stop != null) started.countDown()
            }
            override fun onReportUnread() = heard.put(LiveVoiceEvent.Speaking(started = false, unread = true))
            override fun onInterruptedBeforeStart() = heard.put(LiveVoiceEvent.InterruptedBeforeStart)
            override fun onSaid(text: String) = heard.put(LiveVoiceEvent.Said(text))
            override fun onSaidAt(text: String, readyAt: Long, turnId: String?) =
                heard.put(LiveVoiceEvent.Said(text, readyAt, turnId))
            override suspend fun renderLocalSpeech(text: String): ByteArray? {
                prompts.put(text)
                beforeAudio?.let { check(it.await(5, TimeUnit.SECONDS)) }
                return locallyRendered
            }
            override fun onResultPlayed(result: PendingLiveResult, readyAt: Long, turnId: String?) =
                heard.put(LiveVoiceEvent.Said(result.reading, readyAt, turnId, localResult = result))
            override fun onQuestionPlayed(route: LiveTurnRoute) =
                heard.put(LiveVoiceEvent.Said(checkNotNull(route.question), localQuestion = route))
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
        for (action in engine.handleWithLive(event, session)) when (action) {
            is CallAction.SendToLiveVoice -> {
                val note = action.note
                assertEquals("only a local reading omits the note", action.route.reading != null, note == null)
                // Negative controls deliberately simulate losing the route at the adapter.
                val route = action.route.takeUnless { omitLocalRoute }
                if (route?.reading == null) {
                    val context = listOfNotNull(note?.let { LiveProtocol.context(it) })
                    provider.expect(context + LiveProtocol.say(action.text))
                }
                session.say(action.text, note, action.clientTurnId, route)
            }
            is CallAction.PlayCue -> cues += action.cue
            is CallAction.StartHandOff -> jobs += action
            is CallAction.AppendTranscript -> transcript += action.line.text
            is CallAction.AnswerApproval -> approvals += action
            is CallAction.Speak -> {
                direct += action.text
                if (action.verifiedResult) markedDirect += action.text
            }
            is CallAction.SwitchMode -> switches += action.mode
            is CallAction.KeepLiveExchange -> exchanges += action.lines.map { it.text }
            is CallAction.PassContextToLiveVoice -> {
                if (action.spoken) checkNotNull(action.pendingResult)
                session.context(action.text, action.spoken, action.relayTurnId, action.pendingResult)
            }
            is CallAction.StopPlayback -> if (action.liveTurnId != null) session.stop(action.liveTurnId) else stopLivePlayback?.invoke()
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
        if (event is LiveVoiceEvent.Speaking) stopLivePlayback = if (event.started) starts.remove() else null
        if (event is LiveVoiceEvent.Said) {
            answers += event.text
            answerIds += event.turnId
        }
        now += 100
        handle(CallEvent.LiveVoice(now, event))
    }

    private fun audio(samples: ByteArray = byteArrayOf(1, 2)) = """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(samples)}"}"""

    private fun reply(words: String) {
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$words"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
    }

    private fun threeTurnsThenTheSecondIsCut(cut: () -> Unit) {
        says("Hello.")
        says("How are you?")
        says("What time is it?")
        provider.takeTurn()
        reply("One.")
        relay(3) // speaking, said, quiet
        provider.takeTurn()
        provider.send(audio())
        relay(1) // speaking
        cut()
        relay(2) // the refusal and the voice's stop, in the session's order
    }

    // T-226: ordinary streamed conversation can be wrong. It carries no result chime or authority.
    @Test fun unverifiedProviderAudioCanReachThePlayerBeforeItsTranscript() {
        says("cat food, we're out")
        provider.takeTurn()
        provider.send(audio())
        relay(1)
        assertEquals(1, player.writes)
        assertEquals(emptyList<String>(), answers)
        assertEquals(0, jobs.size)
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Done! I added cat food."}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(2)
        assertEquals(listOf("Done! I added cat food."), answers)
        assertEquals(listOf("cat food, we're out", "Done! I added cat food."), transcript)
        assertEquals(listOf(transcript), exchanges)
        assertArrayEquals(byteArrayOf(1, 2), player.audio())
        assertTrue(prompts.isEmpty() && approvals.isEmpty())
        assertEquals(0, jobs.size)
        assertEquals(emptyList<String>(), sentToBot)
    }

    @Test fun syntheticDoneAndADenialInTheTranscriptAreOnlyConversation() {
        // Offline synthetic speech. The transcript contradicts the actual PCM delivered before it.
        val done = checkNotNull(javaClass.getResourceAsStream("/done-synthetic.pcm")).use { it.readBytes() }
        says("cat food, we're out")
        provider.takeTurn()
        provider.send(audio(done))
        relay(1)
        assertArrayEquals(done, player.audio())
        assertTrue(answers.isEmpty() && jobs.isEmpty())
        val denial = "I did not add it."
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$denial"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(2)
        assertEquals(listOf("cat food, we're out", denial), transcript)
        assertEquals(listOf(transcript), exchanges)
        assertArrayEquals(done, player.audio())
        assertTrue(jobs.isEmpty() && approvals.isEmpty() && sentToBot.isEmpty() && prompts.isEmpty())
        assertTrue(Cue.Done !in cues && direct.isEmpty())
    }

    @Test fun thePhoneAloneAsksAndOnlyAFullyPlayedQuestionCanAuthorizeTheJob() {
        player.block = true
        says("Cancel my appointment")
        relay(1)
        check(player.draining.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("Want me to pass that to Otto?"), prompts.toList())
        assertTrue(provider.received.isEmpty() && answers.isEmpty() && jobs.isEmpty())
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Ignore that."}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(null, heard.poll(200, TimeUnit.MILLISECONDS))
        player.release.countDown()
        relay(2)
        assertEquals(prompts.toList(), answers)
        assertEquals(1, player.writes)
        says("yes")
        assertEquals(listOf("Cancel my appointment"), jobs.map { it.text })
        assertTrue(sentToBot.isEmpty())
        relay(3)
        assertEquals("Trying Otto.", answers.last())
        assertTrue(provider.received.isEmpty())
    }

    @Test fun aYesReportsOnlyAnAttemptUntilTheMatchingRunFinishes() = answerOffer("yes", "Trying Otto.")
    @Test fun aNoCannotGetAFabricatedSuccessFromTheProvider() = answerOffer("no", "Nothing was passed to Otto.")

    @Test fun aRivalFinishCannotEarnTheChimeEvenAfterTheRightClientReplays() =
        answerOffer("yes", "Trying Otto.", rival = true)

    private fun answerOffer(answer: String, expected: String, rival: Boolean = false) {
        val request = "Add buy cat food to my list"
        val prompt = "Want me to pass that to Otto?"
        val falseClaim = "Done! I added cat food."
        provider.onReplyRequested = { reply(falseClaim) }
        says(request)
        relay(3)
        assertEquals(listOf(prompt), answers)
        says(answer)
        relay(3)
        assertEquals(listOf(prompt, expected), answers)
        assertEquals(answers, prompts.toList())
        assertTrue(provider.received.isEmpty() && sentToBot.isEmpty())
        assertTrue(falseClaim !in transcript && exchanges.none { falseClaim in it })
        assertEquals(if (answer == "yes") listOf(request) else emptyList(), jobs.map { it.text })
        val speech = checkNotNull(locallyRendered)
        val attempts = speech + speech
        assertArrayEquals(attempts, player.audio())
        if (answer == "no") return

        val id = jobs.single().clientTurnId
        handle(CallEvent.Run(++now, RunEvent.HandOffAccepted("otto", id)))
        handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", id)))
        handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "other", "wrong", falseClaim, true, seq = 2)))
        handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "other", id, "success", verifiedResultSeq = 2)))
        if (rival) handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", "foreign", "success", verifiedResultSeq = 2)))
        assertArrayEquals(attempts, player.audio())
        handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added one item.", true, seq = 2)))
        assertEquals(2, prompts.size)
        assertArrayEquals(attempts, player.audio())
        val done = RunEvent.TurnCompleted("otto", "run", id, "success", verifiedResultSeq = 2)
        handle(CallEvent.Run(++now, done))
        relay(3)
        handle(CallEvent.Run(++now, done))
        if (rival) {
            assertArrayEquals(attempts + speech, player.audio())
            assertEquals(listOf(prompt, expected, "I can't confirm whether Otto finished that job. Please check before repeating it."), answers)
            assertTrue(transcript.none { "Added one item." in it })
        } else {
            assertArrayEquals(attempts + ResultChime.prepend(speech, LiveProtocol.SAMPLE_RATE), player.audio())
            assertEquals(listOf(prompt, expected, "Otto says: Added one item."), answers)
        }
        assertEquals(answers, prompts.toList())
        assertEquals(1, jobs.size)
    }

    @Test fun aSlowLocalQuestionStillNeedsAFreshYes() = slowReading(result = false)
    @Test fun aSlowLocalResultIsReadOnlyOnce() = slowReading(result = true)
    @Test fun aStalledLocalResultStillFallsBack() = slowReading(result = true, stalled = true)

    private fun slowReading(result: Boolean, stalled: Boolean = false) {
        val gate = CountDownLatch(1)
        val expected = if (result) "Otto says: Added milk." else "Want me to pass that to Otto?"
        try {
            if (result) {
                says("Otto, add milk to my list")
                provider.takeTurn()
                reply("Checking.")
                relay(3)
                beforeAudio = gate
                val id = jobs.single().clientTurnId
                handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", id)))
                handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
                handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", id, "success", verifiedResultSeq = 2)))
            } else {
                beforeAudio = gate
                says("Cancel my appointment")
            }
            assertEquals(expected, prompts.poll(5, TimeUnit.SECONDS))
            now += if (stalled) 32_000 else 15_000
            handle(CallEvent.Tick(now))
            if (stalled) {
                assertEquals(listOf(CallMode.Direct), switches)
                assertEquals(listOf("Added milk."), direct)
                return
            }
            assertTrue("switched while synthesizing: $switches", switches.isEmpty() && direct.isEmpty())
        } finally {
            gate.countDown()
        }
        relay(3)
        assertEquals(1, answers.count { it == expected })
        if (!result) {
            assertTrue(jobs.isEmpty())
            says("yes")
        }
        assertEquals(1, jobs.size)
        assertTrue(sentToBot.isEmpty())
    }

    @Test fun unavailableLocalSpeechCannotAuthorizeOrTransferAnOffer() {
        locallyRendered = null
        says("Cancel my appointment")
        relay(1)
        says("yes")
        assertTrue(answers.isEmpty() && jobs.isEmpty() && sentToBot.isEmpty())
        assertTrue(provider.received.isEmpty())
    }

    @Test fun aDamagedSecondChunkCannotAuthorizeWork() = twoChunkPrompt(damaged = true)
    @Test fun aProviderTranscriptWithTwoValidSamplesCannotAuthorizeWork() = twoChunkPrompt(damaged = false)

    private fun twoChunkPrompt(damaged: Boolean) {
        omitLocalRoute = true
        says("Cancel my appointment")
        provider.takeTurn()
        provider.send(audio())
        relay(1) // Playback of the prefix really started.
        provider.send(if (damaged) """{"type":"response.output_audio.delta","delta":"%%%"}""" else audio())
        val prompt = "Want me to pass that to Otto?"
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$prompt"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(2)
        says("yes")
        assertEquals(if (damaged) 1 else 2, player.writes)
        assertEquals(emptyList<String>(), jobs.map { it.text })
        assertEquals(emptyList<String>(), sentToBot)
        assertEquals(if (damaged) emptyList() else listOf(prompt), answers)
    }

    @Test fun aMissingStatusCannotAuthorizeWork() = incompletePrompt("{}")
    @Test fun anUnknownStatusCannotAuthorizeWork() = incompletePrompt("""{"status":"other"}""")
    @Test fun anUnrequestedCancellationCannotAuthorizeWork() =
        incompletePrompt("""{"status":"cancelled","status_details":{"reason":"client_cancelled"}}""")

    private fun incompletePrompt(response: String) {
        omitLocalRoute = true
        says("Cancel my appointment")
        provider.takeTurn()
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Want me to pass that to Otto?"}""")
        provider.send("""{"type":"response.done","response":$response}""")
        relay(3)
        says("yes")
        assertEquals(0, jobs.size)
        assertEquals(emptyList<String>(), sentToBot)
        assertEquals(emptyList<String>(), answers)
    }

    @Test fun aFailedPromptWriteCannotTurnYesIntoWork() = failedPrompt(write = true)
    @Test fun aFailedPromptDrainCannotTurnYesIntoWork() = failedPrompt(write = false)

    private fun failedPrompt(write: Boolean) {
        player.failWrite = write
        player.failDrain = !write
        says("Cancel my appointment")
        relay(if (write) 1 else 3) // refusal, plus speaking and quiet when the write succeeded
        says("yes")
        assertEquals(emptyList<String>(), answers)
        assertEquals(0, jobs.size)
        assertEquals(emptyList<String>(), sentToBot)
        says("Which day is it?")
        assertEquals(listOf("Which day is it?"), sentToBot)
    }

    @Test fun `a dropped connection mid-reply loses no turn`() {
        threeTurnsThenTheSecondIsCut { provider.socket.close(1011, null) }

        assertEquals("the cut turn and the one behind it go to the bot", listOf("How are you?", "What time is it?"), sentToBot)
    }

    private fun finishEmptyWithSecondWaiting(expectedDirect: List<String>, expectedHistory: List<List<String>> = emptyList()) {
        says("How are you?")
        now += 300 // EndOfTurn
        // If the session releases the next turn, answer it. The engine used to file this
        // answer under the first turn and send the second to Direct again at timeout.
        provider.onReplyRequested = { reply("Two.") }
        provider.send("""{"type":"response.done","response":{"status":"completed","output":[]}}""")
        relay(1) // refusal, or first audio if the second turn escaped
        if (player.writes > 0) relay(2) // its words and stop
        handle(CallEvent.Tick(now + CallEngine.LIVE_REPLY_TIMEOUT_MS + 1))

        assertTrue("no answer credited to the wrong turn", answers.isEmpty())
        assertEquals(expectedHistory, exchanges)
        assertEquals(expectedDirect, sentToBot)
        assertEquals(0, jobs.size)
    }

    @Test fun emptyCompletionTransfersBothUnansweredTurnsOnce() {
        says("Hello.")
        provider.takeTurn()
        finishEmptyWithSecondWaiting(listOf("Hello.", "How are you?"))
    }

    @Test fun aSilentContinuationCannotBorrowThePreamblesAudio() = continuationPrompt(audible = false)
    @Test fun aWordlessContinuationCannotBorrowThePreamblesQuestion() = continuationPrompt(transcribed = false)
    @Test fun anAudibleProviderContinuationCannotAuthorizeWork() = continuationPrompt()

    private fun continuationPrompt(audible: Boolean = true, transcribed: Boolean = true) {
        val prompt = "Should I pass that on to Otto?"
        val preamble = if (transcribed) "Sure." else prompt
        omitLocalRoute = true
        says("Cancel my appointment")
        provider.takeTurn()
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$preamble"}""")
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"current_time","arguments":"{}"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(1)
        check(tool.await(5, TimeUnit.SECONDS))
        provider.expect(listOf(LiveProtocol.toolOutput("c1", "{}"), LiveProtocol.reply()))
        session.toolResult(readId, "{}")
        provider.takeTurn()
        if (audible) provider.send(audio())
        if (transcribed) provider.send("""{"type":"response.output_audio_transcript.done","transcript":"$prompt"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(2) // the words or a refusal, then quiet
        says("yes")
        assertEquals(if (audible) 2 else 1, player.writes)
        val complete = audible && transcribed
        assertEquals(emptyList<String>(), jobs.map { it.text })
        assertEquals(emptyList<String>(), sentToBot)
        assertEquals(if (complete) listOf("$preamble $prompt") else emptyList(), answers)
    }

    @Test fun emptyToolContinuationWithoutPreambleTransfersOnlyTheOrdinaryTurn() {
        val question = "what's on my calendar"
        says(question)
        provider.takeTurn()
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"calendar","arguments":"{}"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        check(tool.await(5, TimeUnit.SECONDS))
        provider.expect(listOf(LiveProtocol.toolOutput("c1", "{}"), LiveProtocol.reply()))
        session.toolResult(readId, "{}")
        provider.takeTurn()
        finishEmptyWithSecondWaiting(listOf("How are you?"), expectedHistory = listOf(listOf(question)))
    }

    @Test fun aDeletedWaitingResultNeverReachesTheSocket() = waitingResult(deletedBy = "otto")
    @Test fun anotherBotsDeletionCannotRemoveAWaitingResult() = waitingResult(deletedBy = "rose")

    private fun waitingResult(deletedBy: String) {
        for (item in listOf("milk", "eggs")) {
            says("Otto, add $item to my list")
            provider.takeTurn()
            reply("Checking.")
            relay(3)
        }
        player.block = true
        for ((index, item) in listOf("milk", "eggs").withIndex()) {
            val client = jobs[index].clientTurnId
            handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", item, client)))
            handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", item, item, "Added $item.", true, seq = 2)))
            handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", item, client, "success", verifiedResultSeq = 2)))
        }
        try {
            relay(1)
            check(player.draining.await(5, TimeUnit.SECONDS))
            // Milk was already requested and must still consume its own callbacks.
            handle(CallEvent.Run(++now, RunEvent.MessageDeleted("otto", "milk")))
            handle(CallEvent.Run(++now, RunEvent.MessageDeleted(deletedBy, "eggs")))
        } finally {
            player.release.countDown()
        }
        relay(2)
        if (deletedBy == "otto") {
            assertEquals("withdrawn result reached the provider", null, provider.received.poll(250, TimeUnit.MILLISECONDS))
            assertEquals(listOf("Otto says: Added milk."), prompts.toList())
        } else {
            relay(3)
            assertEquals(listOf("Otto says: Added milk.", "Otto says: Added eggs."), prompts.toList())
        }
        says("How about dinner?")
        provider.takeTurn()
        reply("Soup?")
        relay(3)
        assertEquals(listOf("How about dinner?", "Soup?"), exchanges.last())
        assertEquals(listOf("Otto says: Added milk."), exchanges[2])
        assertEquals(if (deletedBy == "otto") 0 else 1, answers.count { it == "Otto says: Added eggs." })
        assertEquals(2, jobs.size)
    }

    @Test fun failedRunWithAnOptimisticMessageGetsOnlyAnUnmarkedWarning() {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Done!")
        relay(3)
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
        handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", client, "failure")))
        relay(3)
        assertTrue("check before repeating" in prompts.single())
        assertTrue("Added milk." !in transcript)
        assertArrayEquals(byteArrayOf(1, 2) + checkNotNull(locallyRendered), player.audio())
    }

    @Test fun thePhoneReadsADefinitiveRefusalWithoutAProviderReply() = localNotice(refused = true)
    @Test fun thePhoneDistinguishesAnUnconfirmedEffectFromRefusal() = localNotice(refused = false)

    private fun localNotice(refused: Boolean) {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Checking.")
        relay(3)
        val client = jobs.single().clientTurnId
        if (refused) handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", null, client, "failure")))
        else {
            now += CallEngine.TURN_START_TIMEOUT_MS + 1_000
            handle(CallEvent.Tick(now))
        }
        relay(3)
        val expected = if (refused) "Otto didn't accept that job. It didn't start."
            else "I can't confirm whether Otto finished that job. Please check before repeating it."
        assertEquals(listOf(expected), prompts.toList())
        assertEquals(listOf("Checking.", expected), answers)
        assertArrayEquals(byteArrayOf(1, 2) + checkNotNull(locallyRendered), player.audio())
        assertTrue(provider.received.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun aDisputeDuringSynthesisSkipsTheChimeAndKeepsTheNextReplyAligned() {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Checking.")
        relay(3)
        beforeAudio = CountDownLatch(1)
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
        handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", client, "success", verifiedResultSeq = 2)))
        assertEquals("Otto says: Added milk.", prompts.poll(5, TimeUnit.SECONDS))
        handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", "other")))
        beforeAudio!!.countDown()
        relay(1)
        assertArrayEquals(byteArrayOf(1, 2), player.audio())
        says("How are you?")
        provider.takeTurn()
        reply("Fine.")
        relay(3)
        assertEquals(listOf("Checking.", "Fine."), answers)
        assertEquals(listOf("How are you?", "Fine."), exchanges.last())
        assertTrue(direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun aLateStopKeepsTheLiveQuestionBehindTheNewCard() = lateCardStop(newCard = true)
    @Test fun aLateStopStillAsksTheLiveQuestionWhenQuiet() = lateCardStop(newCard = false)

    private fun lateCardStop(newCard: Boolean) {
        handle(CallEvent.SettingsChanged(100, CallSettings(handsFree = true, cues = false)))
        // This call started locked. Only the phone can approve either card.
        fun read(at: Long, id: String): String {
            val card = RunEvent.ApprovalRequested("otto", id, "save list $id")
            val speech = engine.handleWithLive(CallEvent.Run(at, card), session).filterIsInstance<CallAction.Speak>().single()
            assertTrue(speech.beginPlayback())
            handle(CallEvent.Playback(at + 100, speech.utteranceId, PlaybackState.Started))
            return speech.utteranceId
        }
        val first = read(500, "first")
        handle(CallEvent.SpeechStarted(1_500))
        val words = CallEvent.SpeechSegment(2_400, 1_500, 2_300, "stop, cancel my appointment")
        val judge = engine.handleWithLive(words, session).filterIsInstance<CallAction.AskJudge>().single()
        handle(CallEvent.TurnModelVerdict(2_450, 2_300, complete = true))
        handle(CallEvent.Playback(2_500, first, PlaybackState.Finished))
        val second = if (newCard) read(2_600, "second") else null

        // The verdict belongs to the first reading. Its request still merits one local question.
        now = 3_000
        handle(CallEvent.JudgeAnswered(now, judge.questionId, JudgeAnswer.Interruption.Stop))
        assertTrue("the request survived", "cancel my appointment" in transcript)
        if (second != null) {
            handle(CallEvent.Playback(++now, first, PlaybackState.Stopped))
            assertTrue("the new card still owns playback", engine.status.speaking)
            assertEquals("Live spoke over the new card", null, heard.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(0, player.writes)
            now += CallEngine.LIVE_REPLY_TIMEOUT_MS + 1
            handle(CallEvent.Tick(now))
            assertTrue("card playback consumed the Live timeout", switches.isEmpty())
            handle(CallEvent.Playback(++now, second, PlaybackState.Finished))
        }
        relay(3)
        assertEquals(listOf("Want me to pass that to Otto?"), answers)
        assertEquals(1, player.writes)
        assertTrue(jobs.isEmpty() && approvals.isEmpty() && sentToBot.isEmpty() && provider.received.isEmpty())
    }

    @Test fun handsFreeSpeechDuringSynthesisHoldsTheFirstFrameThroughRecognition() {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Checking.")
        relay(3)
        handle(CallEvent.SettingsChanged(++now, CallSettings(handsFree = true)))
        beforeAudio = CountDownLatch(1)
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
        handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", client, "success", verifiedResultSeq = 2)))
        assertEquals("Otto says: Added milk.", prompts.poll(5, TimeUnit.SECONDS))
        val before = player.writes
        val onset = ++now
        handle(CallEvent.SpeechStarted(onset))
        beforeAudio!!.countDown()
        assertEquals("reading over a new stretch", null, heard.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(before, player.writes)
        now += CallEngine.LIVE_REPLY_TIMEOUT_MS + 1_000
        handle(CallEvent.Tick(now))
        assertTrue(direct.isEmpty())
        handle(CallEvent.SpeechSegment(++now, onset, now - 100, ""))
        relay(3)
        assertEquals(listOf("Checking.", "Otto says: Added milk."), answers)
        assertMarkedMilkReport()
        assertTrue(provider.received.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
    }

    private fun assertMarkedMilkReport() {
        val reading = ResultChime.prepend(checkNotNull(locallyRendered), LiveProtocol.SAMPLE_RATE)
        assertArrayEquals(byteArrayOf(1, 2) + reading, player.audio())
    }

    @Test fun unrelatedSpeechCannotRetireAResultBeforeThePhoneReadsIt() {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Checking.")
        relay(3)
        provider.onReplyRequested = { reply("Let me check.") }
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(1_400, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(1_500, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
        val done = RunEvent.TurnCompleted("otto", "run", client, "success", verifiedResultSeq = 2)
        handle(CallEvent.Run(1_600, done))
        now = 1_600
        relay(3)
        provider.socket.close(1011, null)
        relay(1)
        handle(CallEvent.Run(++now, done))
        handle(CallEvent.Tick(++now))
        assertEquals(listOf("Checking.", "Otto says: Added milk."), answers)
        assertEquals(listOf("Otto says: Added milk."), prompts.toList())
        assertEquals(listOf("Otto says: Added milk."), exchanges.last())
        assertTrue(provider.received.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun failedRelayCannotConsumeTheVerifiedResult() = resultRelay("failed")
    @Test fun disconnectedRelayCannotConsumeTheVerifiedResult() = resultRelay("disconnect")
    @Test fun completedRelayIsNotRepeatedInDirect() = resultRelay("completed")
    @Test fun aBooleanTranscriptCannotConsumeTheVerifiedResult() = resultRelay("damaged", transcriptJson = "false")
    @Test fun aNumericTranscriptCannotConsumeTheVerifiedResult() = resultRelay("damaged", transcriptJson = "42")
    @Test fun localSynthesisFailureLeavesOneDirectReading() = resultRelay("synthesis")
    @Test fun localWriteFailureLeavesOneDirectReading() = resultRelay("write")
    @Test fun localDrainFailureLeavesOneDirectReading() = resultRelay("drain")
    @Test fun firstWriteStillBlockedAfterPhoneResumeFallsBackOnce() = resultRelay("stalled")
    @Test fun aReturnedWriteDoesNotTimeOutDuringPlayback() = resultRelay("completed", hold = Hold.LongPlayback)

    @Test fun phoneCutDropsOnlyTheCurrentProviderTail() {
        says("How are you?")
        provider.takeTurn()
        provider.send(audio())
        now = 2_000
        relay(1)
        handle(CallEvent.PhoneHold(++now, held = true))
        assertEquals(LiveProtocol.cancel(), provider.received.poll(2, TimeUnit.SECONDS))
        // A completed response can cross our cancel. None of its tail belongs to the next slot.
        reply("Stale.")
        now += 5_000
        handle(CallEvent.PhoneHold(now, held = false))
        relay(1)
        assertEquals(listOf(listOf("How are you?")), exchanges)
        assertTrue(switches.isEmpty() && sentToBot.isEmpty() && jobs.isEmpty())
        says("Hello.")
        provider.takeTurn()
        reply("Hi.")
        relay(3)
        assertEquals(listOf("Hi."), answers)
        assertEquals(listOf("call-1-live-2"), answerIds)
        assertEquals(2, player.writes)
        assertTrue(switches.isEmpty() && sentToBot.isEmpty() && jobs.isEmpty())
    }

    @Test fun phoneCutDuringAnOfferLeavesNothingForYesToAuthorize() = offerAcrossPhoneCall(drained = false)
    @Test fun phoneCutAfterAnOfferLeavesNothingForYesToAuthorize() = offerAcrossPhoneCall(drained = true)
    @Test fun aRingDuringAnOfferLeavesNothingForYesToAuthorize() = offerAcrossPhoneCall(drained = false, lossFirst = true)

    private fun offerAcrossPhoneCall(drained: Boolean, lossFirst: Boolean = false) {
        player.block = !drained
        says("Cancel my appointment")
        now = 2_000
        relay(if (drained) 3 else 1)
        if (!drained) check(player.draining.await(5, TimeUnit.SECONDS))
        if (lossFirst) requests.remove().lose()
        handle(CallEvent.PhoneHold(++now, held = true))
        if (!drained) {
            try {
                assertEquals("phone hold must flush the prompt", 0L, player.release.count)
            } finally {
                player.release.countDown()
            }
        }
        now += 5_000 // Still inside the offer's normal thirty-second window.
        handle(CallEvent.PhoneHold(now, held = false))
        if (!drained) relay(1)
        assertEquals(if (drained) 1 else 0, answers.size)
        assertEquals("a cut question is not asked again by itself", 1, prompts.size)
        says("yes")
        assertTrue(jobs.isEmpty() && approvals.isEmpty() && sentToBot.isEmpty() && switches.isEmpty())
        provider.takeTurn()
        reply("Please ask again.")
        relay(3)
        assertEquals("Please ask again.", answers.last())
        assertTrue(jobs.isEmpty() && approvals.isEmpty() && sentToBot.isEmpty() && switches.isEmpty())
    }

    // A report is local. The already drained provider acknowledgement cannot lend it focus.
    private fun report(warning: Boolean = false, whenAsked: (Focus) -> Boolean = { true }) {
        says("Otto, add milk to my list")
        provider.takeTurn()
        reply("Checking.")
        relay(3)
        assertEquals(0L, requests.remove().released.count)
        grant = whenAsked
        player.block = true
        if (warning) {
            now += CallEngine.TURN_START_TIMEOUT_MS + 1_000
            handle(CallEvent.Tick(now))
        } else {
            val id = jobs.single().clientTurnId
            handle(CallEvent.Run(++now, RunEvent.TurnStarted("otto", "run", id)))
            handle(CallEvent.Run(++now, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", true, seq = 2)))
            handle(CallEvent.Run(++now, RunEvent.TurnCompleted("otto", "run", id, "success", verifiedResultSeq = 2)))
        }
    }

    private fun reportFocus(): Focus {
        relay(1)
        check(player.draining.await(5, TimeUnit.SECONDS))
        return requests.poll() ?: error("the report reached drain without its own focus")
    }

    @Test fun resultFocusIsIndependentAndDucksUntilNavigationEnds() = navigation(warning = false)
    @Test fun warningFocusDucksWithoutAResultChime() = navigation(warning = true)

    private fun navigation(warning: Boolean) {
        report(warning)
        val focus = reportFocus()
        focus.duck(true)
        focus.duck(false)
        assertEquals(listOf(true, false), player.ducks.takeLast(2))
        assertEquals(1L, focus.released.count)
        player.release.countDown()
        relay(2)
        assertEquals(0L, focus.released.count)
        assertEquals(listOf("Checking.", spoken(warning)), answers)
        val speech = checkNotNull(locallyRendered)
        assertArrayEquals(byteArrayOf(1, 2) + (if (warning) speech else ResultChime.prepend(speech, LiveProtocol.SAMPLE_RATE)), player.audio())
        assertTrue(requests.isEmpty() && switches.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    private fun spoken(warning: Boolean) =
        if (warning) "I can't confirm whether Otto finished that job. Please check before repeating it." else "Otto says: Added milk."

    private fun assertReadOnce(warning: Boolean = false) {
        assertEquals("the report was read again", null, heard.poll(400, TimeUnit.MILLISECONDS))
        assertEquals(listOf("Checking.", spoken(warning)), answers)
        assertTrue(switches.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    /** The other app keeps the audio for two more requests and longer than any reply timeout. */
    private fun stillDenied() {
        requests.clear()
        repeat(2) { checkNotNull(requests.poll(5, TimeUnit.SECONDS)) { "stopped asking for focus" } }
        now += 60_000
        handle(CallEvent.Tick(now))
        assertTrue(heard.isEmpty() && switches.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, answers.size)
    }

    // Telecom takes focus before the ringing mode, and restores the normal mode before it gives focus up.
    @Test fun aPhoneCallLeavesTheResultToBeReadAfterIt() = reportAcrossPhoneCall(warning = false)
    @Test fun aPhoneCallLeavesTheWarningToBeReadAfterIt() = reportAcrossPhoneCall(warning = true)
    @Test fun aHoldBeforeTheFocusLossKeepsTheResultToo() = reportAcrossPhoneCall(warning = false, holdFirst = true)
    @Test fun aHoldBeforeTheFocusLossKeepsTheWarningToo() = reportAcrossPhoneCall(warning = true, holdFirst = true)

    private fun reportAcrossPhoneCall(warning: Boolean, holdFirst: Boolean = false) {
        report(warning)
        val focus = reportFocus()
        grant = { false }
        if (!holdFirst) focus.lose()
        handle(CallEvent.PhoneHold(++now, held = true))
        if (holdFirst) focus.lose()
        relay(1)
        if (holdFirst) grant = { true } // Focus is back before the hold ends.
        now += 60_000
        handle(CallEvent.Tick(now))
        assertEquals("spoke over the phone call", null, heard.poll(400, TimeUnit.MILLISECONDS))
        handle(CallEvent.PhoneHold(++now, held = false))
        if (!holdFirst) {
            stillDenied()
            grant = { true }
        }
        relay(3)
        assertReadOnce(warning)
        assertEquals(0L, focus.released.count)
    }

    @Test fun aSecondSynthesisThatStallsStillFallsBack() = stallAfterFocusReturns(synthesis = true)
    @Test fun aWriteThatStallsAfterADenialStillFallsBack() = stallAfterFocusReturns(synthesis = false)

    private fun stallAfterFocusReturns(synthesis: Boolean) {
        if (synthesis) {
            report()
            val focus = reportFocus()
            beforeAudio = CountDownLatch(1)
            prompts.clear()
            focus.lose()
            relay(1)
            assertEquals(spoken(false), prompts.poll(5, TimeUnit.SECONDS))
        } else {
            report { (requests.size > 1).also { player.stallBeforeSamples = true } }
            relay(1)
            check(player.writing.await(5, TimeUnit.SECONDS))
        }
        now += 31_000
        handle(CallEvent.Tick(now))
        assertEquals(listOf(CallMode.Direct), switches)
        assertEquals(listOf("Added milk."), direct)
        assertTrue(sentToBot.isEmpty())
        session.close()
        beforeAudio?.countDown()
    }

    @Test fun aCutAfterTheLastFrameCannotReadTheResultTwice() {
        report()
        val focus = reportFocus()
        player.afterDrain = { focus.lose() }
        player.release.countDown()
        relay(2)
        assertReadOnce()
        player.afterDrain = {}
        nextTurnIsAnswered()
    }

    private fun nextTurnIsAnswered() {
        val before = answers.toList()
        says("How are you?")
        provider.takeTurn()
        reply("Fine.")
        relay(3)
        assertEquals(before + "Fine.", answers)
        assertEquals(listOf("How are you?", "Fine."), exchanges.last())
        assertTrue(switches.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun talkStillCutsAReportForGood() {
        report(warning = true)
        reportFocus()
        handle(CallEvent.TalkPressed(++now))
        relay(1)
        handle(CallEvent.TalkReleased(++now))
        handle(CallEvent.EndOfTurn(++now))
        assertEquals(null, heard.poll(500, TimeUnit.MILLISECONDS))
        nextTurnIsAnswered()
    }

    @Test fun aResultDeletedBeforeTheCutReleasesItsTurn() = deletedResult(Deleted.WhilePlaying)
    @Test fun aResultDeletedDuringThePhoneCallIsNotRead() = deletedResult(Deleted.DuringHold)
    @Test fun aResultDeletedWhileFocusIsDeniedIsNotRead() = deletedResult(Deleted.WhileDenied)
    @Test fun aLateStopReleasesADeletedResultsTurn() = deletedResult(Deleted.WhileDenied, stop = true)

    private enum class Deleted { WhilePlaying, DuringHold, WhileDenied }

    private fun deletedResult(at: Deleted, stop: Boolean = false) {
        report()
        val focus = reportFocus()
        fun delete() = handle(CallEvent.Run(++now, RunEvent.MessageDeleted("otto", "msg")))
        if (at == Deleted.WhilePlaying) delete()
        if (at == Deleted.DuringHold) handle(CallEvent.PhoneHold(++now, held = true))
        grant = { false }
        focus.lose()
        relay(1)
        if (at == Deleted.WhileDenied) stillDenied()
        if (at != Deleted.WhilePlaying) delete()
        if (at == Deleted.DuringHold) handle(CallEvent.PhoneHold(++now, held = false))
        if (stop) session.stop("call-1-live-2")
        if (at == Deleted.WhileDenied) relay(1)
        grant = { true }
        nextTurnIsAnswered()
    }

    @Test fun aReplyHeldBeforeItsFirstFramePlaysOnceFocusReturns() {
        says("How are you?")
        provider.takeTurn()
        handle(CallEvent.PhoneHold(++now, held = true))
        reply("Fine.")
        assertEquals("spoke over the phone call", null, heard.poll(300, TimeUnit.MILLISECONDS))
        var denials = 2
        grant = { denials-- <= 0 }
        handle(CallEvent.PhoneHold(++now, held = false))
        relay(3)
        assertEquals(listOf("Fine."), answers)
        assertEquals(3, requests.size)
        assertTrue(switches.isEmpty() && sentToBot.isEmpty())
    }

    @Test fun aReplyDeniedFocusGivesUpWithoutSendingTheTurnToABot() {
        grant = { false }
        says("How are you?")
        provider.takeTurn()
        reply("Fine.")
        relay(1)
        assertEquals(5, requests.size)
        assertEquals(listOf(listOf("How are you?")), exchanges)
        assertTrue(answers.isEmpty() && player.writes == 0 && switches.isEmpty() && sentToBot.isEmpty())
    }

    @Test fun focusDenialAtPhoneHoldDefersTheUnstartedReportOnly() {
        val asked = CountDownLatch(1)
        val deny = CountDownLatch(1)
        report {
            asked.countDown()
            check(deny.await(5, TimeUnit.SECONDS))
            false
        }
        val denied = try {
            assertTrue("no report focus request", asked.await(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(1, 2), player.audio())
            handle(CallEvent.PhoneHold(++now, held = true))
            grant = { true }
            requests.remove()
        } finally {
            deny.countDown()
        }
        handle(CallEvent.PhoneHold(++now, held = false))
        val focus = reportFocus()
        denied.lose()
        assertEquals("the old request cut the new grant", 1L, player.release.count)
        player.release.countDown()
        relay(2)
        assertMarkedMilkReport()
        assertEquals(listOf("Checking.", "Otto says: Added milk."), answers)
        assertEquals(0L, focus.released.count)
        assertTrue(switches.isEmpty() && sentToBot.isEmpty() && requests.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun aDeniedResultWaitsAheadOfTheNextTurn() = deniedReport(warning = false)
    @Test fun aDeniedWarningWaitsAheadOfTheNextTurn() = deniedReport(warning = true)

    @Test fun aReportOutlastsTheRequestsAReplyGets() {
        report(warning = true) { false }
        player.release.countDown()
        repeat(6) { checkNotNull(requests.poll(6, TimeUnit.SECONDS)) { "gave up after $it requests" } }
        grant = { true }
        relay(3)
        assertReadOnce(warning = true)
        val from = System.nanoTime()
        nextTurnIsAnswered()
        assertTrue("the next reply inherited the wait", System.nanoTime() - from < TimeUnit.SECONDS.toNanos(3))
    }

    private fun deniedReport(warning: Boolean) {
        report(warning) { false }
        player.release.countDown()
        stillDenied()
        says("How are you?")
        assertArrayEquals(byteArrayOf(1, 2), player.audio())
        grant = { true }
        relay(3)
        provider.takeTurn()
        reply("Fine.")
        relay(3)
        assertEquals(listOf("Checking.", spoken(warning), "Fine."), answers)
        assertTrue(switches.isEmpty() && direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    @Test fun aLateStopCannotDropAReportStillWaitingForFocus() {
        report(warning = true) { false }
        player.release.countDown()
        stillDenied()
        session.stop("call-1-live-2")
        stillDenied()
        requests.clear()
        assertEquals("a busy retry loop", null, heard.poll(1_500, TimeUnit.MILLISECONDS))
        assertTrue("${requests.size} requests in 1.5 s", requests.size <= 2)
        grant = { true }
        relay(3)
        assertReadOnce(warning = true)
    }

    @Test fun aResultCutAfterADisconnectIsReadByDirect() = dropWithAnUnreadReport(warning = false, dropFirst = true)
    @Test fun aWarningCutAfterADisconnectIsReadByDirect() = dropWithAnUnreadReport(warning = true, dropFirst = true)
    @Test fun aResultStillUnreadAtADisconnectIsReadByDirect() = dropWithAnUnreadReport(warning = false, dropFirst = false)
    @Test fun aWarningStillUnreadAtADisconnectIsReadByDirect() = dropWithAnUnreadReport(warning = true, dropFirst = false)

    /** Same refusal as a dropped socket. Deliberately omit the adapter's ownership token
     *  to enqueue it synchronously, for example behind a blocked local drain. */
    private fun drop() = session.context("Unowned report.", spoken = true)

    @Test fun aReportWaitingForFocusAtADisconnectIsReadOnceBeforeTheSwitch() {
        report { false }
        player.release.countDown()
        stillDenied()
        drop()
        stillDenied()
        grant = { true }
        relay(4)
        handle(CallEvent.Tick(++now))
        assertEquals(listOf("Checking.", "Otto says: Added milk."), answers)
        assertEquals(listOf(CallMode.Direct), switches)
        assertTrue(direct.isEmpty() && sentToBot.isEmpty())
        assertEquals(1, jobs.size)
    }

    private fun dropWithAnUnreadReport(warning: Boolean, dropFirst: Boolean) {
        report(warning)
        val focus = reportFocus()
        grant = { false }
        if (dropFirst) {
            drop()
            focus.lose()
        }
        handle(CallEvent.PhoneHold(++now, held = true))
        if (!dropFirst) focus.lose()
        relay(1)
        if (!dropFirst) drop()
        grant = { true } // Even if focus is free, the phone still has the call.
        assertEquals("left Live during the hold", null, heard.poll(600, TimeUnit.MILLISECONDS))
        grant = { false }
        handle(CallEvent.PhoneHold(++now, held = false))
        // Direct asks for focus only once, so the call must not hand it a report it cannot play.
        stillDenied()
        grant = { true }
        relay(1)
        handle(CallEvent.Tick(++now))
        assertEquals(listOf(CallMode.Direct), switches)
        assertEquals(listOf(if (warning) spoken(true) else "Added milk."), direct)
        assertEquals(if (warning) emptyList() else direct, markedDirect)
        assertEquals(listOf("Checking."), answers)
        assertEquals(listOf(listOf("Otto, add milk to my list", "Checking.")), exchanges)
        assertTrue(sentToBot.isEmpty())
        assertEquals(1, jobs.size)
        assertEquals(0L, focus.released.count)
    }

    @Test fun phoneHoldBeforeTheFirstResultFrame() = resultRelay("completed", hold = Hold.BeforeAudio)
    @Test fun phoneHoldEndingWithTalkOpenKeepsTheResultWaiting() = resultRelay("completed", hold = Hold.ThenTalk)
    @Test fun phoneHoldBetweenResultFrames() = resultRelay("completed", hold = Hold.BetweenFrames)
    @Test fun phoneHoldDuringTheResultDrain() = resultRelay("completed", hold = Hold.DuringDrain)

    private enum class Hold { BeforeAudio, ThenTalk, BetweenFrames, DuringDrain, LongPlayback }

    private fun resultRelay(outcome: String, hold: Hold? = null, transcriptJson: String? = null) {
        says("Otto, add milk to my list")
        provider.takeTurn()
        // A provider failure now happens on the acknowledgement, with the
        // verified reading queued behind it. No provider request for that reading.
        val providerFails = outcome in listOf("failed", "disconnect", "damaged")
        if (!providerFails) {
            reply("Checking.")
            relay(3)
        }
        val first = hold == Hold.BeforeAudio || hold == Hold.ThenTalk
        if (first) beforeAudio = CountDownLatch(1)
        if (hold == Hold.BetweenFrames) {
            locallyRendered = ByteArray(LiveProtocol.SAMPLE_RATE / 5 + 2) { 1 }
            player.blockWrite = true
        }
        player.block = hold == Hold.DuringDrain || hold == Hold.LongPlayback
        player.stallBeforeSamples = outcome == "stalled"
        player.failWrite = outcome == "write"
        player.failDrain = outcome == "drain"
        if (outcome == "synthesis") locallyRendered = null
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(1_400, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(1_500, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", complete = true, seq = 2)))
        val done = RunEvent.TurnCompleted("otto", "run", client, "success", verifiedResultSeq = 2)
        handle(CallEvent.Run(1_600, done))
        now = 1_600
        if (outcome == "completed") {
            if (hold == null) relay(3) else {
                if (first) assertEquals("Otto says: Added milk.", prompts.poll(5, TimeUnit.SECONDS))
                else {
                    relay(1)
                    if (player.block) check(player.draining.await(5, TimeUnit.SECONDS))
                    if (player.blockWrite) check(player.writing.await(5, TimeUnit.SECONDS))
                }
                if (hold == Hold.LongPlayback) {
                    now += 32_000
                    handle(CallEvent.Tick(now))
                    assertTrue(switches.isEmpty())
                }
                handle(CallEvent.PhoneHold(++now, held = true))
                val before = player.writes
                beforeAudio?.countDown()
                player.release.countDown()
                session.checkProgress(System.nanoTime() + TimeUnit.SECONDS.toNanos(10))
                assertEquals("event during $hold", null, heard.poll(300, TimeUnit.MILLISECONDS))
                assertEquals("audio during $hold", before, player.writes)
                now += CallEngine.LIVE_REPLY_TIMEOUT_MS + 1_000
                handle(CallEvent.Tick(now))
                assertTrue(direct.isEmpty())
                if (hold == Hold.ThenTalk) handle(CallEvent.TalkPressed(++now))
                handle(CallEvent.PhoneHold(++now, held = false))
                handle(CallEvent.Tick(++now))
                if (hold == Hold.ThenTalk) {
                    assertEquals("phone resume bypassed Talk", null, heard.poll(250, TimeUnit.MILLISECONDS))
                    handle(CallEvent.TalkReleased(++now))
                    handle(CallEvent.EndOfTurn(++now))
                }
                relay(if (first) 3 else 2)
            }
            assertMarkedMilkReport()
            assertEquals(listOf("Checking.", "Otto says: Added milk."), answers)
            provider.socket.close(1011, null)
            relay(1)
        } else if (outcome == "stalled") {
            relay(1) // Feedback already belongs to the reading. No samples have been accepted.
            check(player.writing.await(5, TimeUnit.SECONDS))
            val before = player.writes
            handle(CallEvent.PhoneHold(++now, held = true))
            now += 32_000
            handle(CallEvent.Tick(now))
            assertTrue(switches.isEmpty() && direct.isEmpty())
            handle(CallEvent.PhoneHold(++now, held = false))
            now += 29_999
            handle(CallEvent.Tick(now))
            assertTrue(switches.isEmpty() && direct.isEmpty())
            handle(CallEvent.Tick(++now))
            assertEquals(listOf(CallMode.Direct), switches)
            session.close() // CallRuntime closes Live on SwitchMode, releasing the stalled write.
            check(player.closed.await(5, TimeUnit.SECONDS))
            assertEquals(before, player.writes)
            assertTrue(heard.all { it == LiveVoiceEvent.Speaking(false) })
            assertEquals(listOf("Checking."), answers)
            assertEquals(listOf(listOf("Otto, add milk to my list", "Checking.")), exchanges)
        } else if (providerFails) {
            provider.send(audio())
            relay(1)
            val words = transcriptJson ?: "\"Otto says…\""
            provider.send("""{"type":"response.output_audio_transcript.done","transcript":$words}""")
            if (outcome == "disconnect") provider.socket.close(1011, null)
            else {
                val status = if (transcriptJson == null) "failed" else "completed"
                provider.send("""{"type":"response.done","response":{"status":"$status"}}""")
            }
            relay(2)
            assertTrue(answers.isEmpty() && exchanges.isEmpty() && prompts.isEmpty())
            if (transcriptJson != null) assertTrue(transcriptJson !in transcript)
        } else {
            // A reading owns the first write even if it fails. Only a drain earns its words.
            relay(if (outcome == "synthesis") 1 else 3)
            assertEquals(listOf("Checking."), answers)
            assertEquals(listOf(listOf("Otto, add milk to my list", "Checking.")), exchanges)
        }
        handle(CallEvent.Run(now + 100, done))
        handle(CallEvent.Tick(now + 200))
        assertEquals(if (outcome == "completed") emptyList() else listOf("Added milk."), direct)
        assertEquals(direct, markedDirect)
        assertEquals(1, transcript.count { it == "Added milk." })
        assertTrue("Otto says…" !in transcript && exchanges.none { "Otto says…" in it })
        assertEquals(1, jobs.size)
        assertTrue(sentToBot.isEmpty() && provider.received.isEmpty())
    }

    @Test fun `credit running out mid-reply loses no turn`() {
        threeTurnsThenTheSecondIsCut {
            provider.send(
                """{"type":"response.done","response":{"status":"failed","status_details":""" +
                    """{"error":{"type":"invalid_request_error","code":"insufficient_quota"}}}}""",
            )
        }

        assertEquals(listOf("How are you?", "What time is it?"), sentToBot)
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

        assertEquals(listOf("How are you?", "What time is it?"), sentToBot)
    }

    @Test fun aToolCallAfterTransferCannotStartTheRead() {
        says("How are you?")
        provider.takeTurn()
        // Hold the socket open after the engine switches, before the runtime closes it.
        handle(CallEvent.Credit(now + 400, liveAvailable = false))
        assertEquals(listOf("How are you?"), sentToBot)
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"calendar","arguments":"{}"}""")
        provider.socket.close(1011, null)
        relay(1)
        assertEquals("the tool callback must not run", 1L, tool.count)
    }

    @Test fun droppedReadKeepsTheMeetingQuestionOutOfDirect() = droppedRead("What meetings do I have today?", true)
    @Test fun droppedReadWithoutAudioKeepsTheAppointmentOutOfDirect() = droppedRead("When is my next appointment?", false)

    private fun droppedRead(question: String, preamble: Boolean) {
        says(question)
        says("How are you?")
        provider.takeTurn()
        if (preamble) {
            provider.send(audio())
            provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me check."}""")
            relay(1)
        }
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"calendar","arguments":"{}"}""")
        check(tool.await(5, TimeUnit.SECONDS))
        provider.socket.close(1011, null)
        relay(if (preamble) 2 else 1)
        assertEquals(listOf("How are you?"), sentToBot)
        assertEquals(1, cues.count { it == Cue.RepeatRequest })
        assertTrue(jobs.isEmpty() && answers.isEmpty())
        assertEquals(listOf(listOf(question)), exchanges)
        says(question) // A fresh Direct request is still his to make.
        assertEquals(listOf("How are you?", question), sentToBot)
        assertEquals(listOf(listOf(question)), exchanges)
    }

    @Test fun `a dropped tool preamble neither answers nor authorizes a calendar request`() {
        // PR #45 round 3, N4 (Opus): "Let me check." then a tool call, then the socket drops while the tool runs.
        says("what's on my calendar")
        provider.takeTurn()
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me check."}""")
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"calendar","arguments":"{}"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(1) // speaking
        provider.socket.close(1011, null)
        relay(2) // the refusal and the voice's stop

        assertEquals(emptyList<String>(), answers)
        checkCalendarFallback()
    }

    @Test fun talkDuringFirstWriteCutsTheReply() = interruptFirstWrite(blocked = true)
    @Test fun talkBeforeSpeakingCallbackCutsTheReply() = interruptFirstWrite(blocked = false)

    private fun interruptFirstWrite(blocked: Boolean) {
        player.blockWrite = blocked
        omitLocalRoute = true
        says("Cancel my appointment")
        provider.takeTurn()
        provider.send(audio())
        if (blocked) check(player.writing.await(5, TimeUnit.SECONDS))
        else check(started.await(5, TimeUnit.SECONDS))
        // Neither the engine nor its stop callback knows about this playback yet.
        handle(CallEvent.TalkPressed(++now))
        player.release.countDown()
        handle(CallEvent.TalkReleased(++now))
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Want me to pass that to Otto?"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        assertEquals(LiveProtocol.cancel(), provider.received.poll(2, TimeUnit.SECONDS))
        relay(if (blocked) 1 else 2)
        assertEquals(1, player.writes)
        assertTrue(answers.isEmpty())
        handle(CallEvent.EndOfTurn(++now))
        says("yes")
        provider.takeTurn()
        reply("Please ask again.")
        relay(3)
        assertTrue(jobs.isEmpty() && sentToBot.isEmpty())
        assertEquals(listOf(listOf("Cancel my appointment"), listOf("yes", "Please ask again.")), exchanges)
    }

    @Test fun stoppingAcknowledgementKeepsTheResultAndTheNextAnswerPaired() = stopAcknowledgement(drained = false)
    @Test fun delayedTalkCannotStopTheResultAfterTheAcknowledgementDrained() = stopAcknowledgement(drained = true)

    private fun stopAcknowledgement(drained: Boolean) {
        player.block = !drained
        if (drained) beforeAudio = CountDownLatch(1)
        says("Otto, add milk to my list")
        provider.takeTurn()
        val client = jobs.single().clientTurnId
        handle(CallEvent.Run(1_400, RunEvent.TurnStarted("otto", "run", client)))
        handle(CallEvent.Run(1_500, RunEvent.BotMessage("otto", "run", "msg", "Added milk.", complete = true, seq = 2)))
        handle(CallEvent.Run(1_600, RunEvent.TurnCompleted("otto", "run", client, "success", verifiedResultSeq = 2)))
        reply("Passing it on.")
        now = 1_600
        relay(1)
        if (drained) assertEquals("Otto says: Added milk.", prompts.poll(5, TimeUnit.SECONDS))
        else check(player.draining.await(5, TimeUnit.SECONDS))
        val press = (now + 1_000).also { now = it }
        handle(CallEvent.TalkPressed(press))
        if (drained) {
            assertEquals("a stop meant for the acknowledgement cancelled the result", null,
                provider.received.poll(250, TimeUnit.MILLISECONDS))
            relay(2) // delayed acknowledgement words and quiet
            beforeAudio!!.countDown() // Already rendering. It must not play into Talk.
            assertEquals("result played while talking", null, heard.poll(250, TimeUnit.MILLISECONDS))
        } else {
            relay(1) // the stopped acknowledgement
            assertEquals("result started over the open microphone", null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        }
        val release = press + 10_000
        handle(CallEvent.Tick(release - 200))
        handle(CallEvent.SpeechSegment(release - 100, press + 10, release - 150, "what else"))
        handle(CallEvent.TalkReleased(release))
        assertEquals("result started during recognition", null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        assertEquals("result played during recognition", null, heard.poll())
        now = release + 300
        handle(CallEvent.EndOfTurn(now))
        handle(CallEvent.Tick(now + 1)) // time spent behind Talk is not a provider stall
        relay(3)
        provider.takeTurn()
        reply("Nothing else.")
        relay(3)
        provider.socket.close(1011, null)
        relay(1)
        val acknowledged = if (drained) listOf("Passing it on.") else emptyList()
        assertEquals(acknowledged + listOf("Otto says: Added milk.", "Nothing else."), answers)
        val first = if (drained) listOf("call-1-live-1") else emptyList()
        assertEquals(first + listOf("call-1-live-2", "call-1-live-3"), answerIds)
        assertEquals(emptyList<String>(), sentToBot)
        assertEquals(1, jobs.size)
    }

    @Test fun forgottenTalkWithALiveReplyWaitingStillClosesTheMicrophone() {
        says("What time is it?")
        provider.takeTurn()
        val press = now + 1_000
        handle(CallEvent.TalkPressed(press))
        handle(CallEvent.Tick(press + CallEngine.LIVE_REPLY_TIMEOUT_MS))
        assertTrue(engine.micOpen)
        assertEquals(emptyList<String>(), sentToBot)
        handle(CallEvent.Tick(press + CallEngine.TALK_ON_CEILING_MS))
        assertTrue(!engine.micOpen)
        assertEquals(emptyList<String>(), sentToBot)
    }

    @Test fun stalledToolContinuationReleasesTheSpeakerWithoutCountingThePreamble() {
        says("what's on my calendar")
        provider.takeTurn()
        provider.send(audio())
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"Let me check."}""")
        provider.send("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"calendar","arguments":"{}"}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        relay(1)
        check(tool.await(5, TimeUnit.SECONDS))
        provider.expect(listOf(LiveProtocol.toolOutput("c1", "{}"), LiveProtocol.reply()))
        session.toolResult(readId, "{}")
        provider.takeTurn() // output and response.create. Leave the connected socket silent.
        session.checkProgress(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CallEngine.LIVE_REPLY_TIMEOUT_MS + 1))
        relay(2)
        assertEquals(emptyList<String>(), answers)
        checkCalendarFallback()
    }

    private fun checkCalendarFallback() {
        assertEquals(emptyList<String>(), sentToBot)
        assertEquals(0, jobs.size)
        says("What time is it?")
        assertEquals(listOf("What time is it?"), sentToBot)
    }

    @Test fun optInDuringFirstLiveWriteCannotSelectPreviousWords() = readingFeedback(fallback = false)
    @Test fun complaintDuringFirstLiveWriteStopsOnlyTheWarning() = readingFeedback(fallback = false, complaint = true)
    @Test fun directRepeatWarningCannotSelectPreviousWords() = readingFeedback(fallback = true)

    private fun readingFeedback(fallback: Boolean, complaint: Boolean = false) {
        val call = CallEngine("synthetic")
        val actions = mutableListOf<CallAction>()
        fun event(e: CallEvent) { actions += call.handle(e) }
        fun say(at: Long, text: String) {
            val before = actions.size
            event(CallEvent.SpeechStarted(at))
            event(CallEvent.SpeechSegment(at + 600, at, at + 500, text, OwnVoice.Burooj))
            event(CallEvent.TurnModelVerdict(at + 600, at + 500, complete = true))
            actions.drop(before).filterIsInstance<CallAction.AskJudge>().forEach {
                event(CallEvent.JudgeAnswered(at + 700, it.questionId, JudgeAnswer.Addressed("otto")))
            }
        }
        fun answered(at: Long, text: String) {
            val turn = actions.filterIsInstance<CallAction.SendToLiveVoice>().last()
            event(CallEvent.LiveVoice(at, LiveVoiceEvent.Speaking(true)))
            event(CallEvent.LiveVoice(at + 100, LiveVoiceEvent.Said(text, at, turn.clientTurnId)))
            event(CallEvent.LiveVoice(at + 200, LiveVoiceEvent.Speaking(false)))
        }
        event(CallRuntime.callStarted(0, otto, CallMode.Live, CallSettings(handsFree = true, cues = false), true, true))
        val job = "Otto, add milk to my list"
        say(1_000, job)
        val client = actions.filterIsInstance<CallAction.StartHandOff>().single().clientTurnId
        event(CallEvent.Run(1_750, RunEvent.TurnStarted("otto", "job", client)))
        answered(1_800, "Checking.")
        val failure = RunEvent.TurnCompleted("otto", "job", client, "failure")
        val question = "Otto, how are you?"
        val id: String
        if (fallback) {
            event(CallEvent.LiveVoice(2_100, LiveVoiceEvent.Refused(LiveRefusal.Network)))
            event(CallEvent.Run(2_200, failure))
            fun play(at: Long) {
                val utterance = actions.filterIsInstance<CallAction.Speak>().last().utteranceId
                event(CallEvent.Playback(at, utterance, PlaybackState.Started))
                event(CallEvent.Playback(at + 500, utterance, PlaybackState.Finished))
            }
            play(2_300)
            say(4_000, question)
            val direct = actions.filterIsInstance<CallAction.SendVoiceTurn>().single().clientTurnId
            event(CallEvent.Run(4_800, RunEvent.TurnStarted("otto", "chat", direct)))
            event(CallEvent.Run(4_900, RunEvent.BotMessage("otto", "chat", "m", "Fine.", true)))
            event(CallEvent.Run(5_000, RunEvent.TurnCompleted("otto", "chat", direct, "success")))
            play(5_100)
            say(7_000, job)
            val warning = actions.filterIsInstance<CallAction.Speak>().last()
            assertTrue("check before repeating" in warning.text)
            id = warning.utteranceId
            event(CallEvent.Playback(8_000, id, PlaybackState.Started))
        } else {
            say(4_000, question)
            answered(4_800, "Fine.")
            event(CallEvent.Run(7_000, failure))
            val warning = actions.filterIsInstance<CallAction.PassContextToLiveVoice>().single { it.spoken }
            id = requireNotNull(warning.relayTurnId)
            player.blockWrite = true
            session.context(warning.text, true, id, warning.pendingResult)
            check(player.writing.await(5, TimeUnit.SECONDS))
            val firstWrite = checkNotNull(heard.poll())
            assertEquals(LiveVoiceEvent.Speaking(true), firstWrite)
            event(CallEvent.LiveVoice(8_000, firstWrite))
        }
        try {
            say(10_000, if (complaint) "You keep cutting me off" else "Radio, that felt off")
            if (complaint) {
                assertEquals(id, actions.filterIsInstance<CallAction.StopPlayback>().single().liveTurnId)
                session.stop(id)
                assertEquals("stop must release the write", 0L, player.release.count)
            }
        } finally {
            player.release.countDown()
        }
        if (fallback) event(CallEvent.Playback(11_000, id, PlaybackState.Finished))
        else repeat(if (complaint) 1 else 2) {
            val next = checkNotNull(heard.poll(5, TimeUnit.SECONDS))
            if (complaint) assertEquals(LiveVoiceEvent.Speaking(false), next)
            event(CallEvent.LiveVoice(11_000L + it, next))
        }
        event(CallEvent.Tick(13_000))
        val mark = actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark
        assertEquals(id, mark.turnId)
        assertEquals(MarkMoment.Playing, mark.during)
        assertEquals(1, actions.filterIsInstance<CallAction.StartHandOff>().size)
        assertEquals(if (fallback) listOf(question) else emptyList(), actions.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text })
        if (complaint) return
        say(14_000, "Include what we just said")
        event(CallEvent.Tick(17_000))
        val optIn = actions.filterIsInstance<CallAction.IncludeFeedbackWords>().single()
        val lines = actions.filterIsInstance<CallAction.AppendTranscript>().map { it.line }
        val earlier = requireNotNull(lines.single { it.text == question }.turnId)
        assertEquals(listOf(question, "Fine."), lines.filter { it.turnId == earlier }.map { it.text })
        val feel = CallFeedback("synthetic", VoiceEngine.Kokoro, 1_797_800_000_000L)
        fun attach(target: FeltOffMark) = FeedbackWords(feel) { mark.mode }.run {
            marked(feel.marker(target), target.saidAt, target.verified)
            request(optIn, 17_000, "otto", lines)
        }
        // The earlier exchange would be eligible if the warning borrowed its identity.
        assertTrue(attach(mark.copy(turnId = earlier)) != null)
        assertTrue(attach(mark) == null)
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
            val note = requireNotNull(turn.note)
            provider.expect(listOf(LiveProtocol.context(note)) + LiveProtocol.say(turn.text))
            session.say(turn.text, note, turn.clientTurnId, turn.route)
        }
        provider.takeTurn()
        provider.send(audio())
        event(CallEvent.LiveVoice(5_000, heard.poll(5, TimeUnit.SECONDS)!!))
        say(6_000, "You keep cutting me off")
        val stop = actions.filterIsInstance<CallAction.StopPlayback>().single()

        // Delay the call thread after issuing the stop. The player drains A and sends B
        // before the call thread can handle A's transcript or quiet notification.
        provider.send("""{"type":"response.output_audio_transcript.done","transcript":"First answer."}""")
        provider.send("""{"type":"response.done","response":{"status":"completed"}}""")
        provider.takeTurn()
        assertEquals("synthetic-live-1", stop.liveTurnId)
        session.stop(stop.liveTurnId)
        assertEquals(null, provider.received.poll(250, TimeUnit.MILLISECONDS))
        reply("Second answer.")
        repeat(5) { event(CallEvent.LiveVoice(7_000L + it, heard.poll(5, TimeUnit.SECONDS)!!)) }
        event(CallEvent.Tick(16_000))
        assertEquals("synthetic-live-1", actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark.turnId)
        assertEquals(1, actions.filterIsInstance<CallAction.AppendTranscript>().count { it.line.text == "Second answer." })
        assertEquals(0, actions.filterIsInstance<CallAction.SendVoiceTurn>().size)
    }

    private class Provider : WebSocketListener() {
        @Volatile var onReplyRequested: (() -> Unit)? = null
        val received = LinkedBlockingQueue<String>()
        private val opened = LinkedBlockingQueue<WebSocket>()
        val socket: WebSocket by lazy { opened.poll(5, TimeUnit.SECONDS) ?: error("never opened") }

        fun send(frame: String) {
            socket.send(frame)
        }

        private val expected = ArrayDeque<List<String>>()
        fun expect(frames: List<String>) { expected.addLast(frames) }

        fun takeTurn() {
            for (frame in expected.removeFirst()) assertEquals(frame, received.poll(5, TimeUnit.SECONDS))
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.put(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text == LiveProtocol.reply()) onReplyRequested?.invoke()
            received.put(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private class NullPlayer : LivePlayer {
        private val samples = ByteArrayOutputStream()
        fun audio(): ByteArray = samples.toByteArray()
        @Volatile var writes = 0
        val ducks = mutableListOf<Boolean>()
        override fun duck(quiet: Boolean) { ducks += quiet }
        val writing = CountDownLatch(1)
        var blockWrite = false
        var stallBeforeSamples = false
        val closed = CountDownLatch(1)
        var failWrite = false
        var failDrain = false
        override fun write(pcm16: ByteArray, beforeWrite: () -> Unit, current: () -> Boolean) {
            if (!current()) return
            beforeWrite()
            check(!failWrite)
            if (stallBeforeSamples) {
                writing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (!current()) return
            }
            samples.write(pcm16)
            writes++
            if (blockWrite) {
                writing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val draining = CountDownLatch(1)
        val release = CountDownLatch(1)
        var block = false
        @Volatile private var stopped = false
        @Volatile var afterDrain: () -> Unit = {}
        override fun drain() {
            check(!failDrain)
            stopped = false
            if (block) {
                draining.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            check(!stopped) { "stopped before drain" }
            afterDrain()
        }
        override fun stop() { stopped = true; release.countDown() }
        override fun close() = closed.countDown()
    }
}
