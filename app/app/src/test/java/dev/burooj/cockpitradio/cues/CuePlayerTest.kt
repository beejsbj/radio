package dev.burooj.cockpitradio.cues

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.phrase
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallRuntimeHarness
import dev.burooj.cockpitradio.calling.DirectNotice
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The cue player gives back what it takes, and doesn't play a cue that was stopped while it was getting ready. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [CuePlayerTest.PcmTrack::class])
class CuePlayerTest {
    // Robolectric models byte writes but its native short-array write always returns zero.
    // Count the actual calls at this boundary, independently of the player's start reports.
    @Implements(AudioTrack::class)
    class PcmTrack : ShadowAudioTrack() {
        val writes = AtomicInteger()
        var onAudible: (() -> Unit)? = null
        var shortWrite = false
        private var playing = false

        @Implementation
        protected fun native_start() {
            playing = true
            if (writes.get() > 0) onAudible?.invoke()
        }

        @Implementation
        @Suppress("UNUSED_PARAMETER")
        protected fun native_write_short(data: ShortArray, offset: Int, size: Int, format: Int, blocking: Boolean): Int {
            writes.incrementAndGet()
            if (playing) onAudible?.invoke()
            return if (shortWrite) size - 1 else size
        }
    }

    private val audio: AudioManager get() = RuntimeEnvironment.getApplication().getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val clip = Clip(48_000, ShortArray(4_800))

