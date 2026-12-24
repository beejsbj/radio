package dev.burooj.cockpitradio.voice

/**
 * Classifies words spoken while Radio is replying so acknowledgements don't cut the reply off,
 * short stop cues silence it without sending a fake question, and real requests interrupt and go through.
 *
 * Original Radio implementation inspired by the three-way classification idea described in
 * issue #116 (hermes-vox's `Overlap` design).
 */
object OverlapClassifier {
    enum class Kind {
        /** Listener acknowledgement ("mm-hm", "uh-huh", "yeah", "right"). Keep playing the reply. */
        BACKCHANNEL,

        /** Short stop/hold cue ("stop", "wait", "hold on", "no"). Stop playback and listen; do not send a turn. */
        STOP,

        /** A new request or correction. Stop playback and forward the full utterance (keeping the first word). */
        NEW_TURN,
    }

    /** Phonetic spellings recognisers produce for nonverbal listening sounds. */
    private val NONVERBAL_BACKCHANNEL =
        Regex("""^(m+[- ]?h+m*|m+|h+m+|u+h+[- ]?h+u+h+|u+h+[- ]?h+m*|a+h+a+|h+u+h+|a+h+)$""")

    private val BACKCHANNEL_PHRASES =
        setOf(
            "yeah",
            "yep",
            "yes",
            "yup",
            "okay",
            "ok",
            "right",
            "sure",
            "got it",
            "gotcha",
            "i see",
            "makes sense",
            "fair enough",
            "sounds good",
            "go on",
            "keep going",
            "continue",
            "go ahead",
            "true",
            "nice",
            "cool",
            "alright",
            "all right",
            "uh huh",
            "mm hmm",
            "mm hm",
            "mhm",
        )

    private val BACKCHANNEL_SINGLE_TOKENS =
        setOf("yeah", "yep", "yes", "yup", "okay", "ok", "right", "sure", "true", "nice", "cool", "alright", "hmm", "hm", "mm", "mhm", "aha", "ah")

    private val STOP_PHRASES =
        setOf(
            "stop",
            "stop talking",
            "stop it",
            "wait",
            "wait a second",
            "wait a sec",
            "wait a minute",
            "hold on",
            "hang on",
            "pause",
            "quiet",
            "be quiet",
            "shush",
            "hush",
            "enough",
            "never mind",
            "nevermind",
            "cancel",
            "no",
            "nope",
            "one second",
            "one sec",
            "one moment",
            "shut up",
        )

    private val STRIP_PUNCT = Regex("""[^\p{L}\p{N}'\- ]+""")
    private val WHITESPACE = Regex("""\s+""")

    fun classify(heard: String?): Kind {
        val raw = heard?.trim().orEmpty()
        if (raw.isEmpty()) return Kind.STOP

        val cleaned =
            raw
                .lowercase()
                .replace(STRIP_PUNCT, " ")
                .replace(WHITESPACE, " ")
                .trim()
        if (cleaned.isEmpty()) return Kind.STOP

        val collapsed = cleaned.replace('-', ' ').replace(WHITESPACE, " ").trim()
        val withoutPlease = collapsed.removePrefix("please ").removeSuffix(" please")
        if (NONVERBAL_BACKCHANNEL.matches(cleaned) || NONVERBAL_BACKCHANNEL.matches(collapsed)) {
            return Kind.BACKCHANNEL
        }
        if (collapsed in BACKCHANNEL_PHRASES) {
            return Kind.BACKCHANNEL
        }
        if (withoutPlease in STOP_PHRASES) {
            return Kind.STOP
        }

        // Repeated short acknowledgements like "yeah okay" or "mm-hm right" remain backchannels.
        val tokens = collapsed.split(' ').filter { it.isNotEmpty() }
        if (tokens.size in 2..3 && tokens.all { it in BACKCHANNEL_SINGLE_TOKENS || NONVERBAL_BACKCHANNEL.matches(it) }) {
            return Kind.BACKCHANNEL
        }

        return Kind.NEW_TURN
    }

    /** [text] in lower case without punctuation, words one space apart. */
    fun plain(text: String): String =
        text
            .lowercase()
            .replace(STRIP_PUNCT, " ")
            .replace('-', ' ')
            .replace(WHITESPACE, " ")
            .trim()

    fun wordCount(text: String): Int = plain(text).split(' ').count { it.isNotEmpty() }

    /** Words that only make sense as a stop, even if the reply happens to contain them too. */
    fun isPlainStop(plain: String): Boolean =
        plain.removePrefix("please ").removeSuffix(" please").let { it in STOP_PHRASES && FIRM_STOP.containsMatchIn(it) }

    private val FIRM_STOP = Regex("^(stop|wait|hold on|hang on|shut up|be quiet)")
}
