package dev.burooj.cockpitradio.voice

import android.content.Context
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.SpeakerEmbedder
import audio.soniqo.speech.SpeakerEmbedderConfig
import kotlin.math.log10

/**
 * The phone's voice printer: soniqo's ReDimNet2-B6 (MIT, 51.2 MB, downloaded once Burooj chooses to
 * enrol; app/speech/UPSTREAM.md). Native: [close] frees it.
 */
class SpeakerPrint private constructor(private val embedder: SpeakerEmbedder) : VoicePrinter {
    override val model = MODEL
    override val dimension get() = embedder.dimension
    override val minimumSamples get() = embedder.minimumSamples

    override fun print(samples: FloatArray): FloatArray = embedder.embed(samples, samples.size, AudioInput.SAMPLE_RATE)

    override fun close() = embedder.close()

    companion object {
        /** The model and the commit it is pinned to in soniqo's ModelManager. A print made by any
         *  other is stale, and Burooj is asked to enrol again. */
        const val MODEL = "ReDimNet2-B6-ONNX-FP32@e911e3f063899805f3d94ee5d1db53fff8e9f3e8"

        /** About this many bytes to download before the first enrolment. */
        const val DOWNLOAD_BYTES = 51_224_520L

        fun ready(context: Context) = ModelManager.areSpeakerEmbeddingModelsReady(context)

        /** Loads the model, which must be on the phone. Throws when it can't. */
        fun load(context: Context): SpeakerPrint =
            SpeakerPrint(SpeakerEmbedder(SpeakerEmbedderConfig(ModelManager.speakerEmbeddingModelDir(context))))
    }
}

/**
 * Turning an enrolment reading into Burooj's voice print (T-216). The reading lives only in memory;
 * what is kept is the print.
 *
 * The quiet stretches come out first ([speechOnly]); then the speech is cut into [PIECE_SAMPLES]
 * pieces (a last piece under the model's minimum is left out), each is printed and scaled to length 1,
 * and their mean direction is the print. A reading must hold [MIN_SPEECH_SAMPLES] of speech, and
 * every piece must sound like every other ([OwnVoiceCheck.THRESHOLD]), so a reading with someone
 * else in it is refused rather than averaged in.
 */
object Enrolment {
    /** The passage the enrolment screen asks Burooj to read: about fifteen seconds aloud. */
    const val PASSAGE = "The radio on my desk talks to the bots I work with. " +
        "When I call one by name it listens, and when I turn to someone in the room it lets them be. " +
        "This is my voice, reading slowly and clearly, so the radio knows it's me."

    const val MIN_SPEECH_SAMPLES = 6 * AudioInput.SAMPLE_RATE
    const val MAX_SAMPLES = 30 * AudioInput.SAMPLE_RATE
    const val PIECE_SAMPLES = 3 * AudioInput.SAMPLE_RATE

    sealed interface Outcome {
        data class Enrolled(val profile: OwnVoiceProfile) : Outcome
        /** Not kept; [why] is for Burooj. */
        data class Refused(val why: String) : Outcome
    }

    fun enrol(reading: FloatArray, printer: VoicePrinter, now: Long): Outcome {
        val speech = speechOnly(reading)
        if (speech.size < MIN_SPEECH_SAMPLES) {
            return Outcome.Refused("That was under ${MIN_SPEECH_SAMPLES / AudioInput.SAMPLE_RATE} seconds of speech. Read the whole passage.")
        }
        val pieces = Prints.pieces(speech, PIECE_SAMPLES).filter { it.size >= printer.minimumSamples }
        val prints = try {
            pieces.map { Prints.unit(printer.print(it)) ?: return Outcome.Refused("The voice model gave no print. Try again.") }
        } catch (e: Exception) {
            return Outcome.Refused("The voice model failed: ${e.message ?: e.javaClass.simpleName}")
        }
        if (prints.isEmpty()) return Outcome.Refused("No speech to learn from. Try again.")
        val sum = FloatArray(printer.dimension)
        for (p in prints) {
            if (p.size != sum.size) return Outcome.Refused("The voice model gave prints of the wrong size.")
            for (i in sum.indices) sum[i] += p[i]
        }
        val mean = Prints.unit(sum) ?: return Outcome.Refused("No speech to learn from. Try again.")
        // Every piece must sound like every other: a second voice in the reading is refused, not averaged in.
        val consistent = prints.indices.all { i -> (i + 1 until prints.size).all { j -> Prints.closeness(prints[i], prints[j]) >= OwnVoiceCheck.THRESHOLD } }
        if (!consistent) {
            return Outcome.Refused("Parts of the reading didn't sound like the rest. Try again somewhere quiet, on your own.")
        }
        return Outcome.Enrolled(OwnVoiceProfile(
            model = printer.model,
            dimension = printer.dimension,
            vector = mean.toList(),
            enrolledAt = now,
            speechSeconds = speech.size / AudioInput.SAMPLE_RATE.toFloat(),
        ))
    }

