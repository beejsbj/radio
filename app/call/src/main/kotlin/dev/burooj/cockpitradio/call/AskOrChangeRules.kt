package dev.burooj.cockpitradio.call

/** What the phone's rules make of a live turn (T-226). */
enum class AskVerdict {
    /** Work for the bot: the engine starts its run at once. */
    Ask,

    /** Talk or a question the live voice answers itself: no run. */
    Talk,

    /** Could be either: the live voice asks Burooj whether to pass it on, and only his yes starts the run. */
    Unsure,
}

/**
 * The phone's rules for "an ask or a change, or just talk?" (T-226), deciding every live turn before it reaches the
 * live voice, so the voice is told whether a run started rather than guessing (ADR 0002; PR #45 round 2).
 *
 * Each sentence is read after what may open it: fillers and greetings ("okay", "hey"), "please", a bot's name, with or
 * without a comma ("Otto, add milk", "hey Otto add milk"), any first word called with a comma, the ways of asking
 * ("can you", "go ahead and", "tell Otto to"). Then:
 * - A verb that only does something ("add", "remind", "cancel", "schedule"), "make a note", "remember to",
 *   "don't forget", "let Sam know" or "turn off the lights": an [AskVerdict.Ask]. Followed by what makes it a noun
 *   ("schedule is packed") it is talk; alone ("cancel."), [AskVerdict.Unsure].
 * - Any verb whose object is only a pointer ("cancel that", "put it on the list", "undo it"), and "remind me what/why":
 *   [AskVerdict.Unsure], never an ask. They may be about the talk itself, and a hand-off would carry "that" to a bot
 *   that never heard what it points at (PR #45 round 3).
 * - A few idioms are talk ("change the subject", "read the room", "move on", "put it this way").
 * - A verb that is as often a noun ("book", "change", "update", "text", "check") is an ask only when what follows is
 *   its object ("book a table", "check my email"). Followed by what makes it a noun ("book was great", "change of
 *   plans", "text from Sam") it is talk; followed by anything else, [AskVerdict.Unsure].
 * - Looking up what the live voice's own tools answer ("check the weather", "look at my calendar") is talk.
 * - "I want to", "I need to" and the like before a doing verb: [AskVerdict.Unsure] ("I need to buy cat food").
 * - Anything else, including questions about the world ("what's on my calendar today"): talk.
 * One sentence that asks makes the turn an ask; otherwise one that is unsure makes it unsure. A clause after a comma
 * ("we're out of milk, put it on the list") can make a turn unsure, never an ask.
 *
 * Plain string rules, no model: they cost nothing and never leave the phone. A miss now costs a question ("want me to
 * pass that to Otto?") or, for talk, nothing; a false [AskVerdict.Ask] costs one bot run.
 */
object AskOrChangeRules {
    fun decide(transcript: String, names: Collection<String> = emptyList()): AskVerdict {
        val called = names.map { it.lowercase() }.toSet()
        val verdicts = sentences(transcript).flatMap { said ->
            // A later clause may make the turn unsure, never an ask: it may be talk said after the point.
            val clauses = said.indices.filter { said[it] == "," }.map { said.drop(it + 1).takeWhile { w -> w != "," } }
            listOf(sentence(said, called)) + clauses.map { sentence(it, called).let { v -> if (v == AskVerdict.Ask) AskVerdict.Unsure else v } }
        }
        return when {
            AskVerdict.Ask in verdicts -> AskVerdict.Ask
            AskVerdict.Unsure in verdicts -> AskVerdict.Unsure
            else -> AskVerdict.Talk
        }
    }

    /** His answer to "Want me to pass that to Otto?" ([confirmation]). */
    enum class Reply { Yes, No, Neither }

    /** [reply] to the question, and [rest]: what he said after it that is a line of its own ("add eggs too"). */
    data class Confirmation(val reply: Reply, val rest: String)

