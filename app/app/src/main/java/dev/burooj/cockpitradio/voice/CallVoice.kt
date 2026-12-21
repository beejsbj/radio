package dev.burooj.cockpitradio.voice

import audio.soniqo.speech.SpeechSynthesisResult
import audio.soniqo.speech.SpeechSynthesizerConfig
import dev.burooj.cockpitradio.cues.CuePlayer
import kotlinx.coroutines.flow.SharedFlow

/**
 * What a call needs of its audio front: the models made ready, the microphone's gate, replies spoken and stopped, and
 * the cues. [VoiceFront] is the real one. A test gives a stand-in, so a whole [dev.burooj.cockpitradio.calling.CallRuntime]
 * runs with no native speech library (T-345).
 */
interface CallVoice {
    val cues: CuePlayer
    var tuning: SpeechTuning
    val spoken: SharedFlow<SpokenTiming>
    val isListening: Boolean

    /** Fetch and load the models; the listener hears `onReady` or `onModelsFailed`. */
    suspend fun prepare()
    /** Check again at recorder startup and after each blocking read. A hold invalidates this opening. */
    fun openGate(allowed: () -> Boolean = { true }): Boolean
    fun closeGate(dropTurn: Boolean = false)
    /**
     * Speak [text]. With [cutIfDucked], another app ducking it stops it so it can be read again.
     * Only a Live hand-off marked [verifiedResult] by the call engine gets Radio's result chime in Direct.
     * Call [beginPlayback] once as the track starts. False means the caller spoke first, so play nothing.
     */
    fun speak(
        utteranceId: String, text: String, voice: String,
        cutIfDucked: Boolean = false, verifiedResult: Boolean = false, beginPlayback: () -> Boolean = { true },
    )
    /** Buffer a mandatory Live reading off the audio thread. A prefix cannot authorize an answer. */
    fun synthesizeReading(config: SpeechSynthesizerConfig, text: String, voice: String): SpeechSynthesisResult? = null
    fun stopPlayback()

    /** Barge-in (T-217): turn the reply down while the call decides what Burooj said over it, or back up. */
    fun duck()
    fun unduck()
    fun turnEnded(at: Long, text: String)
    fun close()
}
