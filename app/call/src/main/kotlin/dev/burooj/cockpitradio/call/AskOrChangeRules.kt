package dev.burooj.cockpitradio.call

/** What the phone's rules make of a live turn (T-226). */
enum class AskVerdict {
    /** Work for the bot, in a line that names it: the engine starts its run at once. */
    Ask,

    /** Talk or a question the live voice answers itself: no run. */
    Talk,

    /** The phone asks whether to pass it on. Only a fresh yes can start the run. */
    Unsure,

    /** A named ask and a separate unconfirmed request. Never forward the pair on loss of Live. */
    Mixed,

    /** An unresolved choice or reserved approval needs a new request. A bare yes cannot settle it. */
    Choice,
}

/**
 * The phone's rules for "an ask or a change, or just talk?" (T-226), deciding every live turn before it reaches the
 * live voice, so the voice is told whether a run started rather than guessing (ADR 0002; PR #45 round 2).
 *
 * Each sentence is read after what may open it: fillers and greetings ("okay", "hey"), "please", a bot's name, with or
 * without a comma ("Otto, add milk", "hey Otto add milk"), the ways of asking
 * ("can you please", "go ahead and", "tell Otto to"). A bare "can you" can be about capability
 * even with a name and a concrete object. Confirm before dispatch, regardless of punctuation. Then:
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
 * A named ask cannot carry another instruction that needs confirmation. A clause after a comma
 * ("we're out of milk, put it on the list") can make a turn unsure, never an ask.
 *
 * **An ask must name a bot** (PR #45 round 4, the orchestrator's design call): "Otto, add milk", "hey Otto add milk",
 * "ask Otto to …", "have Otto …", "let Otto know …". Any other ask is [AskVerdict.Unsure]. No word rule can tell "put
 * the kettle on" said to someone in the room from an ask, since only whom it is said to differs, and with the judge
 * chain off nothing else hears that. The cost: an ask that names no bot takes one more exchange.
 *
 * Plain string rules, no model: they cost nothing and never leave the phone. A miss now costs a question ("want me to
 * pass that to Otto?") or, for talk, nothing; a false [AskVerdict.Ask] costs one bot run, and needs his bot's name.
 */
object AskOrChangeRules {
    /** An explicit take-back anywhere in the line defeats the earlier verb, even when
     *  recognition added no sentence break. Never use the withdrawn text for fallback. */
    fun withdrawn(text: String): Boolean {
        val words = sentences(text).flatten().filterNot { it == "," }
        // Keep looking after the first request, even across lost punctuation.
        // “Don't forget the bins” can start a reminder. “Send it. Don't send it”
        // cannot delegate the contradiction to the bot.
        var sawAction = false
        for ((i, word) in words.withIndex()) {
            // "Why not" can be a yes. After an action, even "never send" or
            // "not the draft" makes the original instruction unsafe to pass.
            if (sawAction && word in NEGATIONS_OR_STOPS) return true
            // A pause cannot detach a prohibition from its verb. Keep both
            // reminder forms. An initial “No,” alone can introduce a correction.
            if (word == "don't" || word == "dont" || (word == "not" && words.getOrNull(i - 1) == "do")) {
                val tail = words.drop(i + 1)
                if (sawAction || word != "don't" ||
                    !(tail.startsWith("forget") || tail.startsWith("let", "me", "forget"))) return true
            }
            // A later hold can take more than one word ("hold off on that").
            // Cancel and undo can also start separate instructions with their own object.
            if (sawAction && word in HOLDS) {
                val reminder = word == "forget" && i >= 3 && words.subList(i - 3, i) == listOf("don't", "let", "me")
                if (!reminder && (word !in DOERS || i == words.lastIndex || words.getOrNull(i + 1) in POINTERS)) return true
            }
            if (TAKE_BACKS.any { phrase ->
                    i + phrase.size <= words.size && words.subList(i, i + phrase.size) == phrase
                }) return true
            if (word in ACTION_WORDS) sawAction = true
        }
        return false
    }

    private val TAKE_BACKS = listOf(
        "take that back", "take it back",
        "changed my mind", "change of plans", "ignore that", "ignore it", "disregard that", "disregard it",
        "no wait", "wait no", "actually no", "actually don't", "actually do not", "no don't",
        "never mind", "nevermind", "scratch that", "on second thought", "on second thoughts",
    ).map { it.split(' ') }

