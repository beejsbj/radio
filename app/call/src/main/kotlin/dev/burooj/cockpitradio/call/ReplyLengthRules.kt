package dev.burooj.cockpitradio.call

/**
 * T-311. Decide at dispatch, from this turn alone. The fallback judge uses the same rule.
 *
 * Keep the short-answer policy separate. A limit wins, then negation. For "briefly" and
 * similar asks, a competing depth cue leaves the usual style. A cue alone can never give Long.
 * Only a complete request to the bot can do that. Extra context costs Usual by design.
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

    /** Cues for conflicting requests like "briefly explain it in detail". See [mixed]. */
    internal val DEPTH = listOf(
        "in detail", "into detail", "in depth", "detailed", "more detail", "more details", "step by step",
        "your reasoning", "the reasoning", "more depth", "fully", "thoroughly", "everything about",
    ).map(::words)

    /** Names for a longer reply. */
    internal val LONG_NAMES = listOf(
        "long version", "longer version", "full version", "full explanation", "whole explanation", "full story",
        "long answer", "longer answer", "full answer",
    ).map(::words)

    // A complete spoken request, including the addressee and what the depth modifies.
    // TOPIC has the only open slot, a single word after a determiner. No free prefix or tail.
    private const val POLITE = "(?:(?:can|could|would|will) you|can we|let's)"
    private const val OPENER = "(?:(?:okay|yes|so|now) )?(?:please )?(?:$POLITE (?:please )?)?"
    private const val TOPIC = "(?:it|this|that|(?:the|my|our) [\\p{L}\\p{N}]+)"
    private const val SUBJECT = "(?:$TOPIC|how $TOPIC works|why $TOPIC failed)"
    private const val MANNER = "(?:in (?:more )?(?:detail|depth)|step by step)"
    private const val PAUSE = "(?:and then |and |then )?"
    private const val THROUGH = "(?:walk|talk|run|take) (?:me|us) through"
    private const val REASONING = "(?:your|the) reasoning"
    private val lengthName = LONG_NAMES.joinToString("|") { it.joinToString(" ") }
    private val requests = listOf(
        "(?:explain|describe) $SUBJECT(?: to me)? $PAUSE$MANNER",
        "(?:explain|describe) $TOPIC (?:fully|thoroughly)",
        "explain $MANNER $SUBJECT",
        "$THROUGH $SUBJECT $PAUSE$MANNER",
        "go (?:through|over) it $MANNER",
        "(?:explain|$THROUGH) $REASONING",
        "(?:cover it|expand on $TOPIC|elaborate|break it down) $MANNER",
        "go into (?:more )?(?:detail|depth)(?: about $TOPIC)?",
        "tell (?:me|us) everything about $TOPIC",
        "give (?:me|us) (?:more details?|a detailed answer|$REASONING behind $TOPIC)",
        "(?:give|tell) (?:me|us) (?:the|a) (?:$lengthName)",
    )
    private val longRequest = Regex(OPENER + requests.joinToString("|", "(?:", ")(?: please)?"))

    // Speech to text may add a comma mid-request. Keep quotes and internal sentence breaks intact.
    private val spacing = Regex("[,\\s]+")
    private fun asksForDepth(transcript: String) = longRequest.matches(
        transcript.lowercase().trim().trimEnd('.', '!', '?').replace('’', '\'').replace(spacing, " ").trim(),
    )

    // The following clause rules only decide whether "briefly" is contested.
    private val ASKING = setOf(
        "explain", "walk", "tell", "give", "go", "talk", "describe", "break", "run", "take", "expand", "elaborate", "cover",
    )

    private val SUBJECTS = setOf("i", "he", "she", "they", "it")

    /** Words a depth phrase may have beside it and still make its clause alone: "…, in detail please". */
    private val ALONGSIDE = setOf("please", "and", "then", "the", "a")

    /** Verbs that ask for a length name in text, not spoken: "go ahead and text me the long version". */
    private val TEXTING = setOf("text", "send", "post", "write", "email")

    /** Negations, with any word ending in "n't". */
    internal val NEGATIONS = setOf(
        "dont", "doesnt", "didnt", "wont", "cant", "isnt", "wouldnt", "no", "not", "never", "without", "skip", "spare",
        "nothing", "none", "less", "fewer", "stop", "nah", "nope", "forget", "instead", "rather", "avoid", "cut", "drop",
        "save", "enough", "except", "minus", "hate", "leave", "easy", "light", "too", "cannot", "nay", "nor", "neither",
        "nobody",
    )

    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")
    private val OWN = setOf("i", "you")
    private val RELAY = setOf("tell", "ask", "text", "message", "email")
    private val TASKS = setOf("remind", "reminder", "note", "todo")
    private val QUESTIONS = setOf("how", "what", "why")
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

        fun find(phrases: List<List<String>>) = words.indices.filter { i -> phrases.any { starts(i, it) } }

        fun joined(i: Int, j: Int) = i in words.indices && j in words.indices && clause[i] == clause[j]
    }

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val turn = Turn(transcript)
        // A negation turns down "keep it short" straight before it, and a limit by name a few words before: "don't
        // give me the short version". Not "I don't have much time so keep it short".
        val limits = turn.find(LIMITS).map { it to 4 } + turn.words.indices.filter { kept(turn, it) }.map { it to 2 }
        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short
        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual
        if (turn.find(BRIEF).isNotEmpty()) {
            return if (mixed(turn)) JudgeAnswer.ReplyLength.Usual else JudgeAnswer.ReplyLength.Short
        }
        return if (asksForDepth(transcript)) JudgeAnswer.ReplyLength.Long else JudgeAnswer.ReplyLength.Usual
    }

    // Retain the existing treatment of mixed asks. A reported, deferred or relayed cue
    // doesn't cancel "briefly". The stricter whole-turn grammar cannot decide that.
    private fun mixed(turn: Turn): Boolean =
        turn.find(DEPTH).any { at -> asked(turn, at, DEPTH)?.let { !framed(turn, at) && !framed(turn, it) } == true } ||
            turn.find(LONG_NAMES).any { at ->
                asked(turn, at, LONG_NAMES)?.let { !framed(turn, at) && !framed(turn, it) && !texted(turn, at) && !texted(turn, it) } == true
            }

    private fun negation(word: String) = word.endsWith("n't") || word in NEGATIONS

    /** A word of [KEEP] at [i] with one of [KEPT] within four words after it, in its clause: "keep it really short". */
    private fun kept(turn: Turn, i: Int) =
        turn.words[i] in KEEP && (i + 1..i + 4).any { turn.joined(it, i) && turn.words[it] in KEPT }

    /** A negation stands in the [reach] words before word [i], in its clause: "not in one sentence". */
    private fun negated(turn: Turn, i: Int, reach: Int) = (i - reach until i).any { turn.joined(it, i) && negation(turn.words[it]) }

    // For a cue on its own after a comma, check the preceding request in the same sentence.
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
