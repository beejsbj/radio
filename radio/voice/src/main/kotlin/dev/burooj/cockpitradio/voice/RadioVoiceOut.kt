package dev.burooj.cockpitradio.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.os.Bundle
import android.os.ParcelFileDescriptor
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Abstraction for speaking text and playing raw PCM frames, so [RadioVoiceOut] is fully
 * unit-testable on the JVM without Android's `TextToSpeech` or `AudioTrack`.
 */
interface SpeakerBackend {
    /**
     * Speaks [text] in [voice] (null = default) at [volume] (0..1), after whatever is still playing.
     * Calls [onFirstSound] on the first sound and [onWordsHeard] as words are heard. Returns once the sound is made,
     * which is before it has been heard, so the next sentence is ready in time. `null` means success.
     */
    suspend fun speak(
        utteranceId: String,
        text: String,
        voice: String?,
        volume: Float,
        onFirstSound: () -> Unit,
        onWordsHeard: (String) -> Unit,
    ): Failure?

    /** Plays a raw mono 16-bit PCM frame at [volume] (0..1), after whatever is still playing. Returns at once. */
    suspend fun playPcm(
        utteranceId: String,
        frame: AudioFrame,
        volume: Float,
        onFirstSound: () -> Unit,
    ): Failure?

    /** Waits until everything has been heard. */
    suspend fun drain(): Failure? = null

    /** How much sound is made but not yet heard. */
    fun waitingMs(): Long = 0

    /** Applies a new playback volume (for `fade()` / `restore()`), to the word being spoken. */
    fun setVolume(volume: Float)

    /** Stops the currently playing utterance or PCM track immediately. */
    fun stopNow()

    fun release() {}
}

