package dev.burooj.cockpitradio.call

/**
 * Spoken approvals and questions (T-218): the call reads a bot's approval or question out, in that bot's own voice,
 * and takes Burooj's next turn as the answer, which goes back to the card instead of to the bot.
 *
 *  - An approval: "Otto wants to add 'buy cat food' to tududi. Yes or no?" The answer goes to the judge
 *    ([JudgeQuestion.YesOrNo]); a clear yes approves the card once ([ONCE]), a clear no denies it, and anything
 *    else is asked again, [MAX_REASKS] times, before the card is left on the phone. Voice never answers with
 *    `session` or `always`: those change what the bot may do from then on, and that stays Burooj's tap.
 *  - A question: "Otto asks: Which shift should I log today? Afternoon 12-5, Evening 5-9, or Full day?" The
 *    answer is the choice it names ([choiceIn]), or for a question without choices, his words. A multi-select
 *    question stays on the phone.
 *  - Before an answer is sent, the card must still be open and still the one that was asked: one that closed
 *    meanwhile (answered on the phone, expired, its run ended) is never answered, and nor is one that replaced it.
 *  - A call that started on a locked phone ([startedLocked]) reads cards out but answers none: anyone near the
 *    microphone can start one (the Feel page's promise; T-293 gap 7).
 *  - Only one card is asked at a time; others wait their turn. What is said is said as the bot that asked, and
 *    by no one else.
 *
 * The engine owns the call; this class owns only the cards. [mouth] is how it speaks and cues.
 */
class SpokenApprovals internal constructor(private val callId: String, private val mouth: Mouth) {
    /** How the cards are heard: [say] speaks as [CallBot], into the transcript; [cue] plays a cue (if the switch is on). */
    internal interface Mouth {
        fun say(at: Long, bot: CallBot, text: String): List<CallAction>
        fun cue(cue: Cue): List<CallAction>
    }

    private sealed interface Card {
        val bot: CallBot
        val id: String
    }

    private class Approval(override val bot: CallBot, override val id: String, val words: String, val choices: List<String>) : Card
    private class Question(override val bot: CallBot, override val id: String, val text: String, val choices: List<String>, val multi: Boolean) : Card

    /** The card being asked, how often it was asked again, and the judge's question about the answer, if one is out. */
    private class Asking(val card: Card, var reasks: Int = 0, var judging: Judging? = null)
    private class Judging(val questionId: String, val transcript: String, val askedAt: Long)

    /** True until the runtime says the phone was unlocked when the call started. */
    internal var startedLocked = true

    private var asking: Asking? = null
    private val waiting = ArrayDeque<Card>()

    /** Every card already announced, so a replayed event isn't read out twice. */
    private val announced = mutableSetOf<String>()

    /** Cards answered by voice, waiting for the stream to say they closed: what the call answered. */
    private val sent = mutableMapOf<String, Card>()
    private var judgeCount = 0

    /** Burooj's next turn is the answer to a card, not a turn for the bot. */
    internal val awaitsAnswer: Boolean get() = asking.let { it != null && it.judging == null }

    /** [bot] asks for an approval or asks a question ([run]). */
    internal fun requested(at: Long, bot: CallBot, run: RunEvent): List<CallAction> {
        val card = when (run) {
            is RunEvent.ApprovalRequested -> Approval(bot, run.requestId, run.text.trim(), run.choices)
            is RunEvent.QuestionAsked -> Question(bot, run.requestId, run.text.trim(), run.choices, run.multiSelect)
            else -> return emptyList()
        }
        if (!announced.add(card.id)) return emptyList()
        if (asking != null) {
            waiting.addLast(card)
            return emptyList()
        }
        return ask(at, card)
    }

