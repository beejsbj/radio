package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * Only an explicit ask changes the usual short spoken style: "explain…", "walk me through it", "in detail", "more
 * detail", "the long version" ask for [JudgeAnswer.ReplyLength.Long]; "the short version", "briefly", "in one sentence"
 * for [JudgeAnswer.ReplyLength.Short]. When a turn holds more than one, the last one he says wins: "the long version, no
 * wait, the short version" is short. The turn is read clause by clause (split at commas, colons, dashes and full stops):
 *  - An ask he turns down is a vote for the usual style, but only when the refusal governs it: in its own clause, with
 *    only joining words between ("don't explain", "no need to go into detail", "not in detail"). A refusal that is a
 *    clause of its own doesn't touch the ask after it: "No, walk me through it again", "I don't get it, explain".
 *  - An ask he reports from someone else counts for nothing: "Sam asked me to explain it", "my boss said, explain the
 *    reasoning". Only a reporting verb in the ask's own clause, or ending the clause just before, with a subject other
 *    than "I", reports it: "The log says the backup failed, explain why" is his own ask.
 *  - An ask that is a reminder's or a note's content, or put off, counts for nothing: "remind me to explain the backup
 *    to Sam", "add a note: explain the reasoning", "tell me more later".
 * Provisional (T-311): Burooj's own phrasings will decide the lists.
 */
object ReplyLengthRules {
    // First: the lists below are split into words as the object is made.
    private val WORD = Regex("[\\p{L}\\p{N}']+")
    private val TOKEN = Regex("[\\p{L}\\p{N}']+|[,;:.!?—–]|\\s-\\s")
    private val SENTENCE_ENDS = setOf(".", "!", "?")

    private val LONG = listOf(
        "explain", "walk me through", "walk through", "talk me through", "in detail", "into detail", "in depth",
        "detailed", "more detail", "more details", "tell me more", "tell me everything", "say more", "expand on",
        "step by step", "go deeper", "elaborate", "break it down", "your reasoning", "the reasoning", "long version",
        "longer version", "full version", "full explanation", "whole explanation", "full story",
    ).map(::words)
    private val SHORT = listOf(
        "short version", "shorter version", "briefly", "in brief", "in short", "in one sentence", "in a sentence",
        "one sentence", "tldr", "tl dr", "keep it short", "keep it brief", "just the answer", "short answer", "the gist",
        "bottom line",
    ).map(::words)

    /** Verbs that report someone else's ask: "Sam asked me to explain it", "my boss said explain it". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Words that turn down the ask they govern: "don't explain", "no need to explain", "without the full story". */
    private val REFUSED = setOf("don't", "dont", "not", "no", "without", "never", "skip")

    /** The only words that may stand between a refusal and the ask it governs: "no need to go into detail". */
    private val JOINING = setOf(
        "need", "needs", "to", "for", "the", "a", "an", "any", "bother", "go", "going", "into", "so", "too", "much",
        "you", "have", "it", "me", "us", "really", "even",
    )

    /** Words earlier in the sentence that make an ask a reminder's or a note's content: "remind me to explain…". */
    private val TASKS = setOf("remind", "reminder", "note", "todo")

    /** Words straight after an ask that put it off: "tell me more later". */
    private val LATER = setOf("later", "tomorrow", "tonight", "sometime")

    private fun words(text: String): List<String> = WORD.findAll(normal(text)).map { it.value }.toList()

    private fun normal(text: String) = text.lowercase().replace('’', '\'')

    private enum class Vote { Long, Short, Usual }

    private class Clause(val words: List<String>, val sentence: Int)

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val clauses = clauses(transcript)
        var last: Vote? = null
        clauses.forEachIndexed { c, clause ->
            val said = clause.words
            for (i in said.indices) {
                val (kind, phrase) = LONG.firstOrNull { starts(said, i, it) }?.let { Vote.Long to it }
                    ?: SHORT.firstOrNull { starts(said, i, it) }?.let { Vote.Short to it }
                    ?: continue
                if (reported(clauses, c, i) || task(clauses, c, i) || said.getOrNull(i + phrase.size) in LATER) continue
                last = if (refused(said, i)) Vote.Usual else kind
            }
        }
        return when (last) {
            Vote.Long -> JudgeAnswer.ReplyLength.Long
            Vote.Short -> JudgeAnswer.ReplyLength.Short
            else -> JudgeAnswer.ReplyLength.Usual
        }
    }

    /** [transcript]'s clauses, in order, each with the number of the sentence it is in. */
    private fun clauses(transcript: String): List<Clause> {
        val clauses = mutableListOf<Clause>()
        var current = mutableListOf<String>()
        var sentence = 0
        for (token in TOKEN.findAll(normal(transcript)).map { it.value.trim() }) {
            if (token.any { it.isLetterOrDigit() }) {
                current += token
                continue
            }
            if (token.all { it == '\'' }) continue
            if (current.isNotEmpty()) clauses += Clause(current, sentence)
            current = mutableListOf()
            if (token in SENTENCE_ENDS) sentence++
        }
        if (current.isNotEmpty()) clauses += Clause(current, sentence)
        return clauses
    }

    private fun starts(said: List<String>, i: Int, phrase: List<String>): Boolean =
        said.subList(i, minOf(said.size, i + phrase.size)) == phrase

    /** A refusal governs the ask at [i]: before it in its clause, with only [JOINING] words between. */
    private fun refused(said: List<String>, i: Int): Boolean {
        var j = i - 1
        while (j >= 0 && said[j] in JOINING) j--
        return j >= 0 && said[j] in REFUSED
    }

    /** The ask at [i] of clause [c] is someone else's, reported: a reporting verb before it in its clause, or ending the
     *  clause just before in the same sentence, whose subject isn't "I". */
    private fun reported(clauses: List<Clause>, c: Int, i: Int): Boolean {
        val said = clauses[c].words
        if ((0 until i).any { said[it] in REPORTED && said.getOrNull(it - 1) != "i" }) return true
        val before = clauses.getOrNull(c - 1)?.takeIf { it.sentence == clauses[c].sentence } ?: return false
        return before.words.last() in REPORTED && before.words.getOrNull(before.words.size - 2) != "i"
    }

    /** The ask at [i] of clause [c] is what a reminder or a note should say, not an ask of the bot. */
    private fun task(clauses: List<Clause>, c: Int, i: Int): Boolean {
        val sentence = clauses[c].sentence
        return clauses.subList(0, c).any { it.sentence == sentence && it.words.any { w -> w in TASKS } } ||
            clauses[c].words.subList(0, i).any { it in TASKS }
    }
}
