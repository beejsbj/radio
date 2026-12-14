package dev.burooj.cockpitradio.voice

import audio.soniqo.speech.KeywordPhrase
import audio.soniqo.speech.KeywordSpotter
import audio.soniqo.speech.KeywordSpotterConfig
import dev.burooj.cockpitradio.call.Keyword
import org.json.JSONArray
import java.io.File

/**
 * The keyword spotter for Radio's command phrases, "send now" and "hold on" (spec user story 17).
 *
 * The model is k2-fsa's GigaSpeech keyword-spotting Zipformer as sherpa-onnx publishes it
 * (Apache-2.0), rearranged by `app/models/kws/build_bundle.py` into the layout soniqo's own
 * streaming keyword spotter reads, and pushed to the phone by `app/proof/push-private-files.sh`
 * (see `docs/dev.md`; it is not downloaded by the app). The bundle's `keywords.json` holds each phrase's tokens in
 * the model's own vocabulary. Wake phrases join with T-220.
 *
 * Feed it the call's 16 kHz audio as it arrives; it answers with the phrases it heard.
 */
class CommandSpotter private constructor(private val spotter: KeywordSpotter) : AutoCloseable {
    fun push(samples: FloatArray, count: Int = samples.size): List<Keyword> =
        spotter.pushAudio(samples, count).mapNotNull { PHRASES[it.phrase] }

    fun reset() = spotter.reset()

    override fun close() = spotter.close()

    companion object {
        const val DIR = "models_kws"

        // "radio that felt off" is T-214's marker. A bundle built before it holds only the first two;
        // then the marker counts from the transcript alone (CallEngine).
        private val PHRASES = mapOf(
            "send now" to Keyword.SendNow,
            "hold on" to Keyword.HoldOn,
            "radio that felt off" to Keyword.ThatFeltOff,
        )

        // Not tuned: these values fired on every synthetic command file on the S23+
        // (docs/proof/T-213). Burooj's own voice may need them changed.
        private const val THRESHOLD = 0.25f
        private const val BOOST = 1.0f

        /** The spotter, or null when its bundle isn't on the phone. */
        fun load(filesDir: File): CommandSpotter? {
            val dir = File(filesDir, DIR)
            val keywords = File(dir, "keywords.json").takeIf { it.isFile && File(dir, "config.json").isFile } ?: return null
            val json = JSONArray(keywords.readText())
            val phrases = (0 until json.length()).map { i ->
                val o = json.getJSONObject(i)
                val tokens = o.getJSONArray("tokens")
                KeywordPhrase(
                    phrase = o.getString("phrase"),
                    tokens = IntArray(tokens.length()) { tokens.getInt(it) },
                    acousticThreshold = THRESHOLD,
                    contextBoost = BOOST,
                )
            }.filter { it.phrase in PHRASES }
            if (phrases.isEmpty()) return null
            return CommandSpotter(KeywordSpotter(KeywordSpotterConfig(dir.absolutePath, phrases)))
        }
    }
}
