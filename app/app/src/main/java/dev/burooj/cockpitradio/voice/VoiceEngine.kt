package dev.burooj.cockpitradio.voice

import audio.soniqo.speech.TtsModel
import dev.burooj.cockpitradio.backend.Bot

/**
 * The speech engines Radio can speak a bot's reply with (spec: Audio front). Both sit behind the
 * speech SDK's one synthesis interface (`SpeechPipeline.synthesizeStreaming`), so the call speaks
 * through [VoiceFront] whichever is chosen; only the models and the voice ids differ.
 *
 * The engine is chosen by how fast and how good it sounds on the S23+ (T-212). The timing is in
 * docs/research/2026-12-13-voice-bakeoff.md. The listening, which timing cannot do, is Burooj's.
 */
enum class VoiceEngine(
    /** The id the backend's bot list uses for this engine's voices (`Bot.voice`). */
    val id: String,
    val label: String,
    internal val model: TtsModel,
) {
    Kokoro("kokoro", "Kokoro 82M", TtsModel.KOKORO_SHORT_TURN),
    Supertonic("supertonic", "Supertonic 3", TtsModel.SUPERTONIC);

    /** The voice id this engine speaks [bot] in, or "" for the engine's own default voice. */
    fun voiceFor(bot: Bot): String = bot.voice[id].orEmpty()

    companion object {
        /**
         * What a call speaks with unless told otherwise: Kokoro, from T-212's bake-off on the S23+
         * (docs/research/2026-12-13-voice-bakeoff.md, 20 samples per engine, phone locked). Median
         * time to first audio 10.4 s against Supertonic's 17.5 s; fastest 1.6 s against 13.0 s.
         * Supertonic is steadier (p90 17.6 s against 20.3 s), but both ran about six times slower
         * than real time with the process confined to the little cores, so this is provisional
         * until the run is repeated with the screen on and Burooj has listened.
         */
        val Default = Kokoro

        fun fromId(id: String?): VoiceEngine? = entries.firstOrNull { it.id == id }
    }
}
