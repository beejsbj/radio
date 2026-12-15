package dev.burooj.cockpitradio.wake

import audio.soniqo.speech.KeywordPhrase
import audio.soniqo.speech.KeywordSpotter
import audio.soniqo.speech.KeywordSpotterConfig
import dev.burooj.cockpitradio.call.WakePhrase
import dev.burooj.cockpitradio.call.WakeRouting
import dev.burooj.cockpitradio.call.WakeTarget
import dev.burooj.cockpitradio.voice.CommandSpotter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * The wake phrases in the keyword bundle (T-220). `app/models/kws/build_bundle.py` writes them into
 * `keywords.json` from `wake-phrases.json`, each with its token ids and the bot it reaches, so the
 * phone has no phrase list of its own: a phrase is heard once the bundle holding it is on the phone.
 */
object WakeBundle {
    class Entry(val phrase: WakePhrase, val tokens: IntArray)

    /** The wake entries of a bundle's `keywords.json`; the call's command phrases are not among them. */
    fun parse(keywordsJson: String): List<Entry> {
        val all: JsonArray = Json.parseToJsonElement(keywordsJson).jsonArray
        return all.map { it.jsonObject }.filter { it.string("kind") == "wake" }.map { o ->
            Entry(
                WakePhrase(o.string("phrase")!!, botId = o.string("bot")!!, botName = o.string("name")!!),
                o.getValue("tokens").jsonArray.map { it.jsonPrimitive.int }.toIntArray(),
            )
        }
    }

    private fun JsonObject.string(key: String): String? = get(key)?.jsonPrimitive?.content
}

/**
 * The keyword spotter for the wake phrases, run by [WakeService] while no call is open. It is the same
 * model as the call's [CommandSpotter] (a bundle holds both phrase sets), loaded with the wake phrases
 * only, so a call's spotter never wakes a second call and the wake spotter never hears "send now".
 *
 * Feed it 16 kHz audio as it arrives; it answers with the bots whose wake phrases it heard.
 */
internal class WakeSpotter private constructor(private val spotter: KeywordSpotter, private val table: List<WakePhrase>) : LoadedSpotter {
    override fun push(samples: FloatArray, count: Int): List<WakeTarget> =
        spotter.pushAudio(samples, count).mapNotNull { WakeRouting.target(it.phrase, table) }

    override fun reset() = spotter.reset()

    override fun close() = spotter.close()

    companion object {
        // Provisional, like the command phrases' (CommandSpotter): a wake that fires on the wrong words starts a
        // call nobody wanted, so this starts a little stricter than the commands' 0.25. Burooj's own voice and a
        // headset hour's false-wake count (docs/proof/T-220) are what will tune it.
        private const val THRESHOLD = 0.3f
        private const val BOOST = 1.0f

        /**
         * The spotter, or null when the bundle on the phone holds no wake phrases (one built before T-220), is
         * damaged, or can't be loaded here. Never throws: Radio carries on without wake phrases (PR #37 round 2).
         */
        fun load(filesDir: File, onFailure: (Throwable) -> Unit = {}): WakeSpotter? = try {
            val dir = File(filesDir, CommandSpotter.DIR)
            val keywords = File(dir, "keywords.json").takeIf { it.isFile && File(dir, "config.json").isFile }
            val entries = keywords?.let { WakeBundle.parse(it.readText()) }?.takeIf { it.isNotEmpty() }
            if (entries == null) null else {
                val phrases = entries.map { KeywordPhrase(it.phrase.phrase, it.tokens, acousticThreshold = THRESHOLD, contextBoost = BOOST) }
                WakeSpotter(KeywordSpotter(KeywordSpotterConfig(dir.absolutePath, phrases)), entries.map { it.phrase })
            }
        } catch (e: Exception) {
            onFailure(e)
            null
        } catch (e: LinkageError) {
            // The keyword library itself is missing or the wrong build for this phone.
            onFailure(e)
            null
        }
    }
}

/** A loaded wake spotter, as [WakeService] holds it: frames in, bots out, and closed when the service stops. */
internal interface LoadedSpotter : MicCapture.Spotting, AutoCloseable

/**
 * Holds the wake spotter once it has loaded, however late. The bundle loads off the main thread; if the
 * service has stopped by the time it finishes, the spotter is closed at once rather than kept (nothing
 * would ever close it, and it holds the model's memory).
 */
internal class SpotterSlot<T : AutoCloseable> {
    private var value: T? = null
    private var closed = false

    @get:Synchronized
    val current: T? get() = value

    /** Keep [spotter]; false (and closed) when this slot has been closed already. A null offer is "nothing loaded". */
    @Synchronized
    fun offer(spotter: T?): Boolean {
        if (closed) {
            runCatching { spotter?.close() }
            return false
        }
        value = spotter
        return true
    }

    @Synchronized
    fun close() {
        closed = true
        value?.let { runCatching { it.close() } }
        value = null
    }
}