    /**
     * Burooj's answer to "Want me to pass that to Otto?" (PR #45 round 3, B1). Not the approvals' closed set: a natural
     * yes carries words. A leading yes ("yes", "yeah", "please do", "go ahead", "pass it on") is a yes for the line he
     * was asked about; a leading no ("no", "nah", "never mind", "don't") is a no. What follows is [Confirmation.rest], a
     * line of its own, except what only points back at the line asked about ("send it", "add it", "put it on the
     * list"), which is part of the yes. Anything else answers [Reply.Neither], and is a line of its own whole.
     */
    fun confirmation(transcript: String, names: Collection<String> = emptyList()): Confirmation {
        val called = names.map { it.lowercase() }.toSet()
        var words = sentences(transcript).flatMap { it + "," }.dropLastWhile { it == "," }
        words = words.dropWhile { it == "," || it in FILLERS }
        val reply = when {
            NO_LEADS.any { words.startsWith(*it) } -> Reply.No
            YES_LEADS.any { words.startsWith(*it) } -> Reply.Yes
            else -> return Confirmation(Reply.Neither, transcript.trim())
        }
        val leads = if (reply == Reply.Yes) YES_LEADS else NO_LEADS
        while (true) {
            val lead = leads.firstOrNull { words.startsWith(*it) } ?: AFTER_ANSWER.firstOrNull { words.startsWith(*it) }
            words = when {
                words.firstOrNull() == "," || words.firstOrNull() in called -> words.drop(1)
                lead != null -> words.drop(lead.size)
                // "send it", "put it on the list": the line asked about, again, up to the next comma.
                reply == Reply.Yes && pointsBack(words, called) -> words.dropWhile { it != "," }
                else -> break
            }
        }
        return Confirmation(reply, words.joinToString(" ").replace(" ,", ","))
    }

    /** Whether [words] open with a verb whose object is only a pointer: the line he was asked about. */
    private fun pointsBack(words: List<String>, names: Set<String>): Boolean {
        val opened = opening(words.takeWhile { it != "," }, names)
        val verb = opened.firstOrNull() ?: return false
        return (verb in DOERS || verb in NOUN_VERBS || verb in LOOKS || verb == "pass" || verb == "do") && opened.getOrNull(1) in POINTERS
    }

    /** Each sentence's words and commas, lower case. */
    private fun sentences(transcript: String): List<List<String>> =
        transcript.lowercase().replace('’', '\'').split(Regex("[.?!;:]+"))
            .map { Regex("[\\p{L}\\p{N}']+|,").findAll(it).map { m -> m.value }.toList() }

    private fun sentence(said: List<String>, names: Set<String>): AskVerdict {
        val words = opening(said, names)
        val verb = words.firstOrNull() ?: return AskVerdict.Talk
        val next = words.getOrNull(1)
        if (IDIOMS.any { words.startsWith(*it) }) return AskVerdict.Talk
        if (words.startsWith("note", "to", "self") || words.startsWith("send", "my", "love")) return AskVerdict.Unsure
        // A question about the talk itself ("remind me why we're doing this"), never a job.
        if (verb == "remind" && next == "me" && words.getOrNull(2) in QUESTIONS) return AskVerdict.Unsure
        if (words.startsWith("make", "a", "note") || words.startsWith("remember", "to") || words.startsWith("don't", "forget") ||
            words.startsWith("don't", "let", "me", "forget") || words.startsWith("make", "a", "reservation") ||
            words.startsWith("make", "a", "booking") || words.startsWith("make", "an", "appointment")
        ) {
            return AskVerdict.Ask
        }
        // "let Sam know I'm late": a message. "let me know" is talk.
        if (verb == "let" && words.getOrNull(2) == "know") return if (next == "me") AskVerdict.Talk else AskVerdict.Ask
        if (verb == "turn" && (next == "off" || next == "on")) return if (words.getOrNull(2) in POINTERS) AskVerdict.Unsure else AskVerdict.Ask
        WANTS.firstOrNull { words.startsWith(*it) }?.let { want ->
            val wanted = words.getOrNull(want.size)
            return if (wanted in DOERS || wanted in NOUN_VERBS) AskVerdict.Unsure else AskVerdict.Talk
        }
        if (verb == "tell") return if (next == "me" || next == null) AskVerdict.Talk else AskVerdict.Unsure
        if (verb in LOOKS && words.any { it in TOOL_TOPICS }) return AskVerdict.Talk
        if (verb in DOERS) return when {
            next == null -> AskVerdict.Unsure
            next in NOUN_NEXT -> AskVerdict.Talk
            next in POINTERS -> AskVerdict.Unsure
            else -> AskVerdict.Ask
        }
        if (verb in NOUN_VERBS || verb in LOOKS) return when {
            next == null || next in NOUN_NEXT -> AskVerdict.Talk
            next in POINTERS -> AskVerdict.Unsure
            next in OBJECTS || next in names -> AskVerdict.Ask
            else -> AskVerdict.Unsure
        }
        return AskVerdict.Talk
    }

