package dev.burooj.cockpitradio.voice

/**
 * Raises quiet speech to a normal level before speech detection. The S10's recognition microphone hears someone a
 * metre away at about 0.4% of full scale, where detection starts late and loses the first words.
 *
 * It follows the loudest recent sound: louder at once, so a sudden voice is never distorted, and quieter slowly, so
 * the level doesn't pump between words. A knock or a tap lasts one frame and is forgotten, so it can't hide what is said
 * after it.
 */
class SpeechLevel(
    private val maxGain: Float = defaultMaxGain,
) {
    private var recentPeak = 0f
    private var lastPeak = 0f
    private var gain = 1f

    /** Scales [frame] in place. */
    fun raise(frame: FloatArray) {
        val peak = frame.maxOfOrNull { kotlin.math.abs(it) } ?: return
        recentPeak = maxOf(minOf(peak, lastPeak), recentPeak * DECAY_PER_FRAME)
        lastPeak = peak
        val next = (TARGET_PEAK / maxOf(recentPeak, peak, 1e-6f)).coerceIn(1f, maxOf(1f, maxGain))
        // Turning down happens at once; turning up is spread over the frame.
        val from = minOf(gain, next)
        for (i in frame.indices) frame[i] *= from + (next - from) * i / frame.size
        gain = next
    }

    companion object {
        const val TARGET_PEAK = 0.3f

        /** Halves in about two seconds of 32 ms frames. */
        const val DECAY_PER_FRAME = 0.989f

        /** Debug builds change this to compare with and without. */
        @Volatile
        var defaultMaxGain: Float = 30f
    }
}