    /** [to]: the bot the turn is with. Only its name makes an ask its run; none given, any of [names] does. */
    fun decide(
        transcript: String, names: Collection<String> = emptyList(), to: String? = null,
        readTools: Set<String> = emptySet(),
    ): AskVerdict {
        if (withdrawn(transcript)) return AskVerdict.Talk
        val called = names.map { it.lowercase() }.toSet()
        val mine = to?.lowercase()?.let { setOf(it) } ?: called
        // Reported speech supplies neither a recipient nor an instruction. An explicit
        // request outside a quote still needs consent to pass the entire original line.
        // Keep the question evidence before sentence splitting consumes punctuation.
        val needsConfirmation = YesOrNoRules.questionOrQuote(transcript)
        val ownWords = AddressingRules.unquoted(transcript)
        val sentences = sentences(ownWords).filter { it.isNotEmpty() }
        // The caller must choose a job or a recipient. A question mark may be missing.
        if (sentences.any { words -> words.any { it in ACTION_WORDS } }) {
            // Approval reserved for later cannot be granted by agreeing to pass the line now.
            // A quote can withhold authority ("written 'OK' from Legal"), never grant it.
            val words = WORD.findAll(pauses(transcript.lowercase())).map { it.value.trim('\'') }
                .filter { it.isNotEmpty() && it != "," }.toList()
            val line = words.joinToString(" ")
            if (sentences.any { "or" in it } || RESERVED_APPROVAL.containsMatchIn(line)) {
                return AskVerdict.Choice
            }
            // Check the whole turn before an opener or tag can turn the instruction
            // into an offer. A yes to passing it on cannot satisfy a future condition.
            if (DEFERRED.containsMatchIn(line) && !timingQuestion(words, called)) return AskVerdict.Choice
            // "Ask Otto if…" is a lookup. A yes cannot establish availability
            // or satisfy any other condition attached to a write.
            if (words.any { it == "if" || it == "whether" } &&
                words.any { it in ACTION_WORDS && it !in LOOKS && it != "ask" } &&
                !availabilityLookup(words, called)) return AskVerdict.Choice
        }
        if (needsSelection(sentences, called)) return AskVerdict.Choice
        val verdicts = sentences.map { said ->
            // An ask names its bot in its own sentence: "Otto, hang on. Cancel your plans" asks the room (round 5).
            val named = addressed(said, called, mine)
            val own = sentence(said, called, if (named) readTools else null)
                .let { if (it == AskVerdict.Ask && (!named || ownWords != transcript)) AskVerdict.Unsure else it }
            // Only count another instruction after a complete ask. The comma in
            // "Otto, add milk" and the conjunction in "add milk and eggs" don't qualify.
            for (i in said.indices) {
                if (said[i] != "," && (own != AskVerdict.Ask || said[i] !in QUALIFIERS)) continue
                val rest = said.drop(i + 1)
                val other = sentence(rest, called, if (named) readTools else null)
                if (own != AskVerdict.Ask) {
                    if (other != AskVerdict.Talk) return@map AskVerdict.Unsure
                    continue
                }
                // A trailing word on a deletion is not a second shopping item.
                val courtesy = said[i] == "," && rest.withoutCourtesyOrFillers().isEmpty()
                val closingName = said[i] == "," && said.closingPause(mine) == i
                val listItem = (said[i] == "," || said[i] == "and") && rest.size == 1 &&
                    rest.first() !in ACTION_WORDS && rest.first() !in HOLDS &&
                    open(said.take(i), called).words.firstOrNull() in setOf("add", "buy")
                if (other == AskVerdict.Talk && (listItem || closingName || courtesy)) continue
                if (sentence(said.take(i), called) == AskVerdict.Ask) return AskVerdict.Mixed
            }
            own
        }
        return when {
            // The bot receives the entire turn. A missed ask on either side
            // of a named instruction must not inherit its permission.
            AskVerdict.Ask in verdicts -> {
                // Speech recognition can split a short preface off the request.
                // Only a known preface can accompany the final sentence.
                val single = sentences.size == 1 || (sentences.size == 2 &&
                    isPreface(sentences.first()))
                when {
                    !single || verdicts.last() != AskVerdict.Ask || sentences.any(::optionalLookup) -> AskVerdict.Mixed
                    needsConfirmation -> AskVerdict.Unsure
                    else -> AskVerdict.Ask
                }
            }
            AskVerdict.Unsure in verdicts -> AskVerdict.Unsure
            else -> AskVerdict.Talk
        }
    }

    // Match the condition even across a pause. A final "as soon as possible" is urgency.
    private val DEFERRED = Regex(
        """\b(?:after|before|once|until|when|whenever|upon|following|unless|as soon as(?! possible$)|""" +
            """depending (?:on|upon)|(?:as|so) long as|the (?:moment|minute|instant)|on condition that)\b"""
    )

    // In "ask Otto if the book is available", "book" is the subject. Match
    // the whole lookup so it cannot conceal a conditional instruction.
    private fun availabilityLookup(words: List<String>, names: Set<String>) =
        words.size == 7 && words[0] == "ask" && words[1] in names &&
            (words[2] == "if" || words[2] == "whether") && words[3] == "the" &&
            words[5] == "is" && words[6] == "available"

    // "Would you cancel" can be an instruction. Only an explicit question
    // about whether cancellation is possible can be offered with a time limit.
    private fun timingQuestion(words: List<String>, names: Set<String>): Boolean {
        val question = open(words, names)
        return question.asksIfPossible && BOOKING_TIME.matches(question.words.joinToString(" "))
    }

    private val BOOKING_TIME = Regex(
        """cancel a (?:hotel )?(?:reservation|booking|ticket) (?:before|after) (?:check ?in|check ?out|the deadline|departure|arrival)"""
    )

