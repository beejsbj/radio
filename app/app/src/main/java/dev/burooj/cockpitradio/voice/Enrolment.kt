package dev.burooj.cockpitradio.voice

import android.content.Context
import dev.burooj.cockpitradio.call.OwnVoice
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
 * The audio of each stretch of speech in a hands-free call, for the own-voice check (T-216). Memory
 * only. A stretch is captured from when the detector hears speech begin ([begin]), with
 * [LEAD_SAMPLES] of what came before so the first syllable is judged too, to when it hears the pause
 * ([end]), less the detector's own trailing silence. Its transcript comes later, and the next stretch
 * can begin before it does, so finished stretches wait in line, and each transcript [take]s the oldest.
 *
 * The recogniser's events carry no index, so that pairing is by order alone, and a transcript that
 * never comes (or comes twice) would put the rest out of step. So a transcript is not judged on one
 * stretch: [take] also gives every stretch still waiting, and the voice check passes it only if
 * all of them are Burooj's (PR #45 round 3). Out of step, a line of his is lost, and that is the usual
 * cost; it is not a guarantee. A stretch that has waited [STALE_MS] for its transcript is let go
 * ([onLetGo] is told how many, as a count), which ends a slip: transcripts come within about 2 s of
 * their pause.
 *
 * Another voice can still pass as Burooj's, in two known cases (T-283 item 3; whether to close them,
 * at the cost of more of his lines, is Burooj's decision; neither has been seen on the phone):
 *  1. The other voice's transcript arrives more than [STALE_MS] after its pause. Its stretch has been
 *     let go, so the transcript is paired with the next stretch to finish, and if that is Burooj's the
 *     words pass as his.
 *  2. A transcript of his never arrives, and then the other voice's arrives while its own stretch is
 *     still open (before its pause). It takes his waiting stretch, which no one else is waiting with.
 *
 * A stretch whose audio isn't all here can't pass. One that began while the gate was shut, and any from
 * before the gate shut ([shut]), have none. One longer than [maxSamples] (PR #45, Sonnet F2: the recogniser's
 * pipeline sets no cap on a stretch's length) keeps its first [maxSamples] and is marked [Stretch.tooLong]:
 * the check can say whether that part is Burooj's, which decides whether he is told it was too long (T-283),
 * but the stretch never passes. Each still waits in its place.
 * At most [MAX_WAITING] waiting stretches keep their audio; older ones keep their place without it.
 */
internal class StretchAudio(private val maxSamples: Int = MAX_SAMPLES, private val onLetGo: (Int) -> Unit = {}) {
    /** One finished stretch: its call-clock span, and its audio, null when it can't be judged. A [tooLong]
     *  stretch's audio is only its first part. */
    class Stretch(val startedAt: Long, val endedAt: Long, audio: FloatArray?, val tooLong: Boolean = false) {
        @Volatile var audio: FloatArray? = audio
            internal set

        /** Its own voice, once checked. Only the turn model's thread reads or writes it. */
        var voice: OwnVoice? = null
    }

    /** What a transcript that just came in is judged on: its own stretch, if one has finished, and
     *  every other stretch still waiting for its transcript. */
    class Pairing(val own: Stretch?, val waiting: List<Stretch>)

    private val lead = FloatArray(LEAD_SAMPLES)
    private var leadTotal = 0L
    private val capture = FloatArray(maxSamples)
    private var count = 0
    private var whole = false
    private var tooLong = false
    private var startedAt: Long? = null
    private var latest = Long.MIN_VALUE
    private val finished = ArrayDeque<Stretch>()

    @Synchronized
    fun append(frame: FloatArray, n: Int) {
        if (startedAt != null) {
            val take = minOf(n, maxSamples - count)
            if (take > 0) System.arraycopy(frame, 0, capture, count, take)
            count += maxOf(take, 0)
            // What was kept is still held, but the stretch is marked: the rest was never checked (T-283 item 2).
            if (take < n) tooLong = true
        }
        for (i in 0 until n) lead[((leadTotal + i) % LEAD_SAMPLES).toInt()] = frame[i]
        leadTotal += n
    }

    /** The detector heard speech begin at [at]: capture from the lead-in on. [heard] is false when
     *  the gate is shut, so the stretch's audio won't all arrive. While a stretch is already being
     *  captured this is the same stretch, as one transcript will come for it. */
    @Synchronized
    fun begin(at: Long, heard: Boolean) {
        seen(at)
        if (startedAt != null) return
        val have = minOf(leadTotal, LEAD_SAMPLES.toLong()).toInt()
        for (i in 0 until have) capture[i] = lead[((leadTotal - have + i) % LEAD_SAMPLES).toInt()]
        count = have
        whole = heard
        tooLong = false
        startedAt = at
    }

    /** The detector heard the pause that began at [at], after [silenceSamples] of silence: the
     *  stretch is over, and waits for its transcript. */
    @Synchronized
    fun end(at: Long, silenceSamples: Int) {
        seen(at)
        val from = startedAt ?: return
        // A stretch that ran past the buffer ends where the buffer does, so none of its kept part is the silence.
        val audio = if (whole) capture.copyOf(if (tooLong) count else maxOf(0, count - silenceSamples)) else null
        finish(Stretch(from, maxOf(from, at), audio, tooLong))
    }

    /**
     * What the transcript that just came in at [now] is judged on, taking its own stretch (the
     * oldest waiting) out of line. With none finished, a stretch still open is that transcript's:
     * it is taken unjudged, and its pause then makes no stretch of its own.
     */
    @Synchronized
    fun take(now: Long = latest): Pairing {
        seen(now)
        val before = finished.size
        finished.removeAll { now - it.endedAt > STALE_MS }
        if (finished.size < before) onLetGo(before - finished.size)
        val own = finished.removeFirstOrNull()
        if (own == null && startedAt != null) drop()
        return Pairing(own, finished.toList())
    }

    /** The gate shut, or opened again: what was heard before can't be judged. Transcripts may still
     *  come for those stretches, so they keep their places, without their audio; one still open
     *  ends here (Hydrogen 1: the stretch after it is captured afresh). */
    @Synchronized
    fun shut() {
        startedAt?.let { from -> finish(Stretch(from, maxOf(from, latest), null)) }
        finished.forEach { it.audio = null }
    }

    /** How many stretches' audio is held now, open or waiting: for tests. */
    @Synchronized
    fun audioHeld(): Int = finished.count { it.audio != null } + if (startedAt != null && whole) 1 else 0

    /** The call is over: nothing is kept. */
    @Synchronized
    fun clear() {
        finished.forEach { it.audio = null }
        finished.clear()
        drop()
        lead.fill(0f)
    }

    private fun finish(stretch: Stretch) {
        drop()
        finished.addLast(stretch)
        // Bounded however long the transcripts take: the oldest let go of their audio, then their place.
        finished.filter { it.audio != null }.dropLast(MAX_WAITING).forEach { it.audio = null }
        var pushedOut = 0
        while (finished.size > MAX_PLACES) { finished.removeFirst(); pushedOut++ }
        if (pushedOut > 0) onLetGo(pushedOut)
    }

    private fun drop() {
        capture.fill(0f, 0, count)
        count = 0
        startedAt = null
    }

    private fun seen(at: Long) {
        if (at > latest) latest = at
    }

    companion object {
        const val LEAD_SAMPLES = AudioInput.SAMPLE_RATE / 2
        const val MAX_SAMPLES = 30 * AudioInput.SAMPLE_RATE

        /**
         * Waiting stretches that keep their audio: at most this many times 30 s of it, 7.7 MB as 16 kHz floats.
         * The memory held is more than that (T-283 item 4): the capture buffer is always allocated (1.92 MB), so
         * the worst case at rest is about 9.6 MB; and a stretch whose transcript is in but not yet checked has
         * left the line and is not counted here, so while the check runs there can be 1.92 MB more for each.
         */
        const val MAX_WAITING = 4

        /** Waiting stretches kept at all. */
        const val MAX_PLACES = 16

        /**
         * How long a stretch waits for its transcript before it is let go (T-283 item 1; provisional). Transcripts
         * took 0.35 to 1.6 s after the pause on the S23+, so this leaves about three times the longest seen. It is
         * also how long a slip in the pairing can last while Burooj talks on without a lull: a stretch that never
         * got its transcript stays one place ahead until it is this old. The trade-off cuts both ways (item 3 below,
         * in the class doc): lower, a transcript that is only late is let go sooner, so case 1 is reachable from a
         * shorter delay; but case 2 needs his unpaired stretch to still be waiting, and its window shrinks with this
         * (10 s to 5 s). The ticket allowed 4 to 5 s; 5 s keeps three times the slowest transcript seen (1.6 s).
         */
        const val STALE_MS = 5_000L
    }
}
