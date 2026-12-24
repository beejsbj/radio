package dev.burooj.cockpitradio.voice

import android.media.AudioAttributes
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** What a short sound tells him, so he needn't look at the phone to know where things stand. */
enum class Sound {
    /** Radio is listening. */
    LISTENING,

    /** It stopped listening. */
    STOPPED_LISTENING,

    /** It has his words and is on it. */
    WORKING,

    /** Still working. */
    STILL_WORKING,

    /** Done, with nothing to say about it. */
    DONE,

    FAILED,
}

/**
 * Plays [Sound]s: a few soft notes each, made here. They go through [PlayedSound] like Radio's voice, so the microphone
 * can take them out again. While Radio speaks they are skipped, since the voice already says it's there.
 */
class Sounds(
    private val ownVoice: OwnVoice,
    openTrack: (Int) -> PcmTrack = ReplyPlayer.speaker(attributes()),
) {
    private val player = ReplyPlayer(openTrack, ownVoice.sound)

    @Synchronized
    fun play(sound: Sound) {
        if (ownVoice.talking()) return
        player.stop()
        player.play(notes(sound), RATE)
        // Frees the speaker once heard.
        player.finish()
    }

    /** Radio is about to speak, or he wants quiet. */
    @Synchronized
    fun stop() = player.stop()

    private class Note(
        val hz: Double,
        val ms: Int,
        val loudness: Double = 1.0,
    )

    companion object {
        internal const val RATE = 24_000
        private const val LOUDNESS = 0.14

        private fun attributes() =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

        private val NOTES =
            mapOf(
                Sound.LISTENING to listOf(Note(659.0, 80), Note(880.0, 130)),
                Sound.STOPPED_LISTENING to listOf(Note(880.0, 80, 0.7), Note(659.0, 130, 0.7)),
                Sound.WORKING to listOf(Note(587.0, 70, 0.8)),
                Sound.STILL_WORKING to listOf(Note(440.0, 60, 0.45), Note(0.0, 70), Note(440.0, 60, 0.45)),
                Sound.DONE to listOf(Note(784.0, 70), Note(1047.0, 160)),
                Sound.FAILED to listOf(Note(392.0, 140), Note(294.0, 240)),
            )

        /** Notes swell and fade, so they never click. */
        internal fun notes(sound: Sound): ShortArray {
            val out = ArrayList<Short>()
            for (note in NOTES.getValue(sound)) {
                val samples = RATE * note.ms / 1_000
                for (i in 0 until samples) {
                    val edge = min(min(i, samples - i) / (RATE * 0.012), 1.0)
                    val tail = 1 - 0.6 * i / samples
                    out += (sin(2 * PI * note.hz * i / RATE) * edge * tail * note.loudness * LOUDNESS * 32_767).toInt().toShort()
                }
            }
            return out.toShortArray()
        }
    }
}