    // Explicit permission language can occur on either side of the request,
    // without any particular conjunction. A bare "yes", "okay" or "go ahead" can also
    // be conversational, so require context for those words alone.
    private val RESERVED_APPROVAL = Regex(
        """\b(?:only (?:with|on|upon|at|after|once|when)|blessing|say so|(?:after|before|until|when|once|if|unless) (?:i|we|my|our)|""" +
            """subject to|pending|provided|assuming|contingent on|clearance|approv(?:al|es?|ed|ing)|permission|consent|""" +
            """authori[sz](?:ation|es?|ed|ing)|confirmation|green light|signoff|sign(?:s|ed|ing)? (?:it )?off|""" +
            """(?:say|says|said|saying) (?:yes|ok|okay)|(?:yes|ok|okay) in writing|""" +
            """(?:(?:after|before|until|when|once|unless|if|upon|with|without|following|my|our|their) (?:.* )?|""" +
            """(?:the|written) )(?:yes|ok|okay|go ahead))\b"""
    )

    // A name chooses the bot, not the object. Check before admitting a job
    // or offering it for a yes. A later instruction cannot finish “send to…”.
    private fun needsSelection(sentences: List<List<String>>, names: Set<String>): Boolean {
        var unfinished = false
        var sawInstruction = false
        for (said in sentences) {
            val named = addressed(said, names, names)
            val namedQuestion = named && said.any(::questionWord)
            var start = 0
            for (end in 0..said.size) {
                val boundary = said.getOrNull(end)
                if (boundary != null && boundary !in QUALIFIERS) continue
                val clause = open(said.subList(start, end).withoutCourtesyOrFillers(), names).words
                start = end + 1
                val want = WANTS.firstOrNull { clause.startsWith(*it) }
                val words = clause.drop(want?.size ?: 0)
                // A correction can replace only the destination ("actually Pat").
                // Even a complete first instruction must not be sent with its replacement.
                // Keep this state across pauses, sentences and empty clauses.
                val verb = words.firstOrNull()
                // Use the same request check as dispatch. Some actions start
                // with a phrase (“don't forget”) rather than a single verb.
                val action = verb in DOERS || verb in NOUN_VERBS || verb == "turn" ||
                    request(words, names, null) == AskVerdict.Ask
                val instruction = action || verb in ACTION_WORDS
                // “Edit: I meant Friday” and “delete that” have neither an
                // addressee nor a specific object. Keep their ordinary offer.
                if (instruction && (named || words.drop(1).any { it !in POINTERS })) sawInstruction = true
                if (sawInstruction && boundary in CORRECTIONS) return true
                if (verb == null) continue
                if (unfinished && instruction) return true
                if (!action && !unfinished) continue
                // “Remind me why…” asks about the conversation. The ordinary
                // rules below still require an offer for it.
                if (!namedQuestion && !unfinished && words.startsWith("remind", "me") && words.getOrNull(2) in QUESTIONS) continue
                if (namedQuestion || words.any(::questionWord)) return true
                if (!action) continue
                unfinished = words.size == 1 || words.last() in UNFINISHED ||
                    (verb == "turn" && words.size == 2 && words.last() in setOf("on", "off"))
            }
        }
        return false
    }

    private fun questionWord(word: String) = word in QUESTIONS || word == "whom" || word == "whose"

    private val PREFACES = setOf("ok", "okay", "hey", "hi", "um", "uh", "oh", "well", "it's early", "it's late")

    private fun isPreface(words: List<String>) = words.joinToString(" ") in PREFACES

    // Talk is the default for unfamiliar words, including missed asks. Only a whole
    // conversational phrase can cross to a bot without a new request after Live loss.
    internal fun canTransferConversation(text: String, recipient: String): Boolean {
        val phrase = text.trim().trimEnd('.', '!', '?').trimEnd().lowercase().replace('’', '\'')
            .replace(Regex("""\s+"""), " ")
        if (phrase in CONVERSATION) return true
        val name = recipient.trim().lowercase()
        if (name.isEmpty()) return false
        val addressed = when {
            phrase.startsWith("$name, ") -> phrase.removePrefix("$name, ")
            phrase.startsWith("$name ") -> phrase.removePrefix("$name ")
            else -> return false
        }
        // A request for a job list belongs to the bot named by the caller.
        return addressed in CONVERSATION || addressed == "list the jobs" || addressed == "list my jobs"
    }

    private val CONVERSATION = setOf(
        "hi", "hello", "hey", "good morning", "good afternoon", "good evening",
        "how are you", "how's it going", "how are you doing", "what's up",
        "what time is it", "what's the time", "what day is it", "which day is it", "what's the date",
        "what's the weather", "what's the weather like", "will it rain",
        "which is first", "which is next", "which one is first", "which one is next",
    )

    // A read tool and a bot are different recipients. Even an available read tool
    // does not authorize copying the lookup into a larger job or a Direct retry.
    fun containsOptionalLookup(text: String) = sentences(text).any(::optionalLookup)

    // The subject alone is enough. An unfamiliar verb must not select a new recipient.
    private fun optionalLookup(words: List<String>) = words.any {
        it.removeSuffix("'s") in OPTIONAL_TOPICS
    }

    private val OPTIONAL_TOPICS = setOf("calendar", "calendars", "plan", "plans")

    /** His answer to "Want me to pass that to Otto?" ([confirmation]). */
    enum class Reply {
        Yes, No,