    /** Read [card] out. Asked if it can be answered by voice; otherwise only told, and the next card's turn comes. */
    private fun ask(at: Long, card: Card): List<CallAction> {
        val name = card.bot.name
        val (text, answerable) = when (card) {
            is Approval -> when {
                card.words.isEmpty() -> "$name needs your OK for something too long to read out. It's on the phone." to false
                startedLocked -> "$name wants to ${card.words}. Approve it on the phone." to false
                ONCE !in card.choices || DENY !in card.choices -> "$name wants to ${card.words}. It's on the phone." to false
                else -> "$name wants to ${card.words}. Yes or no?" to true
            }
            is Question -> when {
                card.text.isEmpty() || card.text.length > MAX_SPOKEN_CHARS -> "$name has a question too long to read out. It's on the phone." to false
                startedLocked -> "$name asks: ${card.text} Answer it on the phone." to false
                card.multi -> "$name asks: ${card.text} It takes more than one answer, so it's on the phone." to false
                card.choices.isEmpty() -> "$name asks: ${card.text}" to true
                else -> "$name asks: ${card.text} ${listed(card.choices)}?" to true
            }
        }
        val actions = (if (card is Approval) mouth.cue(Cue.NeedsYesOrNo) else emptyList()) + mouth.say(at, card.bot, text)
        if (answerable) {
            asking = Asking(card)
            return actions
        }
        return actions + next(at)
    }

    /** Burooj's turn [text], as the answer to the card being asked. */
    internal fun answer(at: Long, text: String): List<CallAction> {
        val a = asking ?: return emptyList()
        return when (val card = a.card) {
            is Approval -> {
                val questionId = "$callId-card-${++judgeCount}"
                a.judging = Judging(questionId, text, at)
                listOf(CallAction.AskJudge(questionId, JudgeQuestion.YesOrNo(text)), CallAction.ScheduleTick(at + CallEngine.JUDGE_TIMEOUT_MS))
            }
            is Question -> {
                val chosen = if (card.choices.isEmpty()) text.trim().takeUnless { isMumble(it) } else choiceIn(text, card.choices)
                if (chosen != null) send(at, card, CallAction.AnswerQuestion(card.bot.id, card.id, chosen))
                else askAgain(at, a, if (card.choices.isEmpty()) "Sorry, I didn't catch that. ${card.text}" else "Sorry, which one? ${listed(card.choices)}?")
            }
        }
    }

    /** The judge answered [questionId]; null if it isn't one of the cards' questions. */
    internal fun judged(at: Long, questionId: String, answer: JudgeAnswer.YesOrNo): List<CallAction>? {
        val a = asking?.takeIf { it.judging?.questionId == questionId }
            // A question about a card that has closed since, or been replaced: nothing to answer (T-218, the stale check).
            ?: return if (questionId.startsWith("$callId-card-")) emptyList() else null
        return decided(at, a, answer)
    }

    /** The judge took too long: the phone's own rule decides. */
    internal fun tick(at: Long): List<CallAction> {
        val a = asking ?: return emptyList()
        val judging = a.judging?.takeIf { at - it.askedAt >= CallEngine.JUDGE_TIMEOUT_MS } ?: return emptyList()
        return decided(at, a, YesOrNoRules.judge(judging.transcript))
    }

    private fun decided(at: Long, a: Asking, answer: JudgeAnswer.YesOrNo): List<CallAction> {
        a.judging = null
        val card = a.card as? Approval ?: return emptyList()
        // Never an approval from a call started on a locked phone, whatever asked for it (T-293 gap 7).
        if (startedLocked) return emptyList()
        return when (answer) {
            JudgeAnswer.YesOrNo.Yes -> send(at, card, CallAction.AnswerApproval(card.bot.id, card.id, approved = true))
            JudgeAnswer.YesOrNo.No -> send(at, card, CallAction.AnswerApproval(card.bot.id, card.id, approved = false))
            JudgeAnswer.YesOrNo.Unclear -> askAgain(at, a, "Sorry, was that a yes or a no? ${card.bot.name} wants to ${card.words}.")
        }
    }

    private fun send(at: Long, card: Card, answer: CallAction): List<CallAction> {
        asking = null
        sent[card.id] = card
        return listOf(answer) + next(at)
    }

