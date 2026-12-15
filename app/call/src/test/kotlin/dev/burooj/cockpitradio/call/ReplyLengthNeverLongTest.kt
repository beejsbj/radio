package dev.burooj.cockpitradio.call

import dev.burooj.cockpitradio.call.JudgeAnswer.ReplyLength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-311. Attack complete requests and fragments separately, and prove the positive controls work. */
class ReplyLengthNeverLongTest {
    private fun phrases(list: List<List<String>>) = list.map { it.joinToString(" ") }

    // Use actual requests for each of the 13 depth cues and nine named lengths.
    private val depth = listOf(
        "explain it in detail", "go into detail", "describe it in depth", "give me a detailed answer",
        "go into more detail", "give me more details", "walk me through it step by step", "explain your reasoning",
        "walk me through the reasoning", "go into more depth", "explain it fully", "explain it thoroughly",
        "tell me everything about the backup",
    ) + phrases(ReplyLengthRules.LONG_NAMES).map { "give me the $it" }

    // Keep attacking with the former veto vocabulary even though Long no longer needs these lists.
    private val VETO = setOf(
        "fast", "hurry", "rush", "few", "gist", "nutshell", "minute", "minutes", "min", "mins", "sec", "secs", "second",
        "seconds", "sentence", "sentences", "line", "lines", "liner", "word", "words", "snappy", "tight", "highlights",
        "busy", "overview", "recap", "digest", "sum", "compact", "crisp", "abridged",
    )

    /** Word beginnings that veto Long: "shorter", "briefest", "quickie", "concise", "succinctly", "summary", "simply". */
    private val VETO_STEMS = listOf("short", "brief", "quick", "concis", "succinct", "summar", "simpl", "terse", "condens")

    private val refusals = ReplyLengthRules.NEGATIONS.toList() +
        listOf("don't", "won't", "can't", "isn't", "shouldn't", "no need", "rather not")

    private val brevity = phrases(ReplyLengthRules.BRIEF) + phrases(ReplyLengthRules.LIMITS) +
        ReplyLengthRules.KEPT.flatMap { listOf("keep it $it", "make it $it", "be $it") } +
        VETO + VETO_STEMS + "just the"

    /** Words and phrases with no listed depth phrase in them, nor any two of them side by side. */
    private val open = listOf(
        // Filler.
        "please", "so", "now", "it", "the backup", "can you", "I'm driving", "okay", "for me", "about the outage",
        "the details", "the whole thing", "long", "full",
        // Bare verbs.
        "explain", "walk me through", "tell me about", "go over", "tell me more", "elaborate", "go deeper",
        "break it down", "describe", "talk me through", "expand on",
        // Brevity and refusals in words the lists don't hold.
        "in a nutshell", "real quick", "cliff notes", "headline only", "long story short", "the condensed version",
        "in thirty seconds", "be snappy", "I'd hate that", "go easy", "leave it out", "that was too much", "you ramble",
    )

    /** Every order of [parts]. */
    private fun orders(parts: List<String>): List<List<String>> =
        if (parts.size <= 1) listOf(parts)
        else parts.indices.flatMap { i -> orders(parts.filterIndexed { j, _ -> j != i }).map { listOf(parts[i]) + it } }

    /** Every turn made of [parts], in every order, joined with a space or with a comma. */
    private fun turns(parts: List<String>) = orders(parts).flatMap { listOf(it.joinToString(" "), it.joinToString(", ")) }

    private fun longOnes(turns: Sequence<String>) = turns.filter { ReplyLengthRules.judge(it) == ReplyLength.Long }.toList()

    @Test
    fun `the lists hold depth, refusals and brevity`() {
        // The generator is only as good as its inputs: a list emptied by mistake would make every test below pass.
        assertTrue(depth.size >= 20 && refusals.size >= 40 && brevity.size >= 50 && open.size >= 35)
        // And each depth phrase alone is Long, so the tests below have something to turn down.
        assertEquals(emptyList<String>(), depth.filter { ReplyLengthRules.judge(it) != ReplyLength.Long })
    }