        /** A questioned, quoted, withdrawn or changed answer. Nothing passes. */
        Changed,

        /** Not an answer: a line of its own. */
        Neither,
    }

    /** [reply] to the question, and [rest]: what he said after it that is a line of its own ("add eggs too"). */
    data class Confirmation(val reply: Reply, val rest: String)

    /**
     * Parse a possible answer and retain any separate instruction in its original words.
     * Only [answerToOffer] checks consent against the pending job. “Yes, send it”
     * can parse as a yes here and still change the action the caller was asked about.
     */
    fun confirmation(transcript: String, asked: String): Confirmation {
        val bot = asked.lowercase()
        // Keep source positions. The normalized words decide consent but cannot reconstruct
        // the next instruction's case, addresses, decimal points or time separators.
        val tokens = CONFIRMATION_TOKEN.findAll(transcript).toList()
            .dropLastWhile { it.value.first() in ",$STOPS" }
        val said = tokens.map {
            if (it.value.first() in STOPS) "," else it.value.lowercase().replace('’', '\'')
        }
        // Enrolled callers may need to say the recipient's full name before yes.
        val name = bot.split(' ')
        var words = if (name.size > 1 && said.take(name.size) == name) said.drop(name.size) else said
        words = words.dropWhile { it == "," || it in FILLERS || it == bot }
        val reply = when {
            NO_LEADS.any { words.startsWith(*it) } -> Reply.No
            YES_LEADS.any { words.startsWith(*it) } -> Reply.Yes
            else -> return Confirmation(Reply.Neither, transcript.trim())
        }
        // Keep an answer like “Send it?” tied to this offer even on fallback. Other
        // questions without an answer lead remain independent conversation above.
        if (YesOrNoRules.questionOrQuote(transcript)) return Confirmation(Reply.Changed, "")
        // Never peel a prohibition off its object. Speech recognition can put a comma
        // anywhere in "do not, please, delete my notes, Otto".
        fun original(after: List<String>) = if (after.isEmpty()) "" else
            transcript.substring(tokens[tokens.size - after.size - 1].range.last + 1).trim()
        if (reply == Reply.No) {
            val next = words.drop(1).dropWhile { it == "," }
            if (words.first() != "no" || next.firstOrNull() != "but") return Confirmation(Reply.No, "")
            val rest = original(next.drop(1).dropWhile { it == "," })
            return Confirmation(Reply.No, if (newLine(rest, bot)) rest else "")
        }
        if (YesOrNoRules.acknowledgement(said, FILLERS) || withdrawn(transcript)) return Confirmation(Reply.Changed, "")
        while (true) {
            // The line asked about, again, first: "send it to Otto" is longer than the yes "send it".
            val lead = pointBack(words, bot) ?: YES_LEADS.firstOrNull { words.startsWith(*it) }
                ?: POLITE.firstOrNull { words.startsWith(*it) }
            words = when {
                words.firstOrNull() == "," || words.firstOrNull() == bot -> words.drop(1)
                lead != null -> words.drop(lead.size)
                else -> break
            }
        }
        if (words.isEmpty()) return Confirmation(reply, "")
        val joiner = YES_JOINERS.firstOrNull { words.startsWith(*it) }
        val after = words.drop(joiner?.size ?: 0).dropWhile { it == "," }
        val rest = original(after)
        return when {
            joiner == null -> Confirmation(Reply.Changed, "")
            // "okay then", "go ahead and add it", "yes, and put it on the list": the yes, and nothing new.
            after.isEmpty() && joiner.contentEquals(arrayOf("then")) -> Confirmation(Reply.Yes, "")
            after.isNotEmpty() && after.all { it == "," || it in THANKS } -> Confirmation(Reply.Yes, "")
            pointBack(after, bot)?.let { it.size == after.size } == true -> Confirmation(Reply.Yes, "")
            newLine(rest, bot) -> Confirmation(Reply.Yes, rest)
            else -> Confirmation(Reply.Changed, "")
        }
    }

    // Parsing a new imperative does not establish that it is separate work.
    // Decide against the actual offer before committing either part. Only a
    // simple shopping addition has an independent object we accept in one turn.
    fun answerToOffer(transcript: String, asked: String, offer: String): Confirmation {
        val answer = confirmation(transcript, asked)
        if (answer.reply != Reply.Yes) return answer
        // “Do it” and “pass it on” confirm the offer. An action like “book
        // it” can reverse a cancellation even though it points at the same object.
        // Only the separately retained instruction can contain another action.
        // “Put it on the list” changes a wish to buy into a request to record it.
        // Check the consent portion even when another item follows it.
        val changed = Confirmation(Reply.Changed, "")
        val consent = transcript.trimEnd().removeSuffix(answer.rest)
        if (sentences(consent).any { words -> words.any { it in ACTION_WORDS || it == "list" } }) return changed
        if (answer.rest.isEmpty()) return answer
        val original = sentences(offer).filter { it.isNotEmpty() }.singleOrNull() ?: return changed
        val prefix = WANTS.firstOrNull { original.startsWith(*it) } ?: return changed
        val job = original.drop(prefix.size)
        if (job.firstOrNull() != "buy" || !item(job.drop(1))) return changed
        val extra = sentences(answer.rest).first()
        val request = if (extra.firstOrNull() == asked.lowercase()) extra.drop(1).dropWhile { it == "," } else extra
        return if (request.firstOrNull() == "add" && item(request.drop(1).dropLastWhile { it == "too" })) answer else changed
    }

