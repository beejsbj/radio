package dev.burooj.cockpitradio.calling

import android.app.Application
import android.media.AudioManager
import android.os.SystemClock
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.feel.ModeChoice
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.cues.CuePlayer
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.CallVoice
import dev.burooj.cockpitradio.voice.CapturePermit
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import dev.burooj.cockpitradio.voice.SpeechTuning
import dev.burooj.cockpitradio.voice.SpokenTiming
import dev.burooj.cockpitradio.voice.VoiceFront
import kotlinx.coroutines.flow.MutableSharedFlow
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A whole [CallRuntime] in a Robolectric test, with no native speech library and no phone (T-345; T-354 reuses it).
 * - The gateway is a [FakeBackend], with one bot, [bot].
 * - The audio front is a [FakeCallVoice]: its models are ready at once, and what the call says is recorded, never
 *   rendered.
 * - The phone's lock is a switch, [locked].
 * The test speaks for the microphone with [says], through the runtime's own listener, and reads what the call said
 * from [voice]. The test class must run with `RobolectricTestRunner`; [close] it after each test.
 */
class CallRuntimeHarness(
    val bot: CallBot = CallBot("otto", "Otto", voice = ""),
    val backend: FakeBackend = FakeBackend("""{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}""", null, stayOpen = true),
) : AutoCloseable {
    val app = RuntimeEnvironment.getApplication() as Application

    /** Whether the phone is locked or its screen dark, as the runtime's `lockedNow` reads it. */
    val locked = AtomicBoolean(false)

    /** How many times the runtime has read [locked]: on regular and scheduled ticks, and at each spoken answer. */
    val lockChecks = AtomicInteger()

    lateinit var voice: FakeCallVoice
        private set
    lateinit var runtime: CallRuntime
        private set

    /** Starts a call to [bot] (hands-free by default) and waits until it is up and listening. */
    fun start(
        settings: CallSettings = CallSettings(handsFree = true),
        startedLocked: Boolean = locked.get(),
        judge: Judge = FallbackJudge(chain = null),
        gateway: Backend = backend,
        ownVoice: OwnVoiceProfile? = null,
        live: ((LiveCredential, LiveSession.Listener) -> LiveSession)? = null,
        waitForTick: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        telecomOwnsAudio: () -> Boolean = { false },
    ): CallRuntime {
        runtime = CallRuntime(
            app, gateway, bot, onEnded = {},
            modeChoice = if (live == null) ModeChoice.Direct else ModeChoice.Live,
            liveSessions = { credential, listener -> checkNotNull(live)(credential, listener) },
            settings = settings,
            judge = judge,
            waitForTick = waitForTick,
            telecomOwnsAudio = telecomOwnsAudio,
            ownVoice = ownVoice,
            startedLocked = startedLocked,
            lockedNow = { lockChecks.incrementAndGet(); locked.get() },
            voiceFront = { listener -> FakeCallVoice(listener, app.getSystemService(AudioManager::class.java)).also { voice = it } },
        )
        runtime.start()
        // Hands-free waits in Listening with the microphone's gate open; push-to-talk waits in Ready.
        waitFor("the call is up") {
            val phase = runtime.state.value.phase
            if (settings.handsFree) phase == CallPhase.Listening && voice.isListening else phase == CallPhase.Ready
        }
        // The bot's stream is open, so what the test publishes next reaches the call live rather than by replay.
        // shortcut: a 200 ms pause covers FakeBackend.events' gap between its replay and its live feed, where an event
        // published in that instant is lost; close the gap in FakeBackend if a harness test ever flakes on it.
        waitFor("the bot's stream is open") { backend.streamRequests.toList().isNotEmpty() }
        Thread.sleep(200)
        return runtime
    }

    /** Waits for another lock check on the call queue. */
    fun justAfterALockTick() {
        val seen = lockChecks.get()
        waitFor("the lock ticker runs", timeoutMs = 3_000) { lockChecks.get() > seen }
    }

    /** Burooj says [text] after a second's pause, as the microphone and the turn model report it. */
    fun says(text: String, ownVoice: OwnVoice = OwnVoice.Unchecked) {
        advance(1_000)
        val from = elapsed()
        voice.heard.onSpeechStarted(from)
        advance(600)
        if (ownVoice == OwnVoice.Unchecked) voice.heard.onSegment(from, from + 500, text)
        else voice.heard.onSegment(from, from + 500, text, ownVoice)
        voice.heard.onTurnModel(from + 500, 0.99f)
    }

    /** The first line the call said that starts with [prefix], once it has said one. */
    fun saidLine(prefix: String): FakeCallVoice.Said {
        waitFor("the call says \"$prefix…\"") { voice.said.any { it.text.startsWith(prefix) } }
        return voice.said.first { it.text.startsWith(prefix) }
    }

    fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                val said = if (::voice.isInitialized) voice.said.map { it.text } else emptyList()
                val call = if (::runtime.isInitialized) runtime.state.value.let { "${it.phase}, ${it.problem}" } else "not made"
                throw AssertionError("timed out: $what (said: $said; call: $call)")
            }
            Thread.sleep(20)
        }
    }

    private val startElapsed = SystemClock.elapsedRealtime()
    private fun elapsed(): Long = SystemClock.elapsedRealtime() - startElapsed
    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    override fun close() {
        try {
            if (::runtime.isInitialized) runtime.end()
            if (::voice.isInitialized) voice.close()
        } finally {
            // CallRuntime binds the process store to this test's Robolectric application.
            // The next test needs the preferences of its own application.
            RadioSettings.forgetForTest()
        }
    }
}

