package dev.burooj.cockpitradio.voice

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells whether words were said by him, from exactly the sound recognition made them from.
 *
 * It starts while he is still talking, as soon as there is enough to go by, so the answer is usually there before
 * recognition is done. One clear look at his voice is enough for a stretch: taking his words out because a television
 * joined in would be worse than letting a few of its words through.
 *
 * Recognition doesn't say which stretch its words belong to, only that one is done. When several are waiting, all of them
 * must be his: pairing them by order alone once let a television pass as him.
 *
 * The microphone loop calls [hear]; recognition calls the rest.
 *
 * @param printer loads the model, or gives null when it can't. Then every voice passes.
 */
class VoiceCheck(
    private val his: FloatArray,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long,
    private val printer: suspend () -> VoicePrinter?,
) {
    enum class Voice {
        HIS,
        OTHER,

        /** Too short to tell. */
        UNSURE,
    }

    private inner class Stretch {
        /** Sound not looked at yet, with a little from before it began. */
        val sound = ArrayDeque<FloatArray>().apply { addAll(lead) }
        var endedAtMs: Long? = null

        /** Recognition has come to it, so its words are next. */
        var reported = false
        val looks = mutableListOf<Deferred<Voice>>()

        @Volatile
        var his = false
    }

    private val lead = ArrayDeque<FloatArray>()
    private var open: Stretch? = null
    private val waiting = ArrayDeque<Stretch>()

    /** The same frames, in the same order, as recognition gets. */
    @Synchronized
    fun hear(frame: FloatArray) {
        lead.addLast(frame)
        if (lead.size > LEAD_FRAMES) lead.removeFirst()
        val stretch = open ?: return
        if (stretch.his) return
        stretch.sound.addLast(frame)
        if (stretch.sound.size == LOOK_FRAMES) look(stretch)
    }

    /** Recognition heard speech begin, so what came before has ended, though it may say so only later. */
    @Synchronized
    fun began() {
        open?.let(::close)
        // Words that never came must not leave every later stretch one behind.
        waiting.removeAll { stretch -> stretch.endedAtMs.let { it != null && clockMs() - it > STALE_MS } }
        open = Stretch()
    }

    /** Recognition has come to the end of the oldest stretch it hadn't got to, and will give the words for it. */
    @Synchronized
    fun paused() {
        val earlier = waiting.firstOrNull { !it.reported }
        if (earlier != null) {
            earlier.reported = true
            // Unless that one was forgotten: then this was the end of the open one.
            open?.endedAtMs = clockMs()
            return
        }
        val stretch = open ?: return
        open = null
        stretch.reported = true
        close(stretch)
    }

    private fun close(stretch: Stretch) {
        if (stretch.endedAtMs == null) stretch.endedAtMs = clockMs()
        // What is left over is only worth a look when there is nothing better to go by.
        if (!stretch.his && (stretch.looks.isEmpty() || stretch.sound.size >= SHORT_FRAMES)) look(stretch)
        waiting.addLast(stretch)
    }

    /** Whether the stretch being said now has already been recognised as his. */
    @Synchronized
    fun knownSoFar(): Boolean = (open ?: waiting.lastOrNull())?.his == true

    /** Whose words have just come. Waits for the answer, but not for long: then they pass. */
    suspend fun whose(): Voice {
        val stretches =
            synchronized(this) {
                val reported = waiting.filter { it.reported }
                waiting.remove(reported.firstOrNull())
                reported.ifEmpty { listOfNotNull(open) }
            }
        val startedAt = clockMs()
        val voices = stretches.map { voiceOf(it) }
        val voice =
            when {
                voices.any { it == Voice.OTHER } -> Voice.OTHER
                voices.any { it == Voice.HIS } -> Voice.HIS
                else -> Voice.UNSURE
            }
        Log.i(TAG, "voice $voice of ${stretches.size}, waited ${clockMs() - startedAt} ms")
        return voice
    }

    private suspend fun voiceOf(stretch: Stretch): Voice {
        if (stretch.his) return Voice.HIS
        val looks = synchronized(this) { stretch.looks.toList() }
        val seen = mutableListOf<Voice>()
        val inTime =
            withTimeoutOrNull(LONGEST_WAIT_MS) {
                for (look in looks) if (look.await().also(seen::add) == Voice.HIS) break
                true
            }
        return when {
            Voice.HIS in seen -> Voice.HIS
            inTime == null -> Voice.UNSURE
            Voice.OTHER in seen -> Voice.OTHER
            else -> Voice.UNSURE
        }
    }

    /** Looks at the sound so far, and begins collecting afresh. */
    private fun look(stretch: Stretch) {
        val sound = FloatArray(stretch.sound.sumOf { it.size })
        var at = 0
        for (frame in stretch.sound) {
            frame.copyInto(sound, at)
            at += frame.size
        }
        stretch.sound.clear()
        stretch.looks +=
            scope.async {
                val speech = VoicePrints.speechOnly(sound)
                val voice =
                    try {
                        val model = if (speech.size < LEAST_SPEECH) null else printer()
                        if (model == null) Voice.UNSURE else judge(VoicePrints.closeness(model.print(speech), his), speech.size)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "voice check failed: ${e.javaClass.simpleName}")
                        Voice.UNSURE
                    }
                if (voice == Voice.HIS) stretch.his = true
                voice
            }
    }

    private fun judge(
        closeness: Float,
        samples: Int,
    ): Voice {
        Log.i(TAG, "voice closeness=%.2f of %.1f s".format(closeness, samples / 16_000f))
        return judged(closeness, samples)
    }

    companion object {
        private const val TAG = "RadioVoiceCheck"

        /** Half a second from before, as recognition hears speech begin a little late. */
        private const val LEAD_FRAMES = 16

        /** Long enough to be sure of a voice, and early enough to be done before he is. */
        private const val LOOK_FRAMES = 63

        /** Half a second more than the pause itself: worth another look. */
        private const val SHORT_FRAMES = 40
        private const val LEAST_SPEECH = 6 * MicCapture.FRAME_SIZE
        private const val LONGEST_WAIT_MS = 1_500L
        private const val STALE_MS = 5_000L

        /**
         * The least closeness that counts as him. Short words are told apart less well, and losing his is worse than
         * hearing somebody else's, so they need less.
         */
        internal fun judged(
            closeness: Float,
            samples: Int,
        ): Voice {
            val seconds = samples.toFloat() / MicCapture.SAMPLE_RATE
            val next = LEAST_CLOSENESS.indexOfFirst { it.first >= seconds }
            val least =
                when (next) {
                    -1 -> LEAST_CLOSENESS.last().second
                    0 -> LEAST_CLOSENESS.first().second
                    else -> {
                        val (s0, c0) = LEAST_CLOSENESS[next - 1]
                        val (s1, c1) = LEAST_CLOSENESS[next]
                        c0 + (c1 - c0) * (seconds - s0) / (s1 - s0)
                    }
                }
            return if (closeness >= least) Voice.HIS else Voice.OTHER
        }

        /** Seconds of speech and closeness, from recordings of 26 people with echo and noise added: see the pull request. */
        private val LEAST_CLOSENESS = listOf(0.5f to 0.1f, 0.8f to 0.2f, 1.2f to 0.27f, 2f to 0.35f)
    }
}

/** Makes a [VoiceCheck] for each time Radio listens, and keeps the model between them, since loading it takes a while. */
class VoiceChecks(
    private val hisVoice: HisVoice,
    private val source: VoicePrintSource,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var model: VoicePrinter? = null
    private val loading = Mutex()

    /** Null while he hasn't taught Radio his voice. */
    fun start(scope: CoroutineScope): VoiceCheck? {
        val his = hisVoice.print ?: return null
        val own = CoroutineScope(scope.coroutineContext + dispatcher)
        own.launch { printer() }
        return VoiceCheck(his, own, clockMs, ::printer)
    }

    private suspend fun printer(): VoicePrinter? =
        loading.withLock {
            model ?: runCatching { source.open() }
                .onFailure { Log.w("RadioVoiceCheck", "no voice model, so every voice passes: ${it.javaClass.simpleName}") }
                .getOrNull()
                ?.also { model = it }
        }
}
