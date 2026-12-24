package dev.burooj.cockpitradio.wake

import audio.soniqo.speech.KeywordPhrase

/** Everything Radio is listening for right now. */
class WakePhrases(
    val names: List<WakeName>,
) {
    /** One entry for each spelling, and the name each of them means. */
    class Spelled(
        val phrases: List<KeywordPhrase>,
        private val names: Map<String, WakeName>,
    ) {
        fun nameOf(phrase: String): WakeName? = names[phrase]
    }

    /** Spells the names for the model. One it can't spell, or that sounds just like an earlier one, is left out. */
    fun spell(spelling: WakeSpelling): Spelled {
        val taken = HashSet<List<Int>>()
        val phrases = mutableListOf<KeywordPhrase>()
        val meant = HashMap<String, WakeName>()
        val spelled = names.filter { WakeSpelling.clean(it.name).isNotEmpty() }
        // Every name as written comes first, so other spellings can't push a name out.
        val asSaid = spelled.map { it to "HEY ${WakeSpelling.clean(it.name)}" } + spelled.flatMap { name -> name.otherWays().map { name to it } }
        for ((name, phrase) in asSaid) {
            if (phrases.size == MOST) break
            // One phrase over the limit would make the spotter refuse them all.
            val tokens = spelling.tokens(phrase)?.takeIf { it.size <= MOST_TOKENS } ?: continue
            if (!taken.add(tokens.toList())) continue
            phrases += KeywordPhrase(phrase, tokens, acousticThreshold = THRESHOLD, contextBoost = BOOST)
            meant[phrase] = name
        }
        return Spelled(phrases, meant)
    }

    private fun WakeName.otherWays(): List<String> {
        val main = WakeSpelling.clean(name)
        // "Hey" is often heard as "he", and may run into the name. Not with every spelling: "the auto..." is common.
        return heardAs.map(WakeSpelling::clean).filter { it.isNotEmpty() }.map { "HEY $it" } + "HE $main" + RUN_TOGETHER[main].orEmpty()
    }

    companion object {
        private val RUN_TOGETHER = mapOf("CPR" to listOf("HAZY PR", "HAZY P R"))

        // Measured on the S10 with sixteen computer voices: see the pull request for #116.
        const val THRESHOLD = 0.1f
        const val BOOST = 1.5f

        // The spotter's own limits.
        private const val MOST = 128
        private const val MOST_TOKENS = 128
    }
}
