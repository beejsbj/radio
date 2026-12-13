package dev.burooj.cockpitradio.voice

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process
import android.util.Log
import java.io.File

/**
 * How a call renders its replies (T-231). The defaults are what a call uses; in debug builds the
 * speech probe (`CallProbeService`) sets others to measure them on a locked phone.
 */
data class SpeechTuning(
    /** Render the first sentence on its own, so it can be heard before the rest is rendered. */
    val firstSentenceAlone: Boolean = false,
    /**
     * An [android.os.Process] priority for the thread that renders a reply and the speech models'
     * own threads, for the length of the reply. Null leaves them as they are.
     */
    val synthesisPriority: Int? = null,
    /** Hold an ADPF hint session over those threads while a reply renders. */
    val performanceHint: Boolean = false,
    /**
     * Play silence from the moment a reply arrives until its first audio ([OutputPrimer]), so a
     * locked phone runs the reply on its big cores. On for calls (T-231; provisional until it is
     * measured locked: set false to reverse).
     */
    val primeOutput: Boolean = true,
) {
    /** The pieces [text] is rendered in, in order. */
    fun pieces(text: String): List<String> = if (firstSentenceAlone) Sentences.firstAndRest(text) else listOf(text)
}

/** One spoken reply, timed from the moment it was handed to [VoiceFront.speak]. */
data class SpokenTiming(
    val utteranceId: String,
    /** Until the first audio was handed to the speaker; null when none was. */
    val firstAudioMs: Long?,
    /** Until the last audio was rendered. */
    val renderMs: Long,
    /** How long the reply's audio lasts. */
    val audioMs: Long,
    val chunks: Int,
    val failed: String?,
    /**
     * Times the reply's track ran dry while playing (`AudioTrack.getUnderrunCount`): gaps the
     * listener heard, when rendering fell behind playback. Null when there was no track.
     */
    val underruns: Int? = null,
)

object Sentences {
    // A sentence ends at . ! or ? (and any closing quotes or brackets), followed by a space.
    private val end = Regex("""[.!?]["')\]]*\s+""")

    /**
     * [text] as its first sentence and the rest, or whole when it is one sentence. A first sentence
     * shorter than [minFirst] characters ("Okay.") is joined to the next, so the first piece is never
     * too short to sound natural on its own.
     */
    fun firstAndRest(text: String, minFirst: Int = 12): List<String> {
        val trimmed = text.trim()
        var from = 0
        while (true) {
            val m = end.find(trimmed, from) ?: return listOf(trimmed)
            val cut = m.range.first + m.value.trimEnd().length
            if (cut >= minFirst) {
                val rest = trimmed.substring(cut).trim()
                return if (rest.isEmpty()) listOf(trimmed) else listOf(trimmed.substring(0, cut), rest)
            }
            from = m.range.last + 1
        }
    }
}

/**
 * The threads a reply renders on: the caller's, and the native threads the speech models started
 * when they loaded ([modelThreads], found by [threadIds] before and after). [during] applies a
 * [SpeechTuning]'s priority and hint session to them for one reply and undoes it afterwards.
 */
class SynthesisThreads(private val context: Context) {
    @Volatile var modelThreads: Set<Int> = emptySet()

    fun boost(tuning: SpeechTuning): Boost = Boost(tuning)

    inner class Boost(tuning: SpeechTuning) : AutoCloseable {
        private val tids = (modelThreads.filter { alive(it) } + Process.myTid()).distinct()
        private val saved = mutableMapOf<Int, Int>()
        private val session: PerformanceHintManager.Session?
        private var lastNs = System.nanoTime()

        init {
            tuning.synthesisPriority?.let { priority ->
                for (tid in tids) {
                    try {
                        saved[tid] = Process.getThreadPriority(tid)
                        Process.setThreadPriority(tid, priority)
                    } catch (e: Exception) {
                        Log.w(TAG, "priority $priority on $tid: ${e.message}")
                    }
                }
            }
            session = if (tuning.performanceHint) {
                try {
                    context.getSystemService(PerformanceHintManager::class.java)
                        ?.createHintSession(tids.toIntArray(), HINT_TARGET_NS)
                        .also { if (it == null) Log.w(TAG, "no hint session on this device") }
                } catch (e: Exception) {
                    Log.w(TAG, "hint session: ${e.message}")
                    null
                }
            } else {
                null
            }
        }

        /** A piece of audio is out: report how long it took, so the hint session can react. */
        fun chunk() {
            val now = System.nanoTime()
            session?.let { runCatching { it.reportActualWorkDuration(maxOf(1L, now - lastNs)) } }
            lastNs = now
        }

        override fun close() {
            session?.let { runCatching { it.close() } }
            for ((tid, priority) in saved) runCatching { Process.setThreadPriority(tid, priority) }
        }
    }

    companion object {
        private const val TAG = "RadioVoiceFront"
        // A reply's audio should keep pace with speech: about 100 ms of work per 100 ms of audio.
        private const val HINT_TARGET_NS = 100_000_000L

        /** The ids of this process's threads now. */
        fun threadIds(): Set<Int> =
            File("/proc/self/task").list()?.mapNotNull { it.toIntOrNull() }?.toSet() ?: emptySet()

        private fun alive(tid: Int) = File("/proc/self/task/$tid").exists()
    }
}
