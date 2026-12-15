package dev.burooj.cockpitradio.call

/**
 * The phone's own answer to the judge's interruption question (T-217): was what Burooj said over a reply "stop",
 * "mm-hm", or someone else? Used when the plugin's judge chain can't answer (it is off by default, and today it
 * answers only who a line was for) and when the judge takes too long.
 *
 * Provisional (noted on T-217): only a stretch that begins with a stop word cuts the reply. Anything else restores
 * it, as speech over a reply was ignored before T-217: a sentence of his that starts some other way is lost, as
 * before, rather than a radio or a TV in the room cutting every reply. The judge chain is where that gets better.
 */
object InterruptionRules {
    /** A stop word at the start of the stretch, after up to three of "okay", "no" or "oh". What follows it is his turn. */
    private val STOP = Regex(
        """^[\s,.;:!?-]*(?:(?:okay|ok|no|oh)[\s,.;:!?-]+){0,3}(?:stop|wait|hold on|hang on|hold up|enough|quiet|shush|pause|cancel that|never ?mind)\b[\s,.;:!?-]*""",
        RegexOption.IGNORE_CASE,
    )

    /** Words that only say "go on". A stretch made of nothing else, up to four words, is a backchannel. */
    private val GO_ON = setOf(
        "mm", "mmm", "mmhm", "mhm", "hm", "hmm", "uhhuh", "uh", "huh", "ah", "oh", "yeah", "yes", "yep", "yup", "right",
        "okay", "ok", "sure", "alright", "all", "i", "see", "got", "it", "cool", "nice", "wow", "true", "exactly", "totally",
    )

    fun interruption(transcript: String): JudgeAnswer.Interruption {
        if (STOP.containsMatchIn(transcript)) return JudgeAnswer.Interruption.Stop
        val words = words(transcript)
        if (words.isNotEmpty() && words.size <= 4 && words.all { it in GO_ON }) return JudgeAnswer.Interruption.Backchannel
        return JudgeAnswer.Interruption.OtherSpeaker
    }

    /** [transcript] without the stop word it begins with: what Burooj said after "stop" is his turn. */
    fun withoutStop(transcript: String): String = transcript.replaceFirst(STOP, "").trim()

    /** Whether all of [heard] is a run of [reply]'s words, in order: the reply's own voice heard back past the echo
     *  canceller, never a sentence of his. */
    fun echoOf(heard: String, reply: String): Boolean {
        val h = words(heard)
        val r = words(reply)
        if (h.isEmpty() || h.size > r.size) return false
        return (0..r.size - h.size).any { from -> h.indices.all { r[from + it] == h[it] } }
    }

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
}
