package dev.burooj.cockpitradio.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Abstraction for speaking text and playing raw PCM frames, so [RadioVoiceOut] is fully
 * unit-testable on the JVM without Android's `TextToSpeech` or `AudioTrack`.
 */
interface SpeakerBackend {
    /**
     * Speaks [text] in [voice] (null = default) at [volume] (0..1).
     * Calls [onFirstSound] on the first sound, [onWordsHeard] as words are spoken, and returns
     * `null` on completion or a [Failure] on error.
     */
    suspend fun speak(
        utteranceId: String,
        text: String,
        voice: String?,
        volume: Float,
        onFirstSound: () -> Unit,
        onWordsHeard: (String) -> Unit,
    ): Failure?

    /** Plays a raw mono 16-bit PCM frame at [volume] (0..1). Returns `null` on completion or a [Failure]. */
    suspend fun playPcm(
        utteranceId: String,
        frame: AudioFrame,
        volume: Float,
        onFirstSound: () -> Unit,
    ): Failure?

    /** Applies a new playback volume (for `fade()` / `restore()`). Instant on PCM tracks. */
    fun setVolume(volume: Float)

    /** Stops the currently playing utterance or PCM track immediately. */
    fun stopNow()

    fun release() {}
}

/**
 * [VoiceOut] implementation using Android's built-in offline [TextToSpeech] for text replies and
 * streaming [AudioTrack] for raw PCM frames.
 *
 * - Never writes conversation audio to disk.
 * - Never logs spoken words (only reply IDs, lengths, and timings).
 * - One reply plays at a time, strictly in FIFO order.
 * - Every call returns immediately without waiting for audio.
 */