    private fun askAgain(at: Long, a: Asking, text: String): List<CallAction> {
        if (a.reasks >= MAX_REASKS) {
            asking = null
            return mouth.say(at, a.card.bot, "I'll leave that one on the phone.") + next(at)
        }
        a.reasks++
        return mouth.say(at, a.card.bot, text)
    }

    /** The next card waiting, if none is being asked. */
    private fun next(at: Long): List<CallAction> {
        if (asking != null) return emptyList()
        val card = waiting.removeFirstOrNull() ?: return emptyList()
        return ask(at, card)
    }

    /** [requestId] stopped waiting, answered with [answer] or not at all. */
    internal fun closed(at: Long, botId: String, requestId: String, answer: String?): List<CallAction> {
        announced += requestId // closed before it was ever read out: a late request event mustn't ask it
        waiting.removeAll { it.id == requestId && it.bot.id == botId }
        sent.remove(requestId)?.takeIf { it.bot.id == botId }?.let { card ->
            // Said once the card has closed with the call's own answer: what was decided, as the bot that asked.
            val said = when {
                card is Approval && answer == ONCE -> "Approved."
                card is Approval && answer == DENY -> "Denied."
                card is Question && answer != null -> "Got it: $answer."
                else -> null
            }
            return said?.let { mouth.say(at, card.bot, it) }.orEmpty()
        }
        if (asking?.card?.let { it.id == requestId && it.bot.id == botId } == true) {
            asking = null
            return next(at)
        }
        return emptyList()
    }

    /** The backend didn't take the call's answer to [requestId]: the card is the phone's now. */
    internal fun notTaken(at: Long, botId: String, requestId: String): List<CallAction> {
        val card = sent.remove(requestId)?.takeIf { it.bot.id == botId } ?: return emptyList()
        return mouth.say(at, card.bot, "That didn't go through. It's on the phone.")
    }

    /** [botId]'s backend restarted: its cards went with it. */
    internal fun restarted(at: Long, botId: String): List<CallAction> {
        waiting.removeAll { it.bot.id == botId }
        sent.values.removeAll { it.bot.id == botId }
        if (asking?.card?.bot?.id == botId) {
            asking = null
            return next(at)
        }
        return emptyList()
    }

    /** Whether [botId]'s run waits on a card the call knows of: being asked, waiting to be, or answered and not yet closed. */
    internal fun holds(botId: String): Boolean =
        asking?.card?.bot?.id == botId || waiting.any { it.bot.id == botId } || sent.values.any { it.bot.id == botId }

