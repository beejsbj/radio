package dev.burooj.cockpitradio.call

/**
 * The phone's own rules for "whom is Burooj speaking to?" (T-215): the judge when the plugin's chain
 * can't answer, and out of the box (the chain is off by default), the judge for every line.
 *
 * A bot is spoken to when its name is used the way you call to someone:
 *  - it opens a sentence, after at most a greeting or a filler ("Rose, what's for dinner", "okay
 *    Rose what's for dinner"), and is followed by a comma, by the end of the sentence, or by words
 *    that start an ask ("Rose what's...", "Rose can you...", "Rose remind me...") or a question
 *    with no comma ("Rose is it going to rain", "Rose will you call my mum");
 *  - it closes a sentence after a comma ("what's for dinner, Rose?"), or is set off by commas
 *    inside one and followed by an ask ("can you, Coach, look at my run", "Dad, Rose, what's for
 *    dinner"); set off with no ask after it, it is an item in a list ("Lunch with Ben, Rose, at noon");
 *  - it follows "hey", "hi" or "hello" with no pause between, when the greeting opens the line
 *    (after at most fillers), whatever comes next ("Hey Rose said Otto is late", "hi Rose is here").
 * A name only mentioned is not ("tell Rose's sister I'm late", "Rose is coming over", "ask Rose
 * later", "cook the rice"), and neither is talk about someone that happens to look like a call
 * (the PR #25 review):
 *  - words inside quotes are someone else's speech: `He said, "Rose, what's for dinner?"`;
 *  - a name straight followed by a word saying something about it, with no comma: "Hey, Rose said
 *    she'd be late", or a greeting someone else said: "I said hi Rose is here";
 *  - a name after a relation word, with a determiner ("my", "a", "the"), up to four words before it:
 *    "I'm meeting my sister, Rose, at six", "a friend of mine, Rose,"; or followed by a short
 *    appositive naming one: "Rose, my wife, is out". A relation word that opens the line is someone
 *    called, not described: "Dad, Rose, what's for dinner" is for Rose;
 *  - a name that is also a common verb ("Cook", "Coach") opening a sentence with no comma must be
 *    followed by a question word to count: "Cook what can I make" calls, "Cook any leftover rice"
 *    does not.
 * When a line calls to more than one bot, the last one called wins: "Thanks
 * Rose. Cook, what can I make?" is for Cook, while "Otto, ask Rose what's for dinner" only
 * mentions Rose, so it is for Otto.
 *
 * Plain string rules, no model: they cost nothing and never leave the phone. Their accuracy on the
 * labelled set is measured beside the plugin's providers (docs/proof/T-215/quality/).
 */
object AddressingRules {
    /** Whom [transcript], said on a call with [currentBotId], speaks to by name among [bots]. */
    fun addressed(transcript: String, currentBotId: String, bots: List<CallBot>): JudgeAnswer.Addressed {
        val names = names(bots)
        // The last sentence that calls to a bot decides: "Thanks Rose. Cook, what can I make?" is for Cook.
        return JudgeAnswer.Addressed(sentences(unquoted(transcript)).mapNotNull { vocative(it, names) }.lastOrNull())
    }

