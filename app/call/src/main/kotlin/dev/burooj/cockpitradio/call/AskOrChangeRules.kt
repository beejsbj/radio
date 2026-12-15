package dev.burooj.cockpitradio.call

/**
 * The phone's own rules for "an ask or a change, or just talk?" (T-226): the judge when the plugin's chain can't
 * answer, and out of the box (the chain is off by default, and it judges addressing only), the judge for every
 * live turn.
 *
 * A line is an ask or a change when, after what may open it, it starts with a verb that does something: "add buy
 * cat food to my list", "remind me to call mum", "move the dentist to thursday". What may open it: a name called
 * with a comma ("Otto, add milk"), fillers and greetings ("okay", "hey"), "please", and the ways of asking someone
 * to do a thing ("can you", "could you", "go ahead and", "I need you to"). Questions about the world ("what's on my
 * calendar today", "what time is it") are not asks: the live voice answers those with its read tools, with no run.
 * "Can you believe this traffic" is not one either, as "believe" does nothing.
 *
 * Plain string rules, no model: they cost nothing and never leave the phone. A miss costs a job not started, which
 * Burooj hears, since nothing is reported done without a run; a false hit costs one bot run.
 */
object AskOrChangeRules {
    fun isAskOrChange(transcript: String): Boolean {
        var words = transcript.lowercase().replace('’', '\'')
            .split(Regex("[.?!;]+")).firstOrNull { it.isNotBlank() }
            ?.let { Regex("[\\p{L}\\p{N}']+|,").findAll(it).map { m -> m.value }.toList() }
            ?: return false
        // A name called before a comma: "Otto, add milk".
        if (words.size > 2 && words[1] == "," && words[0] !in DOERS) words = words.drop(2)
        words = words.filter { it != "," }
        var i = 0
        while (i < words.size) {
            val lead = LEADS.firstOrNull { lead -> lead.indices.all { words.getOrNull(i + it) == lead[it] } } ?: break
            i += lead.size
        }
        val verb = words.getOrNull(i) ?: return false
        if (verb == "don't" && words.getOrNull(i + 1) == "forget") return true
        return verb in DOERS
    }

    /** Verbs that do something to Burooj's lists, calendar, messages or reminders. Words that are as often talk, or
     *  an interruption ("stop", "make", "remember", "open"), are left out: a false hit starts a bot run. */
    private val DOERS = setOf(
        "add", "put", "remind", "note", "log", "record", "save", "jot",
        "move", "reschedule", "schedule", "book", "cancel", "delete", "remove", "clear", "archive",
        "change", "update", "rename", "edit", "set", "mark", "tick", "create", "draft",
        "send", "text", "message", "email", "reply", "forward", "invite", "share", "accept", "decline",
        "buy", "order", "pay", "transfer", "snooze", "unmark", "undo",
    )

    /** What may open an ask before its verb, longest first where one starts another. */
    private val LEADS = listOf(
        "go ahead and", "i need you to", "i want you to", "i'd like you to", "can you please", "could you please",
        "would you please", "will you please", "can you", "could you", "would you", "will you", "can we",
        "please", "okay", "ok", "so", "and", "hey", "hi", "um", "uh", "oh", "right", "also", "now", "just",
        "then", "quickly", "actually",
    ).map { it.split(" ") }.sortedByDescending { it.size }
}