    // An item or a measured quantity. No destination, reference or next clause.
    private fun item(words: List<String>): Boolean {
        val name = words.dropWhile { it.toIntOrNull() != null }
        val item = if (name.size >= 3 && name[1] == "of" && name.size < words.size) name.drop(2) else name
        return item.size in 1..2 && words.none {
            it in ACTION_WORDS || it in QUALIFIERS || it in HOLDS || it in POINTERS || it in BOT_TOPICS ||
                it in setOf("from", "to", "on", "for", "with", "without")
        }
    }

    // A yes can carry one clear instruction, not an uncertain request or another
    // clause that might qualify the yes. Keep the original words for delivery.
    private fun newLine(rest: String, bot: String): Boolean {
        // The comma after the recipient and the separators in 1.5 or 5:30
        // do not split the instruction. Other clauses need a fresh turn.
        val single = sentences(rest).filter { it.isNotEmpty() }.singleOrNull()
            ?: return false
        val words = if (single.take(2) == listOf(bot, ",")) single.drop(2) else single
        if (words.any { it in HOLDS || it in QUALIFIERS }) return false
        return sentence(words, setOf(bot)) == AskVerdict.Ask
    }

    // Apply the same boundary to an immediate hand-off and to a new instruction after yes.
    private val CORRECTIONS = setOf("actually", "instead", "rather", "correction", "sorry", "mean", "meant")
    private val QUALIFIERS = CORRECTIONS + setOf(",", "but", "except", "or", "and", "also", "plus", "then",
        "unless", "if", "dont", "otherwise", "however", "afterwards", "next", "finally")

    /**
     * Whether [said] is said by name to one of [mine]: first ("Otto, add milk"), as "ask Otto to …", or last
     * ("…, Otto"). A name of another bot of [names] isn't enough: "please Rose, add milk" in a call with Otto is never
     * Otto's run (Codex, round 5).
     */
    private fun addressed(said: List<String>, names: Set<String>, mine: Set<String>): Boolean {
        if (open(said, names).named in mine) return true
        // As with a compound opening, require confirmation for a compound closing.
        return said.closingPause(mine) != null
    }

    /** A closing address can also be a list item. It must not override a different
     * recipient at the start, including an indirect request such as "ask Otto to". */
    internal fun conflictingRecipients(text: String, recipients: Map<String, String>): Boolean =
        sentences(text).any { words ->
            val end = words.closingPause(recipients.keys, allowCompound = true) ?: return@any false
            val first = open(words.take(end), recipients.keys).named ?: return@any false
            val last = words.withoutCourtesyOrFillers().drop(end + 1).joinToString(" ")
            recipients[first] != recipients[last]
        }

    // The pause belongs to the closing address. A name in “send it to Otto”
    // belongs to the payload, even when the caller adds “please”.
    private fun List<String>.closingPause(names: Set<String>, allowCompound: Boolean = false): Int? {
        val end = withoutCourtesyOrFillers()
        val pause = end.lastIndexOf(",")
        if (pause <= 0 || (!allowCompound && pause != end.size - 2)) return null
        return pause.takeIf { end.drop(it + 1).joinToString(" ") in names }
    }

    // “Please, Otto” and “Otto, please” leave the same request for both
    // classification and retry comparison. Only strip an address after a pause.
    private fun List<String>.withoutClosingAddressAndCourtesy(names: Set<String>): List<String> {
        val end = closingPause(names, allowCompound = true) ?: size
        return take(end).withoutCourtesyOrFillers()
    }

    // Compare and classify without a trailing hesitation, but keep the original
    // words on the turn. Do not expand the grammar for answering an approval.
    private val HESITATION = Regex("u+m+|u+h+|e+r+m*|h*m{2,}|a+h+")

    private fun String.isFiller() = this in FILLERS || HESITATION.matches(this)

    private fun List<String>.withoutCourtesyOrFillers(): List<String> {
        var end = size
        while (end > 0) {
            when {
                this[end - 1] in setOf(",", "please", "thanks", "cheers") || this[end - 1].isFiller() -> end--
                end >= 2 && this[end - 2] == "thank" && this[end - 1] == "you" -> end -= 2
                else -> break
            }
        }
        return take(end)
    }

    /** The line asked about, said again after a yes ("send it", "put it on the list"), up to a comma or the end. */
    private fun pointBack(words: List<String>, bot: String): Array<String>? {
        if (words.firstOrNull() !in POINT_BACK_VERBS || words.getOrNull(1) !in POINTERS) return null
        val tail = POINT_BACK_TAILS.map { t -> t.map { if (it == "<bot>") bot else it } }.firstOrNull { tail ->
            words.drop(2).startsWith(*tail.toTypedArray()) && words.getOrNull(2 + tail.size).let { it == null || it == "," }
        } ?: return null
        return words.take(2 + tail.size).toTypedArray()
    }

