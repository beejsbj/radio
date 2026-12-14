package dev.burooj.cockpitradio.voice

import android.content.Context
import dev.burooj.cockpitradio.call.OwnVoice
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Burooj's enrolled voice (T-216): a voice print, never audio. [vector] is the unit-length mean of
 * the prints of his enrolment reading; [model] and [dimension] say which model made it, so a print
 * from another model is never compared with this one's ([OwnVoiceStore.State.Stale]).
 */
@Serializable
data class OwnVoiceProfile(
    val model: String,
    val dimension: Int,
    val vector: List<Float>,
    /** Wall-clock milliseconds when he enrolled. */
    val enrolledAt: Long,
    /** How many seconds of his speech the print was made from. */
    val speechSeconds: Float,
) {
    init {
        require(vector.size == dimension) { "a print of ${vector.size} numbers for a model of $dimension" }
    }
}

/** What makes a voice print from 16 kHz mono speech: soniqo's ReDimNet2-B6 on the phone
 *  ([SpeakerPrint]), a stand-in in tests. */
interface VoicePrinter : AutoCloseable {
    /** Which model, at which revision: a print is only ever compared with one from the same model. */
    val model: String
    val dimension: Int

    /** The fewest samples [print] takes; shorter speech is repeated to fill it. */
    val minimumSamples: Int

    /** One print of [samples]. Throws if it can't make one. */
    fun print(samples: FloatArray): FloatArray

    override fun close() = Unit
}

/** Arithmetic on voice prints. */
internal object Prints {
    /** [v] scaled to length 1, or null when it has no direction (all zeros, or not finite). */
    fun unit(v: FloatArray): FloatArray? {
        var sum = 0.0
        for (x in v) {
            if (!x.isFinite()) return null
            sum += x * x.toDouble()
        }
        val length = sqrt(sum)
        if (length < 1e-6) return null
        return FloatArray(v.size) { (v[it] / length).toFloat() }
    }

    /** Cosine closeness of two unit-length prints: 1 the same direction, 0 unrelated. */
    fun closeness(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "prints of ${a.size} and ${b.size} numbers" }
        var dot = 0.0
        for (i in a.indices) dot += a[i] * b[i].toDouble()
        return dot.toFloat()
    }

    /** [samples] repeated until it holds at least [minimum], as the model itself fills its window. */
    fun filled(samples: FloatArray, minimum: Int): FloatArray {
        if (samples.size >= minimum || samples.isEmpty()) return samples
        return FloatArray(minimum) { samples[it % samples.size] }
    }

    /** [samples] cut into ceil(size / [window]) even pieces of at most [window] samples each. */
    fun pieces(samples: FloatArray, window: Int): List<FloatArray> {
        if (samples.size <= window) return listOf(samples)
        val n = ceil(samples.size / window.toDouble()).toInt()
        return (0 until n).map { i ->
            samples.copyOfRange((i.toLong() * samples.size / n).toInt(), ((i + 1L) * samples.size / n).toInt())
        }
    }
}

/**
 * The own-voice check (T-216): is a stretch of a call's speech Burooj's enrolled voice?
 *
 * A stretch longer than the model's [WINDOW_SAMPLES] window is cut into even pieces, and every piece
 * must pass, so a second voice that carries on from his for a window's length doesn't ride along.
 * Each piece is printed and compared with his print; the stretch passes when the lowest closeness
 * reaches [threshold]. It fails closed: with no printer (the model didn't load), under
 * [MIN_SAMPLES] of audio, or any failure to print, the answer is [OwnVoice.Unjudged], which the gate
 * treats like someone else.
 */
class OwnVoiceCheck(
    private val printer: VoicePrinter?,
    profile: OwnVoiceProfile,
    val threshold: Float = THRESHOLD,
) {
    private val enrolled = profile.vector.toFloatArray()
    private val sameModel = printer != null && printer.model == profile.model && printer.dimension == profile.dimension

    /** The answer, and the lowest closeness when there was one (for tuning, never with words). */
    data class Result(val voice: OwnVoice, val score: Float? = null)

    fun judge(samples: FloatArray): Result {
        val p = printer?.takeIf { sameModel } ?: return Result(OwnVoice.Unjudged)
        if (samples.size < MIN_SAMPLES) return Result(OwnVoice.Unjudged)
        var lowest = Float.MAX_VALUE
        for (piece in Prints.pieces(samples, WINDOW_SAMPLES)) {
            val print = try {
                Prints.unit(p.print(Prints.filled(piece, p.minimumSamples)))
            } catch (e: Exception) {
                null
            } ?: return Result(OwnVoice.Unjudged)
            if (print.size != enrolled.size) return Result(OwnVoice.Unjudged)
            lowest = minOf(lowest, Prints.closeness(print, enrolled))
        }
        return Result(if (lowest >= threshold) OwnVoice.Burooj else OwnVoice.SomeoneElse, lowest)
    }

    companion object {
        /**
         * The lowest cosine closeness that counts as Burooj. Provisional: chosen, not measured. Tune
         * it from real scores on the S23+ (docs/proof/T-216/README.md, the calibration recipe).
         */
        const val THRESHOLD = 0.40f

        /** Under half a second of audio (with the detector's lead-in) is too little to judge. */
        const val MIN_SAMPLES = AudioInput.SAMPLE_RATE / 2

        /** ReDimNet2-B6 looks at 6 s at a time; longer audio would be cropped to its centre. */
        const val WINDOW_SAMPLES = 6 * AudioInput.SAMPLE_RATE
    }
}

/**
 * Where Burooj's voice print is kept: one small JSON file in the app's no-backup storage, on the
 * phone only. Never audio. [state] says whether there is one, and whether it fits today's model.
 */
class OwnVoiceStore(private val dir: File, private val currentModel: String = SpeakerPrint.MODEL) {
    sealed interface State {
        data object None : State
        data class Enrolled(val profile: OwnVoiceProfile) : State
        /** Made by another model: never compared, so the gate is off until he enrols again. */
        data class Stale(val profile: OwnVoiceProfile) : State
        /** There, but it won't read: the gate is off until he enrols again, and the Feel page says so
         *  rather than "Not enrolled" (PR #45 round 2, Hydrogen 6, Sonnet F4). */
        data object Damaged : State
    }

    private val file get() = File(dir, FILE)

    fun state(): State {
        if (!file.exists()) return State.None
        val profile = read() ?: return State.Damaged
        return if (profile.model == currentModel) State.Enrolled(profile) else State.Stale(profile)
    }

    /** The print a call checks against, when there is a usable one. */
    fun usable(): OwnVoiceProfile? = (state() as? State.Enrolled)?.profile

    @Synchronized
    fun save(profile: OwnVoiceProfile) {
        dir.mkdirs()
        val tmp = File(dir, "$FILE.tmp")
        tmp.writeText(json.encodeToString(OwnVoiceProfile.serializer(), profile))
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("couldn't keep the voice print")
        }
    }

    @Synchronized
    fun delete() {
        dir.deleteRecursively()
    }

    private fun read(): OwnVoiceProfile? = try {
        json.decodeFromString(OwnVoiceProfile.serializer(), file.readText())
    } catch (e: Exception) {
        // A damaged print is never used: he is asked to enrol again.
        null
    }

    companion object {
        const val DIR = "own_voice"
        private const val FILE = "voice-print.json"
        private val json = Json { ignoreUnknownKeys = true }

        /** The app's store, in no-backup storage. */
        fun of(context: Context) = OwnVoiceStore(File(context.noBackupFilesDir, DIR))
    }
}
