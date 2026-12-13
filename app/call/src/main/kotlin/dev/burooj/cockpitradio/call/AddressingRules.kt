package dev.burooj.cockpitradio.call

/**
 * The phone's own rules for "whom is Burooj speaking to?" (T-215): the judge when the plugin's chain
 * can't answer, and out of the box (the chain is off by default), the judge for every line.
 *
 * A bot is spoken to when its name is used the way you call to someone:
 *  - it opens a sentence, after at most a greeting or a filler ("Rose, what's for dinner", "okay
 *    Rose what's for dinner"), and is followed by a comma, by the end of the sentence, or by words
 *    that start an ask ("Rose what's...", "Rose can you...", "Rose remind me...");
 *  - it closes a sentence after a comma ("what's for dinner, Rose?"), or is set off by commas
 *    inside one ("can you, Coach, look at my run");
 *  - it follows "hey", "hi" or "hello" anywhere.
 * A name only mentioned is not ("tell Rose's sister I'm late", "Rose is coming over", "ask Rose
 * later", "cook the rice"), and neither is talk about someone that happens to look like a call
 * (the PR #25 review):
 *  - words inside double quotes are someone else's speech: `He said, "Rose, what's for dinner?"`;
 *  - a name straight followed by a word saying something about it, with no comma: "Hey, Rose said
 *    she'd be late", "hi Rose is here";
 *  - a name after a relation word: "I'm meeting my sister, Rose, at six", "my friend Rose";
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

    /** [transcript] without what it quotes: a quote left open runs to the end of the line. */
    private fun unquoted(transcript: String): String =
        transcript.replace(Regex("\"[^\"]*(\"|$)|“[^”]*(”|$)"), " ")

    /**
     * Whether [transcript] names a bot of [bots] other than [current] at all, possessives included:
     * only then might it be addressed to another bot, and only then is the judge asked.
     */
    fun namesAnotherBot(transcript: String, current: CallBot?, bots: List<CallBot>): Boolean {
        val words = sentences(transcript).flatten().map { it.word }
        return names(bots.filter { it.id != current?.id }).any { (_, name) -> indexOf(words, name) >= 0 }
    }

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
                val calls = when {
                    // About someone, not to them: "my sister, Rose, ...", "my friend Rose".
                    before != null && before.word in RELATIONS -> false
                    // "Hey, Rose said she'd be late": the name is the subject of what follows.
                    next != null && !last.pauseAfter && next.word in ABOUT_WORDS -> false
                    // "hey Rose", "hi Otto" anywhere.
                    before != null && before.word in GREETINGS -> true
                    // The name opens the sentence, after at most fillers, and then a pause, nothing,
                    // or an ask: "Rose, what's...", "Rose.", "rose what's for dinner".
                    // A name that is also a verb ("Cook any leftover rice") needs a question after it.
                    at == start -> next == null || last.pauseAfter ||
                        next.word in (if (name.size == 1 && name[0] in COMMON_VERBS) QUESTION_OPENERS else ASK_OPENERS)
                    // Set off by commas mid-sentence: "can you, Coach, look at my run".
                    before != null && before.pauseAfter && last.pauseAfter -> true
                    // It closes the sentence after a comma: "what's for dinner, Rose".
                    before != null && before.pauseAfter && next == null -> true
                    else -> false
                }
                if (calls) called += at to botId
            }
        }
        return called.maxByOrNull { it.first }?.second
    }

    private fun startsWith(words: List<String>, at: Int, name: List<String>): Boolean =
        at >= 0 && at + name.size <= words.size && name.indices.all { words[at + it] == name[it] }

    private fun indexOf(words: List<String>, name: List<String>): Int =
        (0..words.size - name.size).firstOrNull { startsWith(words, it, name) } ?: -1

    private val GREETINGS = setOf("hey", "hi", "hello", "yo", "oi")

    private val FILLERS = GREETINGS + setOf("okay", "ok", "oh", "so", "um", "uh", "er", "erm", "and", "right", "well", "alright", "actually", "now", "thanks", "thank", "you")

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
    )
}
