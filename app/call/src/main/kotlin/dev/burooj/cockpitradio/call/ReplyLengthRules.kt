package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * One turn-wide rule, in this order (#44 round 6). It never gives Long to a turn that asks for brevity or turns
 * something down, by construction: only the last step gives Long, and only when neither is there.
 *  1. **A whole-turn limit anywhere gives Short** ([LIMITS], and "keep it short", "brief" or "quick", with an
 *     intensifier allowed: "keep it really short"), whatever else the turn says. Not a limit a negation turns down:
 *     one in the four words before a limit by name ("don't give me the short version", "not in one sentence"), or in
 *     the two before "keep it short" ("I don't have much time so keep it short" is short).
 *  2. **Otherwise a negation anywhere gives Usual**: any word ending in "n't", or one of [NEGATIONS] ("no need", "rather
 *     not"). Broad on purpose: a false positive only gives Usual, the short spoken style main always had.
 *  3. **Otherwise** brevity ([BRIEF]) with no depth gives Short; depth with no brevity gives Long; both or neither give
 *     Usual. A bare verb ([VERBS], "explain") is depth only when nothing asks for brevity: "briefly explain it" is
 *     Short, "explain it in detail and briefly mention the risks" is Usual.
 * A depth ask counts for nothing when he reports it from someone else ("Sam asked me to explain it"), when it is a
 * reminder's or a note's content ("remind me to explain the backup"), a message for someone else ("tell Sam to explain
 * it"), or put off ("tell me more later"). These only ever drop depth, so they never make a turn Long.
 * Every entry in these lists has a row in `ReplyLengthRulesTest` that goes red without it (`docs/proof/T-311/sweep.py`).
 * Provisional (T-311): Burooj's own phrasings will decide the lists.
 */
object ReplyLengthRules {
    private val TOKEN = Regex("[\\p{L}\\p{N}']+|[,;:.!?—–]|\\s-\\s")
    private val SENTENCE_ENDS = setOf(".", "!", "?")

    /** Limits on the whole turn ("keep it short" is [KEEP]). */
    internal val LIMITS = listOf(
        "in short", "in brief", "short version", "shorter version", "short answer", "quick version", "just the answer",
        "the gist", "bottom line", "tldr", "tl dr", "one sentence", "in a sentence", "a sentence or two", "two sentences",
    ).map(::words)

    /** "keep it short", "keep it brief", "keep it quick", with one intensifier allowed between: "keep it really short". */
    private val KEEP = words("keep it")
    internal val KEPT = setOf("short", "brief", "quick")
    internal val INTENSIFIERS = setOf("really", "very", "super")

    /** Brevity that isn't a limit on the whole turn. */
    internal val BRIEF = listOf("briefly", "quickly", "quick explanation").map(::words)

    /** Depth in the way of answering, or a length by name. */
    internal val WAYS = listOf(
        "in detail", "into detail", "in depth", "detailed", "more detail", "more details", "step by step",
        "your reasoning", "the reasoning", "more depth", "long version", "longer version", "full version",
        "full explanation", "whole explanation", "full story", "long answer", "longer answer", "full answer",
    ).map(::words)

    /** Depth by a verb: depth only when nothing in the turn asks for brevity. */
    internal val VERBS = listOf(
        "explain", "walk me through", "walk through", "talk me through", "tell me more", "tell me everything",
        "say more", "expand on", "go deeper", "elaborate", "break it down",
    ).map(::words)

    /** Negations, with any word ending in "n't". */
    internal val NEGATIONS = setOf(
        "dont", "doesnt", "didnt", "no", "not", "never", "without", "skip", "spare", "nothing", "none", "less", "fewer",
        "stop",
    )

    /** Words that may stand between a reporting verb and the ask it reports: "Sam asked me to explain it". */
    private val REPORT_JOINING = setOf(
        "me", "you", "him", "her", "us", "them", "to", "that", "the", "a", "an", "i", "we", "he", "she", "they",
        "should", "could", "would", "can", "please", "just", "it",
    )

    /** Verbs that report someone else's ask: "Sam asked me to explain it", "my boss said explain it". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Subjects whose "said" is still his own ask: "I said explain it", "you said you'd explain it". */
    private val OWN = setOf("i", "you")

    /** Verbs that start a message for someone else: "tell Sam to explain it". */
    private val RELAY = setOf("tell", "ask", "text", "message", "email")

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Question words after "remind me": a question to answer, not a reminder to set. */
    private val QUESTIONS = setOf("how", "what", "why")

    /** Words after an ask, in its clause, that put it off: "tell me more later". */
    private val LATER = setOf("later", "tomorrow", "tonight", "sometime")

    private fun words(text: String): List<String> = text.split(' ')

    /** The turn's words, lower case, with the clause (between punctuation marks) and the sentence each is in. */
    private class Turn(transcript: String) {
        val words = mutableListOf<String>()
        val clause = mutableListOf<Int>()
        val sentence = mutableListOf<Int>()

        init {
            var c = 0
            var s = 0
            for (token in TOKEN.findAll(transcript.lowercase().replace('’', '\'')).map { it.value.trim() }) {
                if (token.any { it.isLetterOrDigit() }) {
                    words += token; clause += c; sentence += s
                } else if (!token.all { it == '\'' }) {
                    c++
                    if (token in SENTENCE_ENDS) s++
                }
            }
        }

        fun starts(i: Int, phrase: List<String>) = words.subList(i, minOf(words.size, i + phrase.size)) == phrase

        /** Where each of [phrases] starts in the turn, with its length. */
        fun find(phrases: List<List<String>>) = words.indices.flatMap { i -> phrases.filter { starts(i, it) }.map { i to it.size } }

        /** Words [i] and [j] are in one clause. */
        fun joined(i: Int, j: Int) = i in words.indices && j in words.indices && clause[i] == clause[j]
    }

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val turn = Turn(transcript)
        // A negation turns down "keep it short" straight before it, and a limit by name a few words before: "don't
        // give me the short version". Not "I don't have much time so keep it short".
        val limits = turn.find(LIMITS).map { it.first to 4 } + turn.words.indices.filter { kept(turn, it) }.map { it to 2 }
        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short
        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual
        val brief = turn.find(BRIEF).isNotEmpty()
        val verbs = turn.find(VERBS)
        val ways = turn.find(WAYS)
        val asked = BooleanArray(turn.words.size)
        for ((at, size) in verbs + ways) for (k in at until at + size) asked[k] = true
        fun own(ask: Pair<Int, Int>) = !framed(turn, ask.first, ask.first + ask.second, asked)
        val depth = ways.any(::own)
        return when {
            brief && !depth -> JudgeAnswer.ReplyLength.Short
            !brief && (depth || verbs.any(::own)) -> JudgeAnswer.ReplyLength.Long
            else -> JudgeAnswer.ReplyLength.Usual
        }
    }

    private fun negation(word: String) = word.endsWith("n't") || word in NEGATIONS

    /** "keep it short" starts at word [i], with one intensifier allowed: "keep it really short". */
    private fun kept(turn: Turn, i: Int): Boolean {
        if (!turn.starts(i, KEEP)) return false
        val next = turn.words.getOrNull(i + KEEP.size)
        return next in KEPT || (next in INTENSIFIERS && turn.words.getOrNull(i + KEEP.size + 1) in KEPT)
    }

    /** A negation stands in the [reach] words before word [i], in its clause: "not in one sentence". */
    private fun negated(turn: Turn, i: Int, reach: Int) = (i - reach until i).any { turn.joined(it, i) && negation(turn.words[it]) }

    /** The depth ask from word [at] up to [end] is not his own ask of the bot: reported, a task's content, relayed or
     *  put off. */
    private fun framed(turn: Turn, at: Int, end: Int, asked: BooleanArray): Boolean =
        reported(turn, at, asked) || task(turn, at) || relayed(turn, at) ||
            (end until turn.words.size).any { turn.joined(it, at) && turn.words[it] in LATER }

    /** A reporting verb whose subject isn't "I" or "you" stands before the ask in its clause, with only joining words or
     *  other asks between ("my boss said explain the reasoning"), or ends the clause just before in its sentence ("Sam
     *  said, explain it"). */
    private fun reported(turn: Turn, at: Int, asked: BooleanArray): Boolean {
        val w = turn.words
        fun reports(v: Int) = w[v] in REPORTED && !(turn.joined(v - 1, v) && w[v - 1] in OWN)
        var v = at - 1
        var near = true
        while (turn.joined(v, at)) {
            if (near && reports(v)) return true
            if (w[v] !in REPORT_JOINING && !asked[v]) near = false
            v--
        }
        // Here v is the last word of the clause before, if there is one.
        return v >= 0 && turn.sentence[v] == turn.sentence[at] && reports(v)
    }

    /** A task word ([isTask]) stands earlier in the ask's sentence. */
    private fun task(turn: Turn, at: Int) = (0 until at).any { turn.sentence[it] == turn.sentence[at] && isTask(turn, it) }

    /** Word [w] sets a task. Not "remind me" alone or before a question ("remind me, how does it work"), and not a note
     *  that says something ("your note says the backup failed"): there it is a source. */
    private fun isTask(turn: Turn, w: Int): Boolean {
        val words = turn.words
        if (words[w] !in TASKS) return false
        if (words[w] == "remind" && words.getOrNull(w + 1) == "me" && (!turn.joined(w, w + 2) || words[w + 2] in QUESTIONS)) return false
        return !(words[w] == "note" && words.getOrNull(w + 1) in REPORTED)
    }

    /** The ask is for someone else to make: "tell Sam to explain it", "ask Rose to walk him through it". */
    private fun relayed(turn: Turn, at: Int): Boolean =
        (maxOf(0, at - 4) until at).any { k ->
            turn.joined(k, at) && turn.words[k] in RELAY && turn.words.getOrNull(k + 1) !in setOf("me", "us") &&
                "to" in turn.words.subList(k + 1, at)
        }
}