    /**
     * [audio] without its quiet frames: a 32 ms frame stays when it is within [SPEECH_RANGE_DB] of the
     * reading's loud level (the 90th percentile of frame levels) and above [FLOOR_DB].
     */
    fun speechOnly(audio: FloatArray): FloatArray {
        val frame = AudioInput.FRAME
        val n = audio.size / frame
        if (n == 0) return FloatArray(0)
        val levels = DoubleArray(n) { i ->
            var sum = 0.0
            for (j in i * frame until (i + 1) * frame) sum += audio[j] * audio[j].toDouble()
            10 * log10(sum / frame + 1e-12)
        }
        val loud = levels.sortedArray()[((n - 1) * 0.9).toInt()]
        val keep = maxOf(FLOOR_DB, loud - SPEECH_RANGE_DB)
        val kept = (0 until n).filter { levels[it] >= keep }
        val out = FloatArray(kept.size * frame)
        kept.forEachIndexed { k, i -> System.arraycopy(audio, i * frame, out, k * frame, frame) }
        return out
    }

    /** Root-mean-square level of [audio] in dB, for the screen's meter. */
    fun level(audio: FloatArray, count: Int): Float {
        if (count <= 0) return -100f
        var sum = 0.0
        for (i in 0 until count) sum += audio[i] * audio[i].toDouble()
        return (10 * log10(sum / count + 1e-12)).toFloat()
    }

    private const val FLOOR_DB = -55.0
    private const val SPEECH_RANGE_DB = 25.0
}

/**
 * The audio of the stretch of speech being said in a hands-free call, for the own-voice check
 * (T-216). Memory only. It keeps [LEAD_SAMPLES] of what came before the detector heard speech begin,
 * so the first syllable is judged too; [end] drops the detector's own trailing silence.
 */
internal class StretchAudio(private val maxSamples: Int = MAX_SAMPLES) {
    private val lead = FloatArray(LEAD_SAMPLES)
    private var leadTotal = 0L
    private val stretch = FloatArray(maxSamples)
    private var count = 0
    private var capturing = false
    private var ended = false

    @Synchronized
    fun append(frame: FloatArray, n: Int) {
        if (capturing && !ended) {
            val take = minOf(n, maxSamples - count)
            if (take > 0) System.arraycopy(frame, 0, stretch, count, take)
            count += maxOf(take, 0)
        }
        for (i in 0 until n) lead[((leadTotal + i) % LEAD_SAMPLES).toInt()] = frame[i]
        leadTotal += n
    }

    /** The detector heard speech begin: capture from the lead-in on. */
    @Synchronized
    fun begin() {
        val have = minOf(leadTotal, LEAD_SAMPLES.toLong()).toInt()
        for (i in 0 until have) stretch[i] = lead[((leadTotal - have + i) % LEAD_SAMPLES).toInt()]
        count = have
        capturing = true
        ended = false
    }

    /** The detector heard [silenceSamples] of silence: the stretch is over. */
    @Synchronized
    fun end(silenceSamples: Int) {
        if (!capturing || ended) return
        ended = true
        count = maxOf(0, count - silenceSamples)
    }

    /** The stretch's audio, once; null if none was being captured. */
    @Synchronized
    fun take(): FloatArray? {
        if (!capturing) return null
        capturing = false
        ended = false
        return stretch.copyOf(count).also { count = 0 }
    }

    @Synchronized
    fun reset() {
        capturing = false
        ended = false
        count = 0
    }

    companion object {
        const val LEAD_SAMPLES = AudioInput.SAMPLE_RATE / 2
        const val MAX_SAMPLES = 30 * AudioInput.SAMPLE_RATE
    }
}
