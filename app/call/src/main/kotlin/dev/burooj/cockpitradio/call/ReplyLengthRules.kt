package dev.burooj.cockpitradio.call

/**
 * How long a turn's reply should be (T-311), by the phone's own rule: the turn's own words, at the moment it is sent,
 * so no judge is waited on and nothing carries over to the next turn. It is also the judge's answer when the chain
 * doesn't give one ([FallbackJudge]).
 *
 * Only an explicit ask changes the usual short spoken style: "explain…", "walk me through it", "in detail", "the long
 * version" ask for [JudgeAnswer.ReplyLength.Long]; "the short version", "briefly", "in one sentence" for
 * [JudgeAnswer.ReplyLength.Short]. An ask he reports from someone else ("my boss said explain it"), one he turns down
 * ("no need to explain"), or both at once is [JudgeAnswer.ReplyLength.Usual].
 */
object ReplyLengthRules {
    // First: the lists below are split into words as the object is made.
    private val WORD = Regex("[\\p{L}\\p{N}']+")

    private val LONG = listOf(
        "explain", "walk me through", "walk through", "talk me through", "in detail", "in depth", "detailed",
        "tell me more", "step by step", "go deeper", "elaborate", "break it down", "your reasoning", "the reasoning",
        "long version", "longer version", "full version", "full explanation", "whole explanation", "full story",
    ).map(::words)
    private val SHORT = listOf(
        "short version", "shorter version", "briefly", "in brief", "in short", "in one sentence", "in a sentence",
        "one sentence", "tldr", "tl dr", "keep it short", "keep it brief", "just the answer", "short answer", "the gist",
        "bottom line",
    ).map(::words)

    /** Words that report someone else's ask, before it: "my boss said explain it". */
    private val REPORTED = setOf("said", "says", "asked", "asks", "told", "tells", "wants", "wanted", "wrote", "writes", "quote")

    /** Words that turn an ask down, just before it: "don't explain", "no need to explain", "without the full story". */
    private val REFUSED = setOf("don't", "dont", "not", "no", "without", "never", "skip")
    private const val REFUSAL_REACH = 4

    private fun words(text: String): List<String> = WORD.findAll(text.lowercase().replace('’', '\'')).map { it.value }.toList()

    fun judge(transcript: String): JudgeAnswer.ReplyLength {
        val said = words(transcript)
        val long = asks(said, LONG)
        val short = asks(said, SHORT)
        return when {
            long && !short -> JudgeAnswer.ReplyLength.Long
            short && !long -> JudgeAnswer.ReplyLength.Short
            else -> JudgeAnswer.ReplyLength.Usual
        }
    }

    /** Whether [said] holds one of [phrases] as his own ask: not reported from someone else, and not turned down. */
    private fun asks(said: List<String>, phrases: List<List<String>>): Boolean =
        said.indices.any { i ->
            phrases.any { phrase -> said.subList(i, minOf(said.size, i + phrase.size)) == phrase } &&
                said.subList(0, i).none { it in REPORTED } &&
                said.subList(maxOf(0, i - REFUSAL_REACH), i).none { it in REFUSED }
        }
}
