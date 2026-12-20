package dev.burooj.cockpitradio.cues

import android.content.Context
import android.util.Log
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.SpeechSynthesisResult
import audio.soniqo.speech.SpeechSynthesizer
import audio.soniqo.speech.SpeechSynthesizerConfig
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.SpeechModels
import dev.burooj.cockpitradio.voice.VoiceAssets
import dev.burooj.cockpitradio.voice.VoiceChoice
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    // Serialize cache updates, but let a waiting Live reading take the speech
    // engine between clips. A single uncached batch can exceed the reply timeout.
    private val batches = Mutex()
    private val speech = Mutex()

    fun cache(context: Context) = CueCache(File(context.applicationContext.filesDir, "cues"))

    /**
     * Render what is missing for [voice] and [bots]. Does nothing, and loads no engine, when every
     * cue is already cached or the speech models aren't on the phone yet (they are fetched by the
     * first call, not here). Returns the keys rendered.
     */
    suspend fun ensureRendered(context: Context, voice: String, bots: List<CueCatalog.Named>): List<String> =
        withContext(Dispatchers.IO) {
            batches.withLock {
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
                    renderMissing(cache, specs, voice) { text, v ->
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

    internal suspend fun renderMissing(
        cache: CueCache, specs: List<CueCatalog.Spec>, voice: String, render: CueCache.Renderer,
    ): CueCache.Resolved =
        cache.ensureWithFallback(specs, ENGINE, voice, RadioSettings.DEFAULT_CUE_VOICE) { text, preset ->
            speech.withLock { render.render(text, preset) }
        }

    /** Read each offer or hand-off outcome with the models the call prepared, even with cues off.
     * Never start a download, cache the words or reuse a clip for another recipient. */
    suspend fun renderLocalSpeech(
        context: Context, engine: VoiceEngine, voice: String, text: String, rate: Int,
        synthesize: (SpeechSynthesizerConfig, String, String) -> SpeechSynthesisResult?,
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            renderReadySpeech(engine, voice, text, rate, readyModelDir = { selected ->
                if (SpeechModels.ready(context, selected)) ModelManager.modelDir(context, ttsModel = selected.model) else null
            }, synthesize = synthesize)
        }

    internal suspend fun renderReadySpeech(
        engine: VoiceEngine,
        voice: String,
        text: String,
        rate: Int,
        readyModelDir: (VoiceEngine) -> String?,
        synthesize: (SpeechSynthesizerConfig, String, String) -> SpeechSynthesisResult?,
    ): ByteArray? = speech.withLock {
        val modelDir = readyModelDir(engine) ?: return@withLock null
        val preset = VoiceChoice(VoiceAssets.availableVoices(engine, File(modelDir))).resolve(voice)
        val result = synthesize(SpeechSynthesizerConfig(modelDir = modelDir, ttsModel = engine.model), text, preset)
            ?: return@withLock null
        if (result.pcm16.size % 2 != 0) return@withLock null
        // Supertonic speaks at 44.1 kHz. Live plays raw mono PCM16 at 24 kHz.
        val pcm = when {
            result.sampleRate == rate -> result.pcm16
            engine == VoiceEngine.Supertonic && result.sampleRate == 44_100 -> {
                val samples = Wav.fromPcm16(result.sampleRate, result.pcm16).resampled(rate).samples
                ByteArray(samples.size * 2).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples) }
            }
            else -> return@withLock null
        }
        pcm.takeIf { it.any { sample -> sample.toInt() != 0 } }
    }

    /** The cues that are rendered now for [voice] and [bots], by key. */
    suspend fun load(context: Context, voice: String, bots: List<CueCatalog.Named>): Map<String, Clip> =
        withContext(Dispatchers.IO) { cache(context).load(CueCatalog.specs(bots), ENGINE, voice) }
}