    companion object {
        /** The only answers voice gives an approval: once, or deny. */
        const val ONCE = "once"
        const val DENY = "deny"

        /** How often an unclear answer is asked again before the card is left on the phone. */
        const val MAX_REASKS = 2

        /** The longest command read out; one longer, or on several lines, can't be heard whole, so it isn't read. */
        const val MAX_COMMAND_CHARS = 120
        private const val MAX_DESCRIPTION_CHARS = 80
        private const val MAX_SPOKEN_CHARS = 300

        /**
         * What a command approval asks, as words that follow "Otto wants to": "run rm -r /tmp/x, flagged as
         * recursive delete". Empty when the command can't be read out whole: Burooj must hear all of what he
         * approves, as Hermes Agent's own gate asks that he sees all of it.
         */
        fun approvalWords(command: String, description: String): String {
            val c = command.trim()
            if (c.isEmpty() || '\n' in c || c.length > MAX_COMMAND_CHARS) return ""
            val why = description.trim().takeIf { it.isNotEmpty() && '\n' !in it && it.length <= MAX_DESCRIPTION_CHARS }
            return "run $c" + (why?.let { ", flagged as $it" } ?: "")
        }

        /** "a", "a or b", "a, b, or c". */
        private fun listed(choices: List<String>): String = when (choices.size) {
            1 -> choices[0]
            2 -> "${choices[0]} or ${choices[1]}"
            else -> choices.dropLast(1).joinToString(", ") + ", or " + choices.last()
        }

        private val NUMBERS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve").withIndex().associate { (n, word) -> word to n.toString() }
        private val ORDINALS = listOf("first", "second", "third", "fourth", "fifth")
        private val SMALL = setOf("the", "a", "an", "to", "of", "and", "or", "one", "1", "please", "that", "it", "is")
        private val WORD = Regex("[\\p{L}\\p{N}']+")

        private fun tokens(text: String): List<String> =
            WORD.findAll(text.lowercase().replace('’', '\'')).map { NUMBERS[it.value] ?: it.value }.toList()

        /**
         * The one choice [transcript] names, or null if it names none or several. A choice is named by all its
         * words, or by a word no other choice has ("evening", "nine" for "Evening 5-9"); "the first one" and "the
         * last one" name by place.
         */
        fun choiceIn(transcript: String, choices: List<String>): String? {
            val said = tokens(transcript)
            if (said.isEmpty()) return null
            val words = choices.map { tokens(it).filter { w -> w !in SMALL } }
            val named = choices.indices.filter { i ->
                val own = words[i]
                own.isNotEmpty() && (said.containsAll(own) || own.any { w -> w in said && words.indices.none { j -> j != i && w in words[j] } })
            }
            if (named.size == 1) return choices[named[0]]
            if (named.isNotEmpty()) return null
            val place = when {
                "last" in said -> choices.lastIndex
                else -> ORDINALS.indexOfFirst { it in said }
            }
            return choices.getOrNull(place)
        }

        private fun isMumble(text: String): Boolean = tokens(text).all { it in YesOrNoRules.FILLERS }
    }
}

/**
 * The phone's own rule for "was that a clear yes or no?" (T-218), used when the judge chain doesn't answer (its
 * default). Clear means short, plain and one-sided: a yes word or a no word, never both, with nothing that
 * hedges or asks. Everything else is [JudgeAnswer.YesOrNo.Unclear], so the call asks again rather than guess:
 * an approval is a one-way door.
 */
object YesOrNoRules {
    internal val FILLERS = setOf("um", "uh", "er", "erm", "hmm", "hm", "mm", "mmm", "ah", "oh")
    private val YES = setOf("yes", "yeah", "yep", "yup", "yea", "sure", "ok", "okay", "approve", "approved", "allow",
        "affirmative", "correct", "fine", "go")
    private val NO = setOf("no", "nope", "nah", "don't", "dont", "deny", "denied", "cancel", "stop", "negative", "not", "never")
    /** Words that make any answer unclear: a hedge, a question, a lasting approval (which voice never gives). */
    private val UNCLEAR = setOf("maybe", "perhaps", "guess", "think", "probably", "unsure", "dunno", "know",
        "what", "which", "why", "who", "how", "wait", "but", "always", "session", "if")
    private const val MAX_WORDS = 6
    private val WORD = Regex("[\\p{L}\\p{N}']+")

    fun judge(transcript: String): JudgeAnswer.YesOrNo {
        val words = WORD.findAll(transcript.lowercase().replace('’', '\'')).map { it.value }.filter { it !in FILLERS }.toList()
        if (words.isEmpty() || words.size > MAX_WORDS || '?' in transcript || words.any { it in UNCLEAR }) return JudgeAnswer.YesOrNo.Unclear
        // "not sure" hedges even though "not" is a no.
        if ("not" in words && "sure" in words) return JudgeAnswer.YesOrNo.Unclear
        // "do it" says yes, unless a no word comes just before it ("don't do it" is a no).
        val doIt = words.windowed(2).withIndex().any { (i, w) -> w == listOf("do", "it") && words.getOrNull(i - 1) !in NO }
        val yes = doIt || words.any { it in YES }
        val no = words.any { it in NO }
        return when {
            yes && !no -> JudgeAnswer.YesOrNo.Yes
            no && !yes -> JudgeAnswer.YesOrNo.No
            else -> JudgeAnswer.YesOrNo.Unclear
        }
    }
}
