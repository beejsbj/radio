package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * One turn-wide rule, in this order (#44 rounds 6 to 8). **Long is earned**: only a listed depth phrase ([DEPTH], "in
 * detail", "step by step", "the long version") after an asking verb in its clause ([ASKING], "explain it in detail",
 * "give me the long version") gives it, and never beside a word that sounds like brevity or a refusal, listed or not
 * as an ask. A bare "explain" asks for nothing, and neither does a depth phrase with no asking verb before it: "is my
 * phone fully charged", "the long version can wait", "what's the detailed forecast". A depth phrase alone in its
 * clause takes the asking verb of the clause before it: "walk me through how it works, step by step".
 *  1. **A whole-turn limit anywhere gives Short** ([LIMITS], or "keep", "make" or "be" with "short", "brief",
 *     "quick" or "concise" a few words after it: "keep your answer short", "be brief"), whatever else the turn says.
 *     Not a limit a negation turns down: one in the four words before a limit by name ("don't give me the short
 *     version", "not in one sentence"), or the two before "keep" ("I don't have much time so keep it short" is short).
 *  2. **Otherwise a negation anywhere gives Usual**: any word ending in "n't", or one of [NEGATIONS] ("no need",
 *     "rather than", "forget the details", "instead of the long version").
 *  3. **Otherwise** a brevity ask ([BRIEF]) with no depth gives Short; depth gives Long unless a word of brevity
 *     ([VETO], [VETO_STEMS]: "in a hurry", "a few words", "real quick") vetoes it; everything else gives Usual.
 * Every veto and negation is broad on purpose: a false one only gives Usual, the spoken style main always had.
 * A depth ask counts for nothing when he reports it from someone else ("Sam said explain it in detail"), when it is a
 * reminder's or a note's content ("remind me to explain the backup in detail"), a message for someone else ("tell
 * Sam to explain it in detail"), something to send in text ("go ahead and text me the long version"), or put off
 * ("tell me everything about it later").
 * Every entry in these lists has a row in `ReplyLengthRulesTest` that goes red without it (`docs/proof/T-311/sweep.py`).
 * Provisional (T-311): Burooj's own phrasings will decide the lists.
 */
object ReplyLengthRules {
    private val TOKEN = Regex("[\\p{L}\\p{N}']+|[,;:.!?—–]|\\s-\\s")
    private val SENTENCE_ENDS = setOf(".", "!", "?")

    /** Limits on the whole turn by name. */
    internal val LIMITS = listOf(
        "in short", "in brief", "short version", "shorter version", "short answer", "quick version", "just the answer",
        "the gist", "bottom line", "tldr", "tl dr", "one sentence", "in a sentence", "a sentence or two", "two sentences",
    ).map(::words)

    /** "keep it short", "keep your answer short", "make it quick", "be brief": a word of [KEEP], then one of [KEPT]
     *  within four words, in its clause. */
    private val KEEP = setOf("keep", "make", "be")
    internal val KEPT = setOf("short", "shorter", "brief", "quick", "concise")

    /** Asks for brevity that aren't a limit on the whole turn: Short when nothing asks for depth. */
    internal val BRIEF = listOf("briefly", "quickly", "concisely", "quick explanation").map(::words)

    /** The only asks for depth, with [LONG_NAMES]: a way of answering, after a word of [ASKING] in its clause. */
    internal val DEPTH = listOf(
        "in detail", "into detail", "in depth", "detailed", "more detail", "more details", "step by step",
        "your reasoning", "the reasoning", "more depth", "fully", "thoroughly", "everything about",
    ).map(::words)

    /** Long length names: asks for depth too, but not when they are to be sent in text ([TEXTING]). */
    internal val LONG_NAMES = listOf(
        "long version", "longer version", "full version", "full explanation", "whole explanation", "full story",
        "long answer", "longer answer", "full answer",
    ).map(::words)

    /** Verbs that ask for an answer: a depth phrase counts only after one of them, in its clause, and not straight after
     *  a subject other than "you" ("did she go into detail"). */
    internal val ASKING = setOf(
        "explain", "walk", "tell", "give", "go", "talk", "describe", "break", "run", "take", "expand", "elaborate", "cover",
    )

    /**
     * Subjects that make an asking verb a statement about someone: "did she go into detail". Not "we": "can we go into
     * detail" is an ask.
     */
    private val SUBJECTS = setOf("i", "he", "she", "they", "it")

    /** Words a depth phrase may have beside it and still make its clause alone: "…, in detail please". */
    private val ALONGSIDE = setOf("please", "and", "then", "the", "a")

    /** Verbs that ask for a length name in text, not spoken: "go ahead and text me the long version". */
    private val TEXTING = setOf("text", "send", "post", "write", "email")

    /** Words of brevity that veto Long, listed or not as asks: "explain it in detail, I'm in a hurry" is usual. */
    internal val VETO = setOf(
        "fast", "hurry", "rush", "few", "gist", "nutshell", "minute", "minutes", "min", "mins", "sec", "secs", "second",
        "seconds", "sentence", "sentences", "line", "lines", "liner", "word", "words", "snappy", "tight", "highlights",
        "busy", "overview", "recap", "digest", "sum", "compact", "crisp", "abridged",
    )

    /** Word beginnings that veto Long: "shorter", "briefest", "quickie", "concise", "succinctly", "summary", "simply". */
    internal val VETO_STEMS = listOf("short", "brief", "quick", "concis", "succinct", "summar", "simpl", "terse", "condens")

    /** Negations, with any word ending in "n't". */
    internal val NEGATIONS = setOf(
        "dont", "doesnt", "didnt", "wont", "cant", "isnt", "wouldnt", "no", "not", "never", "without", "skip", "spare",
        "nothing", "none", "less", "fewer", "stop", "nah", "nope", "forget", "instead", "rather", "avoid", "cut", "drop",
        "save", "enough", "except", "minus", "hate", "leave", "easy", "light", "too", "cannot", "nay", "nor", "neither",
        "nobody",
    )

    /** Verbs that report someone else's ask: "Sam asked me to explain it in detail", "my boss wants the long version". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Subjects whose "said" is still his own ask: "I said explain it in detail". */
    private val OWN = setOf("i", "you")

    /** Verbs that start a message for someone else: "tell Sam to explain it in detail". */
    private val RELAY = setOf("tell", "ask", "text", "message", "email")

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Question words after "remind me": a question to answer, not a reminder to set. */
    private val QUESTIONS = setOf("how", "what", "why")

    /** Words after an ask, in its clause, that put it off: "tell me everything about it later". */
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
            val text = transcript.lowercase().replace(Regex("[’‘`´]"), "'")
            for (token in TOKEN.findAll(text).map { it.value.trim() }) {
                if (token.any { it.isLetterOrDigit() }) {
                    words += token; clause += c; sentence += s
                } else if (!token.all { it == '\'' }) {
                    c++
                    if (token in SENTENCE_ENDS) s++
                }
            }
        }

        fun starts(i: Int, phrase: List<String>) = words.subList(i, minOf(words.size, i + phrase.size)) == phrase

        /** Where each of [phrases] starts in the turn. */
        fun find(phrases: List<List<String>>) = words.indices.filter { i -> phrases.any { starts(i, it) } }

        /** Words [i] and [j] are in one clause. */
        fun joined(i: Int, j: Int) = i in words.indices && j in words.indices && clause[i] == clause[j]
    }

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val turn = Turn(transcript)
        // A negation turns down "keep it short" straight before it, and a limit by name a few words before: "don't
        // give me the short version". Not "I don't have much time so keep it short".
        val limits = turn.find(LIMITS).map { it to 4 } + turn.words.indices.filter { kept(turn, it) }.map { it to 2 }
        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short
        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual
        val brief = turn.find(BRIEF).isNotEmpty()
        val depth = turn.find(DEPTH).any { at -> asked(turn, at, DEPTH)?.let { !framed(turn, at) && !framed(turn, it) } == true } ||
            turn.find(LONG_NAMES).any { at ->
                asked(turn, at, LONG_NAMES)?.let { !framed(turn, at) && !framed(turn, it) && !texted(turn, at) && !texted(turn, it) } == true
            }
        return when {
            brief && !depth -> JudgeAnswer.ReplyLength.Short
            depth && !vetoed(turn) -> JudgeAnswer.ReplyLength.Long
            else -> JudgeAnswer.ReplyLength.Usual
        }
    }

    private fun negation(word: String) = word.endsWith("n't") || word in NEGATIONS

    /** A word of brevity anywhere in the turn, or "just the": "just the highlights". */
    private fun vetoed(turn: Turn) =
        turn.words.any { w -> w in VETO || VETO_STEMS.any { w.startsWith(it) } } || turn.find(listOf(words("just the"))).isNotEmpty()

    /** A word of [KEEP] at [i] with one of [KEPT] within four words after it, in its clause: "keep it really short". */
    private fun kept(turn: Turn, i: Int) =
        turn.words[i] in KEEP && (i + 1..i + 4).any { turn.joined(it, i) && turn.words[it] in KEPT }

    /** A negation stands in the [reach] words before word [i], in its clause: "not in one sentence". */
    private fun negated(turn: Turn, i: Int, reach: Int) = (i - reach until i).any { turn.joined(it, i) && negation(turn.words[it]) }

    /**
     * Whether a word of [ASKING] stands before the depth phrase (one of [phrases]) at [at] in its clause, not straight
     * after one of [SUBJECTS]: "explain it in detail", "can you give me the long version". If so, where to check the
     * frames: [at] itself; or, for a depth phrase that makes its clause alone (give or take [ALONGSIDE]), the last
     * asking verb of the clause just before it in its sentence, which then must ask: speech to text writes "walk me
     * through how it works, step by step". Null if nothing asks.
     */
    private fun asked(turn: Turn, at: Int, phrases: List<List<String>>): Int? {
        val end = at + phrases.filter { turn.starts(at, it) }.maxOf { it.size }
        val alone = turn.words.indices.all { i -> !turn.joined(i, at) || i in at until end || turn.words[i] in ALONGSIDE }
        val before = (0 until at).lastOrNull { !turn.joined(it, at) }
        val asker = if (alone && before != null && turn.sentence[before] == turn.sentence[at]) before else at
        val verb = (0 until at).lastOrNull { v ->
            turn.joined(v, asker) && turn.words[v] in ASKING && !(turn.joined(v - 1, v) && turn.words[v - 1] in SUBJECTS)
        }
        return if (verb == null) null else if (asker == at) at else verb
    }

    /** A word of [TEXTING] stands in the clause of the length name at [at]: "give me the long version in a text". */
    private fun texted(turn: Turn, at: Int) = turn.words.indices.any { turn.joined(it, at) && turn.words[it] in TEXTING }

    /** The depth ask at word [at] is not his own ask of the bot: reported, a task's content, relayed or put off. */
    private fun framed(turn: Turn, at: Int): Boolean =
        reported(turn, at) || task(turn, at) || relayed(turn, at) ||
            (at + 1 until turn.words.size).any { turn.joined(it, at) && turn.words[it] in LATER }

    /** A reporting verb whose subject isn't "I" or "you" stands before the ask in its clause ("my boss said explain
     *  the reasoning"), or ends the clause just before in its sentence ("Sam said, explain it in detail"). */
    private fun reported(turn: Turn, at: Int): Boolean {
        val w = turn.words
        fun reports(v: Int) = w[v] in REPORTED && !(turn.joined(v - 1, v) && w[v - 1] in OWN)
        var v = at - 1
        while (turn.joined(v, at)) {
            if (reports(v)) return true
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

    /** The ask is for someone else to make, in its clause: "tell Sam to explain it in detail", "ask Rose to walk him
     *  through it step by step". Not "tell me how to explain it in detail". */
    private fun relayed(turn: Turn, at: Int): Boolean =
        (0 until at).any { k ->
            turn.joined(k, at) && turn.words[k] in RELAY && turn.words.getOrNull(k + 1) !in setOf("me", "us") &&
                "to" in turn.words.subList(k + 1, at)
        }
}
