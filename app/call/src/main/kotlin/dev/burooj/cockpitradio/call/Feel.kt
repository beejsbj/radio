package dev.burooj.cockpitradio.call

/**
 * Feel feedback from inside a call (T-214; spec user stories 66 and 67): the spoken marker
 * "Radio, that felt off" and each turn's timings. The call engine emits them as
 * [CallAction.MarkFeltOff] and [CallAction.RecordTiming]; the app sends them to the backend's
 * feedback intake. Neither ever holds audio.
 */
object FeltOff {
    /** Upper bound on the window for a separate, explicit request to include words. */
    const val WINDOW_MS = 30_000L

    /** The longest pause between two stretches of speech that one marker can be split across:
     *  "Radio, [pause] that felt off". The start comes off only while the turn holding it is unsent:
     *  a pause long enough to end the turn sends it with "Radio," (T-261). Provisional. */
    const val SPLIT_GAP_MS = 2_000L

    /** How long after its stretch of speech ended a keyword-spotter hit can still belong to it. On
     *  the S23+ the spotter reported phrases about 650 ms after they were said (T-261). Provisional. */
    const val SPOT_LAG_MS = 2_000L

    private val WORDS = listOf("radio", "that", "felt", "off")
    private const val GAP = """[\s,.;:!?\u2026-]"""

    /** Words said to Radio before its name: "Okay, Radio, …", "Hey Radio …" (T-261). */
    private val LEAD_INS = setOf("okay", "ok", "hey", "um", "uh", "so", "well", "hmm", "yeah")

    /** "Cockpit Radio", the app's own name, called like "Radio" (PR #35 round 2). Provisional. */
    private const val OWN_NAME = "cockpit"

    private val CLAUSE_BREAK = Regex("""[.!?\u2026,;:]""")
    private val WORD = Regex("""[\p{L}']+""")

    // The whole phrase, and the phrase's first k words at the end of a stretch (split by a pause).
    // "off" ends the phrase only as a word of its own: "off-putting" is another word.
    private const val OFF_END = """\b(?!-\w)"""
    private val PHRASE = Regex("""\bradio\b$GAP*that\s+felt\s+off$OFF_END$GAP*""", RegexOption.IGNORE_CASE)
    private val HEADS = (1..3).associateWith { k ->
        Regex("""\b""" + WORDS.take(k).joinToString("$GAP+") + """\b$GAP*$""", RegexOption.IGNORE_CASE)
    }
    private val TAILS = (1..3).associateWith { k ->
        Regex("""^$GAP*""" + WORDS.drop(k).joinToString("""\s+""") + OFF_END + """$GAP*""", RegexOption.IGNORE_CASE)
    }
    // Whole utterances only. Never turn an example, a question, or a longer request into consent.
    private val INCLUDE = Regex("""(?:radio[, ]+)?include\s+what\s+we\s+just\s+said[.!]*""", RegexOption.IGNORE_CASE)
    private val COMPLAINT = Regex(
        """(?:hey[, ]+)?otto[, ]+(?:you keep cutting me off|you['’]re cutting me off|you are cutting me off|stop cutting me off|you keep interrupting me)[.!]*""",
        RegexOption.IGNORE_CASE,
    )
    private val OVER_REPLY = Regex(
        """(?:you keep cutting me off|you['’]re cutting me off|you are cutting me off|(?:please )?stop cutting me off)[.!]*""",
        RegexOption.IGNORE_CASE,
    )
    // The spotter needs only a possible quotation to abstain. For a new clause, check the lead-in.
    // Ignore apostrophes inside words, never use one to close an earlier quote.
    private val QUOTING = Regex(
        """\b(?:said|says|say|saying|example|quote|quoted|repeat|phrase|called|heard|told me)\b|["“”‘«»]|(?<!\p{L})['’]|['’](?!\p{L})""",
        RegexOption.IGNORE_CASE,
    )

