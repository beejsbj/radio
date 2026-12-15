package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * Only an explicit ask changes the usual short spoken style: "explain…", "walk me through it", "in detail", "more
 * detail", "the long version" ask for [JudgeAnswer.ReplyLength.Long]; "the short version", "briefly", "in one sentence"
 * for [JudgeAnswer.ReplyLength.Short]. A phrase uses up its words, so the "explain" in "quickly explain" is never read
 * again on its own. The turn is read part by part: split at commas, colons, dashes and full stops, at "and", "then" and
 * "but" ([PART_BREAKS]), and at a correction ([CORRECTIONS]).
 *  - **A refusal never flips a length** (#44 round 5). An ask with a refusal ([REFUSED]) before it in its part decides
 *    nothing: "don't explain it in detail", "it doesn't have to be detailed" and "don't give me the long version" are
 *    the usual style, which is already brief. All it does is cancel an ask of its own kind he made elsewhere: "explain
 *    it, but not in detail" is usual, and "I want the long version, not the short version" is long. Only a bare "no"
 *    straight before a verb isn't a refusal, as a recogniser may drop the comma: "no explain it again". Past "and" or
 *    "then" it still covers asks of the kind it turned down ("don't explain the backup and the restore in detail"),
 *    never the other kind ("don't explain it in detail and give me the short version" is short).
 *  - **A whole-turn limit wins** ([WHOLE_TURN]): "keep it short", "in short", "the short version" are short wherever
 *    they sit and whatever else the turn asks: "please keep it short and explain it in detail".
 *  - Otherwise a turn that holds both kinds asks for a short explanation, so it is short: "briefly explain how the
 *    backup works", "explain it in one sentence". Two exceptions: a correction between them lets the later ask win
 *    ("the short version, no wait, explain it fully" is long), and brevity on one part with depth on another is long
 *    ("explain the plan in detail and briefly mention the risks", [partly]).
 *  - An ask he reports from someone else counts for nothing: "Sam asked me to explain it", "my boss said, explain the
 *    reasoning". Only a reporting verb close before it in its clause, or ending the clause just before, with a subject
 *    other than "I" or "you", reports it: "The log says the backup failed, explain why" and "you said you'd explain
 *    it" are his own asks.
 *  - An ask that is a reminder's or a note's content, a message for someone else, or put off, counts for nothing:
 *    "remind me to explain the backup to Sam", "add a note: explain the reasoning", "tell Sam to explain it", "tell me
 *    more later". "Remind me, how does it work" is a question, and "your note says…" names a source.
 * Every entry in these lists has a row in `ReplyLengthRulesTest` that goes red without it (`docs/proof/T-311/sweep.py`).
 * Provisional (T-311): Burooj's own phrasings will decide the lists.
 */
object ReplyLengthRules {
    // First: the lists below are split into words as the object is made.
    private val WORD = Regex("[\\p{L}\\p{N}']+")
    private val TOKEN = Regex("[\\p{L}\\p{N}']+|[,;:.!?—–]|\\s-\\s")
    private val SENTENCE_ENDS = setOf(".", "!", "?")

    /** Choosing one length by name. */
    private val LONG_CHOICES = listOf(
        "long version", "longer version", "full version", "full explanation", "whole explanation", "full story",
        "long answer", "longer answer", "full answer",
    ).map(::words)
    private val SHORT_CHOICES = listOf(
        "short version", "shorter version", "short answer", "quick version", "just the answer", "the gist",
        "bottom line", "tldr", "tl dr",
    ).map(::words)

    /** Asking for depth with a verb. A bare "no" may stand straight before one ("no explain it again"). */
    private val LONG_VERBS = listOf(
        "explain", "walk me through", "walk through", "talk me through", "tell me more", "tell me everything",
        "say more", "expand on", "go deeper", "elaborate", "break it down",
    ).map(::words)

    /** Asking for depth in a way of answering, not a verb: on a part of its own it scopes that part ([partly]). */
    private val LONG_WAYS = listOf(
        "in detail", "into detail", "in depth", "detailed", "more detail", "more details", "step by step",
        "your reasoning", "the reasoning", "more depth",
    ).map(::words)

    /** Limits on the whole turn: short wherever they sit and whatever else the turn asks. */
    private val WHOLE_TURN = listOf("keep it short", "keep it brief", "in short", "in brief").map(::words) + SHORT_CHOICES

    private val SHORT = listOf(
        "briefly", "in one sentence", "in a sentence", "one sentence", "a sentence or two", "two sentences",
        "quickly explain", "quickly walk me through", "quick explanation",
    ).map(::words) + WHOLE_TURN

    private enum class Kind { Long, Short }

    /** Every ask phrase with its kind. None is the start of another, so at most one starts at any word; it uses up
     *  its words ([judge]). */
    private val ASKS: List<Pair<List<String>, Kind>> =
        (LONG_VERBS + LONG_WAYS + LONG_CHOICES).map { it to Kind.Long } + SHORT.map { it to Kind.Short }

    /** Words he corrects himself with, between two asks: then the later one wins. */
    private val CORRECTIONS = listOf("wait", "actually", "i mean", "sorry", "scratch that", "on second thought", "make that", "rather")
        .map(::words)

    /** Words that start another part of the ask: "explain the plan in detail and briefly mention the risks". */
    private val PART_BREAKS = setOf("and", "then", "but")

    /** Part breaks that end a refusal outright: "not the short version but the long version". After "and" or "then" it
     *  still covers asks of the kind it turned down: "don't explain the backup and the restore in detail". */
    private val CONTRASTS = setOf("but")

    /** Words that may stand between a reporting verb and the ask it reports: "Sam asked me to explain it". */
    private val REPORT_JOINING = setOf(
        "me", "you", "him", "her", "us", "them", "to", "that", "the", "a", "an", "i", "we", "he", "she", "they",
        "should", "could", "would", "can", "please", "just", "it",
    )

    /** Verbs that start a message for someone else: "tell Sam to explain it". */
    private val RELAY = setOf("tell", "ask", "text", "message", "email")

    /** Question words after "remind me": a question to answer, not a reminder to set. */
    private val QUESTIONS = setOf("how", "what", "why")

    /** Verbs that report someone else's ask: "Sam asked me to explain it", "my boss said explain it". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Negations and refusals: an ask after one in its part decides nothing. "no need" and "do not" are "no" and "not". */
    private val REFUSED = setOf(
        "don't", "dont", "doesn't", "doesnt", "didn't", "didnt", "not", "no", "never", "without", "skip", "spare", "stop",
    )

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Words after an ask, in its clause, that put it off: "tell me more later", "walk me through it tomorrow". */
    private val LATER = setOf("later", "tomorrow", "tonight", "sometime")

    private fun words(text: String): List<String> = WORD.findAll(normal(text)).map { it.value }.toList()

    private fun normal(text: String) = text.lowercase().replace('’', '\'')

    /** One ask found in the turn: [phrase], at word [at] of the whole turn. [refused]: a refusal stands before it in
     *  its part. */
    private class Ask(val kind: Kind, val phrase: List<String>, val refused: Boolean, val at: Int)

    private class Clause(val words: List<String>, val sentence: Int, val start: Int)

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val clauses = clauses(transcript)
        val asks = mutableListOf<Ask>()
        clauses.forEachIndexed { c, clause ->
            val said = clause.words
            // Once an ask in a clause is reported, so is the rest of it: "my boss said explain the reasoning".
            var reporting = false
            // A refusal earlier in this part: every ask after it decides nothing.
            var refusing = false
            // The kind of ask refused in an earlier part of this clause: asks of that kind stay refused.
            var carried: Kind? = null
            var i = 0
            while (i < said.size) {
                if (said[i] in PART_BREAKS) refusing = false
                if (said[i] in CONTRASTS || CORRECTIONS.any { starts(said, i, it) }) { refusing = false; carried = null }
                val match = ASKS.firstOrNull { starts(said, i, it.first) }
                if (match == null) {
                    if (refusal(said, i)) refusing = true
                    i++
                    continue
                }
                val (phrase, kind) = match
                val at = i
                i += phrase.size
                if (reporting || reported(clauses, c, at)) { reporting = true; continue }
                if (task(clauses, c, at) || relayed(said, at) || said.drop(i).any { it in LATER }) continue
                val refused = refusing || kind == carried
                carried = if (refused) kind else null
                asks += Ask(kind, phrase, refused, clause.start + at)
            }
        }
        val flat = clauses.flatMap { it.words }
        // The asks he kept since his last correction.
        val kept = mutableListOf<Ask>()
        var lastAt = -1
        for (ask in asks) {
            if (lastAt >= 0 && corrects(flat, lastAt + 1, ask.at)) kept.clear()
            lastAt = ask.at
            // A refused ask cancels an ask of its own kind, never the other: it moves the length towards the usual.
            if (ask.refused) kept.removeAll { it.kind == ask.kind } else kept += ask
        }
        val kinds = kept.map { it.kind }.toSet()
        return when {
            kinds.isEmpty() -> JudgeAnswer.ReplyLength.Usual
            kept.any { it.phrase in WHOLE_TURN } -> JudgeAnswer.ReplyLength.Short
            Kind.Short !in kinds -> JudgeAnswer.ReplyLength.Long
            Kind.Long !in kinds -> JudgeAnswer.ReplyLength.Short
            // Both kinds in one turn: a short explanation, unless the brevity is only for one part.
            partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long
            else -> JudgeAnswer.ReplyLength.Short
        }
    }

    /**
     * Both kinds were kept, none a whole-turn limit, but the brevity is for one part of the ask and the depth for
     * another: every short ask is in a part ([PART_BREAKS], or a clause) with words of its own, and a way of asking for
     * depth ([LONG_WAYS], or a length by name) is in a part with no brevity. "explain the first part briefly and then
     * the second part in detail" is long. Not "briefly, explain it in detail" ("briefly" has no words of its own, so it
     * is on the whole turn), nor "explain the backup and restore briefly" (the depth is only the verb).
     */
    private fun partly(kept: List<Ask>, clauses: List<Clause>, asks: List<Ask>): Boolean {
        val flat = clauses.flatMap { it.words }
        val part = IntArray(flat.size)
        var p = 0
        for (clause in clauses) {
            p++
            for (w in clause.words.indices) {
                if (clause.words[w] in PART_BREAKS) p++
                part[clause.start + w] = p
            }
        }
        val asked = BooleanArray(flat.size)
        for (ask in asks) for (k in ask.at until ask.at + ask.phrase.size) asked[k] = true
        fun ownWords(p: Int) = flat.indices.any { k -> part[k] == p && !asked[k] && flat[k] !in PART_BREAKS }
        val short = kept.filter { it.kind == Kind.Short }
        if (short.any { !ownWords(part[it.at]) }) return false
        return kept.any { ask ->
            ask.kind == Kind.Long && ask.phrase !in LONG_VERBS && short.none { part[it.at] == part[ask.at] }
        }
    }

    /** Word [i] of [said] is a refusal ([REFUSED]). Not "no" when only more "no"s stand between it and a verb ask:
     *  "no explain it again" is "No, explain…" with its comma lost. */
    private fun refusal(said: List<String>, i: Int): Boolean {
        if (said[i] !in REFUSED) return false
        if (said[i] != "no") return true
        var j = i
        while (j < said.size && said[j] == "no") j++
        return LONG_VERBS.none { starts(said, j, it) }
    }

    /** A correction ([CORRECTIONS]) in [flat] from word [from] up to, not including, word [until]. */
    private fun corrects(flat: List<String>, from: Int, until: Int): Boolean =
        (from until until).any { i -> CORRECTIONS.any { starts(flat, i, it) && i + it.size <= until } }

    /** [transcript]'s clauses, in order, each with the number of the sentence it is in. */
    private fun clauses(transcript: String): List<Clause> {
        val clauses = mutableListOf<Clause>()
        var current = mutableListOf<String>()
        var sentence = 0
        var start = 0
        for (token in TOKEN.findAll(normal(transcript)).map { it.value.trim() }) {
            if (token.any { it.isLetterOrDigit() }) {
                current += token
                continue
            }
            if (token.all { it == '\'' }) continue
            if (current.isNotEmpty()) clauses += Clause(current, sentence, start).also { start += current.size }
            current = mutableListOf()
            if (token in SENTENCE_ENDS) sentence++
        }
        if (current.isNotEmpty()) clauses += Clause(current, sentence, start)
        return clauses
    }

    private fun starts(said: List<String>, i: Int, phrase: List<String>): Boolean =
        said.subList(i, minOf(said.size, i + phrase.size)) == phrase

    /** The ask at [i] of clause [c] is someone else's, reported: a reporting verb before it in its clause, or ending the
     *  clause just before in the same sentence, whose subject isn't "I". */
    private fun reported(clauses: List<Clause>, c: Int, i: Int): Boolean {
        val said = clauses[c].words
        if ((0 until i).any { v ->
                said[v] in REPORTED && said.getOrNull(v - 1) !in OWN && (v + 1 until i).all { said[it] in REPORT_JOINING }
            }
        ) return true
        val before = clauses.getOrNull(c - 1)?.takeIf { it.sentence == clauses[c].sentence } ?: return false
        return before.words.last() in REPORTED && before.words.getOrNull(before.words.size - 2) !in OWN
    }

    /** Subjects whose "said" is still his own ask: "I said explain it", "you said you'd explain it". */
    private val OWN = setOf("i", "you")

    /** The ask at [i] is for someone else to make: "tell Sam to explain it", "ask Rose to walk him through it". */
    private fun relayed(said: List<String>, i: Int): Boolean =
        (maxOf(0, i - 4) until i).any { k ->
            said[k] in RELAY && said.getOrNull(k + 1) !in setOf("me", "us") && "to" in said.subList(k + 1, i)
        }

    /** The ask at [i] of clause [c] is what a reminder or a note should say, not an ask of the bot. */
    private fun task(clauses: List<Clause>, c: Int, i: Int): Boolean {
        val sentence = clauses[c].sentence
        return clauses.subList(0, c).any { it.sentence == sentence && it.words.indices.any { w -> isTask(it.words, w) } } ||
            (0 until i).any { isTask(clauses[c].words, it) }
    }

    /** Word [w] of [said] sets a task. Not "remind me" alone or before a question ("remind me, how does it work"),
     *  and not a note that says something ("your note says the backup failed"): there it is a source. */
    private fun isTask(said: List<String>, w: Int): Boolean {
        if (said[w] !in TASKS) return false
        if (said[w] == "remind" && said.getOrNull(w + 1) == "me" && (w + 2 == said.size || said[w + 2] in QUESTIONS)) return false
        return !(said[w] == "note" && said.getOrNull(w + 1) in REPORTED)
    }
}
