package dev.burooj.cockpitradio.call

/**
 * The phone's own answer to the judge's interruption question (T-217): was what Burooj said over a reply "stop"?
 * Used when the plugin's judge chain can't answer (it is off by default, and today it answers only who a line was
 * for) and when the judge takes too long.
 *
 * With a voice enrolled, the own-voice check must first recognise Burooj. His corrections can
 * begin without a stop phrase. With no enrolment only a stop phrase cuts a reply, since Radio
 * cannot tell him from a TV or a passenger.
 *
 * The stop phrases, the one list the docs and T-217 give: stop, wait, hold on, hang on, hold up, pause, never mind.
 * Words said to someone in the room ("quiet", "enough", "shush", "cancel that") are not on it (PR #42 round 2).
 */
object InterruptionRules {
    /** What may come between words: spaces and punctuation. */
    private const val SEP = """[\s,.;:!?-]"""

    /** The end of a word, not the start of a longer one ("stopwatch", "that's"). */
    private const val END = """(?![\p{L}\p{N}'’])"""

    /** The stop phrases, each with the spellings a recogniser writes ("hold on", "hold-on"). */
    private val PHRASES = listOf("""stop""", """wait""", """hold[\s-]+on""", """hang[\s-]+on""", """hold[\s-]+up""", """pause""", """never[\s-]*mind""")

    private val STOP_PHRASE = PHRASES.joinToString("|", prefix = "(?:", postfix = ")$END")

    /** A stop phrase said again at once, in any of its spellings: "wait wait", "hold on hold-on" (PR #56 rounds 1 and 2). */
    private fun repeatedStop(opening: String) = PHRASES.joinToString("|", prefix = "(?:", postfix = ")") {
        "$it$END(?:$SEP+$opening$it$END)*"
    }

    /** Said before the stop: "okay, stop", "um, wait", "please stop", "Otto, stop". Bot names come from the call. */
    private val LEAD_INS = listOf("okay", "ok", "no", "oh", "um", "uh", "er", "hey", "please", "sorry", "actually", "radio")

    /**
     * Said after it, and part of it: "hold on a second", "stop talking", "wait a bit", "stop it", "never mind that",
     * "wait up", "stop right now". A tail counts only where it ends the stretch or a clause (PR #42 round 4): the same
     * words start or carry his own request ("wait, that is wrong", "stop talking about the weather", "hold on, a bit
     * slower please"), and there they stay.
     */
    private const val TAIL =
        """(?:(?:(?:just\s+)?(?:a|one)|for\s+a)\s+(?:sec|second|moment|minute)|a\s+bit|talking|please|right\s+now|it|that|there|now|up)$END"""

    private val possibleStop = Regex(STOP_PHRASE, RegexOption.IGNORE_CASE)

    /** Also used on a pause-normalized copy when comparing jobs. Keep offsets into the original words. */
    internal fun stopPrefixLength(transcript: String, names: List<String>, openers: Set<String> = emptySet()): Int {
        if (!possibleStop.containsMatchIn(transcript)) return 0
        val leads = if (openers.isEmpty()) names else names + openers
        return stop(leads, comparingJobs = openers.isNotEmpty()).find(transcript)?.value?.length ?: 0
    }

    /** Words that ask for nothing: what is left after the stop, if only these, is not a turn. */
    internal val FILLER = setOf("um", "uh", "er", "erm", "hmm", "mm", "so", "well", "okay", "ok", "oh", "like", "yeah", "and")

    /** A stretch of at least this many words is the reply's echo when most of its words are the reply's, in order;
     *  a shorter one only when it is a run of the reply's words exactly. */
    private const val MIN_LOOSE_ECHO_WORDS = 3

    private fun leads(names: List<String>): String =
        (LEAD_INS + names.map { it.lowercase() }).distinct().joinToString("|") { Regex.escape(it) }