    private fun realTrack(c: Clip) = AudioTrack.Builder()
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(c.sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(c.samples.size * 2)
        .build()

    @Test
    fun `audio focus is given back when the track can't be built, and the next cue still plays`() {
        val builds = AtomicInteger()
        val player = CuePlayer(audio, { false }) { c -> if (builds.getAndIncrement() == 0) error("no audio output") else realTrack(c) }
        player.setClips(mapOf("done" to clip))

        player.play("done", "first", System.nanoTime())
        player.awaitIdle(2_000)

        assertNotNull("focus was abandoned", shadowOf(audio).lastAbandonedAudioFocusRequest)
        assertEquals("the failed cue wrote nothing", 0, player.started.get())

        player.play("done", "second", System.nanoTime())
        player.awaitIdle(3_000)
        assertEquals("the worker survived", 1, player.started.get())
        player.close()
    }

    @Test
    fun `a cue stopped while its track was being built never starts`() {
        lateinit var player: CuePlayer
        // stop() lands after the player read the generation and before it holds the track.
        player = CuePlayer(audio, { false }) { c -> player.stop(); realTrack(c) }
        player.setClips(mapOf("done" to clip))

        player.play("done", "stopped", System.nanoTime())
        player.awaitIdle(2_000)

        assertEquals(0, player.started.get())
        assertNotNull("focus was still given back", shadowOf(audio).lastAbandonedAudioFocusRequest)
        player.close()
    }

    @Test
    fun `a cue leaves the focus with the live voice`() {
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        val key = CueCatalog.key(Cue.DeliveryUncertain)
        player.liveHasFocus = true
        player.play(key, "over live", System.nanoTime())
        player.awaitIdle(4_000)
        assertEquals(1, player.started.get())
        assertEquals(null, shadowOf(audio).lastAudioFocusRequest)
        player.close()
    }

    @Test
    fun `an incomplete write cannot report or play a partial cue`() {
        val first = AtomicInteger()
        val player = CuePlayer(audio, { true }) { c ->
            realTrack(c).also { Shadow.extract<PcmTrack>(it).shortWrite = first.getAndIncrement() == 0 }
        }
        val starts = java.util.concurrent.CopyOnWriteArrayList<String>()
        player.onSounding = { on, label -> if (on) starts.add(label) }
        try {
            val key = CueCatalog.key(Cue.DeliveryUncertain)
            player.play(key, "incomplete", System.nanoTime())
            player.play(key, "complete", System.nanoTime())
            player.awaitIdle(4_000)
            assertEquals(listOf("complete"), starts.toList())
            assertEquals(1, player.started.get())
        } finally {
            player.close()
        }
    }

    @Test
    fun `a warning plays two falling notes even before rendering and after a stale cache update`() {
        val clips = java.util.concurrent.CopyOnWriteArrayList<Clip>()
        val player = CuePlayer(audio, { true }) { c -> clips.add(c); realTrack(c) }
        val key = CueCatalog.key(Cue.DeliveryUncertain)
        try {
            for (replacement in listOf(null, emptyMap(), mapOf(key to clip))) {
                if (replacement != null) player.setClips(replacement)
                assertTrue(player.has(key))
                player.play(key, key, System.nanoTime())
                player.awaitIdle(3_000)
            }
            assertEquals(3, player.started.get())
            assertEquals(3, clips.size)
            for (actual in clips) {
                val pcm = actual.samples
                val rate = actual.sampleRate
                fun frame(ms: Int) = rate * ms / 1_000
                fun pitch(from: Int, to: Int): Int {
                    val crossings = (frame(from) until frame(to)).count { pcm[it] <= 0 && pcm[it + 1] > 0 }
                    return crossings * 1_000 / (to - from)
                }
                assertTrue(actual.durationMs in 704L..705L)
                assertTrue(pcm.first().toInt() == 0 && pcm.last().toInt() == 0)
                assertTrue(pcm.maxOf { kotlin.math.abs(it.toInt()) } in 5_000..6_000)
                assertTrue(pitch(10, 110) in 650..670)
                assertTrue((frame(125) until frame(180)).all { pcm[it].toInt() == 0 })
                assertTrue(pitch(190, 290) in 430..450)
                assertTrue((frame(345) until pcm.size).all { pcm[it].toInt() == 0 })
                assertTrue(pcm.size - frame(345) >= frame(300))
            }
        } finally {
            player.close()
        }
    }

    @Test
    fun `a stopped warning cannot write after Talk opens while the track is ready`() {
        val ready = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val tracks = java.util.Collections.synchronizedList(mutableListOf<PcmTrack>())
        val player = CuePlayer(audio, { false }) { c ->
            realTrack(c).also { tracks.add(Shadow.extract<PcmTrack>(it)) }
        }
        val labels = java.util.Collections.synchronizedList(mutableListOf<String>())
        player.onSounding = { on, label -> if (on) labels += label }
        val key = CueCatalog.key(Cue.DeliveryUncertain)
        player.beforePlayback = { ready.countDown(); proceed.await(5, TimeUnit.SECONDS) }
        try {
            player.play(key, key, System.nanoTime())
            assertTrue("track ready", ready.await(3, TimeUnit.SECONDS))
            player.stop() // Talk opens the microphone once this returns.
            proceed.countDown()
            player.awaitIdle(2_000)
            assertEquals("stopped before the native write", 0, tracks.single().writes.get())
            assertEquals("no audio written into Talk", 0, player.started.get())
            player.play(key, "later", System.nanoTime())
            player.awaitIdle(4_000)
            assertEquals(listOf(0, 1), tracks.map { it.writes.get() })
            assertEquals(listOf("later"), labels.toList())
        } finally {
            proceed.countDown()
            player.close()
        }
    }

    @Test
    fun debugDeliveryTimingWritesTheFirstFrameWithoutARealRequest() {
        assumeTrue(BuildConfig.DEBUG)
        CallRuntimeHarness().use { call ->
            RadioSettings.of(call.app).setCuesEnabled(true)
            val runtime = call.start()
            val player = call.voice.cues
            val built = CountDownLatch(1)
            try {
                player.beforePlayback = { built.countDown() }
                val receivedNs = System.nanoTime()
                runtime.fireDebugCue("delivery_uncertain", CallBot("rose", "Rose"), receivedNs)
                assertTrue("debug warning reached the worker", built.await(3, TimeUnit.SECONDS))
                player.awaitIdle(4_000)
                assertEquals("debug warning started", 1, player.started.get())
                val key = CueCatalog.key(Cue.DeliveryUncertain)
                val timing = ShadowLog.getLogsForTag("RadioCue").single {
                    it.msg.startsWith("cue_played label=$key event_ns=$receivedNs ")
                }.msg
                assertTrue(timing.substringAfter("first_frame_written_ns=").substringBefore(' ').toLong() >= receivedNs)
                assertTrue(runtime.state.value.lines.isEmpty())
                assertTrue(runtime.state.value.directNotices.isEmpty())
                assertTrue(call.backend.voiceTurns.isEmpty())
            } finally {
                player.close()
            }
        }
    }

    @Test
    fun aMuteAfterTheReplyEndsCancelsTheReleasedWarning() = duringReply(Interruption.MuteAfter)

    @Test
    fun aFastMuteBeforeTheReplyEndsDiscardsTheDeferredWarning() = duringReply(Interruption.MuteBefore)

    @Test
    fun aReleasedWarningWaitsForTheNewestHandsFreeStretch() = duringReply(Interruption.Speech)

    private enum class Interruption { MuteBefore, MuteAfter, Speech }

    private fun duringReply(interruption: Interruption) {
        CallRuntimeHarness().use { call ->
            val radio = RadioSettings.of(call.app)
            radio.setCuesEnabled(true)
            val origin = SystemClock.elapsedRealtime()
            val runtime = call.start()
            val voice = call.voice
            val player = voice.cues
            val ready = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            try {
                player.hold() // Ignore ordinary acknowledgements during setup.
                voice.holdPlayback = true
                call.says("what is the forecast")
                call.waitFor("first request") { call.backend.voiceTurns.size == 1 }
                call.backend.turnStarted("otto", "forecast", call.backend.voiceTurns.first().third)
                call.says("what time is it")
                call.waitFor("second request") { call.backend.voiceTurns.size == 2 }
                call.backend.turnStarted("otto", "clock", call.backend.voiceTurns.last().third)
                call.backend.botSays("otto", "time", "Noon.", turnId = "clock")
                call.backend.turnCompleted("otto", "clock")
                val answer = call.saidLine("Noon.")
                call.waitFor("answer playing") { voice.playingId == answer.utteranceId }
                call.backend.turnCompleted("otto", "forecast", "failure")
                call.waitFor("the older request is marked") { runtime.state.value.directNotices.isNotEmpty() }
                assertEquals(CallPhase.Speaking, runtime.state.value.phase)
                player.beforePlayback = { ready.countDown(); proceed.await(5, TimeUnit.SECONDS) }
                player.release()
                if (interruption != Interruption.MuteBefore) {
                    voice.finish(answer.utteranceId)
                    assertTrue("deferred warning reached the worker", ready.await(3, TimeUnit.SECONDS))
                }
                if (interruption == Interruption.Speech) {
                    val labels = java.util.concurrent.CopyOnWriteArrayList<String>()
                    player.onSounding = { on, label -> if (on) labels.add(label) }
                    val older = SystemClock.elapsedRealtime() - origin
                    voice.heard.onSpeechStarted(older)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(1_000))
                    val latest = SystemClock.elapsedRealtime() - origin
                    voice.heard.onSpeechStarted(latest)
                    voice.heard.onSegment(older, older + 500, "")
                    // The worker must actually release the built track while the caller is
                    // speaking. An awaitIdle timeout alone would let a stuck worker pass.
                    assertNull(shadowOf(audio).lastAbandonedAudioFocusRequest)
                    proceed.countDown()
                    call.waitFor("first track released") { shadowOf(audio).lastAbandonedAudioFocusRequest != null }
                    player.awaitIdle(4_000)
                    assertEquals("warning played over the newer stretch", 0, player.started.get())
                    ShadowSystemClock.advanceBy(Duration.ofMillis(600))
                    voice.heard.onSegment(latest, latest + 500, "")
                    voice.heard.onTurnModel(latest + 500, 0.99f)
                    call.waitFor("warning after quiet") { player.started.get() > 0 }
                    player.awaitIdle(4_000)
                    assertEquals(listOf(CueCatalog.key(Cue.DeliveryUncertain)), labels.toList())
                    assertEquals(1, player.started.get())
                } else {
                    radio.setCuesEnabled(false)
                    radio.setCuesEnabled(true)
                    if (interruption == Interruption.MuteBefore) voice.finish(answer.utteranceId)
                    proceed.countDown()
                    call.waitFor("the reply ended") { runtime.state.value.phase == CallPhase.Listening }
                    player.awaitIdle(4_000)
                    assertEquals("unmuting cannot revive the warning", 0, player.started.get())
                }
                val state = runtime.state.value
                assertEquals(DirectNotice.Unconfirmed.label, state.noticeFor(state.lines.first()))
                assertEquals(2, call.backend.voiceTurns.size)
            } finally {
                proceed.countDown()
                player.close()
            }
        }
    }

