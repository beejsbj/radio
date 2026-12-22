package dev.burooj.cockpitradio.calling

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Looper
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.backend.LiveLine
import dev.burooj.cockpitradio.backend.LiveSpeaker
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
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
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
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
    @Volatile private var disconnectBeforeReply = false
    private val frames = LinkedBlockingQueue<String>()
    private val requestedTools = LinkedBlockingQueue<String>()
    private val localQuestions = LinkedBlockingQueue<String>()
    private val finished = LinkedBlockingQueue<Unit>()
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
        override fun write(pcm16: ByteArray, beforeWrite: () -> Unit, current: () -> Boolean) {
            if (current()) beforeWrite()
        }
        override fun drain() = Unit
        override fun stop() = Unit
        override fun close() = Unit
    }

    @Before fun start() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.add(text)
                if (text == LiveProtocol.reply()) {
                    if (disconnectBeforeReply) {
                        webSocket.close(1001, null)
                        return
                    }
                    val tool = requestedTools.poll()
                    if (tool != null) {
                        webSocket.send("""{"type":"response.function_call_arguments.done","call_id":"read-1","name":"$tool","arguments":"{}"}""")
                        webSocket.send("""{"type":"response.done","response":{"status":"completed"}}""")
                        return
                    }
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
    }

    private fun startCall(backend: Backend, judge: Judge = FallbackJudge(null), cues: Boolean = true, handsFree: Boolean = true) {
        call.start(settings = CallSettings(handsFree = handsFree, cues = cues), gateway = backend, judge = judge, live = { credential, listener ->
            LiveSession(credential, player, object : LiveSession.Listener by listener {
                override suspend fun renderLocalSpeech(text: String): ByteArray {
                    localQuestions.add(text)
                    return byteArrayOf(1, 2)
                }
                override fun onSpeaking(stop: (() -> Unit)?) {
                    listener.onSpeaking(stop)
                    if (stop == null) finished.add(Unit)
                }
            }, log = { android.util.Log.i("RadioCall", it) })
        })
    }

    private fun switchToRose() {
        startCall(gateway)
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

    // A response request is not the end of playback. Starting the next turn
    // on that frame can interrupt the synthetic reply we just requested.
    private fun throughSpokenReply() = throughReply().also {
        assertEquals("missing end of playback", Unit, finished.poll(5, TimeUnit.SECONDS))
    }

    // T-339. Hold the final sample until the focus callback has run. The socket and the
    // local prompt both provide one PCM16 frame, using the real streaming player.
    private class FocusTrack : AudioTrack(
        CallAudio.PLAYBACK,
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(LiveProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        4096, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    ) {
        val volumes = LinkedBlockingQueue<Float>()
        @Volatile var writes = 0
        override fun setVolume(gain: Float): Int { volumes.add(gain); return SUCCESS }
        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            writes++
            return sizeInBytes
        }
        override fun getPlaybackHeadPosition() = 1
    }

    /** [telecom]: Telecom has the call, so Android refuses every focus request Radio makes (T-277). */
    private inner class Navigation(telecom: Boolean = false) {
        val audio = shadowOf(call.app.getSystemService(AudioManager::class.java))
        val track = FocusTrack()
        val release = Semaphore(0)
        private val draining = Semaphore(0)
        val saved = LinkedBlockingQueue<List<String>>()

        init {
            if (telecom) audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            val recording = object : Backend by gateway {
                override suspend fun keepLiveExchange(exchangeId: String, lines: List<LiveLine>) {
                    saved.add(lines.map { it.text })
                }
            }
            val output = LiveTrackPlayer(newTrack = { track })
            val pausing = object : LivePlayer by output {
                override fun drain() {
                    draining.release()
                    check(release.tryAcquire(5, TimeUnit.SECONDS))
                    output.drain()
                }
                override fun stop() { output.stop(); release.release() }
            }
            call.start(settings = CallSettings(handsFree = false, cues = false), gateway = recording, telecomOwnsAudio = { telecom }, live = { credential, listener ->
                LiveSession(credential, pausing, object : LiveSession.Listener by listener {
                    override suspend fun renderLocalSpeech(text: String) = byteArrayOf(1, 2)
                })
            })
        }

        fun ask(text: String) {
            call.runtime.talk()
            call.waitFor("Talk pressed") { call.voice.isListening }
            call.says(text)
            call.runtime.talk()
            call.waitFor("Talk released") { !call.voice.isListening }
            call.voice.heard.onEndOfTurn()
        }

        fun playing() = assertTrue("no audio to interrupt", draining.tryAcquire(5, TimeUnit.SECONDS))

        fun focus() = run {
            playing()
            // ShadowAudioManager records the listener alongside the platform request.
            val captured = checkNotNull(audio.lastAudioFocusRequest) { "Live did not request focus" }
            checkNotNull(captured.audioFocusRequest) to checkNotNull(captured.listener)
        }

        fun expect(vararg words: String) {
            assertEquals(words.toList(), saved.poll(10, TimeUnit.SECONDS)) // A denied reply asks for almost four seconds.
            assertTrue(posts.isEmpty() && call.backend.delivered.isEmpty())
            assertEquals(CallMode.Live, call.runtime.state.value.mode)
        }
    }

    @Test fun liveFocusDucksRestoresAndIgnoresTheLastReplysListener() = with(Navigation()) {
        ask("Hello.")
        val (first, old) = focus()
        assertTrue("a cue would take Live's focus", call.voice.cues.liveHasFocus)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, first.focusGain)
        assertEquals(CallAudio.PLAYBACK, first.audioAttributes)
        old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0.2f, track.volumes.remove())
        old.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, track.volumes.remove())
        release.release()
        expect("Hello.", "Reply.")
        assertTrue(first === audio.lastAbandonedAudioFocusRequest)
        assertTrue(!call.voice.cues.liveHasFocus)

        ask("How are you?")
        val second = focus().first
        assertTrue(first !== second)
        old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(track.volumes.isEmpty())
        release.release()
        expect("How are you?", "Reply.")
        assertTrue(second === audio.lastAbandonedAudioFocusRequest)
    }

    @Test fun liveFocusDenialCannotWriteOrSendTheTurnToABot() = with(Navigation()) {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        release.release()
        ask("Hello.")
        expect("Hello.")
        assertEquals(0, track.writes)
    }

    @Test fun liveFocusLossStopsOnlyTheCurrentReply() = with(Navigation()) {
        ask("Hello.")
        val (request, listener) = focus()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        expect("Hello.")
        assertTrue(request === audio.lastAbandonedAudioFocusRequest)
        ask("How are you?")
        focus()
        release.release()
        expect("How are you?", "Reply.")
    }

    @Test fun aPhoneCallLeavesTheWarningToBeReadAfterIt() = with(Navigation()) {
        ask("Otto, add milk to my list")
        focus()
        release.release()
        assertEquals(listOf("Otto, add milk to my list", "Reply."), saved.poll(5, TimeUnit.SECONDS))
        call.waitFor("the hand-off") { call.backend.delivered.size == 1 }
        val client = call.backend.delivered.single().clientMessageId
        call.backend.turnStarted("otto", "run", client)
        call.backend.turnCompleted("otto", "run", "failure")
        val (_, listener) = focus()
        // Telecom's order: focus, ringing mode, normal mode, focus again.
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        call.runtime.holdBegan()
        call.runtime.resumeAfterHold()
        assertEquals(null, saved.poll(1, TimeUnit.SECONDS))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        focus()
        release.release()
        assertTrue("check before repeating" in checkNotNull(saved.poll(5, TimeUnit.SECONDS)).single())
        assertEquals(1, call.backend.delivered.size)
        assertEquals(CallMode.Live, call.runtime.state.value.mode)
    }

    // T-277. Telecom locks focus for a registered call, so its hold is the only interruption there is.
    @Test fun aTelecomCallSpeaksWithoutAskingAndroidForFocus() = with(Navigation(telecom = true)) {
        ask("Hello.")
        playing()
        release.release()
        expect("Hello.", "Reply.")
        assertEquals(null, audio.lastAudioFocusRequest)
    }

    @Test fun aTelecomHoldLeavesTheWarningToBeReadOnceFromItsStart() = with(Navigation(telecom = true)) {
        ask("Otto, add milk to my list")
        playing()
        release.release()
        assertEquals(listOf("Otto, add milk to my list", "Reply."), saved.poll(5, TimeUnit.SECONDS))
        call.waitFor("the hand-off") { call.backend.delivered.size == 1 }
        val client = call.backend.delivered.single().clientMessageId
        call.backend.turnStarted("otto", "run", client)
        call.backend.turnCompleted("otto", "run", "failure")
        playing()
        call.runtime.holdBegan()
        assertEquals("read during the phone call", null, saved.poll(1, TimeUnit.SECONDS))
        release.drainPermits()
        call.runtime.resumeAfterHold()
        playing()
        release.release()
        assertTrue("check before repeating" in checkNotNull(saved.poll(5, TimeUnit.SECONDS)).single())
        assertEquals("read twice", null, saved.poll(1, TimeUnit.SECONDS))
        assertEquals(1, call.backend.delivered.size)
        assertEquals(CallMode.Live, call.runtime.state.value.mode)
    }

    @Test fun anOfferCutByATelecomHoldCannotAuthorizeAYes() = with(Navigation(telecom = true)) {
        ask("Cancel my appointment")
        playing()
        call.runtime.holdBegan()
        expect("Cancel my appointment")
        call.runtime.resumeAfterHold()
        release.drainPermits()
        ask("yes")
        playing()
        release.release()
        expect("yes", "Reply.")
    }

    @Test fun liveFocusCoveredOfferCannotAuthorizeAYes() = with(Navigation()) {
        ask("Cancel my appointment")
        focus().second.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        expect("Cancel my appointment")
        assertTrue(track.volumes.isEmpty())
        ask("yes")
        focus()
        release.release()
        expect("yes", "Reply.")
    }

    @Test fun aLostAppendReceiptRetriesTheSameTalkExchangeOnlyInRadio() = lostReceipt(afterOffer = false)

    @Test fun aLostReceiptAfterAnOfferRetriesOnlyTheNewConversation() = lostReceipt(afterOffer = true)

    private fun lostReceipt(afterOffer: Boolean) {
        val appends = LinkedBlockingQueue<Pair<String, List<LiveLine>>>()
        val asked = if (afterOffer) "How are you?" else "Otto, how are you"
        val recording = object : Backend by gateway {
            private var first = true
            override suspend fun keepLiveExchange(exchangeId: String, lines: List<LiveLine>) {
                appends.add(exchangeId to lines)
                if (first && lines.first().text == asked) {
                    first = false
                    throw BackendException.Unreachable(java.io.IOException("lost append receipt"))
                }
            }
        }
        startCall(recording, handsFree = false)
        call.waitFor("roster in Live") { "rose" in call.runtime.state.value.botNames }
        fun press(text: String) {
            call.runtime.talk()
            call.waitFor("Talk pressed") { call.voice.isListening }
            call.says(text)
            call.runtime.talk()
            call.waitFor("Talk released") { !call.voice.isListening }
            call.voice.heard.onEndOfTurn()
        }
        if (afterOffer) {
            press("Add a pear.")
            assertEquals("Want me to pass that to Otto?", localQuestions.poll(5, TimeUnit.SECONDS))
            assertEquals(Unit, finished.poll(5, TimeUnit.SECONDS))
            assertEquals("Add a pear.", appends.poll(5, TimeUnit.SECONDS)?.second?.first()?.text)
        }
        press(asked)
        assertTrue(asked in throughReply())
        val first = appends.poll(5, TimeUnit.SECONDS) ?: error("missing original append")
        assertEquals(listOf(LiveLine(LiveSpeaker.Burooj, asked), LiveLine(LiveSpeaker.LiveVoice, "Reply.")), first.second)
        assertEquals("missing or changed retry", first, appends.poll(5, TimeUnit.SECONDS))
        assertTrue(posts.isEmpty() && call.backend.delivered.isEmpty())
    }

    @Test fun aLostDirectReceiptStaysWithTheOriginalLiveLineAfterAnotherQuestion() {
        disconnectBeforeReply = true
        call.backend.dropNextResponse = true
        startCall(gateway, cues = false)
        val first = "Otto, how are you"
        call.says(first)
        assertTrue(first in throughReply())
        val screen = call.runtime.state
        call.waitFor("the transferred request lost its receipt") {
            screen.value.mode == CallMode.Direct && screen.value.problem == DirectNotice.ReceiptMissing.label
        }
        val transferred = call.backend.delivered.single()
        assertEquals(first, transferred.text)
        call.says("what time is it")
        call.waitFor("the next Direct request") { call.backend.delivered.size == 2 }
        val state = screen.value
        assertEquals(listOf(first, "what time is it"), state.lines.map { it.text })
        assertEquals(null, state.problem)
        assertEquals(DirectNotice.ReceiptMissing.label, state.noticeFor(state.lines.first()))
        assertEquals(null, state.noticeFor(state.lines.last()))
        assertEquals(transferred.clientMessageId, state.lines.first().directRequestId)
        assertEquals("no new feedback permission", null, state.lines.first().turnId)
    }

    @Test fun anUnknownToolNameStaysOffTheWireAndOutOfDiagnostics() {
        val marker = "synthetic private words"
        val calls = LinkedBlockingQueue<String>()
        startCall(object : Backend by gateway {
            override suspend fun liveTool(name: String, arguments: String): String {
                calls.add(name)
                throw IllegalArgumentException(marker)
            }
        })
        call.waitFor("roster in Live") { "rose" in call.runtime.state.value.botNames }
        requestedTools.add(marker)
        call.says("what time is it")
        throughReply()
        val response = throughSpokenReply()
        val logs = ShadowLog.getLogsForTag("RadioCall").map { it.msg }
        assertTrue(logs.any { "tool outputs sent" in it })
        assertTrue(logs.none { marker in it })
        assertTrue(response, "tool_not_allowed" in response)
        assertTrue(calls.isEmpty())
    }

    @Test fun cachedNameCannotHideTheOtherHarper() = renamedStart(duplicate = true)
    @Test fun cachedNameCannotHideTheFirstHarper() = renamedStart(duplicate = true, reverse = true)
    @Test fun theRenamedBotCanStillReceiveItsUniqueAddress() = renamedStart(duplicate = false)

    private fun renamedStart(duplicate: Boolean, reverse: Boolean = false) {
        val refreshed = object : Backend by gateway {
            override suspend fun listBots() = call.backend.listBots().map {
                if (it.id == "otto" || duplicate) it.copy(name = "Harper") else it
            }.let { if (reverse) it.reversed() else it }
        }
        subscribed.complete(Unit)
        rose.complete("fixture")
        call.start(settings = CallSettings(handsFree = false), gateway = refreshed, live = { credential, listener ->
            LiveSession(credential, player, listener)
        })
        call.waitFor("the first roster") { "rose" in call.runtime.state.value.botNames }
        val draft = "Harper, send my draft to Sam"
        call.runtime.talk()
        call.waitFor("Talk pressed") { call.voice.isListening }
        call.says(draft)
        call.runtime.talk()
        call.waitFor("Talk released") { !call.voice.isListening }
        // The fake front does not run a recognizer when its gate closes.
        call.voice.heard.onEndOfTurn()
        call.waitFor("recognition ended") { call.runtime.state.value.phase != CallPhase.Recognising }
        if (!duplicate) assertEquals(draft, posts.poll(5, TimeUnit.SECONDS))
        assertEquals(null, posts.poll(700, TimeUnit.MILLISECONDS))
        assertTrue(fetching.isEmpty())
        val state = call.runtime.state.value
        assertEquals("otto", state.botId)
        assertEquals("Harper", state.botNames["otto"])
        assertEquals("Harper", state.botName)
        if (duplicate) assertTrue(state.lines.isEmpty() && frames.none { draft in it })
    }

    @Test fun aMissingRecipientLosesTheDraftWaitingForReconnect() = lateRoster(allow = false)
    @Test fun aRenamedRecipientLosesTheDraftWaitingForReconnect() = lateRoster(allow = false, rename = true)
    @Test fun aListedRecipientReceivesTheDraftOnceOnReconnect() = lateRoster(allow = true)
    @Test fun aMissingRecipientCannotRecallAnAdmittedPost() = lateRoster(allow = false, admitted = true)

    private fun lateRoster(allow: Boolean, admitted: Boolean = false, rename: Boolean = false) {
        val lookup = CompletableDeferred<Unit>()
        val reconnect = CompletableDeferred<Unit>()
        startCall(object : Backend by gateway {
            private var first = true
            override suspend fun listBots() = call.backend.listBots().also { lookup.await() }
                .filter { allow || rename || it.id == "rose" }
                .map { if (rename && it.id == "otto") it.copy(name = "Harper") else it }

            override fun events(botId: String, after: StreamCursor?) = call.backend.events(botId, after).let { stream ->
                // Connect, then drop before the first replay cursor exists.
                if (first) stream.take(1).also { first = false }
                else stream.onStart {
                    reconnect.complete(Unit)
                    subscribed.await()
                }
            }
        })
        call.waitFor("reconnecting without a cursor") { reconnect.isCompleted }
        val draft = if (admitted) "Otto, add eggs" else "Otto, send my draft"
        call.says(draft)
        assertTrue("trying to pass" in throughSpokenReply())
        assertTrue(posts.isEmpty())
        if (admitted) {
            subscribed.complete(Unit)
            assertEquals(draft, posts.poll(5, TimeUnit.SECONDS))
        }
        lookup.complete(Unit)
        call.waitFor("the first roster") { "rose" in call.runtime.state.value.botNames }
        subscribed.complete(Unit)
        if (allow) assertEquals(draft, posts.poll(5, TimeUnit.SECONDS))
        assertEquals("unexpected POST after the roster", null, posts.poll(500, TimeUnit.MILLISECONDS))
        if (!allow && !admitted) call.saidLine("I didn't send")
        assertEquals(if (!allow && !admitted) 1 else 0, call.voice.said.count { "didn't send" in it.text })
        call.runtime.end()
        call.waitFor("call ended") { call.runtime.state.value.phase == CallPhase.Ended }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("no second unsent notice", null, ShadowToast.getTextOfLatestToast())
    }

    @Test fun endWhileAddressingAnAlreadyFollowedBotCannotPost() = endDuringAddressing(followed = true)
    @Test fun endWhileAddressingAnUnsubscribedBotCannotPost() = endDuringAddressing(followed = false)

    private fun endDuringAddressing(followed: Boolean) {
        val judging = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val target = if (followed) "Otto" else "Rose"
        val draft = "$target, send my draft to Sam"
        startCall(gateway, Judge { question ->
            if (question is JudgeQuestion.Addressed && question.transcript == draft) {
                judging.complete(Unit)
                release.await()
            }
            FallbackJudge(null).answer(question)
        })
        call.waitFor("both recipients in Live") {
            call.runtime.state.value.let { it.mode == CallMode.Live && "rose" in it.botNames }
        }
        if (followed) {
            // Otto's subscription was open before the switch. A backlogged POST
            // could run immediately if End were to manufacture the missing verdict.
            subscribed.complete(Unit)
            rose.complete("rose-fixture")
            call.says("Rose, how are you")
            throughSpokenReply()
        }
        call.says(draft)
        call.waitFor("address verdict outstanding") { judging.isCompleted }
        call.runtime.end()
        call.waitFor("End before address verdict") { call.runtime.state.value.phase == CallPhase.Ended }
        release.complete(Unit)
        subscribed.complete(Unit)
        assertEquals(null, posts.poll(500, TimeUnit.MILLISECONDS))
        assertTrue(frames.none { "draft" in it })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Call ended. 1 queued job was not sent.", ShadowToast.getTextOfLatestToast())
    }

    @Test fun endBeforeSubscriptionCountsTheAttemptAndPreventsALatePost() {
        switchToRose()
        rose.complete("rose-fixture")
        throughSpokenReply()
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
        switchToRose()
        subscribed.complete(Unit)
        rose.complete("rose-fixture")
        throughSpokenReply()
        call.says("Rose, add eggs to my list")
        assertEquals("Rose, add eggs to my list", posts.poll(5, TimeUnit.SECONDS))
        call.runtime.end()
        call.waitFor("End while the POST is in flight") { call.runtime.state.value.phase == CallPhase.Ended }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, ShadowToast.getTextOfLatestToast())
    }

    @Test fun endLeavesBothWaitingJobsUnsentAndShowsOnlyTheCount() {
        switchToRose()
        subscribed.complete(Unit)
        rose.complete("rose-fixture")
        throughSpokenReply()
        for (item in listOf("milk", "eggs", "bread")) {
            call.says("Rose, add $item to my list")
            assertTrue(item in throughSpokenReply())
        }
        assertEquals("Rose, add milk to my list", posts.poll(5, TimeUnit.SECONDS))
        call.runtime.end()
        call.waitFor("End does not wait for the first job") { call.runtime.state.value.phase == CallPhase.Ended }
        assertEquals("a queued job started on End", null, posts.poll(500, TimeUnit.MILLISECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Call ended. 2 queued jobs were not sent.", ShadowToast.getTextOfLatestToast())
    }

    private fun offerToRose() {
        startCall(gateway)
        call.waitFor("roster in Live") {
            call.runtime.state.value.let { it.mode == CallMode.Live && "rose" in it.botNames }
        }
        call.says("Rose, send it")
        assertEquals("rose", fetching.poll(5, TimeUnit.SECONDS))
        rose.complete("rose-fixture")
        assertEquals("Want me to pass that to Rose?", localQuestions.poll(5, TimeUnit.SECONDS))
        assertEquals(Unit, finished.poll(5, TimeUnit.SECONDS))
        assertTrue("a local offer reached the provider", frames.isEmpty())
        assertTrue(posts.isEmpty())
    }

    @Test fun aLocalQuestionKeepsTheSwitchForTheNextProviderTurn() {
        offerToRose()
        call.says("no")
        assertEquals("Nothing was passed to Rose.", localQuestions.poll(5, TimeUnit.SECONDS))
        assertEquals(Unit, finished.poll(5, TimeUnit.SECONDS))
        assertTrue(frames.isEmpty())
        call.says("how are you")
        val first = throughSpokenReply()
        assertTrue(first, first.indexOf("now with Rose") in 0 until first.indexOf("rose-fixture"))
        assertTrue(first, first.indexOf("rose-fixture") in 0 until first.indexOf("how are you"))
        call.says("and now")
        val both = first + throughSpokenReply()
        assertEquals(both, 1, "rose-fixture".toRegex().findAll(both).count())
        assertTrue(both, "send it" !in both && "Want me to pass" !in both)
        assertTrue(posts.isEmpty())
    }

    @Test fun aLocalQuestionCannotCarryRosePastANewSwitch() {
        offerToRose()
        call.says("Otto, how are you")
        assertEquals("otto", fetching.poll(5, TimeUnit.SECONDS))
        val first = throughSpokenReply()
        assertTrue(first, first.indexOf("otto-fixture") in 0 until first.indexOf("Otto, how are you"))
        assertTrue(first, "rose-fixture" !in first && "now with Rose" !in first && "send it" !in first)
        assertTrue(posts.isEmpty())
    }

    @Test fun switchContextPrecedesTheTurnThatNeedsIt() {
        switchToRose()
        assertEquals("no turn or reply while summary is pending", null, frames.poll(100, TimeUnit.MILLISECONDS))
        rose.complete("rose-fixture")
        val turn = throughReply()
        assertTrue(turn, turn.indexOf("rose-fixture") in 0 until turn.indexOf("Rose, how are you"))
    }

    @Test fun aSupersededSummaryCannotChangeTheNewTarget() {
        switchToRose()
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
        switchToRose()
        val turn = throughReply()
        assertTrue(turn, turn.indexOf("now with Rose") in 0 until turn.indexOf("Rose, how are you"))
        rose.complete("too-late")
        assertEquals(null, frames.poll(200, TimeUnit.MILLISECONDS))
    }
}