/**
 * The audio front of a [CallRuntimeHarness] call. Its models are ready as soon as they are asked for. Each line it
 * is asked to speak is recorded in [said], with how it was asked, and plays out at once (started, then finished), in
 * order, on a thread of its own as the real front's player does. With [holdPlayback], a line starts but never
 * finishes until [stopPlayback] or [finish].
 */
class FakeCallVoice(
    /** The runtime's own listener: the test speaks through it, as the microphone would. */
    val heard: VoiceFront.Listener,
    audio: AudioManager,
) : CallVoice {
    data class Said(
        val utteranceId: String, val text: String, val voice: String, val cutIfDucked: Boolean, val verifiedResult: Boolean,
    )

    val said = CopyOnWriteArrayList<Said>()
    val startedIds = CopyOnWriteArrayList<String>()
    @Volatile var beforeFirstFrame: (() -> Unit)? = null
    @Volatile var holdPlayback = false
    @Volatile private var playing: String? = null
    val playingId: String? get() = playing
    @Volatile private var gateOpen = false
    private val player = Executors.newSingleThreadExecutor()

    /** A test can give the audio worker its turn before the runtime next takes the player lock. */
    @Volatile var beforeCueAccess: (() -> Unit)? = null
    override val cues: CuePlayer = CuePlayer(audio, busyElsewhere = { false })
        get() { beforeCueAccess?.invoke(); return field }
    override var tuning = SpeechTuning()
    override val spoken = MutableSharedFlow<SpokenTiming>(extraBufferCapacity = 16)
    override val isListening: Boolean get() = gateOpen

    override suspend fun prepare() = heard.onReady()
    override fun openGate(permit: CapturePermit): Boolean = permit.start { gateOpen = true }
    override fun closeGate(dropTurn: Boolean) { gateOpen = false }
    override fun turnEnded(at: Long, text: String) {}

    override fun speak(
        utteranceId: String, text: String, voice: String, cutIfDucked: Boolean, verifiedResult: Boolean,
        beginPlayback: () -> Boolean,
    ) {
        said += Said(utteranceId, text, voice, cutIfDucked, verifiedResult)
        player.execute {
            beforeFirstFrame?.invoke()
            if (!beginPlayback()) return@execute
            startedIds.add(utteranceId)
            playing = utteranceId
            heard.onPlayback(utteranceId, started = true, finished = false)
            if (!holdPlayback) finish(utteranceId)
        }
    }

    /** The line [utteranceId] has played out whole. */
    fun finish(utteranceId: String) {
        if (playing == utteranceId) playing = null
        heard.onPlayback(utteranceId, started = false, finished = true)
    }

    /** How many times the call turned a reply down ([duck]) and back up ([unduck]). */
    val ducks = java.util.concurrent.atomic.AtomicInteger()
    val unducks = java.util.concurrent.atomic.AtomicInteger()
    override fun duck() { ducks.incrementAndGet() }
    override fun unduck() { unducks.incrementAndGet() }

    override fun stopPlayback() {
        val id = playing ?: return
        playing = null
        player.execute { heard.onPlayback(id, started = false, finished = false) }
    }

    override fun close() {
        gateOpen = false
        player.shutdownNow()
    }
}
