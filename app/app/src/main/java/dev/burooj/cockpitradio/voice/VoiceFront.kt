package dev.burooj.cockpitradio.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import audio.soniqo.speech.PipelineMode
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import audio.soniqo.speech.SpeechSynthesisResult
import audio.soniqo.speech.SpeechSynthesizerConfig
import java.io.ByteArrayOutputStream
import dev.burooj.cockpitradio.cues.CuePlayer
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.call.Keyword
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.Stalls
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * The audio front (spec: Audio front), on soniqo's speech SDK: Silero VAD and Parakeet-EOU recognise
 * speech, and [engine] (Kokoro or Supertonic) speaks.
 *
 * - The microphone runs only while the gate is open, on the voice-communication source with the
 *   platform's echo canceller and noise suppressor. Debug proofs may pass an [input] to use instead.
 * - Push-to-talk (T-211): when the gate shuts, the front flushes the recogniser, waits for the last
 *   transcript, and then reports [Listener.onSegment] for each recognised stretch and always
 *   [Listener.onEndOfTurn], even when something failed, so the call never waits for a turn that
 *   can't come.
 * - Hands-free (T-213, [handsFree]): the front reports each stretch of speech as it starts and
 *   ends, the turn model's verdict on each pause ([TurnModel], Smart Turn v3.2), and the command
 *   phrases the keyword spotter hears ([CommandSpotter]). It never decides when a turn ends; the
 *   call engine does, and tells the front through [turnEnded].
 * - Every [speak] ends in exactly one [Listener.onPlayback] with started = false.
 * - Losing audio focus, or a phone call starting, stops playback and reports
 *   [Listener.onInterrupted], so the runtime can shut the gate.
 * - Own voice (T-216, [ownVoice]): with Burooj's voice print, a hands-free front keeps each stretch's
 *   audio in memory ([StretchAudio]), checks it against the print once it is transcribed
 *   ([OwnVoiceCheck]), and reports the answer with the segment. The check runs on the turn model's
 *   thread, before the turn model, so segments still arrive in order. If the voice model won't
 *   load, every stretch is reported unjudged, which the gate treats as someone else's: it fails closed.
 * - Hermes's cues play through [cues], on the same audio path, ahead of anything the speech engine
 *   could say: they start from memory, need no models, and a reply waits for the one playing.
 * - Audio lives only in memory on its way through. Nothing is written anywhere.
 *
 * Threading: the public methods are called from the call runtime's one serial queue. The native
 * pipeline is shared with background jobs (the microphone loop, the flush after the gate shuts,
 * synthesis). Ordinary calls into it go through [withPipeline] under a read lock. Dropping an
 * unfinished turn and freeing the pipeline take the write lock, once those calls have returned.
 * The turn model and the keyword spotter, native too, live under the same lock.
 *
 * Times passed to the listener come from [clock], the call's own elapsed-time clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceFront(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val listener: Listener,
    private val handsFree: Boolean = false,
    private val input: AudioInput? = null,
    private val engine: VoiceEngine = VoiceEngine.Default,
    /** Makes the native pipeline from its config; tests pass a stand-in that doesn't load the native library. */
    private val buildPipeline: (SpeechConfig) -> SpeechPipeline = { SpeechPipeline(it) },
    /** Where the speech models come from; tests pass a store with a stand-in platform. */
    private val models: SpeechModelStore = SpeechModels.store,
    /** Makes the track a reply plays on, given its sample rate; null for the real one. Tests slow it down. */
    private val trackFactory: ((sampleRate: Int) -> AudioTrack)? = null,
    /** Called on a reply's own thread just before it asks for audio focus; tests hold a reply here. */
    private val beforeFocus: (utteranceId: String) -> Unit = {},
    /** How replies play: media by default; a call's play as voice communication, to follow its route (T-273). */
    private val playback: AudioAttributes = PLAYBACK,
    /** Whether the call itself has the audio, when Telecom holds focus for it (T-277). Null: ask Android for focus. */
    private val callFocus: () -> Boolean? = { null },
    /** Burooj's voice print, when he has enrolled (T-216): a hands-free front checks every stretch against it. */
    private val ownVoice: OwnVoiceProfile? = null,
    /** Loads the voice printer; tests pass a stand-in. */
    private val loadPrinter: () -> VoicePrinter = { SpeakerPrint.load(context) },
    /** CallAudio already watches both edges for a call. Keep this fallback for other users. */
    private val watchPhoneCalls: Boolean = true,
    /** Where the microphone and the pipeline are freed after they stop; tests pass one they can wait on. */
    private val cleanup: CoroutineScope = VoiceFront.cleanup,
    /** What plays silence before a reply's first audio ([OutputPrimer]); tests pass a stand-in. */
    private val openPrimer: () -> AutoCloseable = { OutputPrimer(playback) },
) : CallVoice {
    enum class DownloadDecision { Approved, Declined, Unmetered }

    interface Listener {
        fun onModelsProgress(percent: Int)
        /** The models must be fetched on a metered network: [bytes] is roughly how much. True to go ahead. */
        suspend fun onDownloadNeedsConsent(bytes: Long, mobile: Boolean): Boolean
        /**
         * Calls can wait for an unmetered network alongside the prompt. Only a tap grants metered consent.
         * [paused]: a download under way stopped because the network turned metered (T-258).
         */
        suspend fun awaitDownloadDecision(
            consent: SpeechModelStore.Consent, paused: Boolean, awaitUnmetered: suspend () -> Unit,
        ): DownloadDecision {
            val approved = onDownloadNeedsConsent(consent.bytes, consent.mobile)
            return if (approved) DownloadDecision.Approved else DownloadDecision.Declined
        }
        fun onReady()
        fun onSegment(startedAt: Long, endedAt: Long, transcript: String)

        /** Hands-free with a voice print (T-216): a segment, with the own-voice check's answer. */
        fun onSegment(startedAt: Long, endedAt: Long, transcript: String, ownVoice: OwnVoice) =
            onSegment(startedAt, endedAt, transcript)
        fun onEndOfTurn()
        fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean)

        /** A reply stopped ([started] false) with [stalls], how often it ran dry while playing and for how long
         *  (T-310); null when it never played. */
        fun onPlayback(utteranceId: String, started: Boolean, finished: Boolean, stalls: Stalls?) =
            onPlayback(utteranceId, started, finished)
        /** Something outside the call took the audio (a phone call, another app). */
        fun onInterrupted(reason: String)
        /** A stopped microphone may report its error after capture has already been replaced. */
        fun onInterrupted(reason: String, current: () -> Boolean) {
            if (current()) onInterrupted(reason)
        }
        fun onProblem(message: String)

        /** The speech models couldn't be fetched or loaded: the voice won't come up in this call. */
        fun onModelsFailed(message: String) = onProblem(message)

        /** Hands-free: speech began. */
        fun onSpeechStarted(at: Long) = Unit

        /** Hands-free: the turn model's probability that the turn is complete, for the pause that
         *  began at [pausedAt]. */
        fun onTurnModel(pausedAt: Long, probability: Float) = Unit

        /** Hands-free: a command phrase was heard. */
        fun onKeyword(at: Long, keyword: Keyword) = Unit

        /** A cue (T-219) started to sound or stopped. The microphone may hear it, so the engine is told. */
        fun onCueSounding(sounding: Boolean, label: String) = Unit
    }

    // The native pipeline and the lock that guards its lifetime (see the class comment).
    private val native = ReentrantReadWriteLock()
    private var pipeline: SpeechPipeline? = null
    @Volatile private var closing = false

    // Which voices of [engine] are on disk, known once the models are (see [speak]).
    @Volatile private var voices: VoiceChoice? = null

    @Volatile private var record: AudioRecord? = null
    private var effects: List<AudioEffect> = emptyList()
    private var micJob: Job? = null
    private var closeJob: Job? = null
    @Volatile private var gateOpen = false
    private val frames = Any()
    private var frameOwner: Any? = null

    // Hands-free only. The models are guarded by [native], like the pipeline.
    private var turnModel: TurnModel? = null
    // Read by the microphone loop and written by it, by adopt() and by close(): visible across all of them.
    @Volatile private var spotter: CommandSpotter? = null
    private val turnAudio = TurnAudio(TurnModel.WINDOW)
    // Own voice (T-216). The check's printer is native, guarded by [native] like the turn model.
    private val checksVoice = handsFree && ownVoice != null
    // A count of stretches let go, never anything about them (T-283 item 3): how often the pairing slips.
    @androidx.annotation.VisibleForTesting internal val stretch = StretchAudio(onLetGo = { n ->
        Log.i(TAG, "own voice: $n stretch(es) let go without a transcript")
    })
    private var voiceCheck: OwnVoiceCheck? = null
    private var printer: VoicePrinter? = null
    @Volatile private var pausedAt: Long? = null
    // A pause's turn-model question, asked once the recogniser has finished with the stretch.
    @Volatile private var pendingJudgement: Pair<Long, FloatArray>? = null
    private val turnModelThread = Dispatchers.Default.limitedParallelism(1)

    // What the recogniser has produced since the gate last opened.
    private val segments = mutableListOf<Triple<Long, Long, String>>()
    @Volatile private var speechStartedAt: Long? = null
    @Volatile private var lastEngineEventAt = 0L

    @Volatile private var track: AudioTrack? = null
    /** T-217: the reply plays turned down while Burooj's speech over it is decided ([duck]). Each reply starts at full volume. */
    @Volatile private var ducked = false

    /** The reply playing now and its gap counter, so a stop can say what stalls were heard (T-310). */
    @Volatile private var replyGaps: Pair<String, GapCounter>? = null
    private val playingId = AtomicReference<String?>(null)
    private var speakJob: Job? = null
    private val audio = context.getSystemService(AudioManager::class.java)
    // Audio focus: the request each reply made last, and who may give it up (see [requestFocus]).
    private val focusLock = Any()
    private var focus: AudioFocusRequest? = null // guarded by focusLock
    // Held while a reply's start or stop is reported, so the reports of one reply come in order.
    private val playbackLock = Any()
    // The mode listener: registered only while the call is open (see [adopt] and [close]).
    private val modeLock = Any()
    private var modeListening = false // guarded by modeLock

    /** Hermes's cues (T-219). A cue asks for audio focus itself only while no reply holds it. */
    override val cues = CuePlayer(audio, busyElsewhere = { playingId.get() != null }).also { it.onSounding = { on, label -> listener.onCueSounding(on, label) } }

    // The reply's primer (T-231), held here rather than in speakJob so that stopping the reply or
    // ending the call stops it at once, not when native synthesis gets round to returning.
    private val primerLock = Any()
    private var primer: AutoCloseable? = null // guarded by primerLock
    private var primerFor: String? = null // guarded by primerLock

    /** How replies are rendered (T-231). */
    @Volatile override var tuning = SpeechTuning()
    private val threads = SynthesisThreads(context)
    private val _spoken = MutableSharedFlow<SpokenTiming>(extraBufferCapacity = 16)
    /** Each reply's timing, once it has played or stopped. */
    override val spoken: SharedFlow<SpokenTiming> = _spoken.asSharedFlow()

    @Volatile private var phoneCall = false

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        // A phone call ringing or answered. Not MODE_IN_COMMUNICATION: that can follow Radio's own
        // voice-communication capture, and other apps' calls take audio focus anyway.
        if (mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL) {
            phoneCall = true
            interrupt("Paused for a phone call")
        } else if (phoneCall && mode == AudioManager.MODE_NORMAL) {
            // The call is over: the audio is the call's again, so cues may sound (the gate stays shut until Burooj taps).
            phoneCall = false
            cues.release()
        }
    }

    private fun <T> withPipeline(block: (SpeechPipeline) -> T): T? = native.read { pipeline?.let(block) }

    /**
     * Get the models (asking first on a metered network), load them and start the recogniser. If
     * the call ends meanwhile, the download carries on ([SpeechModels]) and nothing is loaded.
     */
    override suspend fun prepare() {
        try {
            var consent = withContext(Dispatchers.IO) { models.consentNeeded(context, engine) }
            var paused = false
            while (true) {
                val decision = consent?.let { ask ->
                    listener.awaitDownloadDecision(ask, paused) { models.awaitUnmetered(context) }
                }
                currentCoroutineContext().ensureActive()
                if (closing || decision == DownloadDecision.Declined) return
                if (decision == DownloadDecision.Approved) models.consentGiven(engine)
                val download = models.fetch(context, engine)
                val progress = scope.launch { models.percent(engine).collect { listener.onModelsProgress(it) } }
                val dir = try {
                    download.await()
                } catch (stopped: DownloadNeedsConsent) {
                    // The network turned metered (T-258). Keep any partial file for the next Range request.
                    consent = stopped.consent
                    paused = true
                    null
                } finally {
                    progress.cancel()
                }
                if (dir != null) {
                    withContext(Dispatchers.Default) { load(dir) }
                    return
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            // Not ours to report (out of memory, a stack overflow, an internal error): the process is
            // in trouble, and says so.
            throw e
        } catch (e: Throwable) {
            // An Error too (an UnsatisfiedLinkError for a native library that isn't there): reported,
            // not left to crash the app (T-259).
            Log.e(TAG, "speech models failed", e)
            listener.onModelsFailed("Speech models failed to load: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Build the pipeline (and, hands-free, the turn model and keyword spotter) from the models in
     * [dir] and [adopt] it. Whatever is built is freed here if the call ends, or anything fails,
     * before it is adopted. Tests call this with a [buildPipeline] of their own.
     */
    internal suspend fun load(dir: String) {
        if (closing) return
        // The constructor can't be interrupted, and withContext throws CancellationException once it
        // returns if the call has ended meanwhile, which would drop the finished pipeline unfreed.
        var built: SpeechPipeline? = null
        try {
            withContext(Dispatchers.IO) {
                // The threads the models start are the ones a reply renders on (T-231).
                val before = SynthesisThreads.threadIds()
                built = buildPipeline(
                    SpeechConfig(
                        modelDir = dir,
                        ttsModel = engine.model,
                        pipelineMode = PipelineMode.TRANSCRIBE_ONLY,
                        enableEnhancer = false,
                        // The call engine ends the turn, not the recogniser: keep decoding across
                        // sentence ends. Push-to-talk splits speech at 0.8 s pauses; hands-free at
                        // short pauses, each of which the turn model then judges.
                        continueAfterEou = true,
                        endOfSpeechSilenceSec = if (handsFree) HANDS_FREE_PAUSE_MS / 1000f else 0.8f,
                        // Hands-free: stream speech-to-text while Burooj speaks, so only the last
                        // half-second is left to transcribe when he pauses. Without it speech-core
                        // transcribes the whole stretch after the pause, about 2 s on the S23+, and
                        // the turn waits for that transcript (docs/proof/T-213, phone run 2).
                        emitPartialTranscriptions = handsFree,
                    ),
                )
                threads.modelThreads = SynthesisThreads.threadIds() - before
            }
        } catch (e: CancellationException) {
            built?.close()
            throw e
        }
        val p = built ?: return
        // Until the pipeline is handed over below, it and the hands-free models are freed here if
        // anything fails, or if the call ends while they load: as above, withContext then throws
        // once the load returns.
        var model: TurnModel? = null
        var commands: CommandSpotter? = null
        var prints: VoicePrinter? = null
        try {
            voices = VoiceChoice(VoiceAssets.availableVoices(engine, File(dir))) { Log.w(TAG, it) }
            // Kept inside the block, so a printer that finishes loading after the call ended is
            // still in hand to free below (PR #45 round 2, Hydrogen 2).
            if (checksVoice) withContext(Dispatchers.IO) { prints = loadVoicePrinter() }
            if (handsFree) withContext(Dispatchers.IO) { loadHandsFree(dir).let { model = it.first; commands = it.second } }
        } catch (e: Throwable) {
            prints?.let { runCatching { it.close() } }
            closeAllFor(e, p, model, commands)
            throw e
        }
        adopt(p, model, commands, prints)
    }

    /**
     * Take [p] (and the hands-free [model] and [commands], if any) as the call's, start it and
     * report ready. False when the call ended first; then they are freed here. Tests call this with
     * their own pipeline.
     */
    internal fun adopt(
        p: SpeechPipeline,
        model: TurnModel? = null,
        commands: CommandSpotter? = null,
        prints: VoicePrinter? = null,
    ): Boolean {
        // close() may have run while the models were being built: then free them here.
        val kept = native.write {
            if (closing) false else true.also {
                pipeline = p; turnModel = model; spotter = commands
                printer = prints
                // Without a printer the check answers "unjudged" to everything: the gate fails closed.
                voiceCheck = ownVoice?.takeIf { handsFree }?.let { OwnVoiceCheck(prints, it) }
            }
        }
        if (!kept) {
            p.close()
            model?.close()
            commands?.close()
            prints?.let { runCatching { it.close() } }
            return false
        }
        scope.launch { collect(p) }
        withPipeline { it.start() }
        // Under the lock close() takes before it removes the listener: registered here, it is removed
        // there; and when close() came first, it is never registered.
        synchronized(modeLock) {
            if (closing) return false
            if (watchPhoneCalls) {
                audio.addOnModeChangedListener(context.mainExecutor, modeListener)
                modeListening = true
            }
        }
        listener.onReady()
        return true
    }

    /** Hands-free: Smart Turn (downloaded with the speech models) and the keyword spotter (pushed
     *  to the phone; see docs/dev.md). Either may be missing: the call still works without it. */
    private fun loadHandsFree(dir: String): Pair<TurnModel?, CommandSpotter?> = loadHandsFreeModels(
        loadTurnModel = { TurnModel(java.io.File(dir, TurnModel.FILE)) },
        loadSpotter = {
            CommandSpotter.load(context.filesDir).also {
                if (it == null) Log.w(TAG, "keyword spotter off: no ${CommandSpotter.DIR} bundle on the phone")
            }
        },
        // Without the turn model, pauses end turns at the engine's limit for an unfinished verdict.
        turnModelFailed = { e ->
            Log.e(TAG, "turn model failed", e)
            listener.onProblem("Turn model failed to load: ${e.message ?: e.javaClass.simpleName}")
        },
        spotterFailed = { e -> Log.e(TAG, "keyword spotter failed", e) },
    )

    /** The own-voice check's printer (T-216), or null, with the problem shown, when it won't load.
     *  Tests call it directly: the rest of [load] needs native libraries. */
    internal fun loadVoicePrinter(): VoicePrinter? = try {
        loadPrinter()
    } catch (e: Exception) {
        Log.e(TAG, "own voice: the voice model failed to load", e)
        listener.onProblem("Your voice check didn't load, so this call sends nothing you say. " +
            "Enrol again on the Feel page, or remove your voice there to talk without it.")
        null
    }

    /** The own-voice check's answer on one stretch's [audio] (T-216). Turn model's thread. */
    private fun checkVoice(audio: FloatArray): OwnVoice {
        val started = clock()
        val result = native.read { voiceCheck?.judge(audio) } ?: OwnVoiceCheck.Result(OwnVoice.Unjudged)
        // The answer and its time; the score only in debug builds, for tuning. Never what was said.
        Log.i(TAG, if (BuildConfig.DEBUG) "own voice ${result.voice} score=${result.score} in ${clock() - started} ms"
            else "own voice ${result.voice} in ${clock() - started} ms")
        return result.voice
    }

    private suspend fun collect(p: SpeechPipeline) {
        p.events.collect { event ->
            when (event) {
                is SpeechEvent.SpeechStarted -> {
                    val now = clock()
                    lastEngineEventAt = now
                    if (speechStartedAt == null) speechStartedAt = now
                    if (checksVoice) stretch.begin(now, heard = gateOpen)
                    if (handsFree && gateOpen) {
                        // Call-clock times, so the proof can set spotter hits against speech.
                        Log.i(TAG, "speech started atMs=$now")
                        listener.onSpeechStarted(now)
                    }
                }
                is SpeechEvent.SpeechEnded -> {
                    val now = clock()
                    lastEngineEventAt = now
                    if (checksVoice) stretch.end(now - HANDS_FREE_PAUSE_MS, (HANDS_FREE_PAUSE_MS * SAMPLE_RATE / 1000).toInt())
                    if (handsFree && gateOpen) pauseHeard(now - HANDS_FREE_PAUSE_MS)
                }
                is SpeechEvent.PartialTranscription -> lastEngineEventAt = clock()
                is SpeechEvent.TranscriptionCompleted -> {
                    val now = clock()
                    lastEngineEventAt = now
                    val text = event.text.trim()
                    if (handsFree) {
                        pausedAt?.let { Log.i(TAG, "segment in %d ms after the pause (stt %.0f ms)".format(now - it, event.sttMs)) }
                        // Every stretch closes with a segment, blank or not, so the engine knows
                        // the speech it heard starting has ended.
                        if (checksVoice) {
                            reportChecked(speechStartedAt ?: now, pausedAt ?: now, text)
                        } else {
                            if (gateOpen) listener.onSegment(speechStartedAt ?: now, pausedAt ?: now, text)
                            pendingJudgement?.let { (at, audio) -> pendingJudgement = null; judge(at, audio) }
                        }
                    } else if (text.isNotEmpty()) {
                        synchronized(segments) { segments += Triple(speechStartedAt ?: now, now, text) }
                    }
                    speechStartedAt = null
                    // This stretch's pause is spent: a later transcript for a stretch still open
                    // mustn't take it as its end (PR #45 round 3, Hydrogen 2).
                    pausedAt = null
                }
                is SpeechEvent.Error -> Log.w(TAG, "pipeline: ${event.message}")
                else -> Unit
            }
        }
    }

    /**
     * Hands-free with a voice print (T-216): check the stretch this transcript is for, then report
     * it, then ask the turn model, all on the turn model's thread so segments keep their order. Each
     * transcript is checked against its own stretch's audio, by its place in line ([StretchAudio]);
     * without that audio it is reported unjudged. So is a stretch with no words, which carries
     * nothing to check.
     */
    private fun reportChecked(from: Long, to: Long, text: String) {
        val now = clock()
        val pairing = stretch.take(now)
        val own = pairing.own
        // How old the stretch this transcript is paired with is: what STALE_MS is checked against (T-283, Recipe 3).
        // A number only, never words.
        Log.i(TAG, if (own != null) "own voice: transcript paired with a stretch whose pause was ${now - own.endedAt} ms ago"
            else "own voice: transcript with no finished stretch")
        val pause = pendingJudgement
        pendingJudgement = null
        // Its own stretch's span; without one, from when speech began to now, never backwards.
        val start = own?.startedAt ?: minOf(from, now)
        val end = maxOf(start, own?.endedAt ?: now)
        scope.launch(turnModelThread) {
            val voice = if (text.isEmpty() || own == null) OwnVoice.Unjudged else voiceOf(listOf(own) + pairing.waiting)
            // Told it was too long only when the start of it is his; another voice's long stretch is just dropped.
            if (own?.tooLong == true && text.isNotEmpty() && own.voice == OwnVoice.Burooj) tooLong(own)
            own?.audio?.fill(0f)
            if (gateOpen && !closing) listener.onSegment(start, end, text, voice)
            pause?.let { (at, turn) -> judge(at, turn) }
        }
    }

    /**
     * The voice of a transcript that could be its own stretch's or, if the pairing ever slipped, any
     * other stretch still waiting for one (PR #45 round 3): Burooj's only if every one of them is,
     * someone else's if any is. Each stretch is checked once, when first needed.
     */
    private fun voiceOf(stretches: List<StretchAudio.Stretch>): OwnVoice {
        val voices = stretches.map { s ->
            // A too-long stretch can't pass whatever its first part says, so only that decides the message: one window,
            // not the five a 30 s stretch would cost the turn model's thread ahead of Burooj's next line (T-283).
            val voice = s.voice ?: (s.audio?.let { a ->
                checkVoice(if (s.tooLong) a.copyOf(minOf(a.size, OwnVoiceCheck.WINDOW_SAMPLES)) else a)
            } ?: OwnVoice.Unjudged).also { s.voice = it }
            // A stretch too long to check has only its first part's voice: whatever came after was never checked.
            if (s.tooLong && voice == OwnVoice.Burooj) OwnVoice.Unjudged else voice
        }
        return when {
            OwnVoice.SomeoneElse in voices -> OwnVoice.SomeoneElse
            voices.all { it == OwnVoice.Burooj } -> OwnVoice.Burooj
            else -> OwnVoice.Unjudged
        }
    }

    /** A stretch ran past the audio kept for it, so it wasn't checked and isn't sent: say so, and
     *  log its length only (Sonnet F3). */
    private fun tooLong(stretch: StretchAudio.Stretch) {
        Log.i(TAG, "own voice Unjudged: stretch too long to check (${stretch.endedAt - stretch.startedAt} ms)")
        if (!closing) listener.onProblem("That was too long to check without a pause, so it wasn't sent. Pause now and then.")
    }

    /** Hands-free: a pause began at [at]. Keep the turn so far for the turn model, which runs
     *  once the recogniser has transcribed the stretch: run side by side, the two ONNX Runtime
     *  sessions slowed each other several-fold on the S23+ (about 80 ms and 100 ms alone, about
     *  500 ms and 1.5 s together; docs/proof/T-213, phone run 3). */
    private fun pauseHeard(at: Long) {
        Log.i(TAG, "pause atMs=$at")
        pausedAt = at
        if (turnModel == null) return
        pendingJudgement = at to turnAudio.snapshot()
    }

    /** Ask the turn model whether the turn that paused at [at] sounds complete. */
    private fun judge(at: Long, audio: FloatArray) {
        scope.launch(turnModelThread) {
            val started = clock()
            val probability = try {
                native.read { turnModel?.completeProbability(audio) } ?: return@launch
            } catch (e: Exception) {
                Log.w(TAG, "turn model: ${e.message}")
                return@launch
            }
            Log.i(TAG, "turn model p=%.3f in %d ms".format(probability, clock() - started))
            if (!closing) listener.onTurnModel(at, probability)
        }
    }

    /** Hands-free: the call engine ended the turn at [at]. The next turn's audio starts afresh. */
    override fun turnEnded(at: Long, text: String) {
        turnAudio.reset()
        input?.turnEnded(at, text)
    }

    /** Whether audio is flowing into the call: the gate is open and its source still running. */
    override val isListening: Boolean get() = gateOpen && (input != null || micJob?.isActive == true)

    /**
     * Open the gate: start the microphone and feed the recogniser. False, with the reason reported,
     * when it can't; the runtime then shuts the gate again.
     */
    @SuppressLint("MissingPermission") // CallScreen asks for RECORD_AUDIO before the call starts.
    override fun openGate(permit: CapturePermit): Boolean {
        if (closing || permit.held) return false
        if (gateOpen && isListening) return true
        // A cue still playing would be heard by the microphone. Opening the gate also ends an
        // interruption: the call has the audio again.
        cues.release()
        cues.stop()
        // Hands-free, the microphone can stop under an open gate (a call took it): start afresh.
        if (gateOpen) releaseMic()
        if (closeJob?.isActive == true) return false.also { listener.onProblem("Still hearing your last turn") }
        if (withPipeline { true } != true) return false.also { listener.onProblem("Speech isn't ready yet") }
        // Drain a frame already in the recogniser before resetting it. A late reader has
        // to prove that it still owns this opening, even if the new gate is already open.
        val owner = Any()
        synchronized(frames) { frameOwner = owner }
        fun deliver(buf: FloatArray, read: Int) = synchronized(frames) {
            frameOwner === owner && gateOpen && !closing && !permit.held && onFrame(buf, read)
        }
        synchronized(segments) { segments.clear() }
        speechStartedAt = null
        pausedAt = null
        pendingJudgement = null
        turnAudio.reset()
        stretch.shut()
        withPipeline { spotter?.let { s -> runCatching { s.reset() } } }
        if (input != null) {
            return permit.start {
                gateOpen = true
                input.start(scope) { buf, read -> deliver(buf, read) }?.let {
                    gateOpen = false
                    listener.onProblem(it)
                }
            } && gateOpen
        }
        val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val r = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, FRAME * 4) * 4)
                .build()
        } catch (e: Exception) {
            return false.also { listener.onProblem("Microphone unavailable: ${e.message}") }
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return false.also { listener.onProblem("Microphone unavailable") }
        }
        val fx = buildList<AudioEffect> {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.also { it.enabled = true; add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.also { it.enabled = true; add(it) }
        }
        try {
            // A new hold may have arrived while Android was preparing the recorder or its effects.
            permit.start { r.startRecording() }
        } catch (e: IllegalStateException) {
            fx.forEach { it.release() }
            r.release()
            return false.also { listener.onProblem("Microphone unavailable: ${e.message}") }
        }
        if (permit.held || r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            // Another app (a phone call) holds the microphone.
            fx.forEach { it.release() }
            r.release()
            return false.also { if (!permit.held) listener.onProblem("The microphone is in use elsewhere") }
        }
        record = r
        effects = fx
        gateOpen = true
        micJob = scope.launch(Dispatchers.IO) {
            val buf = FloatArray(FRAME)
            while (isActive && gateOpen && record === r && !permit.held) {
                val read = try {
                    r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                } catch (_: IllegalStateException) {
                    break
                }
                // A phone hold can retire this recorder and open another during the read.
                if (record !== r || !gateOpen || closing || permit.held) break
                if (read < 0) {
                    // ERROR_DEAD_OBJECT and friends: the microphone is gone (a call took it, a
                    // headset dropped). Stop instead of spinning, and let the runtime shut the gate.
                    listener.onInterrupted("The microphone stopped (error $read)") { record === r && gateOpen && !closing }
                    break
                }
                if (read > 0 && !deliver(buf, read)) break
            }
        }
        return true
    }

    /** One frame of audio into the recogniser and, hands-free, the turn model's buffer and the
     *  keyword spotter. False once the pipeline is gone. */
    private fun onFrame(buf: FloatArray, read: Int): Boolean {
        val frame = if (read == buf.size) buf else buf.copyOf(read)
        if (checksVoice) stretch.append(frame, read)
        val hits = withPipeline { p ->
            p.pushAudio(frame)
            if (!handsFree) return@withPipeline emptyList()
            turnAudio.append(frame, read)
            val s = spotter ?: return@withPipeline emptyList()
            try {
                s.push(frame, read)
            } catch (e: Exception) {
                Log.w(TAG, "keyword spotter stopped: ${e.message}")
                // Only this loop uses the spotter, so it can go here.
                spotter = null
                runCatching { s.close() }
                emptyList()
            }
        } ?: return false
        if (hits.isNotEmpty()) {
            val now = clock()
            hits.forEach {
                // Times only in release logs: which command was heard is for debug builds (the proofs).
                Log.i(TAG, if (BuildConfig.DEBUG) "keyword $it atMs=$now" else "keyword atMs=$now")
                listener.onKeyword(now, it)
            }
        }
        return true
    }

    /**
     * Stop the microphone and free it, without flushing the recogniser (hands-free). With [dropTurn] (the screen paused,
     * the recogniser stays loaded) drop the unfinished turn if the microphone stops before the gate reopens.
     */
    private fun releaseMic(dropTurn: Boolean = false) {
        val r = record
        val fx = effects
        val mic = micJob
        record = null
        effects = emptyList()
        micJob = null
        gateOpen = false
        input?.stop()
        // What was being said can't all be checked now (PR #45 round 3, Hydrogen 1).
        stretch.shut()
        cleanup.launch {
            runCatching { r?.stop() }
            val stopped = withTimeoutOrNull(MIC_STOP_TIMEOUT_MS) { mic?.join(); input?.awaitStopped(); true } == true
            if (stopped) {
                fx.forEach { runCatching { it.release() } }
                r?.release()
            } else {
                Log.w(TAG, "microphone loop didn't stop; leaving its recorder unreleased")
            }
            if (dropTurn && stopped) dropTurnIfShut()
        }
    }

    /**
     * Drop the recogniser's unfinished turn while the gate is shut and keep the models loaded (T-281).
     * Hold the pipeline's write lock across the check and drop. Audio frames take the read lock, so a
     * drop that has already started finishes before the recogniser can receive audio from a reopened gate.
     */
    private fun dropTurnIfShut() {
        native.write {
            if (!gateOpen) pipeline?.let { runCatching { it.cancelCurrentTurn() } }
        }
    }

    /**
     * Shut the gate: stop the microphone, flush the recogniser with silence so it closes the open
     * utterance, wait for the last transcript, then report the turn. Reports the end of the turn
     * even when the gate wasn't open or something fails. Hands-free, [dropTurn] also drops the turn the recogniser has
     * half-heard (for a pause that keeps the models loaded; a call's gate leaves its turns to the engine).
     * Approach adapted from soniqo speech-android's OverlayBubbleService (Apache-2.0).
     */
    override fun closeGate(dropTurn: Boolean) {
        if (handsFree) {
            // Hands-free, the gate shuts only when the call stops listening; the engine ends turns.
            if (gateOpen) releaseMic(dropTurn) else if (dropTurn) cleanup.launch { dropTurnIfShut() }
            return
        }
        if (!gateOpen) {
            if (!closing) listener.onEndOfTurn()
            return
        }
        gateOpen = false
        val r = record
        val fx = effects
        val mic = micJob
        record = null
        effects = emptyList()
        micJob = null
        closeJob = scope.launch(Dispatchers.IO) {
            try {
                // stop() makes a blocking read return, so the microphone loop ends promptly.
                runCatching { r?.stop() }
                val micDone = withTimeoutOrNull(MIC_STOP_TIMEOUT_MS) { mic?.join() } != null
                if (micDone) {
                    fx.forEach { runCatching { it.release() } }
                    r?.release()
                } else {
                    Log.w(TAG, "microphone loop didn't stop; leaving its recorder unreleased")
                }
                val silence = FloatArray(FRAME)
                repeat(SILENCE_FRAMES) { withPipeline { it.pushAudio(silence) } ?: return@launch }
                val flushedAt = clock()
                while (clock() - flushedAt < SETTLE_TIMEOUT_MS) {
                    val quiet = clock() - maxOf(lastEngineEventAt, flushedAt) >= QUIET_MS
                    val busy = speechStartedAt != null || withPipeline { it.state == PipelineState.Transcribing } == true
                    if (quiet && !busy) break
                    delay(50)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "flushing the turn failed", e)
            } finally {
                val heard = synchronized(segments) { segments.toList().also { segments.clear() } }
                if (!closing) {
                    heard.forEach { (from, to, text) -> listener.onSegment(from, to, text) }
                    listener.onEndOfTurn()
                }
            }
        }
    }

    // The bundled non-streaming synthesizer discards the final flag. Use the prepared
    // pipeline for both a buffered Live reading and each streamed sentence in Direct.
    override fun synthesizeReading(config: SpeechSynthesizerConfig, text: String, voice: String): SpeechSynthesisResult? =
        withPipeline { p ->
            if (closing || config.ttsModel != engine.model) return@withPipeline null
            val pcm = ByteArrayOutputStream()
            var rate = 0
            val complete = p.renderPiece(text, voice, required = true) {
                rate = it.sampleRate
                pcm.write(it.pcm16)
            }
            if (complete && !closing) SpeechSynthesisResult(rate, pcm.toByteArray()) else null
        }

    private fun SpeechPipeline.renderPiece(
        text: String, voice: String, required: Boolean, write: (SpeechSynthesisResult) -> Unit,
    ): Boolean {
        var finished = false
        var damaged = false
        var rate: Int? = null
        synthesizeStreaming(text, "en", voice) { chunk, isFinal ->
            if (required) {
                // Kokoro and Supertonic mark the last speech chunk itself, never a pause.
                if (finished || chunk.pcm16.size % 2 != 0 || (rate != null && rate != chunk.sampleRate) ||
                    (isFinal && chunk.pcm16.all { it.toInt() == 0 })) damaged = true
                if (damaged) return@synthesizeStreaming
                finished = isFinal
                rate = chunk.sampleRate
            }
            write(chunk)
        }
        return !required || (finished && !damaged)
    }

    /**
     * Speak [text] in [voice] (a voice id of [engine]; empty for the engine's default). A voice that
     * isn't available on this phone is spoken in the engine's default voice instead. [cutIfDucked]: a card's
     * reading, which must be heard whole; if another app asks to play over it (a navigation prompt), it is
     * stopped and reported stopped rather than ducked under it (T-345). Everything else ducks.
     */
    override fun speak(
        utteranceId: String, text: String, voice: String, cutIfDucked: Boolean, verifiedResult: Boolean,
        beginPlayback: () -> Boolean,
    ) {
        val handedAt = clock()
        stopPlayback()
        if (closing) return
        ducked = false
        // A card can take an answer only after the whole reading. Only a verified result gets the chime.
        val requireFullPlayback = cutIfDucked || verifiedResult
        playingId.set(utteranceId)
        speakJob = scope.launch(Dispatchers.IO) {
            var t: AudioTrack? = null
            var frames = 0L
            var sampleRate = 0
            var failed: String? = null
            var cancelledBeforeStart = false
            var firstAudioAt: Long? = null
            var renderedAt = handedAt
            var chunks = 0
            var underruns: Int? = null
            // When synthesis threw: the stall under way then counts as far as it went (T-351).
            var threwAt: Long? = null
            val gapCounter = GapCounter()
            var myFocus: AudioFocusRequest? = null
            // It played: synthesis ran to its end and audio reached the track, with nothing failing (T-218, #35).
            var played = false
            try {
                beforeFocus(utteranceId)
                // The counter a stop reads this reply's stalls from: only while this reply is the one playing, so
                // a reply replaced before it got here never leaves its counter over the new one's (T-351).
                synchronized(playbackLock) { if (playingId.get() == utteranceId) replyGaps = utteranceId to gapCounter }
                // Null: a newer reply replaced this one before it got here; it touches nothing.
                val asked = requestFocus(utteranceId, cutIfDucked) ?: return@launch
                myFocus = asked.request
                if (!asked.granted) {
                    failed = "Another app has the audio"
                    return@launch
                }
                // A voice the engine hasn't got is spoken in its default, never failed or left silent.
                val speakIn = voices.speakIn(voice)
                if (tuning.primeOutput) startPrimer(utteranceId)
                val ran = withPipeline { p ->
                    threads.boost(tuning).use { boost ->
                        for (piece in tuning.pieces(text)) {
                            if (playingId.get() != utteranceId || failed != null) break
                            val complete = p.renderPiece(piece, speakIn, requireFullPlayback) { chunk ->
                                if (playingId.get() != utteranceId || failed != null || cancelledBeforeStart) return@renderPiece
                                // An empty callback is neither the start of speech nor a reason to play the chime.
                                if (requireFullPlayback && chunk.pcm16.isEmpty()) return@renderPiece
                                // Do not count silence or the chime itself as speech. Once speech
                                // begins, keep the pauses in the reading and drain them normally.
                                if (requireFullPlayback && firstAudioAt == null && chunk.pcm16.all { it.toInt() == 0 })
                                    return@renderPiece
                                boost.chunk()
                                val arrivedAt = clock()
                                chunks++
                                // A cue that is playing ("done") ends first; synthesis ran meanwhile.
                                if (t == null) {
                                    cues.awaitIdle(CUE_WAIT_MS)
                                    if (playingId.get() != utteranceId) return@renderPiece
                                }
                                val first = firstAudioAt == null
                                // One track and one write for the chime and first speech, even across sentence splits.
                                val pcm16 = if (first && verifiedResult && !cutIfDucked) {
                                    ResultChime.prepend(chunk.pcm16, chunk.sampleRate)
                                } else chunk.pcm16
                                if (first) stopPrimer(utteranceId)
                                val tr = t ?: (trackFactory ?: ::newTrack)(chunk.sampleRate).let { made ->
                                    // Starting and stopping are reported one after the other, and the front's
                                    // track is only ever the current reply's. A reply replaced or stopped while
                                    // its track was being made reports no start, plays nothing, doesn't touch
                                    // the track field (it may hold the next reply's) and frees what it made.
                                    val current = synchronized(playbackLock) {
                                        (playingId.get() == utteranceId && beginPlayback()).also { current ->
                                            if (current) {
                                                t = made
                                                track = made
                                                // Ducked before its first audio: it starts turned down.
                                                if (ducked) runCatching { made.setVolume(DUCKED_VOLUME) }
                                                made.play()
                                                listener.onPlayback(utteranceId, started = true, finished = false)
                                            }
                                        }
                                    }
                                    if (!current) {
                                        cancelledBeforeStart = true
                                        runCatching { made.release() }
                                        return@renderPiece
                                    }
                                    sampleRate = chunk.sampleRate
                                    made
                                }
                                // Read before the write: the track's buffer is smaller than a chunk, so a write
                                // blocks while the chunk plays; playback began when it was handed over.
                                val handedToTrackAt = clock()
                                // The counter hears of the chunk before its write, which blocks while the chunk
                                // plays: a reply stopped inside the write was playing, not stalled (PR #43 round 3).
                                // Playback starts when the track has its first chunk, not when the renderer made
                                // it: making the track is not a gap in the reply (PR #36). A write that fails ends
                                // the reply, so what it counted is never reported as heard.
                                val playsForMs = pcm16.size / 2 * 1_000L / maxOf(chunk.sampleRate, 1)
                                // Counted under the lock a stop reads the counter under, and only while this reply
                                // still plays: a stop's stalls are the count as it stood when it stopped (T-351).
                                // The write stays outside, so a stop can still report while it blocks.
                                val counted = synchronized(playbackLock) {
                                    (playingId.get() == utteranceId).also { if (it) gapCounter.chunk(if (first) handedToTrackAt else arrivedAt, playsForMs) }
                                }
                                if (!counted) return@renderPiece
                                val written = tr.write(pcm16, 0, pcm16.size)
                                // First audio is when the track was handed its first chunk, at the moment its write
                                // began (a write that failed took none). It leaves out the device's output latency.
                                // Tables before T-237 stamped it when the chunk arrived from the engine.
                                if (first && (written > 0 || !requireFullPlayback && written == 0)) firstAudioAt = handedToTrackAt
                                if (written < 0 || (requireFullPlayback && written != pcm16.size)) {
                                    if (playingId.get() != utteranceId) return@renderPiece
                                    // The output went away (dead object, a call took it): stop
                                    // synthesising rather than wait for audio that will never play.
                                    failed = if (written < 0) "Audio output failed (error $written)" else "Incomplete audio write"
                                    runCatching { p.cancelSynthesis() }
                                } else {
                                    frames += written / 2
                                }
                            }
                            if (cancelledBeforeStart) break
                            if (!complete && failed == null && playingId.get() == utteranceId) failed = "Incomplete synthesis"
                        }
                    }
                    renderedAt = clock()
                    gapCounter.done()
                }
                // Read now, with everything written: what comes after is the queue playing out, and
                // the end of the stream would count as one more underrun.
                underruns = t?.let { runCatching { it.underrunCount }.getOrNull() }
                if (ran == null) return@launch
                // Let the buffered tail play out, but never wait longer than it could take.
                val tr = t ?: return@launch
                val deadline = clock() + frames * 1_000 / maxOf(sampleRate, 1) + DRAIN_MARGIN_MS
                while (isActive && playingId.get() == utteranceId && failed == null &&
                    tr.playState == AudioTrack.PLAYSTATE_PLAYING && tr.playbackHeadPosition < frames && clock() < deadline
                ) {
                    delay(40)
                }
                if (!isActive || playingId.get() != utteranceId) return@launch
                if (requireFullPlayback && failed == null && tr.playbackHeadPosition < frames) {
                    failed = "Playback stopped early"
                }
                played = firstAudioAt != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                threwAt = clock()
                failed = e.message ?: e.javaClass.simpleName
            } finally {
                stopPrimer(utteranceId)
                // A reply cut short never got to the read above.
                if (underruns == null) underruns = t?.let { runCatching { it.underrunCount }.getOrNull() }
                t?.let { runCatching { it.pause(); it.flush() }; it.release() }
                // Under the lock the next reply's track is stored under: checked and cleared in one step,
                // so this reply can't clear a track a newer reply has stored since it looked (T-259).
                synchronized(playbackLock) { if (track === t) track = null }
                // Only a request this reply made: one that was replaced before it asked made none.
                myFocus?.let { abandonOwnFocus(it) }
                val timing = SpokenTiming(
                    utteranceId, firstAudioAt?.minus(handedAt), renderedAt - handedAt,
                    frames * 1_000 / maxOf(sampleRate, 1), chunks, failed, underruns,
                    gapCounter.gaps, gapCounter.gapMs,
                )
                Log.i(TAG, "spoke $timing")
                _spoken.tryEmit(timing)
                // Exactly one end report per utterance: here, unless stopPlayback already made it. Finished only when
                // it played; one that failed (another app had the audio, the output went, synthesis threw) or never
                // made a sound is reported stopped, so nothing takes it as heard (a spoken approval, T-218).
                if (playingId.compareAndSet(utteranceId, null)) {
                    failed?.let { if (!closing) listener.onProblem("Couldn't speak the reply: $it") }
                    // A stall still open when synthesis threw counts as far as it went, as a stop's does (T-351);
                    // a reply that rendered to its end has only its closed gaps.
                    listener.onPlayback(utteranceId, started = false, finished = played && failed == null,
                        stalls = if (firstAudioAt == null) null
                        else threwAt?.let { gapCounter.heardBy(it) } ?: Stalls(gapCounter.gaps, gapCounter.gapMs))
                }
            }
        }
    }

    /**
     * Barge-in (T-217): turn the reply down to [DUCKED_VOLUME] while the call decides what Burooj said over it, or
     * back up ([unduck]). On the reply's own track, so a cue and the microphone are untouched. A reply that hasn't
     * made its track yet starts turned down.
     */
    override fun duck() = synchronized(playbackLock) {
        ducked = true
        track?.let { runCatching { it.setVolume(DUCKED_VOLUME) } }
        Unit
    }

    override fun unduck() = synchronized(playbackLock) {
        ducked = false
        track?.let { runCatching { it.setVolume(1f) } }
        Unit
    }

    override fun stopPlayback() {
        // Reported under the lock a reply's start is reported under, so a start never follows its stop.
        // The native calls come after it: they take the pipeline's lock, which the reply's own thread
        // may hold while it waits for this one.
        synchronized(playbackLock) {
            val id = playingId.getAndSet(null) ?: return
            val stalls = replyGaps?.takeIf { it.first == id }?.second?.heardBy(clock())
            listener.onPlayback(id, started = false, finished = false, stalls = stalls)
        }
        stopPrimer()
        withPipeline { runCatching { it.cancelSynthesis() } }
        runCatching { track?.pause(); track?.flush() }
        speakJob?.cancel()
    }

    /** Something else took the audio: stop speaking and ask the runtime to shut the gate. */
    private fun interrupt(reason: String) {
        if (closing) return
        stopPlayback()
        // Not over a phone call or another app's audio: no cues until Burooj opens the gate again.
        cues.hold()
        if (gateOpen) listener.onInterrupted(reason)
    }

    /**
     * End the call's audio. Stops the microphone and synthesis at once; the native pipeline is freed
     * once every call into it has returned (on [cleanup], since the call's scope is cancelled next).
     */
    override fun close() {
        synchronized(modeLock) {
            if (closing) return
            closing = true
            if (modeListening) runCatching { audio.removeOnModeChangedListener(modeListener) }
            modeListening = false
        }
        gateOpen = false
        cues.close()
        playingId.set(null)
        stretch.clear()
        stopPrimer()
        withPipeline { runCatching { it.cancelSynthesis() } }
        runCatching { track?.pause(); track?.flush() }
        val r = record
        val fx = effects
        record = null
        effects = emptyList()
        runCatching { r?.stop() }
        input?.stop()
        val jobs = listOfNotNull(micJob, closeJob, speakJob)
        cleanup.launch {
            val done = withTimeoutOrNull(CLOSE_TIMEOUT_MS) { jobs.joinAll() } != null
            if (done) {
                fx.forEach { runCatching { it.release() } }
                r?.release()
            }
            val lock = native.writeLock()
            if (lock.tryLock(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                try {
                    pipeline?.let { runCatching { it.stop() }; it.close() }
                    pipeline = null
                    spotter?.let { runCatching { it.close() } }
                    spotter = null
                    turnModel?.let { runCatching { it.close() } }
                    turnModel = null
                    voiceCheck = null
                    printer?.let { runCatching { it.close() } }
                    printer = null
                } finally {
                    lock.unlock()
                }
            } else {
                // Freeing it now could crash in native code; leaking one pipeline is the lesser harm.
                Log.e(TAG, "a native speech call is still running; leaving the pipeline unfreed")
            }
            abandonAllFocus()
        }
    }

    /**
     * Start priming for [utteranceId], unless it was stopped or the call ended meanwhile. Checked
     * again under the lock once the primer is built: [stopPlayback] and [close] clear [playingId]
     * before they take it to stop the primer, so a primer is either never started or stopped by them.
     */
    private fun startPrimer(utteranceId: String) {
        if (closing || playingId.get() != utteranceId) return
        // Built outside the lock: building a track is a call to the audio server, and a stop (or the
        // focus listener, on the main thread) must not wait for it.
        val made = openPrimer()
        synchronized(primerLock) {
            // Stopped meanwhile: stopPlayback and close clear playingId before they look for a primer,
            // so this one is either installed in time for them to stop it, or seen to be too late here.
            if (closing || playingId.get() != utteranceId) {
                made.close()
                return
            }
            primer?.close()
            primer = made
            primerFor = utteranceId
        }
    }

    /** Stop the primer: [utteranceId]'s only, or whichever is playing when null. */
    private fun stopPrimer(utteranceId: String? = null) = synchronized(primerLock) {
        if (utteranceId != null && utteranceId != primerFor) return@synchronized
        primer?.close()
        primer = null
        primerFor = null
    }

    private fun newTrack(sampleRate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(playback)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(min * 4)
            .build()
    }

    private class Focus(val request: AudioFocusRequest?, val granted: Boolean)

    /**
     * Ask for transient focus for [utteranceId]'s reply; losing it (a call, another app) stops the
     * reply. All under one lock: the request an earlier reply made is given up first (two held at
     * once would tell the first it lost focus), and a reply that a newer one replaced asks for
     * nothing (null). [abandonOwnFocus] gives a reply's own request up only while it is the one held.
     */
    private fun requestFocus(utteranceId: String, cutIfDucked: Boolean = false): Focus? = synchronized(focusLock) {
        if (playingId.get() != utteranceId) return@synchronized null
        focus?.let { audio.abandonAudioFocusRequest(it) }
        // Android refuses every request while Telecom has the call, Radio's too. Its hold stops the reply instead.
        callFocus()?.let { granted ->
            focus = null
            return@synchronized Focus(null, granted)
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(playback)
            .setOnAudioFocusChangeListener { change ->
                if (playingId.get() != utteranceId) return@setOnAudioFocusChangeListener
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interrupt("Another app took the audio")
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && cutIfDucked && playingId.get() == utteranceId) {
                    // A card's reading under a navigation prompt isn't heard: stop it, so the call reads it again
                    // once the prompt is over. Not an interruption: the gate and the cues stay as they are.
                    Log.i(TAG, "a reading was ducked under another app: stopped, to be read again")
                    stopPlayback()
                }
            }
            .build()
        focus = request
        Focus(request, audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    /**
     * Give up [request], this reply's own, but only while it is the one held: a newer reply's request
     * replaced it, and its end must not take that one away.
     */
    private fun abandonOwnFocus(request: AudioFocusRequest) = synchronized(focusLock) {
        if (focus !== request) return@synchronized
        audio.abandonAudioFocusRequest(request)
        focus = null
    }

    /** Give up whatever is held: the call ends. */
    private fun abandonAllFocus() = synchronized(focusLock) {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    private companion object {
        const val TAG = "RadioVoiceFront"
        const val SAMPLE_RATE = AudioInput.SAMPLE_RATE
        const val FRAME = AudioInput.FRAME

        /** Hands-free: the silence that marks a pause for the turn model to judge. Smart Turn's
         *  authors run it after about 200 ms of silence; this is a little longer, so short gaps
         *  between words don't split the recogniser's stretches. */
        const val HANDS_FREE_PAUSE_MS = 300L
        const val SILENCE_FRAMES = 40 // 1.3 s, longer than the 0.8 s end-of-speech silence
        const val QUIET_MS = 400L
        const val SETTLE_TIMEOUT_MS = 6_000L
        const val MIC_STOP_TIMEOUT_MS = 1_000L
        const val DRAIN_MARGIN_MS = 2_000L
        const val CLOSE_TIMEOUT_MS = 5_000L
        const val CUE_WAIT_MS = 1_500L

        /** A ducked reply's volume (T-217): about 14 dB down, still heard, out of the way of his voice. Chosen, not measured. */
        const val DUCKED_VOLUME = 0.2f

        /** Where audio is freed after a call ends; it outlives the call's own scope. */
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Media usage, so replies follow the media volume and route to a headset or the car.
        // T-217 revisits routing and ducking for barge-in.
        val PLAYBACK: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

/** The current turn's audio, the last [capacity] samples of it, for the turn model. Memory only. */
private class TurnAudio(private val capacity: Int) {
    private val ring = FloatArray(capacity)
    private var total = 0L

    @Synchronized
    fun append(samples: FloatArray, count: Int) {
        for (i in 0 until count) {
            ring[(total % capacity).toInt()] = samples[i]
            total++
        }
    }

    @Synchronized
    fun reset() {
        total = 0
    }

    @Synchronized
    fun snapshot(): FloatArray {
        val n = minOf(total, capacity.toLong()).toInt()
        val out = FloatArray(n)
        val start = total - n
        for (i in 0 until n) out[i] = ring[((start + i) % capacity).toInt()]
        return out
    }
}

/**
 * Load the hands-free call's two models. Either may be missing (a failure with an exception, or no
 * bundle on the phone): the call still works without it, and the failure is reported. A failure
 * that is an `Error` rather than an `Exception` (an `UnsatisfiedLinkError` from the spotter's
 * native library, say) stops the load, and frees the turn model that was already loaded, which no
 * one else holds yet.
 */
internal fun <M : AutoCloseable, S : AutoCloseable> loadHandsFreeModels(
    loadTurnModel: () -> M,
    loadSpotter: () -> S?,
    turnModelFailed: (Exception) -> Unit,
    spotterFailed: (Exception) -> Unit,
): Pair<M?, S?> {
    val model = try {
        loadTurnModel()
    } catch (e: Exception) {
        turnModelFailed(e)
        null
    }
    val commands = try {
        loadSpotter()
    } catch (e: Exception) {
        spotterFailed(e)
        null
    } catch (e: Throwable) {
        closeAllFor(e, model)
        throw e
    }
    return model to commands
}

/**
 * Close each of [closeables] on the way out of failing with [failure]: all of them, though one fails
 * to close, and a failure to close is attached to [failure] ([Throwable.addSuppressed]) rather than
 * thrown over it, so what the caller sees is what went wrong first (T-259).
 */
internal fun closeAllFor(failure: Throwable, vararg closeables: AutoCloseable?) {
    for (closeable in closeables) {
        try {
            closeable?.close()
        } catch (closing: Throwable) {
            if (closing !== failure) failure.addSuppressed(closing)
        }
    }
}
