package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.flow.Flow

/** Mono 16-bit PCM. Treat [samples] as read-only: the same frame may go to several readers. */
class AudioFrame(
    val samples: ShortArray,
    val sampleRate: Int,
)

/** The microphone and the speech recognition on the phone. */
interface VoiceIn {
    /**
     * Opens the microphone when collected and closes it when collection stops, which is the only way to end it early.
     * Turn follows turn until then. Collect one at a time, and not while an [AudioUse.OWNS_DEVICE] session is open.
     *
     * It never throws a failure: [VoiceInEvent.Failed] comes last and the flow ends.
     *
     * @param words recognise speech, giving [VoiceInEvent.Heard]. Off for an engine that recognises it itself.
     * @param audio also give the raw audio.
     */
    fun listen(
        words: Boolean = true,
        audio: Boolean = false,
    ): Flow<VoiceInEvent>
}

sealed interface VoiceInEvent {
    /** He started speaking. Comes before any [Heard] with the same [turnId]. */
    data class SpeechStarted(
        val turnId: String,
    ) : VoiceInEvent

    /**
     * What he has said in this turn so far. Each one replaces the one before, since partial words get corrected.
     *
     * [final] comes exactly once for each [SpeechStarted], and is the end of his turn: he is done, not just pausing.
     * Its text is empty when it was only noise.
     */
    data class Heard(
        val turnId: String,
        val text: String,
        val final: Boolean,
    ) : VoiceInEvent

    data class Audio(
        val frame: AudioFrame,
    ) : VoiceInEvent

    data class Failed(
        val failure: Failure,
    ) : VoiceInEvent
}

/**
 * The speaker. One reply plays at a time, in the order they came. Each is a run of [say] or [play] calls with one reply
 * ID, closed by [end]. No call waits for the sound.
 */
interface VoiceOut {
    /** One collector. Buffered, so nothing is missed between calls. */
    val events: Flow<VoiceOutEvent>

    /**
     * Adds [piece] to what is said in this reply. Speaking may start before the reply is complete.
     *
     * @param voice a bot's voice, as [Bot.voice]. Null, or one that can't be used, means Radio's own.
     */
    fun say(
        replyId: String,
        piece: String,
        voice: String? = null,
    )

    /** Adds ready-made sound to this reply. */
    fun play(
        replyId: String,
        frame: AudioFrame,
    )

    /** Nothing more is coming for this reply. Without it, [VoiceOutEvent.Finished] never comes. */
    fun end(replyId: String)

    /** Turns the voice down at once, because he may be speaking. It keeps playing. */
    fun fade()

    /** Undoes [fade], because he wasn't interrupting. */
    fun restore()

    /**
     * Silence now, and forget everything waiting. Later pieces of the stopped replies are ignored.
     *
     * @return what he heard of the reply that was playing, or null when none was.
     */
    fun stop(): Playback?
}

sealed interface VoiceOutEvent {
    /** The first sound. */
    data class Started(
        val replyId: String,
    ) : VoiceOutEvent

    /** Heard to its end. */
    data class Finished(
        val replyId: String,
    ) : VoiceOutEvent

    /** Cut off by [VoiceOut.stop]. */
    data class Stopped(
        val heard: Playback,
    ) : VoiceOutEvent

    data class Failed(
        val heard: Playback,
        val failure: Failure,
    ) : VoiceOutEvent
}

/**
 * How much of a reply actually came out of the speaker.
 *
 * @property text the words heard, to the nearest word that can be told. Null when only [ms] is known, as for raw audio.
 */
data class Playback(
    val replyId: String,
    val text: String?,
    val ms: Long,
)