    fun markerHead(text: String) = HEADS.values.any { head ->
        head.find(text)?.let { markerStart(text, it.range.first) } != null
    }
    fun includeWords(text: String) = INCLUDE.matches(text.trim())
    // A bare “you” needs the reply it interrupts. The call being open is insufficient.
    fun complaint(text: String, overReply: Boolean = false) =
        COMPLAINT.matches(tidy(text)) || overReply && OVER_REPLY.matches(tidy(text))
    fun quoting(text: String) = QUOTING.containsMatchIn(text)
    // Only a completed report or request can separate a cue from a following marker.
    private val REPORT = Regex("""\b(?:heard|repeat)\s+(?!after\b|to\b|the following\b)[^:!?…]+[.!?]\s*$""", RegexOption.IGNORE_CASE)
    fun introducesQuote(text: String) = text.trimEnd().endsWith(':') || QUOTING.findAll(text).any {
        it.value.length == 1 || !REPORT.matches(text.substring(it.range.first))
    }
    // Only clear attribution can restore a spoken example. A fragment can only veto the mark.
    private const val VERB = "(?:is|was|were|are|as)"
    private const val SUBJECT = "(?:that|she|he|they|I|you|we)"
    private const val ARTICLE = "(?:the|an?|my|your|his|her|their)"
    private const val REPORTED = """$SUBJECT\s+(?:said|says|quoted|told me)"""
    private val ATTRIBUTION = Regex(
        """^$REPORTED\s*$|^$VERB\s+(?:(?:$ARTICLE\s+)?(?:example|quote|phrase|words)(?:\s+$SUBJECT\b|\s*$)|what\s+$REPORTED\b)""", RegexOption.IGNORE_CASE,
    )
    private val CONTINUATION = Regex("""^(?:$VERB|$REPORTED|example|quote|phrase)\b""", RegexOption.IGNORE_CASE)
    private val FRAGMENT = Regex("""(?:$VERB(?:\s+(?:$ARTICLE|what))?|$SUBJECT)[.,…!]*""", RegexOption.IGNORE_CASE)
    private fun clause(text: String) = text.trimStart { it.isWhitespace() || it == ',' }.takeWhile { it !in ".,!;…" }
    fun attribution(text: String) = clause(text).let { '?' !in it && ATTRIBUTION.containsMatchIn(it) }
    fun ambiguous(text: String) = clause(text).let {
        attribution(it) || FRAGMENT.matches(it.trim()) || '?' !in it && CONTINUATION.containsMatchIn(it) && quoting(it)
    }
    private fun attributed(text: String, match: MatchResult): Boolean {
        val tail = text.substring(match.range.first + match.value.trimEnd { !it.isLetter() }.length)
        return attribution(tail) || tail.firstOrNull() in listOf('"', '”', '’', '»')
    }

    private val SPACES = Regex("""\s+""")

    private fun tidy(text: String) = text.replace(SPACES, " ").trim()

    /**
     * Where the marker said with "radio" at [radioAt] starts, lead-in words and all, or null when
     * it isn't the marker. Burooj's words are never eaten to make a mark, so "radio" (or the
     * lead-ins before it, or "Cockpit" before it) must start a clause: the start of the stretch,
     * or straight after `. ! ? … , ; :`. Any other word right before it ("the old radio that felt
     * off", "on the radio", "car radio") and the whole line is his, sent to the bot.
     */
    private fun markerStart(text: String, radioAt: Int): Int? {
        val prefix = text.substring(0, radioAt)
        if (introducesQuote(prefix)) return null
        var words = WORD.findAll(text.substring(0, radioAt)).toList()
        var start = radioAt
        // "Cockpit Radio" is the app's own name: it counts as "Radio", and comes off with it.
        words.lastOrNull()?.takeIf { it.value.lowercase() == OWN_NAME && text.substring(it.range.last + 1, radioAt).isBlank() }?.let {
            start = it.range.first
            words = words.dropLast(1)
        }
        // The lead-ins said right before the name come off with it.
        val leadIns = words.takeLastWhile { it.value.lowercase() in LEAD_INS }
        leadIns.firstOrNull()?.let { start = it.range.first }
        val before = words.getOrNull(words.size - 1 - leadIns.size) ?: return 0
        return start.takeIf { CLAUSE_BREAK.containsMatchIn(text.substring(before.range.last + 1, start)) }
    }