    private fun stop(names: List<String>, comparingJobs: Boolean = false): Regex {
        val filler = FILLER.joinToString("|")
        // A tail, or another stop phrase, counts when, after any more of them, a clause ends (a comma, a full stop…) or
        // the stretch does, with only filler left: "wait, stop" is all stop, "wait, stop the timer" asks to stop the
        // timer (T-355). The same stop phrase said again at once is always the stop: "wait wait what about Friday"
        // (PR #56 round 1).
        val ends = """(?=(?:$SEP+(?:$STOP_PHRASE|$TAIL))*(?:\s*[,.;:!?]|(?:$SEP+(?:$filler)$END)*$SEP*$))"""
        val opening = """(?:(?:${leads(names)})$END$SEP+){0,5}"""
        // A repeated "wait" can straddle a name even without a transcribed pause.
        // A different verb still needs a clause end: "wait, Otto, stop the timer".
        val between = if (comparingJobs) opening else ""
        val repeated = repeatedStop(between)
        return Regex(
            """^$SEP*$opening$repeated(?:$SEP+(?:$between$STOP_PHRASE|$TAIL)$ends)*$SEP*""",
            RegexOption.IGNORE_CASE,
        )
    }

    private fun leadingStop(leadIns: String): Regex =
        Regex("""^$SEP*(?:(?:$leadIns)$END$SEP+){0,5}($STOP_PHRASE)""", RegexOption.IGNORE_CASE)

    /** The last bot explicitly named before the stop, even if filler follows its name. */
    internal fun namedBeforeStop(transcript: String, names: List<String>): String? {
        val bots = names.distinct().sortedByDescending(String::length)
            .joinToString("|", transform = Regex::escape).ifEmpty { "(?!)" }
        return leadingStop("(?<bot>$bots)|${leads(emptyList())}").find(transcript)?.groups?.get("bot")?.value
    }

    /** A spoken stop, distinct from other verified speech that also cuts playback. */
    internal fun beginsWithStop(transcript: String, names: List<String>): Boolean = stop(names).containsMatchIn(transcript)

    /**
     * "Stop" if [transcript] begins with a stop phrase (after any of the lead-ins, or a bot's name in [names]). With
     * [verified] (the own-voice gate heard Burooj's voice), anything of his but a backchannel ("mm-hm", "yeah", "I
     * see") is a stop too (T-313): no TV or passenger gets past the gate, so a correction needn't start with a stop
     * phrase ("don't do that, use the other one"). Provisional: a line of his meant for someone in the room cuts the
     * reply too, and is then judged like any line, so it may still not reach the bot.
     */
    fun interruption(transcript: String, names: List<String> = emptyList(), verified: Boolean = false): JudgeAnswer.Interruption =
        when {
            beginsWithStop(transcript, names) -> JudgeAnswer.Interruption.Stop
            verified && !backchannel(transcript) -> JudgeAnswer.Interruption.Stop
            else -> JudgeAnswer.Interruption.PlaysOn
        }

    /** Words said to show he is listening, not to change anything: only these, and a few of them ("mm-hm", "yeah, I see"). */
    private val BACKCHANNEL = setOf("mm", "mhm", "mmhm", "hm", "hmm", "uh", "huh", "uhhuh", "um", "ah", "oh", "wow", "yeah", "yep",
        "yes", "ok", "okay", "alright", "right", "sure", "cool", "nice", "great", "good", "fine", "true", "exactly", "i", "see",
        "got", "it", "thanks", "thank", "you", "ha", "haha")
    private const val MAX_BACKCHANNEL_WORDS = 4

    /** Whether [transcript] is only a backchannel: nothing in it to act on. An empty one is too. */
    fun backchannel(transcript: String): Boolean = words(transcript).let { it.size <= MAX_BACKCHANNEL_WORDS && it.all { w -> w in BACKCHANNEL } }

    /**
     * What Burooj asked for in [transcript], to send as his turn once it has cut a reply: without the stop phrase it
     * begins with and its tails ("hold on a second", "stop it", "wait wait"), and empty when what is left is only
     * filler. A stretch with no stop phrase is all his words.
     */
    fun withoutStop(transcript: String, names: List<String> = emptyList()): String {
        val rest = transcript.drop(stopPrefixLength(transcript, names)).trim()
        return if (words(rest).all { it in FILLER }) "" else rest
    }

