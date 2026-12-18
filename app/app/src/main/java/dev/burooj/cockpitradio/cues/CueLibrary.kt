package dev.burooj.cockpitradio.cues

import android.content.Context
import android.util.Log
import audio.soniqo.speech.SpeechSynthesizer
import audio.soniqo.speech.SpeechSynthesizerConfig
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.SpeechModels
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Renders Hermes's cues with the phone's own speech engine (on-phone Kokoro, from the models the
 * call already uses) and keeps them in `files/cues` (T-219). Nothing here calls a paid service.
 *
 * Rendering happens ahead of time, never when a cue must play: when a call starts and when the
 * voice or the bot list changes, off the audio path, one pass at a time. Cues the cache is still
 * missing are skipped when they come due; a call never waits for one.
 */
object CueLibrary {
    private const val TAG = "RadioCues"

    /** Names the speech engine and model profile the clips come from; a different engine renders anew. */
    const val ENGINE = "kokoro-short-turn"

    private val one = Mutex()

    fun cache(context: Context) = CueCache(File(context.applicationContext.filesDir, "cues"))

    /**
     * Render what is missing for [voice] and [bots]. Does nothing, and loads no engine, when every
     * cue is already cached or the speech models aren't on the phone yet (they are fetched by the
     * first call, not here). Returns the keys rendered.
     */
    suspend fun ensureRendered(context: Context, voice: String, bots: List<CueCatalog.Named>): List<String> =
        withContext(Dispatchers.IO) {
            one.withLock {
                val cache = cache(context)
                val specs = CueCatalog.specs(bots)
                if (cache.isComplete(specs, ENGINE, voice)) return@withLock emptyList()
                if (!SpeechModels.ready(context)) {
                    Log.i(TAG, "cues not rendered yet: speech models aren't on the phone")
                    return@withLock emptyList()
                }
                val modelDir = SpeechModels.store.fetch(context, VoiceEngine.Default).await()
                val startedAt = System.nanoTime()
                // A standalone synthesizer on the same model files the call uses: no second download.
                val synth = SpeechSynthesizer(SpeechSynthesizerConfig(modelDir = modelDir))
                val resolved = try {
                    cache.ensureWithFallback(specs, ENGINE, voice, RadioSettings.DEFAULT_CUE_VOICE) { text, v ->
                        val r = synth.synthesize(text, "en", v)
                        Wav.fromPcm16(r.sampleRate, r.pcm16)
                    }
                } finally {
                    synth.close()
                }
                val outcome = resolved.outcome
                if (resolved.voice != voice) {
                    // The engine has no such voice: use the default, and stop trying the unknown one.
                    Log.w(TAG, "the speech engine can't speak voice '$voice'; using the default voice")
                    RadioSettings.of(context).setCueVoice(resolved.voice)
                }
                Log.i(
                    TAG,
                    "rendered ${outcome.rendered.size} cues (voice='${voice.ifEmpty { "default" }}') in " +
                        "${(System.nanoTime() - startedAt) / 1_000_000} ms; kept ${outcome.kept.size}; failed ${outcome.failed}",
                )
                outcome.rendered
            }
        }

    /** Consent uses the phone's cue voice, even with optional cues off. Never substitute
     * a previous wording or a clip for another recipient. Only a fixed app prompt is rendered. */
    suspend fun renderQuestion(context: Context, voice: String, text: String, rate: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            one.withLock {
                if (!SpeechModels.ready(context)) return@withLock null
                val modelDir = SpeechModels.store.fetch(context, VoiceEngine.Default).await()
                val synth = SpeechSynthesizer(SpeechSynthesizerConfig(modelDir = modelDir))
                try {
                    val result = synth.synthesize(text, "en", voice)
                    result.pcm16.takeIf { result.sampleRate == rate && it.any { sample -> sample.toInt() != 0 } }
                } finally {
                    synth.close()
                }
            }
        }

    /** The cues that are rendered now for [voice] and [bots], by key. */
    suspend fun load(context: Context, voice: String, bots: List<CueCatalog.Named>): Map<String, Clip> =
        withContext(Dispatchers.IO) { cache(context).load(CueCatalog.specs(bots), ENGINE, voice) }
}