    @Test
    fun `depth with a refusal is never long`() {
        val turns = depth.asSequence().flatMap { d -> refusals.asSequence().flatMap { r -> turns(listOf(d, r)) } }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `depth with brevity is never long`() {
        val turns = depth.asSequence().flatMap { d -> brevity.asSequence().flatMap { b -> turns(listOf(d, b)) } }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `depth with a refusal and brevity, in any order, is never long`() {
        val turns = depth.asSequence().flatMap { d ->
            refusals.asSequence().flatMap { r -> brevity.asSequence().flatMap { b -> turns(listOf(d, b, r)) } }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `nothing without a listed depth phrase is long`() {
        // Every one, two or three of the open vocabulary, repeats allowed, in every order, by a space or a comma.
        val turns = open.asSequence().flatMap { a ->
            sequenceOf(a) + open.asSequence().flatMap { b ->
                turns(listOf(a, b)).asSequence() + open.asSequence().flatMap { c -> listOf("$a $b $c", "$a, $b, $c") }
            }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    /** Turns that hold a depth phrase ({p}) with no asking verb before it in its clause. */
    private val unasked = listOf(
        // Status questions.
        "is it {p}", "is the backup {p} done", "did the sync finish {p}", "was that {p}", "is this the {p}",
        "is my phone {p} charged",
        // Other senses.
        "that was {p}, thanks", "I like the {p}", "open the {p} view", "play {p}", "add {p} to my list",
        "who sings {p}", "what's the {p} forecast", "I {p} agree", "do you know {p}",
        // Refused or set aside, in words no list holds.
        "ditch the {p}, explain it", "the {p} can wait", "I already know the {p}", "{p}? hard pass", "scrap {p}",
        "omit {p} and explain it", "explain it, {p} later maybe",
        // An asking verb only after it.
        "{p} is hard to explain", "the {p} takes ages to go through",
        // To be sent in text.
        "text me {p}", "send me {p}", "email me {p}", "post {p} in the chat", "yes, put {p} in the chat",
    )

    /** A length name ({p}) asked for in text, even after an asking verb. */
    private val inText = listOf(
        "go ahead and text me the {p}", "give me the {p} in a text", "go ahead and post the {p}",
        "take the {p} and email it to me", "go ahead and send me the {p}", "go write up the {p}",
    )

    @Test
    fun `a depth phrase with no asking verb before it is never long`() {
        val all = phrases(ReplyLengthRules.DEPTH) + phrases(ReplyLengthRules.LONG_NAMES)
        val turns = unasked.asSequence().flatMap { frame ->
            all.asSequence().flatMap { p ->
                val turn = frame.replace("{p}", p)
                sequenceOf(turn, "okay so $turn", "$turn please", "hey, $turn, thanks")
            }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `a length name to be sent in text is never long`() {
        val turns = inText.asSequence().flatMap { frame ->
            phrases(ReplyLengthRules.LONG_NAMES).asSequence().map { frame.replace("{p}", it) }
        }
        assertEquals(emptyList<String>(), longOnes(turns))
    }

    @Test
    fun `no brevity or refusal turn the re-checks quoted is long`() {
        val quoted = javaClass.getResource("/reply-length-adversarial.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(quoted.size >= 90)
        assertEquals(emptyList<String>(), quoted.filter { ReplyLengthRules.judge(it) == ReplyLength.Long })
    }

    // Round 9. Cross genuine requests with context on either side, including after pauses.
    // Keep the counts executable so a smaller corpus cannot silently give the same result.
    private fun neverLong(count: Int, vararg fields: List<String>) {
        val corpus = fields.fold(listOf("")) { rows, field -> rows.flatMap { row -> field.map { row + it } } }
        assertEquals(count, corpus.distinct().size)
        assertEquals(emptyList<String>(), longOnes(corpus.asSequence()))
    }

    private val openers = listOf("", "please ", "can you ", "could you ", "would you ", "okay, can you please ")
    private val pauses = listOf(" ", ", ", ". ", " — ")

    @Test
    fun `an intent or a report is not an instruction`() {
        neverLong(1232, listOf(
            "I'll", "I'd", "we'll", "she'll", "you'll", "let me", "I need to", "I'm going to", "Sam will",
            "I always", "I could", "I plan to", "my boss said", "you did",
        ), pauses, depth)
    }

    @Test
    fun `a question about someone else or about the past is not an instruction`() {
        neverLong(1188, listOf("did ", "does ", "will ", "can ", "would ", "should "),
            listOf("Sam ", "the doctor ", "the article ", "the video ", "my boss ", "Rose ", "the manual ",
                "your answer ", "the report "), depth)
        neverLong(132, listOf("did you ", "did we ", "did I ", "did she ", "did they ", "did he "), depth)
    }

    @Test
    fun `questions about state and requests to notify`() {
        neverLong(2160, openers, listOf("tell me ", "give me a shout ", "let me know ", "explain "),
            listOf("if ", "when ", "once ", "whether ", "until "),
            listOf("the backup is ", "my phone is ", "the upload is "),
            listOf("fully done", "fully charged", "fully finished", "fully synced", "detailed enough", "in depth"))
    }

    @Test
    fun `actions and other senses of depth`() {
        neverLong(432, openers, listOf("run ", "take ", "go ", "cover ", "give me ", "break "),
            listOf("the migration step by step", "the detailed report", "the full version of the tests",
                "the long version of the route", "the pipes fully", "fully vegan", "fully offline", "fully electric",
                "the fully loaded one", "the full story to Sam", "the car in for a detailed service", "the cache fully"))
    }

    @Test
    fun `a named recipient is not the listener even when speech to text adds a pause`() {
        neverLong(2400, openers, listOf("tell ", "give ", "talk to ", "walk ", "explain it to "),
            listOf("Sam", "her", "my boss", "the team"), pauses,
            listOf("in detail", "the long version", "through it step by step", "everything about it", "about it in depth"))
    }

    @Test
    fun `requests for writing before and after every kind of depth`() {
        val written = listOf("in writing", "in the chat", "in a message", "over chat", "in the app", "on Telegram",
            "by email", "in a text", "in a document", "via DM", "in my inbox", "as a comment")
        neverLong(6336, openers, depth, pauses, written)
        neverLong(1056, written, pauses, depth)
    }

    @Test
    fun `brevity in other words and taking it back`() {
        neverLong(1408, depth, pauses, listOf("bare bones", "I'm driving", "I gotta go", "headlines only",
            "I only have a moment", "I'm at the door", "ELI5", "the cliff notes", "at a high level",
            "essentials only", "abbreviated", "bullet points", "my battery is dying", "trim it down",
            "I have a flight to catch", "I'm out of time"))
        neverLong(704, depth, pauses, listOf("scratch that", "nevermind", "cancel", "kidding", "jk", "hold on",
            "I take that back", "I changed my mind"))
        neverLong(528, listOf("ditch", "scrap", "omit", "hold off on", "quit saying", "I'm good on"), pauses, depth)
    }

    @Test
    fun `literal content conditionals and scheduled requests`() {
        neverLong(110, depth.map { "\"$it\"" } + depth.map { "“$it”" } + depth.map { "'$it'" } +
            depth.map { "«$it»" } + depth.map { "‘$it’" })
        neverLong(704, listOf("translate", "spell", "a file called", "the subject line is",
            "does this sound rude", "the password hint is", "read back", "add a calendar entry"), pauses, depth)
        neverLong(528, listOf("if I say", "when I ask", "unless I say", "whether I say", "after I leave", "tomorrow"), pauses, depth)
        neverLong(528, depth, pauses, listOf("tomorrow", "next week", "after dinner", "later", "if I ask", "once Sam arrives"))
    }

    @Test
    fun `each direct request still works with polite openers`() {
        val requests = openers.flatMap { prefix -> depth.map { "$prefix$it?" } }
        assertEquals(132, requests.distinct().size)
        assertEquals(requests, longOnes(requests.asSequence()))
    }
}
