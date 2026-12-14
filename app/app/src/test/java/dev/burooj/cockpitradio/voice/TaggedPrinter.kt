package dev.burooj.cockpitradio.voice

/**
 * A voice printer for tests (T-216): the "voice" of a stretch is the sign of its mean sample, so a test
 * makes Burooj's audio with [buroojs] and anyone else's with [someoneElses]. Burooj prints as (1, 0),
 * anyone else as (0, 1): closeness 1 to his own print, 0 to the other.
 */
class TaggedPrinter(
    override val model: String = SpeakerPrint.MODEL,
    override val minimumSamples: Int = 2 * AudioInput.SAMPLE_RATE,
    private val fails: Boolean = false,
) : VoicePrinter {
    override val dimension = 2
    val printed = mutableListOf<Int>()
    var closed = false

    override fun print(samples: FloatArray): FloatArray {
        if (fails) throw IllegalStateException("the model failed")
        printed += samples.size
        val mean = samples.sum() / samples.size
        return if (mean > 0) floatArrayOf(3f, 0f) else floatArrayOf(0f, 2f)
    }

    override fun close() {
        closed = true
    }

    companion object {
        fun buroojs(seconds: Double) = FloatArray((seconds * AudioInput.SAMPLE_RATE).toInt()) { if (it % 2 == 0) 0.3f else -0.1f }
        fun someoneElses(seconds: Double) = FloatArray((seconds * AudioInput.SAMPLE_RATE).toInt()) { if (it % 2 == 0) -0.3f else 0.1f }
        fun silence(seconds: Double) = FloatArray((seconds * AudioInput.SAMPLE_RATE).toInt())

        val profile = OwnVoiceProfile(SpeakerPrint.MODEL, 2, listOf(1f, 0f), enrolledAt = 0, speechSeconds = 12f)
    }
}
