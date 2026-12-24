package dev.burooj.cockpitradio.voice

/**
 * Decides how long to wait after a VAD pause before committing a spoken turn.
 *
 * Combines three signals:
 * - Smart Turn v3.2 prosody probability (when available)
 * - Dangling-word / unfinished-punctuation heuristics, following Skysurf's `core/Ears.kt`
 *   (`HARD_ENDS` / `OPEN_ENDS`) and hermes-vox's `SemanticEndpoint.kt` (`DANGLING` set)
 * - Generous mid-sentence thinking tolerance so a ~3-second pause does not cut a sentence in half.
 *
 * All times are in milliseconds. Pure Kotlin so it is fully unit-tested on the JVM.
 */
object TurnEndDecider {
    /** Pause duration VAD uses to flag a candidate break in speech. */
    const val VAD_PAUSE_MS = 350L

    /** Wait after a pause when Smart Turn is very confident the turn is complete and text looks finished. */
    const val CONFIDENT_COMPLETE_WAIT_MS = 350L

    /** Wait after a pause when Smart Turn is moderately confident and text looks finished. */
    const val COMPLETE_WAIT_MS = 600L

    /** Fallback wait after a pause when Smart Turn is unavailable and text looks finished. */
    const val NO_MODEL_COMPLETE_WAIT_MS = 750L

    /**
     * Wait after a pause when Smart Turn thinks the speaker is still mid-thought (p < threshold).
     * Long enough to survive a 3-second thinking pause without splitting the turn.
     */
    const val INCOMPLETE_PROSODY_WAIT_MS = 3_900L

    /**
     * Wait after a pause when the text ends on a dangling word or trailing comma/ellipsis.
     * Long enough to survive a 3-second thinking pause without sending half a request.
     */
    const val DANGLING_TEXT_WAIT_MS = 4_200L

    /** How long "hold on" keeps a turn open. */
    const val HOLD_ON_WAIT_MS = 60_000L

    /** Wait after a noise-only / empty pause before closing the turn cleanly. */
    const val EMPTY_WAIT_MS = 350L

    /** Smart Turn probability threshold at or above which prosody sounds complete. */
    const val COMPLETE_THRESHOLD = 0.50f

    /** High-confidence Smart Turn threshold for snappy turn completion. */
    const val CONFIDENT_THRESHOLD = 0.70f

    /**
     * Words that rarely end a complete English request — conjunctions, articles, prepositions,
     * fillers, dangling auxiliaries/pronouns (from Skysurf Ears.kt and hermes-vox SemanticEndpoint.kt).
     * "on", "in" and "you" are left to Smart Turn: "turn the flashlight on" is a whole request.
     */
    private val DANGLING_WORDS =
        setOf(
            "and", "or", "but", "so", "because", "if", "then", "than", "that", "which", "who", "when",
            "while", "where", "the", "a", "an", "my", "your", "his", "her", "their", "our", "its",
            "of", "to", "with", "at", "for", "from", "by", "about", "into", "like",
            "um", "uh", "er", "erm", "hmm", "i", "we", "they", "he", "she", "is", "are",
            "was", "were", "be", "been", "do", "does", "did", "have", "has", "had", "will", "would",
            "can", "could", "should", "not", "very", "just", "also", "some", "maybe", "saying", "called",
        )

    private val WORD_SPLIT = Regex("""[^a-z']+""")

    /** Reason code for diagnostics (never contains spoken words). */
    enum class Reason {
        EMPTY,
        DANGLING_WORD,
        INCOMPLETE_PUNCTUATION,
        INCOMPLETE_PROSODY,
        COMPLETE_CONFIDENT,
        COMPLETE,
        COMPLETE_NO_MODEL,

        /** He said "send now" or "hold on". */
        COMMAND,
    }

    data class Decision(
        /** Additional milliseconds to wait from the pause moment before emitting `final = true`. */
        val waitMoreMs: Long,
        val reason: Reason,
    )

    /** True if [text] looks unfinished (ends on a dangling word, comma, dash, or ellipsis). */
    fun looksUnfinished(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.endsWith(",") || trimmed.endsWith("...") || trimmed.endsWith("…") || trimmed.endsWith("-") || trimmed.endsWith("—")) {
            return true
        }
        val lastWord =
            trimmed
                .lowercase()
                .split(WORD_SPLIT)
                .lastOrNull { it.isNotEmpty() }
                ?: return false
        return lastWord in DANGLING_WORDS
    }

    /**
     * How many extra milliseconds to wait after a VAD pause (measured from the start of the pause)
     * before committing [text].
     */
    fun decide(
        text: String,
        smartTurnProbability: Float?,
    ): Decision {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return Decision(EMPTY_WAIT_MS, Reason.EMPTY)
        }
        if (trimmed.endsWith(",") || trimmed.endsWith("...") || trimmed.endsWith("…") || trimmed.endsWith("-") || trimmed.endsWith("—")) {
            return Decision(DANGLING_TEXT_WAIT_MS, Reason.INCOMPLETE_PUNCTUATION)
        }
        if (looksUnfinished(trimmed)) {
            return Decision(DANGLING_TEXT_WAIT_MS, Reason.DANGLING_WORD)
        }
        if (smartTurnProbability == null) {
            return Decision(NO_MODEL_COMPLETE_WAIT_MS, Reason.COMPLETE_NO_MODEL)
        }
        return when {
            smartTurnProbability < COMPLETE_THRESHOLD -> Decision(INCOMPLETE_PROSODY_WAIT_MS, Reason.INCOMPLETE_PROSODY)
            smartTurnProbability >= CONFIDENT_THRESHOLD -> Decision(CONFIDENT_COMPLETE_WAIT_MS, Reason.COMPLETE_CONFIDENT)
            else -> Decision(COMPLETE_WAIT_MS, Reason.COMPLETE)
        }
    }

    /**
     * Combines two consecutive speech stretches inside one turn without duplicating spacing or
     * dropping a leading/trailing empty stretch.
     */
    fun joinStretches(
        existing: String,
        next: String,
    ): String {
        val a = existing.trim()
        val b = next.trim()
        return when {
            a.isEmpty() -> b
            b.isEmpty() -> a
            else -> "$a $b"
        }
    }
}
