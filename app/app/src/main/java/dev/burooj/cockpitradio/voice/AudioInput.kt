package dev.burooj.cockpitradio.voice

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * A source of call audio in place of the microphone: 16 kHz mono float frames, delivered as they
 * arrive on a background thread. Only [FileInput], for the debug build's latency proof; real calls
 * use the microphone inside [VoiceFront].
 */
interface AudioInput {
    /** Start delivering frames to [onFrame]; answer a problem to show, or null once started. */
    fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String?

    fun stop()

    /** Suspend until the input has delivered its last frame after [stop]. */
    suspend fun awaitStopped() = Unit

    /** The call engine ended a turn at [at] (call time) holding [text]. */
    fun turnEnded(at: Long, text: String) = Unit

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME = 512
    }
}

/**
 * Debug builds only: plays WAV files (16 kHz mono 16-bit PCM) into the call in place of the
 * microphone, in real time, for T-213's end-of-turn latency proof on the phone. Burooj's voice is
 * never used for it: the files are synthetic speech, pushed into the app's private files.
 *
 * Each file is one utterance. After it, silence follows (as a quiet room would) until the call
 * engine ends the turn or [turnTimeoutMs] passes; then a gap, then the next file. For each file it
 * logs one `RadioTurnProof` line: where the speech ended (the last sample above a small threshold),
 * when each turn ended, and the difference. When every file has played it calls [onDone].
 */
class FileInput(
    private val files: List<File>,
    private val clock: () -> Long,
    private val onDone: () -> Unit,
    private val turnTimeoutMs: Long = 12_000,
    private val gapMs: Long = 1_500,
) : AudioInput {
    private var job: Job? = null
    private val turns = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, String>>()

    override fun start(scope: CoroutineScope, onFrame: (FloatArray, Int) -> Unit): String? {
        if (files.isEmpty()) return "No proof audio files"
        job = scope.launch(Dispatchers.IO) {
            val frame = FloatArray(AudioInput.FRAME)
            val frameMs = AudioInput.FRAME * 1000.0 / AudioInput.SAMPLE_RATE
            val startedAt = clock()
            var pushed = 0L
            // Push one frame of audio, paced like a microphone: a frame arrives once its 32 ms
            // have passed. Returns the call time it was delivered.
            suspend fun push(samples: FloatArray, from: Int, n: Int): Long {
                frame.fill(0f)
                System.arraycopy(samples, from, frame, 0, n)
                pushed++
                val due = startedAt + (pushed * frameMs).toLong()
                val wait = due - clock()
                if (wait > 0) delay(wait)
                onFrame(frame, AudioInput.FRAME)
                return clock()
            }
            val silence = FloatArray(AudioInput.FRAME)
            suspend fun silenceFor(ms: Long, until: () -> Boolean = { false }) {
                val end = clock() + ms
                while (isActive && clock() < end && !until()) push(silence, 0, AudioInput.FRAME)
            }
            silenceFor(gapMs)
            for (file in files) {
                if (!isActive) break
                val pcm = try {
                    readWav(file)
                } catch (e: Exception) {
                    Log.w(TAG, "utterance=${file.name} unreadable: ${e.message}")
                    continue
                }
                val speechEnd = lastLoudSample(pcm)
                turns.clear()
                var speechEndAt = -1L
                var i = 0
                while (i < pcm.size && isActive) {
                    val n = minOf(AudioInput.FRAME, pcm.size - i)
                    val deliveredAt = push(pcm, i, n)
                    if (speechEnd in i until i + n) {
                        // The frame left the "microphone" at its end; speech ended inside it.
                        speechEndAt = deliveredAt - ((i + AudioInput.FRAME - speechEnd) * 1000L / AudioInput.SAMPLE_RATE)
                    }
                    i += n
                }
                silenceFor(turnTimeoutMs) { turns.any { it.first >= speechEndAt } }
                val ended = turns.toList()
                val after = ended.firstOrNull { it.first >= speechEndAt }
                val cut = ended.filter { it.first < speechEndAt }
                Log.i(
                    TAG,
                    "utterance=${file.name} speechEndMs=$speechEndAt " +
                        (if (after != null) "turnEndMs=${after.first} latencyMs=${after.first - speechEndAt} " else "turnEndMs=none ") +
                        "cutBefore=${cut.size} text=\"${(cut.map { it.second } + listOfNotNull(after?.second)).joinToString(" | ")}\"",
                )
                silenceFor(gapMs)
            }
            Log.i(TAG, "done files=${files.size}")
            onDone()
        }
        return null
    }

    override fun turnEnded(at: Long, text: String) {
        turns += at to text
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        const val TAG = "RadioTurnProof"

        fun readWav(file: File): FloatArray {
            val bytes = file.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
            var pos = 12
            var rate = 0
            var channels = 0
            var bits = 0
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4)
                val size = b.getInt(pos + 4)
                val body = pos + 8
                when (id) {
                    "fmt " -> {
                        require(b.getShort(body).toInt() == 1) { "not PCM" }
                        channels = b.getShort(body + 2).toInt()
                        rate = b.getInt(body + 4)
                        bits = b.getShort(body + 14).toInt()
                    }
                    "data" -> {
                        require(rate == AudioInput.SAMPLE_RATE && channels == 1 && bits == 16) {
                            "need 16 kHz mono 16-bit, got $rate Hz $channels ch $bits bit"
                        }
                        val n = minOf(size, bytes.size - body) / 2
                        return FloatArray(n) { b.getShort(body + it * 2) / 32768f }
                    }
                }
                pos = body + size + (size and 1)
            }
            error("no data chunk")
        }

        fun lastLoudSample(pcm: FloatArray, threshold: Float = 0.02f): Int {
            for (i in pcm.indices.reversed()) if (abs(pcm[i]) > threshold) return i + 1
            return 0
        }
    }
}