    /**
     * [transcript] without the marker phrase, and whether it held one. The phrase is said to Radio,
     * never to the bot, so it comes off with any lead-in words; the words around it stay. Not at a
     * clause start ("on the radio, that felt off") the whole line is Burooj's words.
     */
    fun strip(transcript: String): Pair<String, Boolean> {
        for (match in PHRASE.findAll(transcript)) {
            if (attributed(transcript, match)) continue
            val from = markerStart(transcript, match.range.first) ?: continue
            val rest = transcript.substring(match.range.last + 1)
            return tidy(transcript.substring(0, from) + " " + rest) to true
        }
        return transcript to false
    }

    /** Whether [transcript] says the phrase where it is not the marker ("on the radio, …"). */
    fun saidMidSentence(transcript: String): Boolean =
        PHRASE.containsMatchIn(transcript) && !strip(transcript).second

    /**
     * The phrase split across a pause: how many of its words [before] ends with (where the marker
     * can start) when [after] begins with the rest, or 0 when it isn't.
     */
    fun splitAt(before: String, after: String): Int = (3 downTo 1).firstOrNull { k ->
        val head = HEADS.getValue(k).find(before)
        head != null && markerStart(before, head.range.first) != null && TAILS.getValue(k).find(after)?.let { !attributed(after, it) } == true
    } ?: 0

    /** [before] without the phrase's first [k] words at its end, and their lead-ins. */
    fun withoutHead(before: String, k: Int): String {
        val head = HEADS.getValue(k).find(before) ?: return before
        val from = markerStart(before, head.range.first) ?: return before
        return tidy(before.substring(0, from))
    }

    /** [after] without the phrase's last 4 - [k] words at its start. */
    fun withoutTail(after: String, k: Int): String = tidy(after.replace(TAILS.getValue(k), ""))
}

/**
 * "Radio, that felt off", heard at [at] (call time) on a call with [botId], running with
 * [settings]. A mark has no words, including when the judge is still deciding a turn.
 *
 * Which turn it is about (T-310), filled in by [WaitClock] at the moment it was said (not when its
 * transcript arrived): [turnId] is the turn whose reply was playing, else the newest turn still
 * waiting for its answer, else the newest turn sent before it (null before any); [during] says which
 * of those it was, so a pause heard before Otto answered and one heard in
 * his reply are told apart. [mode] is the call's mode at the moment.
 */
data class FeltOffMark(
    val at: Long,
    val botId: String,
    val settings: CallSettings,
    val turnId: String? = null,
    val during: MarkMoment? = null,
    val mode: CallMode = CallMode.Direct,
    /** The keyword spotter heard it, and [at] is its hit; false: the transcript alone heard it, and [at] is when
     *  the transcript arrived (T-351). */
    val spotted: Boolean = false,
    /** A complaint yields the floor locally. It never waits for the keyword spotter. */
    val interruption: Boolean = false,
    /** Consent cannot reach past the beginning of the marker into later speech. */
    val saidAt: Long = at,
    val verified: Boolean = false,
)

/** What Burooj was doing when he marked a moment (T-310). */
enum class MarkMoment {
    /** A turn was sent and its answer hadn't begun to play: the pause was before the answer. */
    Waiting,

    /** A reply was playing: the pause was in the answer (a stall, or the reply itself). */
    Playing,

