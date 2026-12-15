package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * Only an explicit ask changes the usual short spoken style: "explain…", "walk me through it", "in detail", "more
 * detail", "the long version" ask for [JudgeAnswer.ReplyLength.Long]; "the short version", "briefly", "in one sentence"
 * for [JudgeAnswer.ReplyLength.Short]. A phrase uses up its words, so "in one sentence" is never read again as "one
 * sentence". A turn that holds both asks for a short explanation, so it is short: "briefly explain how
 * the backup works", "explain it in one sentence", "keep it short and explain why it failed". Two exceptions:
 *  - A correction between them lets the later ask win: "the short version, no wait, explain it fully" is long
 *    ([CORRECTIONS]).
 *  - Brevity on one part of the ask and a way of asking for depth on another is long: "explain the plan in detail
 *    and briefly mention the risks" ([partly]). The long note lets the bot be brief where he said so; the short one
 *    would cut the part he wanted in depth. A limit with no words of its own limits the whole turn: "keep it short,
 *    and explain the second part in detail" is short.
 * The turn is read clause by clause (split at commas, colons, dashes and full stops):
 *  - An ask he turns down counts only when a refusal governs it. A refusal governs the first ask it reaches with only
 *    joining words between ("don't explain", "no need to go into detail", "don't give me the long version"), and from
 *    there every later ask in its clause, whatever words lie between, up to "but", "just" or a correction ("don't
 *    explain how the backup works in detail"). A refusal that is a clause of its own doesn't touch the ask after it:
 *    "No, walk me through it again", "I don't get it, explain"; nor does one with words of its own before the ask ("I
 *    don't get it explain it again"), nor a bare "no" straight before the verb, as a recogniser may drop the comma: "no
 *    explain it".
 *  - Turning down one length ([LONG_CHOICES], [SHORT_CHOICES]) asks for the other: "don't give me the long version" is
 *    short. Turning down a way of asking ("not in detail") cancels an ask of the same kind and is the usual style.
 *    Neither ever cancels the other kind of ask he kept: "I want the long version, not the short version" is long.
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

    /** Choosing one length by name: turning it down asks for the other. */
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

    private val SHORT = listOf(
        "briefly", "in brief", "in short", "in one sentence", "in a sentence",
        "one sentence", "keep it short", "keep it brief", "a sentence or two", "two sentences",
        "quickly explain", "quickly walk me through", "quick explanation",
    ).map(::words)

    private enum class Kind { Long, Short }

    /** Every ask phrase with its kind. None is the start of another, so at most one starts at any word; it uses up
     *  its words ([judge]). */
    private val ASKS: List<Pair<List<String>, Kind>> =
        (LONG_VERBS + LONG_WAYS + LONG_CHOICES).map { it to Kind.Long } + (SHORT + SHORT_CHOICES).map { it to Kind.Short }

    /** Words he corrects himself with, between two asks: then the later one wins. */
    private val CORRECTIONS = listOf("wait", "actually", "i mean", "sorry", "scratch that", "on second thought", "make that", "rather")
        .map(::words)

    /** Words that end a refusal's reach in its clause, as a correction does: "not the short version but the long one",
     *  "don't explain it in detail just give me the gist". Before the first ask it governs, "just" joins instead: "not
     *  just the gist". */
    private val REACH_ENDS = setOf("but", "just")

    /** Words that start another part of the ask: "explain the plan in detail and briefly mention the risks". */
    private val PART_BREAKS = setOf("and", "then")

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

    /** Words that turn down the ask they govern: "don't explain", "no need to explain", "spare me the long version". */
    private val REFUSED = setOf("don't", "dont", "not", "no", "without", "never", "skip", "spare", "stop")

    /** The only words that may stand between a refusal and the first ask it governs: "no need to go into detail". */
    private val JOINING = setOf(
        "need", "to", "for", "the", "a", "an", "any", "bother", "go", "going", "into", "so", "too",
        "you", "have", "it", "me", "us", "really", "even", "want", "wanna", "like", "hear", "listen", "just",
        "give", "tell", "be", "read", "with", "explaining",
    )

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Words after an ask, in its clause, that put it off: "tell me more later", "walk me through it tomorrow". */
    private val LATER = setOf("later", "tomorrow", "tonight", "sometime")

    private fun words(text: String): List<String> = WORD.findAll(normal(text)).map { it.value }.toList()

    private fun normal(text: String) = text.lowercase().replace('’', '\'')

    /** One ask found in the turn: [phrase], at word [at] of the whole turn. [refused]: turned down by a refusal. */
    private class Ask(val kind: Kind, val phrase: List<String>, val refused: Boolean, val at: Int) {
        val choice get() = phrase in LONG_CHOICES || phrase in SHORT_CHOICES
    }

    private class Clause(val words: List<String>, val sentence: Int, val start: Int)

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val clauses = clauses(transcript)
        val asks = mutableListOf<Ask>()
        clauses.forEachIndexed { c, clause ->
            val said = clause.words
            // Once an ask in a clause is reported, so is the rest of it: "my boss said explain the reasoning".
            var reporting = false
            // Once a refusal governs an ask, it governs every later one in the clause, up to [REACH_ENDS] or a correction.
            var reach = false
            var i = 0
            while (i < said.size) {
                if (said[i] in REACH_ENDS || CORRECTIONS.any { starts(said, i, it) }) reach = false
                val match = ASKS.firstOrNull { starts(said, i, it.first) }
                if (match == null) { i++; continue }
                val (phrase, kind) = match
                val at = i
                i += phrase.size
                if (reporting || reported(clauses, c, at)) { reporting = true; continue }
                if (task(clauses, c, at) || relayed(said, at) || said.drop(i).any { it in LATER }) continue
                val refused = reach || refused(said, at, phrase)
                reach = refused
                asks += Ask(kind, phrase, refused, clause.start + at)
            }
        }
        val flat = clauses.flatMap { it.words }
        // The asks he kept since his last correction, each with the length it asks for.
        val kept = mutableListOf<Pair<Ask, Kind>>()
        var lastAt = -1
        for (ask in asks) {
            if (lastAt >= 0 && corrects(flat, lastAt + 1, ask.at)) kept.clear()
            lastAt = ask.at
            val wants = when {
                !ask.refused -> ask.kind
                // Turning down one length by name asks for the other.
                ask.choice -> if (ask.kind == Kind.Long) Kind.Short else Kind.Long
                // Turning down a way of asking cancels an ask of its own kind, never the other.
                else -> { kept.removeAll { it.second == ask.kind }; continue }
            }
            kept += ask to wants
        }
        val kinds = kept.map { it.second }.toSet()
        return when {
            kinds.isEmpty() -> JudgeAnswer.ReplyLength.Usual
            Kind.Short !in kinds -> JudgeAnswer.ReplyLength.Long
            Kind.Long !in kinds -> JudgeAnswer.ReplyLength.Short
            // Both kinds in one turn: a short explanation, unless the brevity is only for one part.
            partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long
            else -> JudgeAnswer.ReplyLength.Short
        }
    }

    /**
     * Both kinds were kept, but the brevity is for one part of the ask and the depth for another: every short ask is in
     * a part ([PART_BREAKS], or a clause) with words of its own, and a way of asking for depth ([LONG_WAYS], or a length
     * by name) is in a part with no brevity. "explain the first part briefly and then the second part in detail" is
     * long. Not "keep it short, and explain the second part in detail" nor "briefly, explain it in detail" (the limit
     * has no words of its own, so it is on the whole turn), nor "explain the backup and restore briefly" (the depth is
     * only the verb).
     */
    private fun partly(kept: List<Pair<Ask, Kind>>, clauses: List<Clause>, asks: List<Ask>): Boolean {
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
        fun ownWords(p: Int) = flat.indices.any { k ->
            part[k] == p && !asked[k] && flat[k] !in JOINING && flat[k] !in PART_BREAKS
        }
        val short = kept.filter { it.second == Kind.Short }.map { it.first }
        if (short.any { !ownWords(part[it.at]) }) return false
        return kept.any { (ask, wants) ->
            wants == Kind.Long && ask.phrase !in LONG_VERBS && short.none { part[it.at] == part[ask.at] }
        }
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

    /** A refusal governs [phrase], the first ask it reaches at [i]: before it in its clause, with only [JOINING] words
     *  between. */
    private fun refused(said: List<String>, i: Int, phrase: List<String>): Boolean {
        var j = i - 1
        while (j >= 0 && said[j] in JOINING) j--
        if (j < 0 || said[j] !in REFUSED) return false
        // "no explain it again": a bare "no" straight before the verb is "No, explain…" with its comma lost.
        return !(said[j] == "no" && j == i - 1 && phrase in LONG_VERBS)
    }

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