class RadioVoiceOut(
    private val backend: SpeakerBackend,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val replyTimeoutMs: Long = DEFAULT_REPLY_TIMEOUT_MS,
    private val ownVoice: OwnVoice = OwnVoice(),
) : VoiceOut {
    constructor(context: Context, ownVoice: OwnVoice = OwnVoice()) : this(
        AndroidTtsBackend(context.applicationContext),
        ownVoice = ownVoice,
    )

    private sealed interface Segment {
        data class Text(
            val value: String,
            val voice: String?,
        ) : Segment

        data class Pcm(
            val frame: AudioFrame,
        ) : Segment
    }

    private class ReplyQueueItem(
        val replyId: String,
    ) {
        val segments = ArrayDeque<Segment>()
        var ended = false
        var hasText = false
        var hasPcm = false
        var started = false
        var startedAtMs: Long? = null
        var heardText = ""
        var currentSegmentText = ""
        var currentSegmentHeard = ""
        var fullTextSoFar = ""
        var totalMs = 0L
        var closed = false
            private set
        private val stopSignal = CompletableDeferred<Unit>()

        fun close() {
            closed = true
            stopSignal.complete(Unit)
        }

        /** Runs [play], but gives up the moment the reply is stopped, even while the voice is still loading. */
        suspend fun untilStopped(play: suspend () -> Failure?): Failure? =
            coroutineScope {
                val playing = async { play() }
                select {
                    stopSignal.onAwait {
                        playing.cancel()
                        null
                    }
                    playing.onAwait { it }
                }
            }
    }

    private val lock = Any()
    private val eventChannel = Channel<VoiceOutEvent>(Channel.UNLIMITED)
    private val queue = ArrayDeque<ReplyQueueItem>()
    private val stoppedIds = LinkedHashSet<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val utteranceIds = AtomicInteger(0)

    @Volatile
    private var faded = false

    @Volatile
    private var active: ReplyQueueItem? = null

    override val events: Flow<VoiceOutEvent> = eventChannel.receiveAsFlow()

    init {
        scope.launch {
            while (true) {
                val next = nextPlayable()
                if (next == null) {
                    wake.receive()
                    continue
                }
                playReply(next)
            }
        }
    }

    override fun say(
        replyId: String,
        piece: String,
        voice: String?,
    ) {
        synchronized(lock) {
            if (replyId in stoppedIds) return
            val item = getOrCreate(replyId)
            item.hasText = true
            item.segments.addLast(Segment.Text(piece, voice))
        }
        wake.trySend(Unit)
    }

    override fun play(
        replyId: String,
        frame: AudioFrame,
    ) {
        synchronized(lock) {
            if (replyId in stoppedIds) return
            val item = getOrCreate(replyId)
            item.hasPcm = true
            item.segments.addLast(Segment.Pcm(frame))
        }
        wake.trySend(Unit)
    }

    override fun end(replyId: String) {
        synchronized(lock) {
            if (replyId in stoppedIds) return
            getOrCreate(replyId).ended = true
        }
        wake.trySend(Unit)
    }

    override fun fade() {
        faded = true
        backend.setVolume(DUCKED_VOLUME)
    }

    override fun restore() {
        faded = false
        backend.setVolume(FULL_VOLUME)
    }

    override fun stop(): Playback? {
        faded = false
        val stoppedPlayback: Playback?
        synchronized(lock) {
            val current = active
            if (current == null && queue.isEmpty()) {
                return null
            }
            val primary = current ?: queue.first()
            if (current != null) {
                rememberStopped(current.replyId)
                current.close()
            }
            for (item in queue) {
                rememberStopped(item.replyId)
                item.close()
            }
            queue.clear()
            active = null
            stoppedPlayback = snapshotPlayback(primary)
            eventChannel.trySend(VoiceOutEvent.Stopped(stoppedPlayback))
        }
        backend.stopNow()
        return stoppedPlayback
    }

    fun release() {
        stop()
        backend.release()
    }

    private fun nextPlayable(): ReplyQueueItem? =
        synchronized(lock) {
            if (active != null) return null
            val first = queue.firstOrNull() ?: return null
            // Wait until it has at least one segment or has already ended.
            if (first.segments.isEmpty() && !first.ended) return null
            queue.removeFirst()
            active = first
            first
        }

    private suspend fun playReply(item: ReplyQueueItem) {
        val pendingText = StringBuilder()
        var pendingVoice: String? = null
        var failure: Failure? = null

        suspend fun speakChunk(text: String): Boolean {
            if (synchronized(lock) { item.closed }) return true
            val uttId = "r-${item.replyId}-${utteranceIds.incrementAndGet()}"
            val vol = if (faded) DUCKED_VOLUME else FULL_VOLUME
            synchronized(lock) {
                item.currentSegmentText = text
                item.currentSegmentHeard = ""
            }
            var speakFailure: Failure? = null
            val completed =
                ownVoice.during {
                    withTimeoutOrNull(replyTimeoutMs) {
                        speakFailure =
                            item.untilStopped {
                                backend.speak(
                                    utteranceId = uttId,
                                    text = text,
                                    voice = pendingVoice,
                                    volume = vol,
                                    onFirstSound = { emitStartedIfNeeded(item) },
                                    onWordsHeard = { heard ->
                                        synchronized(lock) {
                                            if (!item.closed) {
                                                item.currentSegmentHeard = heard
                                                item.heardText = TurnEndDecider.joinStretches(item.fullTextSoFar, heard)
                                            }
                                        }
                                    },
                                )
                            }
                        true
                    }
                }
            val result =
                if (completed == null) {
                    backend.stopNow()
                    Failure(Failure.Kind.OTHER, "Speech playback timed out.")
                } else {
                    speakFailure
                }
            if (result != null) {
                failure = result
                return false
            }
            synchronized(lock) {
                item.fullTextSoFar = TurnEndDecider.joinStretches(item.fullTextSoFar, text)
                item.heardText = item.fullTextSoFar
                item.currentSegmentText = ""
                item.currentSegmentHeard = ""
            }
            return true
        }

        suspend fun flushPendingText(): Boolean {
            val text = pendingText.toString()
            pendingText.setLength(0)
            return speechChunks(text).all { speakChunk(it) }
        }

        while (true) {
            val segment: Segment?
            val done: Boolean
            synchronized(lock) {
                if (item.closed || active !== item) return
                segment = item.segments.removeFirstOrNull()
                done = segment == null && item.ended
            }
            if (segment != null) {
                when (segment) {
                    is Segment.Text -> {
                        if (pendingText.isEmpty()) pendingVoice = segment.voice
                        if (segment.voice != pendingVoice && pendingText.isNotEmpty()) {
                            if (!flushPendingText()) break
                            pendingVoice = segment.voice
                        }
                        pendingText.append(segment.value)
                        // Flush at sentence boundaries or when ending so streaming feels responsive.
                        if (endsWithSentence(pendingText)) {
                            if (!flushPendingText()) break
                        }
                    }

                    is Segment.Pcm -> {
                        if (pendingText.isNotEmpty() && !flushPendingText()) break
                        val uttId = "p-${item.replyId}-${utteranceIds.incrementAndGet()}"
                        val vol = if (faded) DUCKED_VOLUME else FULL_VOLUME
                        val frameMs = segment.frame.samples.size * 1_000L / maxOf(segment.frame.sampleRate, 1)
                        var pcmFailure: Failure? = null
                        val completed =
                            ownVoice.during {
                                withTimeoutOrNull(maxOf(frameMs + 10_000L, replyTimeoutMs)) {
                                    pcmFailure =
                                        item.untilStopped {
                                            backend.playPcm(
                                                utteranceId = uttId,
                                                frame = segment.frame,
                                                volume = vol,
                                                onFirstSound = { emitStartedIfNeeded(item) },
                                            )
                                        }
                                    true
                                }
                            }
                        val result =
                            if (completed == null) {
                                backend.stopNow()
                                Failure(Failure.Kind.OTHER, "Audio playback timed out.")
                            } else {
                                pcmFailure
                            }
                        if (result != null) {
                            failure = result
                            break
                        }
                        synchronized(lock) {
                            item.totalMs += frameMs
                        }
                    }
                }
            } else if (done) {
                if (pendingText.isNotEmpty()) flushPendingText()
                break
            } else {
                // Wait for more pieces or end(replyId).
                wake.receive()
            }
        }

        synchronized(lock) {
            if (item.closed || active !== item) return
            active = null
            rememberStopped(item.replyId)
            val err = failure
            if (err != null) {
                eventChannel.trySend(VoiceOutEvent.Failed(snapshotPlayback(item), err))
            } else {
                eventChannel.trySend(VoiceOutEvent.Finished(item.replyId))
            }
            Log.i(TAG, "reply done id=${item.replyId} failed=${err != null} ms=${elapsedMs(item)}")
        }
    }

    private fun emitStartedIfNeeded(item: ReplyQueueItem) {
        // stop() can land before the backend has anything to stop, for example while the voice loads.
        if (synchronized(lock) { item.closed }) {
            backend.stopNow()
            return
        }
        synchronized(lock) {
            if (item.closed || item.started || active !== item) return
            item.started = true
            item.startedAtMs = clockMs()
            eventChannel.trySend(VoiceOutEvent.Started(item.replyId))
        }
    }

    private fun snapshotPlayback(item: ReplyQueueItem): Playback {
        val text = if (item.hasPcm && !item.hasText) null else item.heardText.trim()
        return Playback(replyId = item.replyId, text = text, ms = elapsedMs(item))
    }

    private fun elapsedMs(item: ReplyQueueItem): Long {
        val startedAt = item.startedAtMs
        return if (startedAt != null) maxOf(item.totalMs, (clockMs() - startedAt).coerceAtLeast(0L)) else item.totalMs
    }

    private fun getOrCreate(replyId: String): ReplyQueueItem {
        active?.takeIf { it.replyId == replyId }?.let { return it }
        queue.firstOrNull { it.replyId == replyId }?.let { return it }
        return ReplyQueueItem(replyId).also { queue.addLast(it) }
    }

    private fun rememberStopped(replyId: String) {
        stoppedIds.add(replyId)
        while (stoppedIds.size > MAX_STOPPED_IDS) {
            val iter = stoppedIds.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
    }

    private fun endsWithSentence(sb: StringBuilder): Boolean {
        val trimmed = sb.toString().trimEnd()
        return trimmed.length >= 16 && (trimmed.endsWith('.') || trimmed.endsWith('!') || trimmed.endsWith('?'))
    }

    companion object {
        private const val TAG = "RadioVoiceOut"
        const val FULL_VOLUME = 1.0f
        const val DUCKED_VOLUME = 0.2f
        private const val DEFAULT_REPLY_TIMEOUT_MS = 120_000L
        private const val MAX_STOPPED_IDS = 256
        private const val MAX_CHUNK_CHARS = 600

        /** Splits long text at sentence ends, then spaces: Android refuses more than 4,000 characters. */
        internal fun speechChunks(
            text: String,
            max: Int = MAX_CHUNK_CHARS,
        ): List<String> {
            val chunks = mutableListOf<String>()
            var rest = text
            while (rest.length > max) {
                val head = rest.substring(0, max)
                val sentence = head.indices.lastOrNull { it > 0 && head[it].isWhitespace() && head[it - 1] in ".!?" }
                val cut = sentence ?: head.indexOfLast { it.isWhitespace() }.takeIf { it > 0 } ?: max
                chunks += rest.substring(0, cut)
                rest = rest.substring(cut)
            }
            chunks += rest
            return chunks.filter { it.isNotBlank() }
        }
    }
}

/**
 * Android's built-in offline [TextToSpeech] + streaming [AudioTrack] backend.
 *
 * Uses [TextToSpeech.speak] directly so no conversation audio is ever written to disk.
 * Reports exact word progress via [UtteranceProgressListener.onRangeStart] (API 26+).
 */
class AndroidTtsBackend(
    private val context: Context,
) : SpeakerBackend {
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var readyDeferred: CompletableDeferred<Boolean>? = null

    /** The voice Radio speaks with when a reply doesn't name one. */
    private var usualVoice: Voice? = null
    private var activeTrack: AudioTrack? = null
    private var activeDone: CompletableDeferred<Failure?>? = null
    private var activeUtteranceId: String? = null
    private var activeOnStart: (() -> Unit)? = null
    private var activeOnWords: ((String) -> Unit)? = null
    private var activeText: String = ""

    @Volatile
    private var currentVolume = RadioVoiceOut.FULL_VOLUME

    private val attributes: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun ensureTts(): TextToSpeech? {
        val existing: TextToSpeech?
        val wait: CompletableDeferred<Boolean>
        synchronized(lock) {
            existing = tts
            if (existing != null && readyDeferred?.isCompleted == true) {
                if (readyDeferred?.getCompleted() == true) return existing
                // It failed after everyone stopped waiting: start again.
                runCatching { existing.shutdown() }
                tts = null
                readyDeferred = null
            }
            if (readyDeferred != null) {
                wait = readyDeferred!!
            } else {
                wait = CompletableDeferred()
                readyDeferred = wait
                val instance =
                    TextToSpeech(context) { status ->
                        val ok = status == TextToSpeech.SUCCESS
                        if (ok) {
                            runCatching {
                                tts?.setAudioAttributes(attributes)
                                val langRes = tts?.setLanguage(Locale.getDefault())
                                if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                                    tts?.setLanguage(Locale.US)
                                }
                                usualVoice = tts?.let { offlineVoice(it) }
                            }
                        }
                        wait.complete(ok)
                    }
                instance.setOnUtteranceProgressListener(progressListener)
                tts = instance
            }
        }
        val ok = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) { wait.await() } == true
        return synchronized(lock) {
            if (!ok && wait.isCompleted && readyDeferred === wait) {
                // Start again next time instead of staying silent until the app restarts.
                tts?.let { runCatching { it.shutdown() } }
                tts = null
                readyDeferred = null
            }
            if (ok) tts else null
        }
    }

    /** The engine's own choice, or another voice for the same language when that one needs the network. */
    private fun offlineVoice(engine: TextToSpeech): Voice? {
        val chosen = engine.voice
        if (chosen != null && chosen.worksOffline()) return chosen
        val locale = chosen?.locale ?: Locale.getDefault()
        val offline = engine.voices.orEmpty().filter { it.worksOffline() }
        return offline.firstOrNull { it.locale == locale }
            ?: offline.firstOrNull { it.locale.language == locale.language }
    }

    private fun Voice.worksOffline(): Boolean =
        !isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()

    /** Replies stay on the phone: speaks with [name] or the usual voice, never one that needs the network. */
    private fun chooseVoice(
        engine: TextToSpeech,
        name: String?,
    ): Boolean {
        val named = if (name.isNullOrBlank()) null else engine.voices?.firstOrNull { it.name == name && it.worksOffline() }
        return listOfNotNull(named, usualVoice).any { it == engine.voice || engine.setVoice(it) == TextToSpeech.SUCCESS }
    }

    private val progressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val cb = synchronized(lock) { if (utteranceId == activeUtteranceId) activeOnStart else null }
                cb?.invoke()
            }

            override fun onRangeStart(
                utteranceId: String?,
                start: Int,
                end: Int,
                frame: Int,
            ) {
                val pair =
                    synchronized(lock) {
                        if (utteranceId == activeUtteranceId) activeOnWords to activeText else null
                    } ?: return
                val (cb, text) = pair
                if (cb != null && end in 1..text.length) {
                    cb(text.substring(0, end))
                }
            }

            override fun onDone(utteranceId: String?) {
                val done = synchronized(lock) { if (utteranceId == activeUtteranceId) activeDone else null }
                done?.complete(null)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(
                utteranceId: String?,
                errorCode: Int,
            ) {
                val done = synchronized(lock) { if (utteranceId == activeUtteranceId) activeDone else null }
                done?.complete(Failure(Failure.Kind.OTHER, "Speech playback failed (error $errorCode)."))
            }

            override fun onStop(
                utteranceId: String?,
                interrupted: Boolean,
            ) {
                val done = synchronized(lock) { if (utteranceId == activeUtteranceId) activeDone else null }
                done?.complete(null)
            }
        }

    override suspend fun speak(
        utteranceId: String,
        text: String,
        voice: String?,
        volume: Float,
        onFirstSound: () -> Unit,
        onWordsHeard: (String) -> Unit,
    ): Failure? {
        val engine = ensureTts() ?: return Failure(Failure.Kind.NOT_FOUND, "Android speech voice isn't available.")
        val done = CompletableDeferred<Failure?>()
        synchronized(lock) {
            activeUtteranceId = utteranceId
            activeDone = done
            activeOnStart = onFirstSound
            activeOnWords = onWordsHeard
            activeText = text
            currentVolume = volume
        }
        try {
            if (!runCatching { chooseVoice(engine, voice) }.getOrDefault(false)) {
                return Failure(Failure.Kind.NOT_FOUND, "No offline voice is installed on this phone.")
            }
            val params =
                Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, currentVolume)
                }
            // Under the lock stopNow() uses, so a reply stopped just before this point is never heard.
            val rc =
                synchronized(lock) {
                    if (done.isCompleted) return null
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
                }
            if (rc != TextToSpeech.SUCCESS) {
                return Failure(Failure.Kind.OTHER, "Couldn't start speaking.")
            }
            return done.await()
        } finally {
            synchronized(lock) {
                if (activeUtteranceId == utteranceId) {
                    activeUtteranceId = null
                    activeDone = null
                    activeOnStart = null
                    activeOnWords = null
                    activeText = ""
                }
            }
        }
    }

    override suspend fun playPcm(
        utteranceId: String,
        frame: AudioFrame,
        volume: Float,
        onFirstSound: () -> Unit,
    ): Failure? {
        if (frame.samples.isEmpty()) return null
        val minBytes = AudioTrack.getMinBufferSize(frame.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track =
            try {
                AudioTrack
                    .Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(frame.sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    ).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minBytes, frame.samples.size * 2))
                    .build()
            } catch (e: Exception) {
                return Failure(Failure.Kind.OTHER, "Audio output unavailable: ${e.message ?: e.javaClass.simpleName}")
            }
        synchronized(lock) {
            activeTrack = track
            currentVolume = volume
        }
        return try {
            track.setVolume(currentVolume)
            track.play()
            onFirstSound()
            val written = track.write(frame.samples, 0, frame.samples.size)
            if (written < 0) {
                Failure(Failure.Kind.OTHER, "Audio output failed (error $written).")
            } else {
                val frameMs = written * 1_000L / maxOf(frame.sampleRate, 1)
                val deadline = System.nanoTime() / 1_000_000L + frameMs + 500L
                while (synchronized(lock) { activeTrack === track } &&
                    track.playState == AudioTrack.PLAYSTATE_PLAYING &&
                    track.playbackHeadPosition < written &&
                    System.nanoTime() / 1_000_000L < deadline
                ) {
                    kotlinx.coroutines.delay(20)
                }
                null
            }
        } catch (e: Exception) {
            Failure(Failure.Kind.OTHER, "Audio output failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            synchronized(lock) { if (activeTrack === track) activeTrack = null }
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }

    override fun setVolume(volume: Float) {
        currentVolume = volume
        synchronized(lock) {
            activeTrack?.let { runCatching { it.setVolume(volume) } }
        }
    }

    override fun stopNow() {
        val done: CompletableDeferred<Failure?>?
        synchronized(lock) {
            done = activeDone
            activeTrack?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
            }
            tts?.let { runCatching { it.stop() } }
        }
        done?.complete(null)
    }

    override fun release() {
        stopNow()
        synchronized(lock) {
            tts?.let { runCatching { it.shutdown() } }
            tts = null
            readyDeferred = null
        }
    }

    private companion object {
        const val TTS_INIT_TIMEOUT_MS = 10_000L
    }
}