    @Test fun aVerifiedLateAnswerSettlesTheOriginalRowWhileRoseSpeaks() = lateAnswer(atWorker = false)

    @Test fun aVerifiedLateAnswerCancelsTheFirstWrite() = lateAnswer()

    @Test fun aMatchingLateStartAndAnswerCancelTheFirstWrite() = lateAnswer(lateStart = true)

    @Test fun anUnrelatedLateAnswerLeavesTheWarningQueued() = lateAnswer(unrelated = true)

    @Test fun aFailedLateRunLeavesTheWarningQueued() = lateAnswer(failed = true)

    @Test fun aProvisionalReplyCancelsTheWarningBeforeItsFirstWrite() = lateAnswer(provisional = true)

    private fun lateAnswer(
        atWorker: Boolean = true, lateStart: Boolean = false, unrelated: Boolean = false, failed: Boolean = false,
        provisional: Boolean = false,
    ) {
        val backend = FakeBackend(
            """{"contract":"v0","bots":[{"id":"otto","name":"Otto"},{"id":"rose","name":"Rose"}]}""",
            null, stayOpen = true,
        )
        CallRuntimeHarness(backend = backend).use { call ->
            val started = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val observed = object : Backend by backend {
                override fun events(botId: String, after: StreamCursor?) = flow<ConversationEvent> {
                    backend.events(botId, after).collect { event ->
                        emit(event)
                        if (botId == "otto") {
                            // The stream just queued this event. A stale microphone callback takes
                            // the same serial queue and returns false without changing the call.
                            val applied = when (event) {
                                is ConversationEvent.TurnStarted -> started
                                is ConversationEvent.TurnCompleted -> finished
                                else -> null
                            }
                            if (applied != null) call.voice.heard.onInterrupted("stale") { applied.countDown(); false }
                        }
                    }
                }
            }
            RadioSettings.of(call.app).setCuesEnabled(true)
            val state = call.start(gateway = observed).state
            val voice = call.voice
            val player = voice.cues
            val built = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            try {
                player.hold() // Exclude ordinary acknowledgements and the switch cue.
                voice.holdPlayback = true
                call.waitFor("both bots in the roster") { "rose" in state.value.botNames }
                call.says("Otto, what is the forecast")
                call.waitFor("Otto's POST") { backend.voiceTurns.size == 1 }
                val client = backend.voiceTurns.single().third
                if (!lateStart) {
                    backend.turnStarted("otto", "forecast", client)
                    assertTrue("forecast started", started.await(3, TimeUnit.SECONDS))
                }
                val timeout = if (lateStart) CallEngine.TURN_START_TIMEOUT_MS else CallEngine.TURN_QUIET_TIMEOUT_MS
                ShadowSystemClock.advanceBy(Duration.ofMillis(timeout - 5_000))
                call.says("Rose, what time is it")
                call.waitFor("Rose's POST") { backend.voiceTurns.size == 2 }
                backend.turnStarted("rose", "clock", backend.voiceTurns.last().third)
                backend.botSays("rose", "time", "Noon.", turnId = "clock")
                backend.turnCompleted("rose", "clock")
                val answer = call.saidLine("Noon.")
                call.waitFor("Rose playing") { voice.playingId == answer.utteranceId }
                assertTrue(state.value.directNotices.isEmpty())
                player.beforePlayback = { built.countDown(); proceed.await(8, TimeUnit.SECONDS) }
                player.release()
                ShadowSystemClock.advanceBy(Duration.ofMillis(5_000))
                call.waitFor("Otto timed out") { state.value.directNotices[client] == DirectNotice.Unconfirmed }
                assertEquals(CallPhase.Speaking, state.value.phase)
                assertEquals(1L, built.count)
                if (atWorker) {
                    voice.finish(answer.utteranceId)
                    assertTrue("warning at first write", built.await(3, TimeUnit.SECONDS))
                }
                val run = if (unrelated) "other" else "forecast"
                val owner = if (unrelated) "other-client" else client
                if (lateStart || unrelated) backend.turnStarted("otto", run, owner)
                backend.publish(ConversationEvent.BotText(201, "otto", "weather", run, "Rain.", true))
                val finish = if (provisional) ContractCodec.decodeEvent(
                    """{"type":"turn.completed","seq":202,"bot":"otto","data":{"turn_id":"$run",
                        "client_message_id":"$owner","outcome":"success","outcome_confirmed":false}}"""
                ) else ConversationEvent.TurnCompleted(202, "otto", run, if (failed) "failure" else "success",
                    clientMessageId = owner, verifiedResultSeq = if (failed) null else 201L)
                backend.publish(finish)
                assertTrue("completion processed", finished.await(3, TimeUnit.SECONDS))
                if (!atWorker) {
                    assertEquals(answer.utteranceId, voice.playingId)
                    voice.finish(answer.utteranceId)
                }
                proceed.countDown()
                call.waitFor("Rose finished") { state.value.phase == CallPhase.Listening }
                if (atWorker) call.waitFor("track released") { shadowOf(audio).lastAbandonedAudioFocusRequest != null }
                player.awaitIdle(4_000)
                val settled = !unrelated && !failed
                assertEquals("warning starts", if (settled) 0 else 1, player.started.get())
                val notice = if (settled) "Reply arrived late. Check before repeating." else DirectNotice.Unconfirmed.label
                assertEquals(mapOf(client to notice), state.value.directNotices.mapValues { it.value.label })
                assertEquals(notice, state.value.noticeFor(state.value.lines.first()))
                assertEquals(listOf("Noon."), voice.said.map { it.text })
                assertEquals(listOf("otto", "rose"), backend.voiceTurns.map { it.first })
                assertTrue(backend.turnStops.isEmpty())
            } finally {
                proceed.countDown()
                player.close()
            }
        }
    }

