package dev.burooj.cockpitradio.cues

import dev.burooj.cockpitradio.call.Cue

/**
 * What each cue says (T-219), and the name its audio file is kept under.
 *
 * "Switching to <bot>" is one cue per bot ("Switching to Rose."), not "switching to" plus a name:
 * one clip has natural rhythm, plays with no gap, and the bot list is short and comes from the
 * backend, so a new bot only means one more small clip rendered the next time the app has the
 * list. A split cue would save a handful of clips and cost a seam in every switch.
 */
object CueCatalog {
    /** One clip to render: [key] names its file, [text] is what Hermes says. */
    data class Spec(val key: String, val text: String)

    /** A bot that has a switching cue. */
    data class Named(val id: String, val name: String)

    fun key(cue: Cue, botId: String? = null): String = when (cue) {
        Cue.HeardYou -> "heard-you"
        Cue.Working -> "working"
        Cue.Done -> "done"
        Cue.Switching -> "switching-" + safe(botId ?: "unknown")
        Cue.NeedsYesOrNo -> "needs-yes-or-no"
        Cue.SwitchedToDirect -> "switched-to-direct"
        Cue.NoSignal -> "no-signal"
    }

    fun text(cue: Cue, botName: String? = null): String = when (cue) {
        Cue.HeardYou -> "Heard you."
        Cue.Working -> "Working on it."
        Cue.Done -> "Done."
        Cue.Switching -> "Switching to ${botName ?: "another bot"}."
        Cue.NeedsYesOrNo -> "Needs a yes or no."
        Cue.SwitchedToDirect -> "Switching to direct mode."
        Cue.NoSignal -> "No signal."
    }

    /** Every clip to have ready: one per fixed cue, and a switching cue for each of [bots]. */
    fun specs(bots: List<Named>): List<Spec> {
        val fixed = Cue.entries.filter { it != Cue.Switching }.map { Spec(key(it), text(it)) }
        val switching = bots.distinctBy { it.id }.map { Spec(key(Cue.Switching, it.id), text(Cue.Switching, it.name)) }
        return fixed + switching
    }

    private fun safe(id: String) = id.lowercase().replace(Regex("[^a-z0-9_-]"), "_")
}
