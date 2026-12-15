package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * Only an explicit ask changes the usual short spoken style: "explain…", "walk me through it", "in detail", "more
 * detail", "the long version" ask for [JudgeAnswer.ReplyLength.Long]; "the short version", "briefly", "in one sentence"
 * for [JudgeAnswer.ReplyLength.Short]. A turn that holds both asks for a short explanation, so it is short: "briefly
 * explain how the backup works", "explain it in one sentence". Only a correction between them lets the later ask win:
 * "the short version, no wait, explain it fully" is long ([CORRECTIONS]). The turn is read clause by clause (split at
 * commas, colons, dashes and full stops):
 *  - An ask he turns down counts only when the refusal governs it: in its own clause, with only joining words between
 *    ("don't explain", "no need to go into detail", "I don't want you to explain it"). A refusal that is a clause of its
 *    own doesn't touch the ask after it: "No, walk me through it again", "I don't get it, explain"; nor does a bare
 *    "no" straight before the verb, as a recogniser may drop the comma: "no explain it again".
 *  - Turning down one length ([CHOICES]) asks for the other: "I don't want the long version" is short. Turning down a
 *    way of asking ("not in detail") cancels an ask of the same kind and is the usual style. Neither ever cancels the
 *    other kind of ask he kept: "I want the long version, not the short version" is long.
 *  - An ask he reports from someone else counts for nothing: "Sam asked me to explain it", "my boss said, explain the
 *    reasoning". Only a reporting verb close before it in its clause, or ending the clause just before, with a subject
 *    other than "I" or "you", reports it: "The log says the backup failed, explain why" and "you said you'd explain
 *    it" are his own asks.
 *  - An ask that is a reminder's or a note's content, a message for someone else, or put off, counts for nothing:
 *    "remind me to explain the backup to Sam", "add a note: explain the reasoning", "tell Sam to explain it", "tell me
 *    more later". "Remind me, how does it work" is a question, and "your note says…" names a source.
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

    private val LONG = listOf(
        "explain", "walk me through", "walk through", "talk me through", "in detail", "into detail", "in depth",
        "detailed", "more detail", "more details", "tell me more", "tell me everything", "say more", "expand on",
        "step by step", "go deeper", "elaborate", "break it down", "your reasoning", "the reasoning", "more depth",
    ).map(::words) + LONG_CHOICES
    private val SHORT = listOf(
        "briefly", "in brief", "in short", "in one sentence", "in a sentence",
        "one sentence", "keep it short", "keep it brief", "one or two sentences", "a sentence or two", "two sentences",
        "quickly explain", "quickly walk me through", "quick explanation",
    ).map(::words) + SHORT_CHOICES

    /** Words he corrects himself with, between two asks: then the later one wins. */
    private val CORRECTIONS = listOf("wait", "actually", "i mean", "sorry", "scratch that", "on second thought", "make that", "rather")
        .map(::words)

    /** Words that may stand between a reporting verb and the ask it reports: "Sam asked me to explain it". */
    private val REPORT_JOINING = setOf(
        "me", "you", "him", "her", "us", "them", "to", "that", "the", "a", "an", "i", "we", "he", "she", "they",
        "should", "could", "would", "can", "please", "just", "it",
    )

    /** Verbs that start a message for someone else: "tell Sam to explain it". */
    private val RELAY = setOf("tell", "ask", "text", "message", "email")

    /** Verbs a bare "no" can stand straight before without turning them down: "no explain it again". */
    private val VERBS = setOf("explain", "walk", "talk", "tell", "say", "expand", "go", "elaborate", "break")

    /** Question words after "remind me": a question to answer, not a reminder to set. */
    private val QUESTIONS = setOf("how", "what", "why", "when", "where", "who", "which")

    /** Verbs that report someone else's ask: "Sam asked me to explain it", "my boss said explain it". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Words that turn down the ask they govern: "don't explain", "no need to explain", "without the full story". */
    private val REFUSED = setOf("don't", "dont", "not", "no", "without", "never", "skip")

    /** The only words that may stand between a refusal and the ask it governs: "no need to go into detail". */
    private val JOINING = setOf(
        "need", "needs", "to", "for", "the", "a", "an", "any", "bother", "go", "going", "into", "so", "too", "much",
        "you", "have", "it", "me", "us", "really", "even", "want", "wanna", "like", "hear", "listen", "just",
    )

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Words after an ask, in its clause, that put it off: "tell me more later", "walk me through it tomorrow". */
    private val LATER = setOf("later", "tomorrow", "tonight", "sometime")

    private fun words(text: String): List<String> = WORD.findAll(normal(text)).map { it.value }.toList()

    private fun normal(text: String) = text.lowercase().replace('’', '\'')

    private enum class Kind { Long, Short }

    /** One ask found in the turn, at word [at] of the whole turn. [refused]: turned down by a refusal that governs it. */
    private class Ask(val kind: Kind, val choice: Boolean, val refused: Boolean, val at: Int)

    private class Clause(val words: List<String>, val sentence: Int, val start: Int)

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val clauses = clauses(transcript)
        val asks = mutableListOf<Ask>()
        clauses.forEachIndexed { c, clause ->
            val said = clause.words
            // Once an ask in a clause is reported, so is the rest of it: "my boss said explain the reasoning".
            var reporting = false
            for (i in said.indices) {
                val (kind, phrase) = LONG.firstOrNull { starts(said, i, it) }?.let { Kind.Long to it }
                    ?: SHORT.firstOrNull { starts(said, i, it) }?.let { Kind.Short to it }
                    ?: continue
                if (reporting || reported(clauses, c, i)) { reporting = true; continue }
                if (task(clauses, c, i) || relayed(said, i) ||
                    said.drop(i + phrase.size).any { it in LATER }
                ) continue
                val choice = phrase in LONG_CHOICES || phrase in SHORT_CHOICES
                asks += Ask(kind, choice, refused(said, i), clause.start + i)
            }
        }
        val flat = clauses.flatMap { it.words }
        var now: Kind? = null
        var lastAt = -1
        for (ask in asks) {
            val corrected = lastAt >= 0 && corrects(flat, lastAt + 1, ask.at)
            lastAt = ask.at
            val wants = when {
                !ask.refused -> ask.kind
                // Turning down one length by name asks for the other.
                ask.choice -> if (ask.kind == Kind.Long) Kind.Short else Kind.Long
                // Turning down a way of asking cancels an ask of its own kind, never the other.
                else -> {
                    if (now == ask.kind || corrected) now = null
                    continue
                }
            }
            now = when {
                now == null || now == wants || corrected -> wants
                // Both kinds in one turn: a short explanation.
                else -> Kind.Short
            }
        }
        return when (now) {
            Kind.Long -> JudgeAnswer.ReplyLength.Long
            Kind.Short -> JudgeAnswer.ReplyLength.Short
            null -> JudgeAnswer.ReplyLength.Usual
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

    /** A refusal governs the ask at [i]: before it in its clause, with only [JOINING] words between. */
    private fun refused(said: List<String>, i: Int): Boolean {
        var j = i - 1
        while (j >= 0 && said[j] in JOINING) j--
        if (j < 0 || said[j] !in REFUSED) return false
        // "no explain it again": a bare "no" straight before the verb is "No, explain…" with its comma lost.
        return !(said[j] == "no" && j == i - 1 && said[i] in VERBS)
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