    /** Neither: he was talking, or the call was quiet. */
    Listening,
}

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
 * One turn's timings, in call time (milliseconds since the call started). A value the call didn't
 * observe is null, never 0, and [missing] says why (T-310).
 *
 * - [speechEndedAt]: when Burooj stopped speaking (where the last pause began, so a thinking pause
 *   inside the turn is not part of the wait), or null when the audio front didn't say.
 * - [turnEndedAt]: when the call decided the turn was over.
 * - [sentAt]: when it went to [botId]; later than [turnEndedAt] when it waited for the judge.
 * - [botStartedAt], [botDoneAt]: when the backend said the bot started the turn, and finished it.
 * - [speakAt]: when the reply was asked to play.
 * - [firstAudioAt]: when the reply's own first audio played, or null if none did. Never a cue's: no
 *   cue or progress sound starts the answer clock. It is the phone's stamp, a proxy for the ear: when
 *   the runtime heard that the speaker's track began, before the device's output latency (the
 *   mixer, and a Bluetooth headset's own), so what Burooj hears comes later, never earlier.
 * - [cues]: the cues and progress Burooj heard (or was meant to) while he waited: from the turn's
 *   sending to its answer's first audio.
 * - [playbackEndedAt], [playbackEnd]: when and how the reply stopped playing. [PlaybackEnd.Stopped]
 *   is a reply cut short (interrupted).
 * - [stalls]: how often the reply ran dry while playing, and the silence that added, estimated by
 *   T-237's gap counter from when the reply's audio arrived and how long it plays (not the platform's
 *   underruns). Null when the speaker didn't count, or the call ended before it said.
 */
data class TurnTiming(
    val clientTurnId: String,
    val botId: String,
    val speechEndedAt: Long?,
    val turnEndedAt: Long,
    val sentAt: Long,
    val firstAudioAt: Long?,
    val outcome: TimingOutcome,
    val botStartedAt: Long? = null,
    val botDoneAt: Long? = null,
    val speakAt: Long? = null,
    val cues: List<HeardCue> = emptyList(),
    val playbackEndedAt: Long? = null,
    val playbackEnd: PlaybackEnd? = null,
    val stalls: Stalls? = null,
) {
    /** End-of-turn latency: from the end of Burooj's speech to the end of the turn. */
    val endOfTurnMs: Long? get() = speechEndedAt?.let { turnEndedAt - it }

    /** Time to first audio: from the end of Burooj's speech (or the end of the turn, when that
     *  isn't known: [waitFrom] says which) to the reply's first audio, the judge's wait and the
     *  bot's run included. */
    val firstAudioMs: Long? get() = firstAudioAt?.let { it - (speechEndedAt ?: turnEndedAt) }

    /** What [firstAudioMs] counts from; [WaitFrom.TurnEnd] is an estimated start. Null with no first audio. */
    val waitFrom: WaitFrom? get() = when {
        firstAudioAt == null -> null
        speechEndedAt != null -> WaitFrom.SpeechEnd
        else -> WaitFrom.TurnEnd
    }

    /** Each measure the call didn't observe, with why. A measure that was observed is not in it. */
    val missing: Map<Measure, MissingCause>
        get() {
            val unanswered = when (outcome) {
                TimingOutcome.NoAnswer -> MissingCause.NoAnswer
                TimingOutcome.CallEnded -> MissingCause.CallEnded
                else -> MissingCause.NotReported
            }
            val unheard = when (outcome) {
                TimingOutcome.Unspoken -> MissingCause.Unspoken
                TimingOutcome.Spoken -> MissingCause.NotReported
                else -> unanswered
            }
            return buildMap {
                if (speechEndedAt == null) put(Measure.SpeechEnd, MissingCause.NotReported)
                if (botStartedAt == null) put(Measure.BotStart, unanswered)
                if (botDoneAt == null) put(Measure.BotDone, unanswered)
                if (speakAt == null) put(Measure.Speak, unanswered)
                if (firstAudioAt == null) put(Measure.Answer, unheard)
                val played = if (firstAudioAt == null) unheard else MissingCause.NotReported
                if (playbackEnd == null) put(Measure.PlaybackEnd, played)
                if (stalls == null) put(Measure.Stalls, if (playbackEnd == PlaybackEnd.CallEnded) MissingCause.CallEnded else played)
            }
        }
}

/** A cue asked for at [askedAt], and when it began to sound ([soundedAt]; null if the player never said). */
data class HeardCue(val cue: Cue, val askedAt: Long, val soundedAt: Long?)

/** How often a reply ran dry while it played ([count]), and the silence that added up to ([ms]). */
data class Stalls(val count: Int, val ms: Long)

enum class PlaybackEnd { Finished, Stopped, CallEnded }

enum class WaitFrom { SpeechEnd, TurnEnd }

/** The parts of a turn's timings that can go unobserved (T-310). */
enum class Measure { SpeechEnd, BotStart, BotDone, Speak, Answer, PlaybackEnd, Stalls }

/** Why a measure is missing. [NotReported]: the part of the phone or backend that knows didn't say. */
enum class MissingCause { NotReported, NoAnswer, Unspoken, CallEnded }
