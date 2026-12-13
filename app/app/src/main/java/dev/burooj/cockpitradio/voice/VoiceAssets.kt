package dev.burooj.cockpitradio.voice

import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Kokoro's English voices beyond `af_heart`. The speech SDK downloads one voice per language, and
 * its only English voice is `af_heart`; Radio wants a different voice for each bot, so it fetches
 * the other English presets itself, next to the SDK's own files, from the same Hugging Face
 * revision of soniqo's Kokoro bundle. Each file is 1 KB. The SDK never deletes files it did not
 * list, so they survive its cache checks; a cache the SDK clears is simply filled again.
 *
 * Keep [KOKORO_ENGLISH_VOICES] in step with the plugin's catalogue (`plugin/cockpit/voices.py`).
 * Supertonic needs nothing extra: its ten voice styles are part of the SDK's download.
 */
object VoiceAssets {
    /** The revision of `soniqo/Kokoro-82M-ONNX` the SDK's own Kokoro files come from (`KokoroPack.MULTILINGUAL`). */
    const val KOKORO_REVISION = "b561586381f1b212a8d6bd2a46483e04f54f4ebf"

    val KOKORO_ENGLISH_VOICES = listOf(
        "af_alloy", "af_bella", "af_heart", "af_nicole", "af_sky",
        "am_adam", "am_michael", "bf_emma", "bm_george",
    )

    fun kokoroVoiceUrl(voice: String): String =
        "https://huggingface.co/soniqo/Kokoro-82M-ONNX/resolve/$KOKORO_REVISION/voices/$voice.bin"

    /**
     * The voices [engine] can speak from [modelDir] right now: Kokoro's complete voice files, or
     * Supertonic's voice styles. A half-written or empty file doesn't count, and a missing folder
     * means no voices, so every bot is then spoken in the engine's default voice ([VoiceChoice]).
     */
    fun availableVoices(engine: VoiceEngine, modelDir: File): Set<String> = when (engine) {
        VoiceEngine.Kokoro -> voiceFiles(File(modelDir, "voices"), ".bin") { it.length() == VOICE_BYTES.toLong() }
        VoiceEngine.Supertonic -> voiceFiles(File(modelDir, "voice_styles"), ".json") { it.length() > 0 }
    }

    private fun voiceFiles(dir: File, extension: String, complete: (File) -> Boolean): Set<String> =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(extension) && complete(it) }
            .map { it.name.removeSuffix(extension) }
            .toSet()

    /** A Kokoro voice is 256 float32 values. */
    private const val VOICE_BYTES = 1024

    /**
     * Download any of [voices] missing from [modelDir]`/voices` and return the ones now present. A
     * voice that cannot be fetched is left out of the result, and the engine speaks that bot in its
     * default voice instead.
     */
    fun ensureKokoroVoices(
        modelDir: File,
        voices: Collection<String> = KOKORO_ENGLISH_VOICES,
        client: OkHttpClient = OkHttpClient(),
        urlOf: (String) -> String = ::kokoroVoiceUrl,
    ): Set<String> {
        val dir = File(modelDir, "voices").apply { mkdirs() }
        val present = mutableSetOf<String>()
        for (voice in voices) {
            val file = File(dir, "$voice.bin")
            if (file.length() == VOICE_BYTES.toLong()) {
                present += voice
                continue
            }
            val tmp = File(dir, "$voice.bin.tmp")
            val fetched = runCatching {
                client.newCall(Request.Builder().url(urlOf(voice)).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val bytes = response.body.bytes()
                    if (bytes.size != VOICE_BYTES) return@use false
                    tmp.writeBytes(bytes)
                    tmp.renameTo(file)
                }
            }.getOrDefault(false)
            if (fetched) present += voice else tmp.delete()
        }
        return present
    }
}
