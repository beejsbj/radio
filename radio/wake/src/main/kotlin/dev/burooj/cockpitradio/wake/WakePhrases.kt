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
        for (name in names) {
            for (spelled in name.spellings) {
                val phrase = "HEY ${WakeSpelling.clean(spelled)}"
                if (phrase == "HEY " || phrases.size == MOST) continue
                val tokens = spelling.tokens(phrase) ?: continue
                if (!taken.add(tokens.toList())) continue
                phrases += KeywordPhrase(phrase, tokens, acousticThreshold = THRESHOLD, contextBoost = BOOST)
                meant[phrase] = name
            }
        }
        return Spelled(phrases, meant)
    }

    companion object {
        // Measured on ten computer voices: see the pull request for #116.
        const val THRESHOLD = 0.1f
        const val BOOST = 1.5f

        /** The spotter's own limit. */
        private const val MOST = 128
    }
}
