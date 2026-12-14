package dev.burooj.cockpitradio.call

/**
 * Feel feedback from inside a call (T-214; spec user stories 66 and 67): the spoken marker
 * "Radio, that felt off" and each turn's timings. The call engine emits them as
 * [CallAction.MarkFeltOff] and [CallAction.RecordTiming]; the app sends them to the backend's
 * feedback intake. Neither ever holds audio.
 */
object FeltOff {
    /** How much of the call's transcript a mark keeps: the lines of the 30 seconds before it. */
    const val WINDOW_MS = 30_000L

    /** A second mark this soon after the last is the same one heard twice (the keyword spotter's
     *  hit, then the transcript of the same words). */
    const val SAME_MARK_MS = 5_000L

    /** The longest pause between two stretches of speech that one marker can be split across:
     *  "Radio, [pause] that felt off". Provisional (PR #29 round 2). */
    const val SPLIT_GAP_MS = 2_000L

    private val WORDS = listOf("radio", "that", "felt", "off")
    private const val GAP = """[\s,.;:!?-]"""

    // Where a sentence starts: the start of a stretch (a pause), or after a full stop, question or
    // exclamation mark. "On the radio, that felt off" is Burooj talking about the radio.
    private const val SENTENCE_START = """(^|[.!?\u2026])[\s,;:-]*"""

    // "Radio, that felt off" at a sentence start, with any punctuation the recogniser puts between
    // the words. "Radio" is part of the phrase: "that felt off" alone is Burooj talking to the bot.
    private val PHRASE = Regex(
        SENTENCE_START + """radio\b$GAP*that\s+felt\s+off\b$GAP*""",
        RegexOption.IGNORE_CASE,
    )

    // Anywhere, for telling a phrase mid-sentence from no phrase at all.
    private val ANYWHERE = Regex("""\bradio\b$GAP*that\s+felt\s+off\b""", RegexOption.IGNORE_CASE)

    // The phrase split by a pause after its first k words (k = 1..3): the stretch before ends with
    // them, at a sentence start; the stretch after begins with the rest.
    private val HEADS = (1..3).associateWith { k ->
        Regex(SENTENCE_START + WORDS.take(k).joinToString("$GAP+") + """\b$GAP*$""", RegexOption.IGNORE_CASE)
    }
    private val TAILS = (1..3).associateWith { k ->
        Regex("""^$GAP*""" + WORDS.drop(k).joinToString("""\s+""") + """\b$GAP*""", RegexOption.IGNORE_CASE)
    }
    private val SPACES = Regex("""\s+""")

    private fun tidy(text: String) = text.replace(SPACES, " ").trim()

    /**
     * [transcript] without the marker phrase, and whether it held one. The phrase is said to Radio,
     * never to the bot, so it comes off where it starts the stretch or a sentence; the words around
     * it stay. Said mid-sentence ("on the radio, that felt off") it is Burooj's words.
     */
    fun strip(transcript: String): Pair<String, Boolean> {
        if (!PHRASE.containsMatchIn(transcript)) return transcript to false
        return tidy(transcript.replace(PHRASE) { it.groupValues[1] + " " }) to true
    }

    /** Whether [transcript] says the phrase where it is not the marker (mid-sentence). */
    fun saidMidSentence(transcript: String): Boolean =
        ANYWHERE.containsMatchIn(transcript) && !PHRASE.containsMatchIn(transcript)

    /**
     * The phrase split across a pause: how many of its words [before] ends with (at a sentence
     * start) when [after] begins with the rest, or 0 when it isn't.
     */
    fun splitAt(before: String, after: String): Int =
        (3 downTo 1).firstOrNull { k -> HEADS.getValue(k).containsMatchIn(before) && TAILS.getValue(k).containsMatchIn(after) } ?: 0

    /** [before] without the phrase's first [k] words at its end. */
    fun withoutHead(before: String, k: Int): String =
        tidy(before.replace(HEADS.getValue(k)) { it.groupValues[1] })

    /** [after] without the phrase's last 4 - [k] words at its start. */
    fun withoutTail(after: String, k: Int): String = tidy(after.replace(TAILS.getValue(k), ""))
}

/**
 * "Radio, that felt off", heard at [at] (call time) on a call with [botId], running with
 * [settings]. [transcript] is what was said in the [FeltOff.WINDOW_MS] before it: the call's lines
 * from then, the reply playing at the time even if it began earlier, and the words of a turn not
 * yet sent (stamped [at]).
 */
data class FeltOffMark(
    val at: Long,
    val botId: String,
    val settings: CallSettings,
    val transcript: List<TranscriptLine>,
)

/** How a turn's timing ended. */
enum class TimingOutcome {
    /** The reply began to play. */
    Spoken,

    /** The reply was asked for, but never began to play (the speaker failed or was stopped first). */
    Unspoken,

    /** The bot didn't answer ([CallAction.NoAnswer]). */
    NoAnswer,

    /** The call ended before the reply came. */
    CallEnded,
}

/**
 * One turn's timings, in call time (milliseconds since the call started).
 *
 * - [speechEndedAt]: when Burooj stopped speaking (where the last pause began), or null when the
 *   audio front didn't say.
 * - [turnEndedAt]: when the call decided the turn was over.
 * - [sentAt]: when it went to [botId]; later than [turnEndedAt] when it waited for the judge.
 * - [firstAudioAt]: when the reply's first audio played, or null if none did.
 */
data class TurnTiming(
    val clientTurnId: String,
    val botId: String,
    val speechEndedAt: Long?,
    val turnEndedAt: Long,
    val sentAt: Long,
    val firstAudioAt: Long?,
    val outcome: TimingOutcome,
) {
    /** End-of-turn latency: from the end of Burooj's speech to the end of the turn. */
    val endOfTurnMs: Long? get() = speechEndedAt?.let { turnEndedAt - it }

    /** Time to first audio: from the end of Burooj's speech (or the end of the turn, when that
     *  isn't known) to the reply's first audio, the judge's wait and the bot's run included. */
    val firstAudioMs: Long? get() = firstAudioAt?.let { it - (speechEndedAt ?: turnEndedAt) }
}