    /** The sentence's words from its verb on: what may open it is dropped, and commas once that is done. */
    private fun opening(said: List<String>, names: Set<String>): List<String> {
        var words = said
        while (true) {
            val lead = LEADS.firstOrNull { words.startsWith(*it) }
            words = when {
                words.firstOrNull() == "," -> words.drop(1)
                lead != null -> words.drop(lead.size)
                words.firstOrNull() in names -> words.drop(1)
                // "tell Otto to add milk", "ask Rose to …", "get Otto to …": the ask is what follows "to".
                words.firstOrNull() in setOf("tell", "ask", "get") && words.getOrNull(2) == "to" -> words.drop(3)
                // "have Otto add milk".
                words.firstOrNull() == "have" && words.getOrNull(1) in names -> words.drop(2)
                // Any first word called with a comma ("Sam, add milk"), unless it is the verb itself ("add, um, milk").
                words.size > 2 && words[1] == "," && words[0] !in DOERS && words[0] !in NOUN_VERBS -> words.drop(2)
                else -> return words.filter { it != "," }
            }
        }
    }

    private fun List<String>.startsWith(vararg prefix: String) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    /** Verbs that only do something to Burooj's lists, calendar, messages or reminders. */
    private val DOERS = setOf(
        "add", "put", "remind", "jot", "move", "reschedule", "schedule", "cancel", "delete", "remove", "archive",
        "rename", "edit", "create", "draft", "send", "forward", "invite", "accept", "decline", "buy", "transfer",
        "snooze", "unmark", "undo",
    )

    /** Verbs that are as often nouns, or talk: an ask only before their object. */
    private val NOUN_VERBS = setOf(
        "book", "change", "update", "note", "set", "mark", "tick", "text", "message", "email", "reply", "record", "log",
        "save", "share", "pay", "order", "clear", "ping", "start",
    )

    /** Looking things up: work for the bot, unless the live voice's own tools answer it. */
    private val LOOKS = setOf("check", "find", "look", "search", "read")
    private val TOOL_TOPICS = setOf("weather", "forecast", "rain", "time", "calendar", "plan", "today's", "date")

    /** What starts a verb's object. */
    private val OBJECTS = setOf(
        "a", "an", "the", "my", "me", "it", "that", "this", "these", "those", "him", "her", "them", "us", "our",
        "everything", "all", "up", "some", "every", "mum", "mom", "dad", "tomorrow's", "today's",
    )

    /** What makes the word before it a noun, or the line talk: "book was great", "change of plans", "text from Sam". */
    private val NOUN_NEXT = setOf(
        "was", "is", "are", "were", "of", "from", "came", "comes", "went", "looks", "looked", "sounds", "seems", "has",
        "had", "i", "i'm", "i've", "we", "we're", "he's", "she's", "it's", "it'll", "you're", "they're", "thinking",
    )

    /** An object that only points: at the line he was asked about, or at the talk itself. */
    private val POINTERS = setOf("that", "it", "this", "these", "those", "them")

    /** "remind me what / why …": a question about the conversation. */
    private val QUESTIONS = setOf("what", "what's", "why", "how", "where", "when", "who", "which")

    /** Talk that opens with a doing verb. */
    private val IDIOMS = listOf(
        "mark my words", "change the subject", "read the room", "move on", "move over", "put it this way",
    ).map { it.split(" ").toTypedArray() }

    /** Sounds before an answer that say nothing. */
    private val FILLERS = setOf("um", "uh", "oh", "hmm", "erm", "well", "ah")

    /** A yes to "Want me to pass that on?", longest first where one starts another. */
    private val YES_LEADS = listOf(
        "yes please do", "yes please", "yes", "yeah", "yep", "yup", "sure", "okay", "ok", "please do", "go ahead",
        "go for it", "do it", "do that", "pass it on", "pass it along", "send it", "absolutely", "of course",
        "definitely", "sounds good", "why not",
    ).map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    /** A no to it. */
    private val NO_LEADS = listOf(
        "no thanks", "no thank you", "no", "nah", "nope", "never mind", "nevermind", "don't", "do not", "not now",
        "forget it", "leave it", "skip it",
    ).map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    /** Joining words between the answer and a new line ("yes, and add eggs"). */
    private val AFTER_ANSWER = listOf("and", "but", "also", "then", "too", "please", "thanks", "thank you")
        .map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    /** "I want to", "I need to": a wish that may or may not be a job. */
    private val WANTS = listOf(
        "i want to", "i need to", "i'd like to", "i have to", "i've got to", "i gotta", "we need to", "i should",
        "we should",
    ).map { it.split(" ").toTypedArray() }

    /** What may open an ask before its verb, longest first where one starts another. */
    private val LEADS = listOf(
        "go ahead and", "i need you to", "i want you to", "i'd like you to", "can you please", "could you please",
        "would it be possible to", "is it possible to", "make sure you", "make sure to", "let's", "maybe",
        "would you please", "will you please", "can you", "could you", "would you", "will you", "can we",
        "please", "okay", "ok", "so", "and", "hey", "hi", "um", "uh", "oh", "right", "also", "now", "just",
        "then", "quickly", "actually", "yeah", "well",
    ).map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }
}