/**
 * [VoiceOut] implementation using Android's built-in offline [TextToSpeech] for text replies. That voice and raw PCM
 * frames both play through one [ReplyPlayer].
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
        AndroidTtsBackend(context.applicationContext, ownVoice.sound),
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

        /** Everything given to the voice so far, heard or not. */
        var fullTextSoFar = ""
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
        ownVoice.controls =
            object : OwnVoice.Controls {
                override fun fade() = this@RadioVoiceOut.fade()

                override fun restore() = this@RadioVoiceOut.restore()

                override fun stop() {
                    this@RadioVoiceOut.stop()
                }
            }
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
        ownVoice.quiet()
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
        val failure =
            try {
                // After a failure, what was already made is still heard before Radio says so.
                val failed = speakAll(item)
                val unheard = item.untilStopped { backend.drain() }
                failed ?: unheard
            } finally {
                ownVoice.quiet()
            }

        synchronized(lock) {
            if (item.closed || active !== item) return
            active = null
            rememberStopped(item.replyId)
            if (failure != null) {
                eventChannel.trySend(VoiceOutEvent.Failed(snapshotPlayback(item), failure))
            } else {
                eventChannel.trySend(VoiceOutEvent.Finished(item.replyId))
            }
            Log.i(TAG, "reply done id=${item.replyId} failed=${failure != null} ms=${elapsedMs(item)}")
        }
    }

    /** Gives every piece of [item] to the voice. Returns when the last one is made, or with what went wrong. */
    private suspend fun speakAll(item: ReplyQueueItem): Failure? {
        val pendingText = StringBuilder()
        var pendingVoice: String? = null

        suspend fun flushPendingText(): Failure? {
            val text = pendingText.toString()
            pendingText.setLength(0)
            return speechChunks(text).firstNotNullOfOrNull { speakChunk(item, it, pendingVoice) }
        }

        while (true) {
            val segment: Segment?
            val done: Boolean
            synchronized(lock) {
                if (item.closed || active !== item) return null
                segment = item.segments.removeFirstOrNull()
                done = segment == null && item.ended
            }
            when (segment) {
                is Segment.Text -> {
                    if (segment.voice != pendingVoice && pendingText.isNotEmpty()) flushPendingText()?.let { return it }
                    pendingVoice = segment.voice
                    pendingText.append(segment.value)
                    // Flush at sentence boundaries or when ending so streaming feels responsive.
                    if (endsWithSentence(pendingText)) flushPendingText()?.let { return it }
                }

                is Segment.Pcm -> {
                    if (pendingText.isNotEmpty()) flushPendingText()?.let { return it }
                    playFrame(item, segment.frame)?.let { return it }
                }

                null -> {
                    if (done) return if (pendingText.isEmpty()) null else flushPendingText()
                    waitForMore(item)?.let { return it }
                }
            }
        }
    }

    /** Waits for more pieces or the end. Once everything so far has been heard, Radio no longer counts as talking. */
    private suspend fun waitForMore(item: ReplyQueueItem): Failure? {
        val more = scope.async { wake.receive() }
        try {
            while (!more.isCompleted) {
                if (backend.waitingMs() == 0L) {
                    ownVoice.quiet()
                    more.await()
                } else {
                    withTimeoutOrNull(HEARD_POLL_MS) { more.join() }
                }
            }
        } finally {
            more.cancel()
        }
        return null
    }

    private suspend fun speakChunk(
        item: ReplyQueueItem,
        text: String,
        voice: String?,
    ): Failure? {
        // A long reply isn't made whole at once: he may stop it after a sentence.
        while (backend.waitingMs() > AHEAD_MS && !synchronized(lock) { item.closed }) delay(HEARD_POLL_MS)
        val before =
            synchronized(lock) {
                if (item.closed) return null
                item.fullTextSoFar.also { item.fullTextSoFar = TurnEndDecider.joinStretches(it, text) }
            }
        ownVoice.speaking(item.fullTextSoFar)
        return inTime(replyTimeoutMs, "Speech playback timed out.") {
            item.untilStopped {
                backend.speak(
                    utteranceId = "r-${item.replyId}-${utteranceIds.incrementAndGet()}",
                    text = text,
                    voice = voice,
                    volume = if (faded) DUCKED_VOLUME else FULL_VOLUME,
                    onFirstSound = { emitStartedIfNeeded(item) },
                    onWordsHeard = { heard ->
                        synchronized(lock) {
                            if (!item.closed) item.heardText = TurnEndDecider.joinStretches(before, heard)
                        }
                    },
                )
            }
        }
    }

    private suspend fun playFrame(
        item: ReplyQueueItem,
        frame: AudioFrame,
    ): Failure? {
        ownVoice.speaking(item.fullTextSoFar)
        return inTime(replyTimeoutMs, "Audio playback timed out.") {
            item.untilStopped {
                backend.playPcm(
                    utteranceId = "p-${item.replyId}-${utteranceIds.incrementAndGet()}",
                    frame = frame,
                    volume = if (faded) DUCKED_VOLUME else FULL_VOLUME,
                    onFirstSound = { emitStartedIfNeeded(item) },
                )
            }
        }
    }

    private suspend fun inTime(
        ms: Long,
        late: String,
        play: suspend () -> Failure?,
    ): Failure? {
        var failure: Failure? = null
        if (withTimeoutOrNull(ms) { failure = play() } == null) {
            backend.stopNow()
            return Failure(Failure.Kind.OTHER, late)
        }
        return failure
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

    private fun elapsedMs(item: ReplyQueueItem): Long = item.startedAtMs?.let { (clockMs() - it).coerceAtLeast(0L) } ?: 0L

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
        const val DUCKED_VOLUME = 0.1f
        private const val DEFAULT_REPLY_TIMEOUT_MS = 120_000L
        private const val MAX_STOPPED_IDS = 256
        private const val MAX_CHUNK_CHARS = 600
        private const val HEARD_POLL_MS = 50L

        /** How far ahead of the speaker sentences are made. */
        private const val AHEAD_MS = 15_000L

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
 * Android's built-in offline [TextToSpeech], played by Radio's own [ReplyPlayer].
 *
 * Android would play the speech itself, but then its volume can't change until the next sentence, and nobody knows what
 * the speaker is saying at any moment, which hearing him over it needs. So Android is asked to write the speech to a
 * file, that file is /dev/null, and the sound is taken as it is made. Nothing is stored.
 */
class AndroidTtsBackend(
    private val context: Context,
    played: PlayedSound = PlayedSound(),
) : SpeakerBackend {
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var readyDeferred: CompletableDeferred<Boolean>? = null

    /** The voice Radio speaks with when a reply doesn't name one. */
    private var usualVoice: Voice? = null
    private var active: Utterance? = null

    /** One sentence being made. Its callbacks come on a binder thread, in order. */
    private inner class Utterance(
        val id: String,
        val text: String,
        val onStart: () -> Unit,
        val onWords: (String) -> Unit,
    ) {
        val done = CompletableDeferred<Failure?>()
        val start = player.end
        var rate = 0
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var channels = 1

        init {
            player.mark(start) { onStart() }
        }

        fun sound(audio: ByteArray) {
            if (rate <= 0) return
            player.play(monoSamples(audio, encoding, channels), rate)
        }
    }

    private val attributes: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private val player =
        ReplyPlayer(
            openTrack = ReplyPlayer.speaker(attributes),
            played = played,
            onDone = { Log.i(TAG, "played ms=${it.playedMs} longestGapMs=${it.longestGapMs}") },
        )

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

    /** Under the lock [stopNow] uses, so a late callback can't start the sound again. */
    private fun current(
        id: String?,
        act: Utterance.() -> Unit,
    ) {
        synchronized(lock) { active?.takeIf { it.id == id }?.act() }
    }

    private val progressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onBeginSynthesis(
                utteranceId: String?,
                sampleRateInHz: Int,
                audioFormat: Int,
                channelCount: Int,
            ) {
                current(utteranceId) {
                    rate = sampleRateInHz
                    encoding = audioFormat
                    channels = channelCount
                }
            }

            override fun onAudioAvailable(
                utteranceId: String?,
                audio: ByteArray?,
            ) {
                if (audio != null) current(utteranceId) { sound(audio) }
            }

            override fun onRangeStart(
                utteranceId: String?,
                start: Int,
                end: Int,
                frame: Int,
            ) {
                current(utteranceId) {
                    if (end in 1..text.length) player.mark(this.start + frame) { onWords(text.substring(0, end)) }
                }
            }

            override fun onDone(utteranceId: String?) {
                current(utteranceId) {
                    player.mark(player.end) { onWords(text) }
                    done.complete(null)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(
                utteranceId: String?,
                errorCode: Int,
            ) {
                current(utteranceId) { done.complete(Failure(Failure.Kind.OTHER, "Speech playback failed (error $errorCode).")) }
            }

            override fun onStop(
                utteranceId: String?,
                interrupted: Boolean,
            ) {
                current(utteranceId) { done.complete(null) }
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
        val now = synchronized(lock) { Utterance(utteranceId, text, onFirstSound, onWordsHeard).also { active = it } }
        try {
            if (!runCatching { chooseVoice(engine, voice) }.getOrDefault(false)) {
                return Failure(Failure.Kind.NOT_FOUND, "No offline voice is installed on this phone.")
            }
            player.setVolume(volume)
            // Under the lock stopNow() uses, so a reply stopped just before this point is never heard.
            val rc =
                synchronized(lock) {
                    if (now.done.isCompleted) return null
                    ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY).use {
                        engine.synthesizeToFile(text, Bundle(), it, utteranceId)
                    }
                }
            if (rc != TextToSpeech.SUCCESS) return Failure(Failure.Kind.OTHER, "Couldn't start speaking.")
            return now.done.await()
        } finally {
            synchronized(lock) {
                if (active === now) active = null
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
        if (frame.sampleRate <= 0) return Failure(Failure.Kind.BAD_REQUEST, "Sound with no sample rate.")
        player.setVolume(volume)
        player.mark(player.end, onFirstSound)
        player.play(frame.samples, frame.sampleRate)
        return null
    }

    override suspend fun drain(): Failure? = player.drain()

    override fun waitingMs(): Long = player.waitingMs()

    override fun setVolume(volume: Float) = player.setVolume(volume)

    override fun stopNow() {
        synchronized(lock) {
            active?.done?.complete(null)
            active = null
            tts?.let { runCatching { it.stop() } }
        }
        player.stop()
    }

    override fun release() {
        stopNow()
        synchronized(lock) {
            tts?.let { runCatching { it.shutdown() } }
            tts = null
            readyDeferred = null
        }
    }

    internal companion object {
        private const val TAG = "RadioTtsBackend"
        private const val TTS_INIT_TIMEOUT_MS = 10_000L

        /** One channel of 16-bit sound, whatever the voice made. */
        fun monoSamples(
            audio: ByteArray,
            encoding: Int,
            channels: Int,
        ): ShortArray {
            val bytes = ByteBuffer.wrap(audio).order(ByteOrder.nativeOrder())
            val step = channels.coerceAtLeast(1)
            return when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> ShortArray(audio.size / step) { ((audio[it * step].toInt() and 0xFF) - 128 shl 8).toShort() }
                AudioFormat.ENCODING_PCM_FLOAT ->
                    ShortArray(audio.size / 4 / step) { (bytes.getFloat(it * step * 4).coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
                else -> ShortArray(audio.size / 2 / step) { bytes.getShort(it * step * 2) }
            }
        }
    }
}