    // Preserve boundaries even in “milk.Cancel”. For classification only,
    // skip a separator between digits or the first domain dot in an address.
    private val IN_VALUE = Regex("""(?<=\d)[.:](?=\d)|@[\p{L}\p{N}-]+\.(?=\p{L})""")

    // In a transcript a dash can stand for a pause between instructions.
    // Leave signs and word-internal hyphens alone in classification and comparison.
    private val CLAUSE_BREAK = Regex("""[—–&]|(?<!\S)[+\-]+(?!\S)""")

    private val WORD = Regex("""[\p{L}\p{N}']+|,""")
    // A recognizer may write a pause as one character. Keep the same
    // sentence boundary when parsing the original ask and a later answer.
    private const val STOPS = ".?!;:…"
    private val END = Regex("[$STOPS]+")

    // Keep offsets into the lower-case line so comparison can retain punctuation
    // inside the payload, even when a pause was transcribed as several dashes.
    private fun pauses(line: String): String {
        val words = line.replace('’', '\'').replace(CLAUSE_BREAK) { ",".padEnd(it.value.length) }
        return IN_VALUE.replace(words) { it.value.dropLast(1) + " " }
    }

    // Match values first. Otherwise every sentence stop is a pause, with or
    // without a following space. Keep punctuation in numbers and email addresses.
    private val JOB_PART = Regex(
        """(\b[\p{L}\p{N}_.+'%&-]+@[\p{L}\p{N}.-]*[\p{L}\p{N}]|(?<=\d)[.,:](?=\d))|[,$STOPS]|${CLAUSE_BREAK.pattern}"""
    )

    internal fun jobKey(recipient: String, text: String, id: String = recipient, original: String = recipient): String {
        val names = setOf(recipient.trim().lowercase(), original.trim().lowercase(),
            id.replace('-', ' ').replace('_', ' ').trim().lowercase())
        val line = text.trim().lowercase().replace('’', '\'')
        // Only for comparison, a sentence break and a comma mark the same pause.
        // Scan the whole utterance so “Otto. Please.” can't leave a name or
        // separator behind. Admission still checks each sentence separately.
        val scan = END.replace(pauses(line)) { ",".padEnd(it.value.length) }
        // A stop followed by the same job is a repeat even before playback
        // starts or after a Live offer. Only the comparison skips the stop.
        val parts = WORD.findAll(scan).toList()
        // Match drawn-out hesitations as spoken, keeping offsets into the caller's line.
        val openers = JOB_OPENERS + parts.mapNotNull { it.value.takeIf(HESITATION::matches) }
        val stop = InterruptionRules.stopPrefixLength(scan, names.toList(), openers)
        // The stop rule accepts a trailing dash. Keep a minus attached to a value.
        val prefix = if (stop > 0 && scan[stop - 1] == '-' && scan.getOrNull(stop)?.isDigit() == true) stop - 1 else stop
        val tokens = parts.dropWhile { it.range.first < prefix }
        val words = tokens.map { it.value }
        val pause = words.indexOf(",")
        val skip = if (pause > 0 && isPreface(words.take(pause))) pause + 1 else 0
        val first = skip + open(words.drop(skip), names, comparingJobs = true).payloadAt
        val start = if (first in 1 until tokens.size) {
            val before = tokens[first - 1].range.last + 1
            before + scan.substring(before).takeWhile { it.isWhitespace() }.length
        } else if (tokens.isEmpty()) 0 else prefix
        val cut = words.withoutClosingAddressAndCourtesy(names).size
        val end = tokens.getOrNull(cut)?.range?.first?.takeIf { it > start } ?: line.length
        // A second transcription may spell out a conjunction. Compare the spoken
        // form without changing what goes to the bot or rewriting an address.
        val payload = line.substring(start, end).replace(JOB_PART) { part ->
            part.groups[1]?.value ?: when (part.value) {
                "&" -> " and "
                "+" -> " plus "
                else -> " "
            }
        }
        return payload.trim().replace(Regex("""\s+"""), " ")
    }

    /** Each sentence's words and commas, lower case. */
    private fun sentences(transcript: String): List<List<String>> =
        pauses(transcript.lowercase()).split(END).map { WORD.findAll(it).map { m -> m.value }.toList() }

    private fun sentence(said: List<String>, names: Set<String>, namedTools: Set<String>? = null): AskVerdict {
        // Decide who was addressed from the full sentence, but never let
        // “Otto” or “please” supply the missing object of “delete”.
        val instruction = said.withoutClosingAddressAndCourtesy(names)
        val start = open(instruction, names)
        val request = request(start.words, names, namedTools)
        // A question about feasibility can name the bot and a real action.
        // Ask before passing it on, even if recognition dropped the question mark.
        // A named instruction can still end mid-phrase when recognition cuts out.
        // Check the whole removed tail. “Um, Otto” and “Otto, um” both leave the caller unsure.
        val incomplete = start.words.lastOrNull() in UNFINISHED || said.drop(instruction.size).any { it.isFiller() }
        // A spoken tag can survive even when both the comma and question mark disappear.
        val tagged = start.words.lastOrNull() in QUESTION_TAGS
        return if (request == AskVerdict.Ask && (start.tentative || incomplete || tagged)) AskVerdict.Unsure else request
    }