    private const val SINGLE = "'‘’＇"
    // An attached opening quote can look like an apostrophe. Keep only
    // familiar contraction and possessive endings as part of an unquoted word.
    private val ending = Regex("""(?:s|t|m|d|re|ll|ve)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val pairs = mapOf(
        '"' to "\"＂", '＂' to "＂\"", '“' to "”", '„' to "“”", '«' to "»", '»' to "«",
        '‹' to "›", '›' to "‹", '「' to "」", '『' to "』",
        '\'' to "'’", '‘' to "’'", '’' to "’'", '＇' to "＇",
    )

    /** Omit reported speech, including nested quotes. An unmatched opener hides the rest. */
    internal fun unquoted(transcript: String): String = unquoted(transcript, ArrayDeque())

    // Recognizers can omit every pause and comma. A free-text tail can
    // include a second listener, so admit only a complete day restriction.
    private val DAY_RESTRICTION = Regex(
        """(?:only for|only on|and) (?:today|tomorrow|monday|tuesday|wednesday|thursday|friday|saturday|sunday)[.!?]?""",
        RegexOption.IGNORE_CASE,
    )

    internal enum class PressBoundary { Continuation, Separate, Unclear }

    /** A pause is not a sentence boundary. A new request must start at the
     *  split and address the same bot both alone and in the whole turn. */
    internal fun pressBoundary(parts: List<String>, bots: List<CallBot>): PressBoundary {
        val closing = ArrayDeque<String>()
        val visible = parts.map { unquoted(it, closing) }
        val aliases = names(bots)
        fun recipient(text: String) = sentences(text).mapNotNull { vocative(it, aliases) }.lastOrNull()
        val first = recipient(visible.first())
        // A press spanning a second stretch cannot donate an address to an aside.
        // Treat quoted dictation and a complete day restriction as continuations.
        if (parts.size != 2) return PressBoundary.Unclear
        val left = visible.first().trimEnd()
        val right = visible.last()
        // Joining two stretches can create a different multi-word name. Use
        // the same joined text and quote handling as ordinary admission.
        val whole = recipient(unquoted(parts.joinToString(" ")))
        val together = if (whole == first) PressBoundary.Continuation else PressBoundary.Unclear
        val changed = recipient(right)
        // The pause is still open, even if recognition punctuated the first part.
        // An exact day restriction introduces no address. Preserve the original
        // recipient (including no name) and let ordinary admission decide.
        if (changed == null && left.isNotBlank() && DAY_RESTRICTION.matches(parts.last().trim())) return together
        if (first == null) return PressBoundary.Unclear
        if (right != unquoted(parts.last())) {
            return if (right.isBlank()) together else PressBoundary.Unclear
        }
        if (changed == null) return PressBoundary.Unclear
        val opening = sentences(right).singleOrNull() ?: return PressBoundary.Unclear
        val words = opening.map { it.word }
        if (aliases.none { (id, name) -> id == changed && startsWith(words, 0, name) }) return PressBoundary.Unclear
        if (changed == first) return together
        // A roster name after a relationship can be a description or a
        // fresh request. Never pick one recipient on conflicting evidence.
        if (left.last() !in ".?!;") return PressBoundary.Unclear
        return if (whole == changed && vocative(opening, aliases) == changed) PressBoundary.Separate
        else PressBoundary.Unclear
    }

    private fun unquoted(transcript: String, closing: ArrayDeque<String>): String = buildString {
        for ((i, mark) in transcript.withIndex()) {
            val single = mark in SINGLE
            val pair = pairs[mark]
            // A mark touching the end of a word can be a possessive (kids’ lunches).
            // Inside single quotes keep it private even if this costs a later address.
            val afterWord = single && mark != '‘' && transcript.getOrNull(i - 1)?.isLetterOrDigit() == true
            when {
                afterWord && closing.isNotEmpty() -> continue
                afterWord && ending.matchesAt(transcript, i + 1) -> append(mark)
                mark in closing.lastOrNull().orEmpty() &&
                    !(single && transcript.getOrNull(i + 1)?.isLetterOrDigit() == true) -> closing.removeLast()
                pair != null -> {
                    if (closing.isEmpty()) append(' ')
                    closing.addLast(pair)
                }
                closing.isEmpty() -> append(mark)
            }
        }
    }

    /**
     * Whether [transcript] names a bot of [bots] other than [current] at all, possessives included:
     * only then might it be addressed to another bot, and only then is the judge asked.
     */
    fun namesAnotherBot(transcript: String, current: CallBot?, bots: List<CallBot>): Boolean {
        val words = sentences(transcript).flatten().map { it.word }
        return names(bots.filter { it.id != current?.id }).any { (_, name) -> indexOf(words, name) >= 0 }
    }

    // A display name and a spoken id can sound alike. Two aliases for one
    // bot are harmless, but roster order cannot disambiguate different bots.
    private fun sharedNames(bots: List<CallBot>) = names(bots).groupBy({ it.second }, { it.first })
        .filterValues { ids -> ids.any { it != ids.first() } }

    internal fun ambiguousName(text: String, bots: List<CallBot>): Boolean {
        if (bots.size < 2) return false
        val spoken = unquoted(text)
        val aliases = names(bots)
        val words = sentences(spoken).flatten().map { it.word }
        val mentioned = aliases.filter { (_, name) -> indexOf(words, name) >= 0 }
        if (mentioned.map { it.first }.distinct().size < 2) return false
        if (sharedNames(bots).keys.any { indexOf(words, it) >= 0 }) return true
        return AskOrChangeRules.conflictingRecipients(spoken, aliases.associate { (id, name) -> name.joinToString(" ") to id })
    }

    /** Check again when an offer, queued job or unsent POST outlives a roster change. */
    fun uniqueRecipient(target: CallBot, bots: List<CallBot>) =
        target in bots && sharedNames(bots).values.none { target.id in it }

    private data class Word(val word: String, val possessive: Boolean, val pauseAfter: Boolean)

    /** Each bot's name, as lowercase words: its display name and its id ("burooj-inc" is "burooj inc"). */
    private fun names(bots: List<CallBot>): List<Pair<String, List<String>>> =
        bots.flatMap { bot ->
            listOf(bot.name, bot.id.replace('-', ' ').replace('_', ' '))
                .map { it.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty) }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { bot.id to it }
        }.sortedByDescending { it.second.size } // "burooj inc" before a bot called "burooj"

    /** The transcript as sentences of words, each word lowercased, with its apostrophe-s and any
     *  comma or dash after it noted. */
    private fun sentences(transcript: String): List<List<Word>> =
        transcript.split(Regex("[.?!;]+")).map { sentence ->
            Regex("[\\p{L}\\p{N}'’]+|[,:—–-]").findAll(sentence).map { it.value }.toList().let { tokens ->
                tokens.mapIndexedNotNull { i, token ->
                    if (!token[0].isLetterOrDigit()) return@mapIndexedNotNull null
                    val lower = token.lowercase().replace('’', '\'')
                    val possessive = lower.endsWith("'s") || lower.endsWith("s'")
                    val bare = lower.removeSuffix("'s").removeSuffix("'")
                    Word(bare, possessive, pauseAfter = tokens.getOrNull(i + 1)?.let { !it[0].isLetterOrDigit() } == true)
                }
            }
        }.filter { it.isNotEmpty() }

    /** The bot this sentence calls to, if any: the last one it calls to ("Otto, ask Rose to sit
     *  down, no sorry, Cook, can you..." is for Cook). */
    private fun vocative(sentence: List<Word>, names: List<Pair<String, List<String>>>): String? {
        val words = sentence.map { it.word }
        val called = mutableListOf<Pair<Int, String>>() // (where the name starts, which bot)
        var start = 0
        while (start < sentence.size && sentence[start].word in FILLERS) start++
        for ((botId, name) in names) {
            for (at in words.indices) {
                if (!startsWith(words, at, name)) continue
                val last = sentence[at + name.size - 1]
                if (last.possessive) continue
                val before = sentence.getOrNull(at - 1)
                val next = sentence.getOrNull(at + name.size)
                val asks = next != null && (next.word in ASK_OPENERS || asksQuestion(sentence, at + name.size))
                val calls = when {
                    // "hey Rose", "hi Otto" opening the line, even when a word about the name follows:
                    // "Hey Rose said Otto is late", "Hi Rose, my sister is visiting". "Hey, Rose said
                    // she'd be late" (a pause after the greeting) is the name as the subject, below,
                    // and so is a greeting that someone else said: "I said hi Rose is here".
                    before != null && before.word in GREETINGS && !before.pauseAfter && at - 1 < start -> true
                    // About someone, not to them: "my sister, Rose, ...", "a friend of mine, Rose,",
                    // "Rose, my wife, is out".
                    isAboutSomeone(sentence, at, name.size) -> false
                    // "Rose said she'd be late": the name is the subject of what follows, unless that
                    // is a question ("Rose is it going to rain").
                    next != null && !last.pauseAfter && next.word in ABOUT_WORDS && !asksQuestion(sentence, at + name.size) -> false
                    // The name opens the sentence, after at most fillers, and then a pause, nothing,
                    // or an ask: "Rose, what's...", "Rose.", "rose what's for dinner".
                    // A name that is also a verb ("Cook any leftover rice") needs a question after it.
                    at == start -> next == null || last.pauseAfter ||
                        (if (name.size == 1 && name[0] in COMMON_VERBS) {
                            next.word in QUESTION_OPENERS || asksQuestion(sentence, at + name.size)
                        } else asks)
                    // Set off by commas mid-sentence, then an ask: "can you, Coach, look at my run",
                    // "Dad, Rose, what's for dinner". Not a list ("Lunch with Ben, Rose, at noon").
                    before != null && before.pauseAfter && last.pauseAfter -> asks
                    // It closes the sentence after a comma: "what's for dinner, Rose".
                    before != null && before.pauseAfter && next == null -> true
                    else -> false
                }
                if (calls) called += at to botId
            }
        }
        return called.maxByOrNull { it.first }?.second
    }

    /** Whether the name at [at] (of [size] words) is someone Burooj is talking about: a relation word
     *  with a determiner ("my sister", "a friend") within the four words before it, or a short
     *  appositive with one after it ("Rose, my wife, is out"). A relation word that opens the line
     *  ("Dad, Rose, what's for dinner") is a call to that person, not a description. */
    private fun isAboutSomeone(sentence: List<Word>, at: Int, size: Int): Boolean {
        // "a bot called Rose", "the one named Rose": these two words are in RELATIONS, and mean it
        // with or without a determiner before them.
        if (sentence.getOrNull(at - 1)?.word.let { it == "called" || it == "named" }) return true
        for (i in maxOf(1, at - 4) until at) {
            if (sentence[i].word in RELATIONS && !sentence[i].possessive && sentence[i - 1].word in DETERMINERS) return true
        }
        val after = at + size
        if (!sentence[after - 1].pauseAfter || sentence.getOrNull(after)?.word !in DETERMINERS) return false
        val appositive = sentence.drop(after).take(4)
        val closes = appositive.indexOfFirst { it.pauseAfter }
        return closes >= 0 && appositive.take(closes + 1).any { it.word in RELATIONS && !it.possessive }
    }

    /** Whether the words from [at] are the start of a question, with no comma before it: "is it
     *  going to rain", "will you call my mum". Said after a name that is also a statement opener.
     *  "is there" asks only with something asked after it ("is there any bread"); "is there
     *  already", "is there on Thursdays" say where someone is. */
    private fun asksQuestion(sentence: List<Word>, at: Int): Boolean {
        if (sentence.getOrNull(at)?.word !in QUESTION_AUXILIARIES) return false
        val subject = sentence.getOrNull(at + 1)?.word
        if (subject != "there") return subject in QUESTION_SUBJECTS
        val existential = sentence.getOrNull(at + 2)?.word
        return existential in EXISTENTIALS && !(existential == "a" && sentence.getOrNull(at + 3)?.word in AMOUNTS)
    }

    private fun startsWith(words: List<String>, at: Int, name: List<String>): Boolean =
        at >= 0 && at + name.size <= words.size && name.indices.all { words[at + it] == name[it] }

    private fun indexOf(words: List<String>, name: List<String>): Int =
        (0..words.size - name.size).firstOrNull { startsWith(words, it, name) } ?: -1

    private val GREETINGS = setOf("hey", "hi", "hello", "yo", "oi")

    internal val FILLERS = GREETINGS + setOf("then", "okay", "ok", "oh", "so", "um", "uh", "er", "erm", "and", "right", "well", "alright", "actually", "now", "thanks", "thank", "you")

    /** Words that open a question, the only ask that may follow a verb-like name with no comma. */
    private val QUESTION_OPENERS = setOf(
        "what", "what's", "whats", "when", "where", "who", "why", "how", "which",
        "can", "could", "would", "do", "did", "have", "are", "please", "i", "i'm", "im", "i've", "we", "you",
    )

    /** Names that are also everyday verbs, so a line can open with them as an instruction. */
    private val COMMON_VERBS = setOf(
        "cook", "coach", "guide", "nurse", "judge", "mind", "plan", "play", "watch", "track", "note",
        "check", "clean", "train", "teach", "help", "budget", "shop", "read", "write", "mark", "will",
    )

    /** Words that, straight after a name with no comma, say something about that name. */
    private val ABOUT_WORDS = setOf(
        "said", "says", "say", "told", "tells", "is", "was", "isn't", "wasn't", "has", "had", "hasn't",
        "will", "won't", "wants", "wanted", "needs", "needed", "thinks", "thought", "called", "calls",
        "texted", "texts", "asked", "asks", "mentioned", "and", "or", "got", "went", "came", "likes",
        "loves", "hates", "knows", "knew", "sent", "left", "just", "always", "never", "isnt", "wasnt",
    )

    /** Words before a relation word that make it describe someone: "my sister", "a friend". */
    private val DETERMINERS = setOf("my", "our", "your", "his", "her", "their", "a", "an", "the", "this", "that", "one")

    /** An about-word that, followed by a [QUESTION_SUBJECTS] word, opens a question: "is it", "will you".
     *  Not "does" or "isn't": "Rose does the cooking" and "Rose isn't there tonight" are statements. */
    private val QUESTION_AUXILIARIES = setOf("is", "will")

    /** Words that, after [QUESTION_AUXILIARIES], make a question rather than a statement about the name.
     *  "the" and "that" are left out: "Rose is the dog fed yet" asks and "Rose is the best cook"
     *  doesn't, and nothing in the line tells them apart. The reviewers' labelled lines of that shape
     *  split evenly, and the rules false-switched every statement among them (PR #41). A missed
     *  question only means Burooj says the name again; a false switch sends his words to the wrong
     *  bot. */
    private val QUESTION_SUBJECTS = setOf(
        "it", "this", "we", "you", "i", "he", "she", "they", "anyone", "anybody", "everyone",
    )

    /** What may follow "is there" for it to ask: "is there any bread", "is there enough flour". Not
     *  "no" ("Rose is there no matter what"), nor "a" in an amount ([AMOUNTS]: "Rose is there a lot"). */
    private val EXISTENTIALS = setOf(
        "any", "anything", "anyone", "anybody", "enough", "some", "something", "a", "an", "another", "much", "many",
    )

    /** "a lot", "a bit"...: "a" that measures how much, not "is there a bus". */
    private val AMOUNTS = setOf("lot", "bit", "couple", "few", "little")

    /** Words that make the name after them someone Burooj is talking about. */
    private val RELATIONS = setOf(
        "sister", "brother", "mum", "mom", "mother", "dad", "father", "son", "daughter", "wife",
        "husband", "partner", "friend", "boss", "colleague", "cousin", "aunt", "uncle", "niece",
        "nephew", "grandma", "grandpa", "neighbour", "neighbor", "teacher", "doctor", "girlfriend",
        "boyfriend", "roommate", "flatmate", "coworker", "manager", "named", "called",
    )

    /** Words that, straight after a name with no comma, start an ask of that bot rather than a
     *  sentence about it ("Rose what's...", not "Rose is..."). */
    private val ASK_OPENERS = setOf(
        "what", "what's", "whats", "when", "where", "who", "why", "how", "which",
        "can", "could", "would", "do", "did", "have", "are", "please", "quick", "listen",
        "i", "i'm", "im", "i've", "i'd", "we", "we're", "let's", "lets", "let",
        "tell", "remind", "set", "add", "find", "check", "play", "read", "show", "give", "make", "put",
        "help", "start", "stop", "book", "order", "send", "note", "write", "look", "pull", "open", "any", "you",
        // a bare imperative: "Klaw, scrap that", "Rose bring the car round"
        "scrap", "cancel", "forget", "ignore", "never", "take", "bring", "call", "get", "pass", "turn", "go", "ask",
        "run", "schedule", "update", "delete", "remove", "move", "change", "search", "pick", "keep", "text", "save",
    )
}
