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
 * - A verb that only does something ("add", "remind", "cancel", "schedule"), "make a note", "remember to" or
 *   "don't forget": an [AskVerdict.Ask].
 * - A verb that is as often a noun ("book", "change", "update", "text", "check") is an ask only when what follows is
 *   its object ("book a table", "check my email"). Followed by what makes it a noun ("book was great", "change of
 *   plans", "text from Sam") it is talk; followed by anything else, [AskVerdict.Unsure].
 * - Looking up what the live voice's own tools answer ("check the weather", "look at my calendar") is talk.
 * - "I want to", "I need to" and the like before a doing verb: [AskVerdict.Unsure] ("I need to buy cat food").
 * - Anything else, including questions about the world ("what's on my calendar today"): talk.
 * One sentence that asks makes the turn an ask; otherwise one that is unsure makes it unsure.
 *
 * Plain string rules, no model: they cost nothing and never leave the phone. A miss now costs a question ("want me to
 * pass that to Otto?") or, for talk, nothing; a false [AskVerdict.Ask] costs one bot run.
 */
object AskOrChangeRules {
    fun decide(transcript: String, names: Collection<String> = emptyList()): AskVerdict {
        val called = names.map { it.lowercase() }.toSet()
        val verdicts = transcript.lowercase().replace('’', '\'').split(Regex("[.?!;:]+"))
            .map { sentence(Regex("[\\p{L}\\p{N}']+|,").findAll(it).map { m -> m.value }.toList(), called) }
        return when {
            AskVerdict.Ask in verdicts -> AskVerdict.Ask
            AskVerdict.Unsure in verdicts -> AskVerdict.Unsure
            else -> AskVerdict.Talk
        }
    }

    private fun sentence(said: List<String>, names: Set<String>): AskVerdict {
        val words = opening(said, names)
        val verb = words.firstOrNull() ?: return AskVerdict.Talk
        val next = words.getOrNull(1)
        if (words.startsWith("mark", "my", "words")) return AskVerdict.Talk
        if (words.startsWith("note", "to", "self")) return AskVerdict.Unsure
        if (words.startsWith("make", "a", "note") || words.startsWith("remember", "to") || words.startsWith("don't", "forget")) {
            return AskVerdict.Ask
        }
        WANTS.firstOrNull { words.startsWith(*it) }?.let { want ->
            val wanted = words.getOrNull(want.size)
            return if (wanted in DOERS || wanted in NOUN_VERBS) AskVerdict.Unsure else AskVerdict.Talk
        }
        if (verb == "tell") return if (next == "me" || next == null) AskVerdict.Talk else AskVerdict.Unsure
        if (verb in LOOKS && words.any { it in TOOL_TOPICS }) return AskVerdict.Talk
        if (verb in DOERS) return AskVerdict.Ask
        if (verb in NOUN_VERBS || verb in LOOKS) return when {
            next == null || next in NOUN_NEXT -> AskVerdict.Talk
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
                // "tell Otto to add milk", "ask Rose to …": the ask is what follows "to".
                (words.firstOrNull() == "tell" || words.firstOrNull() == "ask") && words.getOrNull(2) == "to" -> words.drop(3)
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
        "save", "share", "pay", "order", "clear",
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
        "had", "i", "i'm", "i've", "we", "we're", "he's", "she's", "it's", "it'll", "you're", "they're",
    )

    /** "I want to", "I need to": a wish that may or may not be a job. */
    private val WANTS = listOf(
        "i want to", "i need to", "i'd like to", "i have to", "i've got to", "i gotta", "we need to", "i should",
        "we should",
    ).map { it.split(" ").toTypedArray() }

    /** What may open an ask before its verb, longest first where one starts another. */
    private val LEADS = listOf(
        "go ahead and", "i need you to", "i want you to", "i'd like you to", "can you please", "could you please",
        "would you please", "will you please", "can you", "could you", "would you", "will you", "can we",
        "please", "okay", "ok", "so", "and", "hey", "hi", "um", "uh", "oh", "right", "also", "now", "just",
        "then", "quickly", "actually", "yeah", "well",
    ).map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }
}
