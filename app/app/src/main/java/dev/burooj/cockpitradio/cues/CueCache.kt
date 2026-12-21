package dev.burooj.cockpitradio.cues

import kotlinx.coroutines.CancellationException
import java.io.File
import java.security.MessageDigest

/**
 * The rendered cues, kept as WAV files in the app's storage, one per cue, so a call plays them
 * from memory with nothing left to synthesize (T-219).
 *
 * A file's name carries a short hash of what it was rendered from (engine, voice and text), so a
 * changed voice, engine or wording simply doesn't find the old file and renders anew; the stale
 * file of the same cue is removed then. [render] is the only part that needs the speech engine.
 */
class CueCache(private val dir: File) {
    /** What the speech engine returned for one phrase. */
    fun interface Renderer {
        suspend fun render(text: String, voice: String): Clip
    }

    data class Outcome(val rendered: List<String>, val kept: List<String>, val failed: Map<String, String>)

    /** The file [spec] has under [engine] and [voice]. */
    fun file(spec: CueCatalog.Spec, engine: String, voice: String): File =
        File(dir, "${spec.key}.${fingerprint(engine, voice, spec.text)}.wav")

    /** [outcome] of an [ensureWithFallback] and the voice that ended up used. */
    class Resolved(val voice: String, val outcome: Outcome)

    /**
     * Like [ensure], with [defaultVoice] as the way out when [voice] can't be rendered at all (an
     * unknown voice id fails every cue, and nothing was kept). One cue failing for another reason
     * doesn't change the voice.
     */
    suspend fun ensureWithFallback(specs: List<CueCatalog.Spec>, engine: String, voice: String, defaultVoice: String, renderer: Renderer): Resolved {
        val first = ensure(specs, engine, voice, renderer)
        if (voice == defaultVoice || first.rendered.isNotEmpty() || first.kept.isNotEmpty() || first.failed.isEmpty()) return Resolved(voice, first)
        return Resolved(defaultVoice, ensure(specs, engine, defaultVoice, renderer))
    }

    /** Whether every cue in [specs] has a file for [engine] and [voice] that is a clip. */
    fun isComplete(specs: List<CueCatalog.Spec>, engine: String, voice: String): Boolean =
        specs.all { spec -> file(spec, engine, voice).let { it.isFile && Wav.decode(it.readBytes()) != null } }

    /** Render every cue in [specs] that has no file yet for [engine] and [voice]. */
    suspend fun ensure(specs: List<CueCatalog.Spec>, engine: String, voice: String, renderer: Renderer): Outcome {
        dir.mkdirs()
        val rendered = mutableListOf<String>()
        val kept = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (spec in specs) {
            val target = file(spec, engine, voice)
            if (target.isFile && Wav.decode(target.readBytes()) != null) {
                kept += spec.key
                continue
            }
            target.delete() // a damaged file isn't a cue
            try {
                val clip = renderer.render(spec.text, voice).trimmed()
                require(clip.samples.isNotEmpty()) { "the engine returned no audio" }
                // Write beside and rename, so a stop mid-write never leaves half a cue behind.
                val tmp = File(dir, target.name + ".tmp")
                tmp.writeBytes(Wav.encode(clip))
                check(tmp.renameTo(target)) { "could not move ${tmp.name} into place" }
                rendered += spec.key
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed[spec.key] = e.message ?: e.javaClass.simpleName
            }
        }
        // Only a cue that now has its file in the new voice gives up its old ones: a failed render
        // leaves what was working.
        val done = (rendered + kept).toSet()
        removeStale(done, keep = specs.filter { it.key in done }.map { file(it, engine, voice).name }.toSet())
        return Outcome(rendered, kept, failed)
    }

    /**
     * The clips that exist now for [specs], by key. While a cue is being rendered in a new voice
     * (or wording), the newest file it had before stands in for it; a cue never rendered is left out.
     */
    fun load(specs: List<CueCatalog.Spec>, engine: String, voice: String): Map<String, Clip> =
        specs.mapNotNull { spec ->
            val exact = file(spec, engine, voice)
            val candidates = listOf(exact) + (dir.listFiles { f -> f.name.substringBefore('.') == spec.key && f.name.endsWith(".wav") && f != exact }
                ?.sortedByDescending { it.lastModified() } ?: emptyList())
            candidates.firstNotNullOfOrNull { f -> if (f.isFile) Wav.decode(f.readBytes())?.let { spec.key to it } else null }
        }.toMap()

    /**
     * Files of the cues in [keys] that were rendered from something else (an old voice, wording or leftovers).
     * shortcut: a removed bot's "switching-<id>" file is never pruned (about 70 KB each, bounded by the
     * bots there have ever been); prune it when the backend's bot list is known to be complete.
     */
    private fun removeStale(keys: Set<String>, keep: Set<String>) {
        dir.listFiles()?.forEach { f ->
            val key = f.name.substringBefore('.')
            if (key in keys && f.name !in keep) f.delete()
            if (f.name.endsWith(".tmp")) f.delete()
        }
    }

    private fun fingerprint(engine: String, voice: String, text: String): String =
        MessageDigest.getInstance("SHA-256").digest("$engine\n$voice\n$text".toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
}