    /**
     * Whether [heard] is [reply]'s own voice heard back past the echo canceller, never a sentence of his
     * (PR #42 rounds 2 and 3). The rule:
     * - [verified]: the own-voice gate has said the stretch is Burooj's, so it is never echo. The reply's voice can't
     *   pass that gate, and a correction of his repeats most of the reply's words ("wait, book the flight to Boston
     *   on Saturday" over "Should I book the flight to Boston on Friday?");
     * - a bare stop (a stop phrase and nothing to send) is never echo, though the reply said the same words:
     *   Burooj's own "wait" must cut a reply that says "wait" somewhere;
     * - a stretch that begins with a stop phrase is echo only if the reply says that phrase itself, followed by the
     *   stretch's next word or one a letter off it, and more than two thirds of the stretch's words are the reply's,
     *   in order, a word a letter off counting ("no wait tuesday is try", "wait tuesdy" for "No, wait, Tuesday is
     *   dry"). A reply that never says "wait" has no "wait" to echo;
     * - any other stretch of fewer than three words is echo only as a run of the reply's words, exactly; a longer
     *   one when more than two thirds of its words are the reply's, in order. Such a stretch cuts nothing by the
     *   phone's rules; this is for "stop at once" and the judge chain.
     */
    fun echoOf(heard: String, reply: String, names: List<String> = emptyList(), verified: Boolean = false): Boolean {
        if (verified) return false
        val h = words(heard)
        val r = words(reply)
        if (h.isEmpty() || r.isEmpty()) return false
        val stop = leadingStop(leads(names)).find(heard)
        if (stop != null) {
            if (withoutStop(heard, names).isEmpty()) return false
            val phrase = words(stop.groupValues[1])
            val next = words(heard.substring(stop.range.last + 1)).firstOrNull() ?: return false
            val said = (0 until r.size - phrase.size).any { i -> phrase.indices.all { r[i + it] == phrase[it] } && near(r[i + phrase.size], next) }
            return said && inOrder(h, r, ::near) * 3 > h.size * 2
        }
        if (h.size < MIN_LOOSE_ECHO_WORDS) {
            if (h.size > r.size) return false
            return (0..r.size - h.size).any { from -> h.indices.all { r[from + it] == h[it] } }
        }
        return inOrder(h, r) * 3 > h.size * 2
    }

    /** The same word, or one misheard by a letter: one letter off in five or more, two in eight or more. */
    private fun near(a: String, b: String): Boolean {
        if (a == b) return true
        val shorter = minOf(a.length, b.length)
        val allowed = when {
            shorter >= 8 -> 2
            shorter >= 5 -> 1
            else -> 0
        }
        return allowed > 0 && kotlin.math.abs(a.length - b.length) <= allowed && distance(a, b) <= allowed
    }

    /** Letters added, dropped or changed to turn [a] into [b]. */
    private fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val row = IntArray(b.length + 1)
            row[0] = i + 1
            for (j in b.indices) row[j + 1] = minOf(prev[j + 1] + 1, row[j] + 1, prev[j] + if (a[i] == b[j]) 0 else 1)
            prev = row
        }
        return prev[b.length]
    }

    /** How many of [a]'s words are [b]'s, in order: the longest common subsequence, words matching by [same]. */
    private fun inOrder(a: List<String>, b: List<String>, same: (String, String) -> Boolean = { x, y -> x == y }): Int {
        var prev = IntArray(b.size + 1)
        for (x in a) {
            val row = IntArray(b.size + 1)
            for (j in b.indices) row[j + 1] = if (same(x, b[j])) prev[j] + 1 else maxOf(prev[j + 1], row[j])
            prev = row
        }
        return prev[b.size]
    }

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("[\\s-]+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
}