    private val QUESTION_TAGS = setOf("right", "correct", "okay", "ok", "yes", "yeah", "sure")
    private val UNFINISHED = setOf("a", "an", "the", "my", "our", "your", "to", "for", "and", "with", "if", "whether", "about")

    private fun request(words: List<String>, names: Set<String>, namedTools: Set<String>?): AskVerdict {
        val verb = words.firstOrNull() ?: return AskVerdict.Talk
        val next = words.getOrNull(1)
        if (IDIOMS.any { words.startsWith(*it) }) return AskVerdict.Talk
        if (words.startsWith("note", "to", "self") || words.startsWith("send", "my", "love")) return AskVerdict.Unsure
        // A question about the talk itself ("remind me why we're doing this"), never a job.
        if (verb == "remind" && next == "me" && (words.size == 2 || words[2] in QUESTIONS)) return AskVerdict.Unsure
        if (words.startsWith("make", "a", "note") || words.startsWith("remember", "to") || words.startsWith("don't", "forget") ||
            words.startsWith("don't", "let", "me", "forget") || words.startsWith("make", "a", "reservation") ||
            words.startsWith("make", "a", "booking") || words.startsWith("make", "an", "appointment")
        ) {
            return if (words == listOf("don't", "forget") || words == listOf("don't", "let", "me", "forget") ||
                words == listOf("make", "a", "note")) AskVerdict.Unsure else AskVerdict.Ask
        }
        // "let Sam know I'm late": a message. "let me know" is talk.
        if (verb == "let" && words.getOrNull(2) == "know") return when {
            next == "me" -> AskVerdict.Talk
            words.size == 3 -> AskVerdict.Unsure
            else -> AskVerdict.Ask
        }
        if (verb == "turn" && (next == "off" || next == "on")) {
            return if (words.size == 2 || words[2] in POINTERS) AskVerdict.Unsure else AskVerdict.Ask
        }
        WANTS.firstOrNull { words.startsWith(*it) }?.let { want ->
            val wanted = words.getOrNull(want.size)
            return if (wanted in DOERS || wanted in NOUN_VERBS) AskVerdict.Unsure else AskVerdict.Talk
        }
        if (verb == "tell") return if (next == "me" || next == null) AskVerdict.Talk else AskVerdict.Unsure
        if (verb == "ask") return when {
            next == null -> AskVerdict.Unsure
            next !in names || words.getOrNull(2) !in ASK_ABOUT -> AskVerdict.Talk
            words.size == 3 -> AskVerdict.Unsure
            else -> AskVerdict.Ask
        }
        // Only a lookup of what the tools read: "check today's email" is the bot's (Codex, round 5).
        if (verb in LOOKS && words.any { it in TOOL_TOPICS } && words.none { it in BOT_TOPICS }) {
            // An optional read being off is never permission to disclose it to a bot.
            if (namedTools != null && (("calendar" in words && "calendar" !in namedTools) ||
                    ("plan" in words && "todays_plan" !in namedTools))) return AskVerdict.Unsure
            return AskVerdict.Talk
        }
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

    /** A sentence's [words] from its verb on, and which of the bots it may be said to it [named], if any. */
    private class Opened(
        val words: List<String>, val named: String?, val tentative: Boolean = false, val diverted: Boolean = false,
        val payloadAt: Int = 0, val asksIfPossible: Boolean = false,
    )

    /** An apparent address to somebody else after the bot can be a private aside. */
    fun diverted(text: String, names: Collection<String>): Boolean {
        val called = names.map { it.lowercase() }.toSet()
        return sentences(text).any { open(it, called).diverted }
    }

    private fun open(said: List<String>, names: Set<String>, comparingJobs: Boolean = false): Opened {
        var words = said
        var named: String? = null
        var tentative = false
        var asksIfPossible = false
        var otherRecipientAt: Int? = null
        while (true) {
            val proposal = TENTATIVE.firstOrNull { words.startsWith(*it) }
            val lead = LEADS.firstOrNull { words.startsWith(*it) }
            val first = words.firstOrNull()
            // Match a compound name before a shorter roster prefix. The
            // phone must still ask before sending a job to this address.
            val compound = names.filter { ' ' in it && words.startsWith(*it.split(' ').toTypedArray()) }
                .maxByOrNull { it.length }
            words = when {
                compound != null && named != null && compound != named -> return Opened(emptyList(), null, diverted = true)
                compound != null -> words.drop(compound.split(' ').size).also { named = compound; tentative = true }
                first == "," -> words.drop(1)
                // Match the explicit "can you please" before the tentative "can you".
                lead != null -> words.drop(lead.size)
                proposal != null -> words.drop(proposal.size).also {
                    tentative = true
                    asksIfPossible = "possible" in proposal
                }
                first in names && named != null && first != named -> return Opened(emptyList(), null, diverted = true)
                first in names -> words.drop(1).also { named = first }
                // A hesitation can separate the stop from the address. Keep words
                // such as "thank" that can start an instruction in their own right.
                comparingJobs && first != null && (first.isFiller() || first in YesOrNoRules.FILLERS) -> words.drop(1)
                // "tell Otto to add milk", "ask Rose to …", "get Otto to …": the ask is what follows "to".
                first in setOf("tell", "ask", "get") && words.getOrNull(2) == "to" ->
                    words.drop(3).also {
                        if (words[1] in names) named = words[1]
                        else if (otherRecipientAt == null) otherRecipientAt = said.size - words.size
                    }
                // "have Otto add milk".
                first == "have" && words.getOrNull(1) in names -> words.drop(2).also { named = words[1] }
                // "ask Otto if the invoice came in": a question for the bot to look into (round 5).
                first == "ask" && words.getOrNull(1) in names && words.getOrNull(2) in ASK_ABOUT ->
                    return Opened(words.filter { it != "," }, words[1], tentative, payloadAt = otherRecipientAt ?: (said.size - words.size))
                // Never skip an unknown prefix to find an actionable verb.
                // A later clause can still make the line unsure, never a named ask.
                words.size > 2 && words[1] == "," && first !in ACTION_WORDS ->
                    return Opened(emptyList(), null, diverted = named != null)
                // What is left, from the verb on; "let Otto know …" names him too.
                else -> return Opened(words.filter { it != "," },
                    if (first == "let" && words.getOrNull(1) in names) words[1] else named, tentative,
                    payloadAt = otherRecipientAt ?: (said.size - words.size), asksIfPossible = asksIfPossible)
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
    private val ACTION_WORDS = DOERS + NOUN_VERBS + LOOKS + setOf("make", "remember", "forget", "let", "turn", "tell", "ask")
    private val TOOL_TOPICS = setOf("weather", "forecast", "rain", "time", "calendar", "plan", "today's", "date")

    /** What only the bot can look into: a lookup that names one is never the live voice's. */
    private val BOT_TOPICS = setOf(
        "email", "emails", "mail", "inbox", "messages", "texts", "notes", "list", "lists", "files", "docs", "drive",
        "tasks", "reminders", "invoice", "invoices", "orders",
    )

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

    /** Politeness after a joiner: "yes, and thanks". */
    private val THANKS = setOf("please", "thanks", "thank", "you", "cheers")

    /** "ask Otto if / whether / about …". */
    private val ASK_ABOUT = setOf("if", "whether", "about")

    /** Words that put off or take back what came before ("yes, and wait"): never a new line after a yes. */
    private val HOLDS = setOf(
        "wait", "hold", "hang", "scratch", "stop", "cancel", "forget", "undo", "not", "maybe", "never", "nope", "nah",
        "no", "don't", "skip", "leave",
    )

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

    // A refusal has the same force after a job as it does after a question.
    private val NEGATIONS_OR_STOPS = NO_LEADS.mapNotNull { it.singleOrNull() }.toSet() +
        setOf("not", "never", "wait", "stop")

    /** Politeness after an answer: it changes nothing. */
    private val POLITE = listOf("please", "thanks", "thank you", "cheers")
        .map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    private val CONFIRMATION_TOKEN = Regex("""[\p{L}\p{N}'’]+|,|[$STOPS]+""")

    /** What joins a new line to a yes ("yes, and add eggs too"). Not "but": "yes, but…" changes the yes. */
    private val YES_JOINERS = listOf("and also", "and then", "and", "also", "plus", "then")
        .map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    /** The line asked about, again: a verb, a pointer ([POINTERS]), and one of these, longest first. */
    private val POINT_BACK_VERBS = setOf("send", "add", "put", "pass", "do")
    private val POINT_BACK_TAILS = listOf(
        // A specific list, owner or third party can change the destination.
        "on the list", "to the list", "on to <bot>", "along to <bot>", "over to <bot>", "to <bot>",
        "on", "along", "over", "through", "too", "",
    ).map { if (it.isEmpty()) emptyList() else it.split(" ") }

    /** "I want to", "I need to": a wish that may or may not be a job. */
    private val WANTS = listOf(
        "i want to", "i need to", "i'd like to", "i have to", "i've got to", "i gotta", "we need to", "i should",
        "we should",
    ).map { it.split(" ").toTypedArray() }

    private val TENTATIVE = listOf(
        "would it be possible to", "is it possible to", "can we", "let's", "maybe",
        "can you", "could you", "would you", "will you",
    ).map { it.split(" ").toTypedArray() }

    /** What may open an ask before its verb, longest first where one starts another. */
    private val LEADS = listOf(
        "go ahead and", "i need you to", "i want you to", "i'd like you to", "can you please", "could you please",
        "make sure you", "make sure to",
        "would you please", "will you please",
        "please", "okay", "ok", "so", "and", "hey", "hi", "um", "uh", "oh", "right", "also", "now", "just",
        "then", "quickly", "actually", "yeah", "well",
    ).map { it.split(" ").toTypedArray() }.sortedByDescending { it.size }

    // Before "stop" also accept fillers from addressing, interruptions and answers.
    // They grant no new permission to interrupt playback or start a job.
    private val JOB_OPENERS = PREFACES + (LEADS + TENTATIVE).map { it.joinToString(" ") } +
        FILLERS + YesOrNoRules.FILLERS + InterruptionRules.FILLER + AddressingRules.FILLERS
}