    @Test fun aMatchingFinishAtTheEndOfStopHoldSuppressesTheParkedWarning() = parkedWarning(success = true)

    @Test fun aFailedFinishAtTheEndOfStopHoldStillWarnsOnce() = parkedWarning(success = false)

    private fun parkedWarning(success: Boolean) {
        CallRuntimeHarness().use { call ->
            val backend = call.backend
            val applied = CountDownLatch(1)
            val gateway = object : Backend by backend {
                override fun events(botId: String, after: StreamCursor?) = flow<ConversationEvent> {
                    backend.events(botId, after).collect { event ->
                        if (event.seq == 202L) {
                            // These stale callbacks bracket the finish on the serial call queue.
                            // No tick or final text should reopen the window before this finish.
                            call.voice.heard.onInterrupted("stale") {
                                ShadowSystemClock.advanceBy(Duration.ofMillis(10_000)) // StopHold.HOLD_MS
                                false
                            }
                            emit(event)
                            call.voice.heard.onInterrupted("stale") { applied.countDown(); false }
                        } else emit(event)
                    }
                }
            }
            RadioSettings.of(call.app).setCuesEnabled(true)
            val state = call.start(gateway = gateway).state
            val voice = call.voice
            val player = voice.cues
            val built = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            try {
                player.hold() // Exclude acknowledgements.
                voice.holdPlayback = true
                call.says("what is the forecast")
                call.waitFor("forecast sent") { backend.voiceTurns.size == 1 }
                val client = backend.voiceTurns.single().third
                ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS - 5_000))
                call.says("what time is it")
                call.waitFor("clock sent") { backend.voiceTurns.size == 2 }
                val clock = backend.voiceTurns.last().third
                backend.turnStarted("otto", "clock", clock)
                player.beforePlayback = { built.countDown(); proceed.await(8, TimeUnit.SECONDS) }
                player.release()
                ShadowSystemClock.advanceBy(Duration.ofMillis(5_000))
                assertTrue("warning built at a quiet break", built.await(3, TimeUnit.SECONDS))
                assertEquals(DirectNotice.Unconfirmed, state.value.directNotices[client])
                // Same-bot overlap needs both run owners before either reply can play.
                // The late start alone leaves the timed-out request unconfirmed.
                backend.turnStarted("otto", "forecast", client)
                backend.botSays("otto", "time", "Noon.", turnId = "clock")
                backend.turnCompleted("otto", "clock")
                val answer = call.saidLine("Noon.")
                call.waitFor("clock playing") { voice.playingId == answer.utteranceId && state.value.phase == CallPhase.Speaking }
                assertEquals(clock, state.value.lines.single { it.text == "Noon." }.turnId)
                assertEquals(mapOf(client to DirectNotice.Unconfirmed), state.value.directNotices)
                assertNull(shadowOf(audio).lastAbandonedAudioFocusRequest)
                proceed.countDown()
                call.waitFor("first track released") { shadowOf(audio).lastAbandonedAudioFocusRequest != null }
                player.awaitIdle(4_000)
                assertEquals(0, player.started.get())
                call.says("stop")
                call.waitFor("clock stopped") { voice.playingId == null && state.value.phase == CallPhase.Listening }
                backend.publish(ConversationEvent.BotText(201, "otto", "weather", "forecast", "Rain.", true))
                call.justAfterALockTick()
                assertEquals(0, player.started.get())
                // If the window reopens before the row changes, let the worker take the lock
                // first. A runtime holding that lock across both operations already excludes it.
                voice.beforeCueAccess = { if (!Thread.holdsLock(player)) player.awaitIdle(4_000) }
                backend.publish(ConversationEvent.TurnCompleted(202, "otto", "forecast", if (success) "success" else "failure",
                    clientMessageId = client, verifiedResultSeq = if (success) 201L else null))
                assertTrue("finish applied", applied.await(6, TimeUnit.SECONDS))
                player.awaitIdle(4_000)
                val notice = if (success) DirectNotice.LateReply else DirectNotice.Unconfirmed
                assertEquals(notice.label, state.value.noticeFor(state.value.lines.first()))
                assertEquals("parked warning starts", if (success) 0 else 1, player.started.get())
                assertEquals(listOf("Noon."), voice.said.map { it.text })
                assertEquals(2, backend.voiceTurns.size)
                assertTrue(backend.turnStops.isEmpty())
            } finally {
                voice.beforeCueAccess = null
                proceed.countDown()
                player.close()
            }
        }
    }

    private fun CallRuntimeHarness.cacheNoSignal(): String {
        val radio = RadioSettings.of(app)
        radio.setCuesEnabled(true)
        val key = CueCatalog.key(Cue.NoSignal)
        val spec = CueCatalog.Spec(key, Cue.NoSignal.phrase())
        // Use the normal cache loader, including any refresh after a bot switch.
        CueLibrary.cache(app).file(spec, CueLibrary.ENGINE, radio.cueVoice.value).apply {
            checkNotNull(parentFile).mkdirs()
            writeBytes(Wav.encode(Clip(48_000, ShortArray(4_800) { (if (it % 96 < 48) 800 else -800).toShort() })))
        }
        return key
    }

    @Test fun aRefusedSavedCorrectionPlaysNoSignalOnceOnTheLockedCall() {
        CallRuntimeHarness().use { call ->
            val key = call.cacheNoSignal()
            val attempts = AtomicInteger()
            val admitted = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, String>>()
            val gateway = object : Backend by call.backend {
                override suspend fun sendCorrection(
                    botId: String, transcript: String, clientMessageId: String, admit: suspend () -> Boolean,
                ): SendReceipt? {
                    attempts.incrementAndGet()
                    if (!admit()) return null
                    admitted += Triple(botId, transcript, clientMessageId)
                    throw BackendException.Http(413, "refused")
                }
            }
            call.locked.set(true)
            val state = call.start(gateway = gateway, ownVoice = TaggedPrinter.profile).state
            val player = call.voice.cues
            val original = "Otto, check the morning pickup"
            val change = "Otto, actually check the evening pickup instead"
            val confirm = "Otto, I checked, use my correction"
            try {
                call.waitFor("signal clip loaded") { player.has(key) }
                call.says(original, OwnVoice.Burooj)
                call.waitFor("original delivered") { call.backend.voiceTurns.size == 1 }
                call.backend.turnStarted("otto", "pickup", call.backend.voiceTurns.single().third)
                call.justAfterALockTick()
                call.says(change, OwnVoice.Burooj)
                call.waitFor("stop requested") { call.backend.turnStops.isNotEmpty() }
                call.backend.turnCompleted("otto", "pickup", outcome = "cancelled")
                call.waitFor("correction offer heard") {
                    state.value.lines.any { "use my correction" in it.text } && state.value.phase == CallPhase.Listening
                }
                val labels = java.util.concurrent.CopyOnWriteArrayList<String>()
                player.onSounding = { on, label -> if (on) labels.add(label) }
                call.says(confirm, OwnVoice.Burooj)
                call.waitFor("refusal reported") { state.value.problem?.startsWith("Not sent") == true }
                call.justAfterALockTick()
                player.awaitIdle(4_000)
                assertEquals(1, attempts.get())
                assertEquals(listOf("otto" to change), admitted.map { it.first to it.second })
                assertEquals(listOf(original), call.backend.delivered.map { it.text })
                assertEquals(listOf("otto" to "pickup"), call.backend.turnStops)
                assertEquals(listOf(key), labels.toList())
                assertEquals(1, player.started.get())
                val row = state.value.lines.single { it.text == confirm }
                assertEquals(admitted.single().third, row.directRequestId)
                assertEquals(DirectNotice.NotSent.label, state.value.noticeFor(row))
                assertEquals(mapOf(admitted.single().third to DirectNotice.NotSent), state.value.directNotices)
            } finally {
                player.close()
            }
        }
    }

    @Test fun aRefusedRequestWaitsForQuietAfterNoSignalReachesTheWorker() {
        val backend = FakeBackend(
            """{"contract":"v0","bots":[{"id":"otto","name":"Otto"},{"id":"rose","name":"Rose"}]}""",
            null, stayOpen = true,
        )
        val attempts = AtomicInteger()
        val refuse = CountDownLatch(1)
        val gateway = object : Backend by backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                if (botId != "otto") return backend.sendVoiceTurn(botId, transcript, clientMessageId)
                attempts.incrementAndGet()
                check(refuse.await(15, TimeUnit.SECONDS))
                throw BackendException.Http(413, "refused")
            }
        }
        CallRuntimeHarness(backend = backend).use { call ->
            val key = call.cacheNoSignal()
            val origin = SystemClock.elapsedRealtime()
            val state = call.start(gateway = gateway).state
            val voice = call.voice
            val player = voice.cues
            val built = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val labels = java.util.concurrent.CopyOnWriteArrayList<String>()
            try {
                voice.holdPlayback = true
                call.waitFor("roster and signal clip") { "rose" in state.value.botNames && player.has(key) }
                call.says("Otto, what is the forecast")
                call.waitFor("Otto's POST") { attempts.get() == 1 }
                val original = state.value.lines.first()
                call.says("Rose, what time is it")
                call.waitFor("Rose's POST") { backend.voiceTurns.size == 1 }
                backend.turnStarted("rose", "clock", backend.voiceTurns.single().third)
                backend.botSays("rose", "time", "Noon.", turnId = "clock")
                backend.turnCompleted("rose", "clock")
                val answer = call.saidLine("Noon.")
                call.waitFor("Rose playing") { voice.playingId == answer.utteranceId && state.value.phase == CallPhase.Speaking }
                player.onSounding = { on, label -> if (on) labels.add(label) }
                player.beforePlayback = { built.countDown(); proceed.await(5, TimeUnit.SECONDS) }
                refuse.countDown()
                call.waitFor("Otto refused before starting") { state.value.noticeFor(original) == DirectNotice.NotSent.label }
                assertEquals(1L, built.count)
                voice.finish(answer.utteranceId)
                assertTrue("deferred refusal reached the worker", built.await(3, TimeUnit.SECONDS))
                val at = SystemClock.elapsedRealtime() - origin
                voice.heard.onSpeechStarted(at)
                assertNull(shadowOf(audio).lastAbandonedAudioFocusRequest)
                proceed.countDown()
                call.waitFor("first track released") { shadowOf(audio).lastAbandonedAudioFocusRequest != null }
                player.awaitIdle(4_000)
                assertEquals("No signal played over the caller", 0, player.started.get())
                ShadowSystemClock.advanceBy(Duration.ofMillis(600))
                voice.heard.onSegment(at, at + 500, "")
                voice.heard.onTurnModel(at + 500, 0.99f)
                call.waitFor("refusal after quiet") { player.started.get() > 0 }
                player.awaitIdle(4_000)
                assertEquals(listOf(key), labels.toList())
                assertEquals(1, player.started.get())
                assertEquals(DirectNotice.NotSent.label, state.value.noticeFor(original))
                assertEquals(1, attempts.get())
                assertEquals(listOf("rose"), backend.voiceTurns.map { it.first })
            } finally {
                refuse.countDown()
                proceed.countDown()
                player.close()
            }
        }
    }

    @Test fun aConnectionLossStillPlaysNoSignalWithTheDeliveryWindowClosed() {
        assumeTrue(BuildConfig.DEBUG)
        CallRuntimeHarness().use { call ->
            val key = call.cacheNoSignal()
            val runtime = call.start()
            val player = call.voice.cues
            try {
                call.waitFor("signal clip loaded") { player.has(key) }
                ShadowSystemClock.advanceBy(Duration.ofMillis(1_000))
                call.voice.heard.onSpeechStarted(1_000)
                // The debug script runs the real Connectivity(online = false) rule. No request owns it.
                runtime.fireDebugCue("no_signal", CallBot("rose", "Rose"), System.nanoTime())
                call.waitFor("connection cue during the stretch") { player.started.get() > 0 }
                player.awaitIdle(4_000)
                assertEquals(1, player.started.get())
                assertTrue(runtime.state.value.directNotices.isEmpty())
                assertTrue(call.backend.voiceTurns.isEmpty())
            } finally {
                player.close()
            }
        }
    }

    @Test
    fun aLateRefusalRetractsTheWarningWhileAnotherAnswerPlays() = lateReceipt(413, atWorker = false)

    @Test
    fun aLateRefusalRetractsTheWarningBeforeItsFirstWrite() = lateReceipt(413, atWorker = true)

    @Test
    fun aLateMissingReceiptStillWarnsOnce() = lateReceipt(503, atWorker = true)

    private fun lateReceipt(status: Int, atWorker: Boolean) {
        // Separate streams let Otto answer without a start for Rose's outstanding POST.
        val backend = FakeBackend(
            """{"contract":"v0","bots":[{"id":"otto","name":"Otto"},{"id":"rose","name":"Rose"}]}""",
            null, stayOpen = true,
        )
        val posts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val receipt = CountDownLatch(1)
        val slow = object : Backend by backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                posts.add(botId)
                if (botId != "rose") return backend.sendVoiceTurn(botId, transcript, clientMessageId)
                check(receipt.await(15, TimeUnit.SECONDS))
                throw BackendException.Http(status, "late response")
            }
        }
        CallRuntimeHarness(backend = backend).use { call ->
            RadioSettings.of(call.app).setCuesEnabled(true)
            val state = call.start(gateway = slow).state
            val voice = call.voice
            val player = voice.cues
            val ready = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            try {
                player.hold()
                voice.holdPlayback = true
                call.waitFor("both bots in the roster") { "rose" in state.value.botNames }
                call.says("Rose, what is the forecast")
                call.waitFor("Rose's POST") { "rose" in posts }
                val original = state.value.lines.first()
                ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS - 5_000))
                call.says("Otto, what time is it")
                call.waitFor("Otto's POST") { backend.voiceTurns.isNotEmpty() }
                backend.turnStarted("otto", "clock", backend.voiceTurns.single().third)
                backend.botSays("otto", "time", "Noon.", turnId = "clock")
                backend.turnCompleted("otto", "clock")
                val answer = call.saidLine("Noon.")
                call.waitFor("answer playing") { voice.playingId == answer.utteranceId }
                assertNull(state.value.noticeFor(original))
                player.beforePlayback = { ready.countDown(); proceed.await(5, TimeUnit.SECONDS) }
                player.release()
                ShadowSystemClock.advanceBy(Duration.ofMillis(5_000))
                call.waitFor("Rose missed the start deadline") {
                    state.value.noticeFor(original) == DirectNotice.Unconfirmed.label
                }
                assertEquals(CallPhase.Speaking, state.value.phase)
                assertEquals("warning is deferred", 1L, ready.count)
                if (atWorker) {
                    voice.finish(answer.utteranceId)
                    assertTrue("warning reached the worker", ready.await(3, TimeUnit.SECONDS))
                }
                receipt.countDown()
                val notice = if (status == 413) DirectNotice.NotSent else DirectNotice.ReceiptMissing
                call.waitFor("late HTTP result on Rose's row") { state.value.noticeFor(original) == notice.label }
                if (!atWorker) voice.finish(answer.utteranceId)
                proceed.countDown()
                call.waitFor("the reply ended") { state.value.phase == CallPhase.Listening }
                if (atWorker) call.waitFor("track released") { shadowOf(audio).lastAbandonedAudioFocusRequest != null }
                player.awaitIdle(4_000)
                assertEquals(if (status == 413) 0 else 1, player.started.get())
                assertEquals(notice.label, state.value.noticeFor(state.value.lines.first()))
                assertEquals(listOf("Noon."), voice.said.map { it.text })
                assertEquals(listOf("rose", "otto"), posts.toList())
            } finally {
                receipt.countDown()
                proceed.countDown()
                player.close()
            }
        }
    }

    @Test
    fun muteBeforeTheFirstWriteRevokesBothTakenAndQueuedTonesEvenWithoutACollector() {
        val radio = RadioSettings.create(RuntimeEnvironment.getApplication()
            .getSharedPreferences("tone_switch", Context.MODE_PRIVATE))
        radio.setCuesEnabled(true)
        val ready = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val tracks = java.util.concurrent.CopyOnWriteArrayList<PcmTrack>()
        val player = CuePlayer(audio, { true }) { c ->
            realTrack(c).also { tracks.add(Shadow.extract<PcmTrack>(it)) }
        }
        val key = CueCatalog.key(Cue.DeliveryUncertain)
        val labels = java.util.concurrent.CopyOnWriteArrayList<String>()
        player.onSounding = { on, label -> if (on) labels.add(label) }
        player.beforePlayback = { ready.countDown(); proceed.await(5, TimeUnit.SECONDS) }
        try {
            val permit = checkNotNull(radio.cuePermit())
            player.play(key, "taken", System.nanoTime(), permit)
            assertTrue("track built", ready.await(3, TimeUnit.SECONDS))
            player.play(key, "waiting", System.nanoTime(), permit)
            radio.setCuesEnabled(false)
            assertNull(radio.cuePermit())
            radio.setCuesEnabled(true)
            player.play(key, "new", System.nanoTime(), checkNotNull(radio.cuePermit()))
            proceed.countDown()
            player.awaitIdle(4_000)
            assertEquals(listOf(0, 1), tracks.map { it.writes.get() })
            assertEquals(listOf("new"), labels.toList())
            assertEquals(1, player.started.get())
        } finally {
            proceed.countDown()
            player.close()
        }
    }

    @Test
    fun `the warning reaches the call queue before Talk can capture the first audible sample`() {
        val engine = CallEngine("call-1")
        val initial = listOf(
            CallEvent.CallStarted(0, CallBot("otto", "Otto"), CallMode.Direct),
            CallEvent.TalkPressed(1_000),
            CallEvent.SpeechSegment(1_900, 1_100, 1_800, "set a timer"),
            CallEvent.TalkReleased(2_000),
            CallEvent.EndOfTurn(2_250),
        ).flatMap(engine::handle)
        val cue = engine.handle(CallEvent.Tick(22_250)).filterIsInstance<CallAction.PlayCue>().single()
        assertEquals(Cue.DeliveryUncertain, cue.cue)
        // Delay the worker at the first instant when both play and write have happened.
        // Queue the entire Talk turn before letting it make any further reports.
        val events = java.util.concurrent.CopyOnWriteArrayList<CallEvent>()
        val player = CuePlayer(audio, { false }) { c ->
            realTrack(c).also {
                Shadow.extract<PcmTrack>(it).onAudible = {
                    events += CallEvent.TalkPressed(22_350)
                    events += CallEvent.SpeechSegment(22_800, 22_400, 22_750, cue.cue.phrase())
                    events += CallEvent.TalkReleased(22_850)
                    events += CallEvent.EndOfTurn(23_100)
                }
            }
        }
        try {
            val key = CueCatalog.key(cue.cue)
            player.onSounding = { on, _ -> events += CallEvent.CueSounding(if (on) 22_300 else 23_110, on, cue.cue.phrase(), tone = true) }
            player.play(key, key, System.nanoTime())
            player.awaitIdle(3_000)
            assertEquals(1, events.count { it is CallEvent.SpeechSegment })
            val all = initial + events.flatMap(engine::handle)
            assertEquals(listOf("set a timer"), all.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text })
            assertTrue(events.first() is CallEvent.CueSounding)
        } finally {
            player.close()
        }
    }

    @Test
    fun `a cue reports when it starts to sound and when it stops`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.onSounding = { on, _ -> seen += on }
        player.setClips(mapOf("done" to clip))

        player.play("done", "cue", System.nanoTime())
        player.awaitIdle(3_000)

        assertEquals(listOf(true, false), seen.toList())
        player.close()
    }

    @Test
    fun `a cue that fails before it sounds reports nothing`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val player = CuePlayer(audio, { false }) { error("no audio output") }
        player.onSounding = { on, _ -> seen += on }
        player.setClips(mapOf("done" to clip))

        player.play("done", "cue", System.nanoTime())
        player.awaitIdle(2_000)

        assertEquals(emptyList<Boolean>(), seen.toList())
        player.close()
    }

    @Test
    fun `a cue cut short still reports that it stopped`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val long = Clip(48_000, ShortArray(48_000 * 3))
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.onSounding = { on, _ -> seen += on }
        player.setClips(mapOf("long" to long))

        player.play("long", "cue", System.nanoTime())
        val until = System.nanoTime() + 3_000_000_000L
        while (player.started.get() == 0 && System.nanoTime() < until) Thread.sleep(5)
        player.stop()
        player.awaitIdle(3_000)

        assertEquals(listOf(true, false), seen.toList())
        player.close()
    }

    @Test
    fun `while held no cue plays and none asks for audio focus, and releasing lets them play again`() {
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.setClips(mapOf("done" to clip))

        player.hold()
        player.play("done", "held", System.nanoTime())
        player.awaitIdle(2_000)
        assertEquals("nothing played over the interruption", 0, player.started.get())
        assertNull("no focus was asked for", shadowOf(audio).lastAudioFocusRequest)

        player.release()
        player.play("done", "released", System.nanoTime())
        player.awaitIdle(3_000)
        assertEquals(1, player.started.get())
        player.close()
    }

    @Test
    fun `holding cuts a cue that is sounding`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val long = Clip(48_000, ShortArray(48_000 * 3))
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.onSounding = { on, _ -> seen += on }
        player.setClips(mapOf("long" to long))

        player.play("long", "cue", System.nanoTime())
        val until = System.nanoTime() + 3_000_000_000L
        while (player.started.get() == 0 && System.nanoTime() < until) Thread.sleep(5)
        player.hold()
        player.awaitIdle(3_000)

        assertEquals(listOf(true, false), seen.toList())
        player.close()
    }

    @Test
    fun `the report names the cue that sounds`() {
        val labels = java.util.Collections.synchronizedList(mutableListOf<String>())
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.onSounding = { _, label -> labels += label }
        player.setClips(mapOf("done" to clip))

        player.play("done", "done", System.nanoTime())
        player.awaitIdle(3_000)

        assertEquals(listOf("done", "done"), labels.toList())
        player.close()
    }

    // The worker has taken a request when an interruption lands: that cue must not play, over a phone
    // call or anything else (Opus 4, Hydrogen H1 on a0b8a54).
    @Test
    fun `a cue the worker has already taken does not play once an interruption holds the player`() {
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.setClips(mapOf("done" to clip))
        player.afterTake = { player.hold() }

        player.play("done", "taken", System.nanoTime())
        player.awaitIdle(2_000)

        assertEquals(0, player.started.get())
        assertNull("no focus was asked for", shadowOf(audio).lastAudioFocusRequest)
        player.close()
    }

    @Test
    fun `a cue the worker has already taken does not play once the player is stopped`() {
        val player = CuePlayer(audio, { false }) { c -> realTrack(c) }
        player.setClips(mapOf("done" to clip))
        player.afterTake = { player.stop() }

        player.play("done", "taken", System.nanoTime())
        player.awaitIdle(2_000)

        assertEquals(0, player.started.get())
        player.close()
    }
}
