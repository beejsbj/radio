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
 *  - Only speech that began after the read-out played out whole answers it: playback reported it Started, then
 *    Finished. A turn begun before the card was read out is a turn for the bot, as it was meant; one begun over the
 *    read-out (Talk pressed into it, cutting it) answers nothing, and the card is read again. A read-out that never
 *    played or was cut off (another app had the audio, the output went, a navigation prompt ducked it) wasn't heard:
 *    it is read again once the call is quiet and [REREAD_PAUSE_MS] have passed, so it doesn't talk over whatever cut
 *    it, [MAX_REASKS] times at most. A one-way action needs an answer to the question as heard. A turn begun after the
 *    reading was cut and before it is read again goes to the bot, unless it reads as an answer to the card (a possible
 *    yes or no, or a choice named): that is kept from the bot, and the card is read again (T-345). A question without
 *    choices has no answer to tell apart from talk: his words in that gap go to the bot as an ordinary turn, even when
 *    he meant them as the answer, and the card is still read again.
 *  - While the phone is locked or its screen dark ([lockedNow]) an approval is read as needing the phone, and invites
 *    only a no: "…It needs the phone to approve. Say no to turn it down." A no denies it, since a deny is safe whoever
 *    says it; a yes approves nothing, even once the phone is unlocked, and the card stays on the phone (T-345 item 3).
 *    A question is read as being on the phone and asks nothing: no spoken answer to it would be sent then (T-345).
 *  - A question whose choices are Yes and No is an approval in all but name: it takes only a clear yes or no.
 *  - What this class says waits for quiet: nothing playing, and Burooj not mid-turn ([quiet]). One line at a time,
 *    so a confirmation never cuts the next card's read-out, nor a read-out his turn.
 *  - Only one card is asked at a time; the next waits until the last answer is confirmed. What is said is said as
 *    the bot that asked, and by no one else.
 *
 * The engine owns the call; this class owns only the cards. [mouth] is how it speaks and cues.
 */
class SpokenApprovals internal constructor(
    private val callId: String,
    private val mouth: Mouth,
    private val currentRun: (String, String, Long, String?) -> Boolean = { _, _, _, _ -> false },
) {
    /** How the cards are heard: [say] speaks as [CallBot], into the transcript; [cue] plays a cue (if the switch is on). */
    internal interface Mouth {
        fun say(at: Long, bot: CallBot, text: String, reading: Boolean = false): List<CallAction>
        fun cue(cue: Cue): List<CallAction>
    }

    private sealed interface Card {
        val bot: CallBot
        val id: String
    }

    private class Approval(override val bot: CallBot, override val id: String, val words: String, val choices: List<String>) : Card
    private class Question(override val bot: CallBot, override val id: String, val text: String, val choices: List<String>, val multi: Boolean) : Card

    /**
     * The card being asked: how often it was asked again, the judge's question about the answer if one is out, and
     * when its latest reading was said ([readAt]) and played out whole ([heardAt]), by utterance [readId]: it
     * [started] playing, then finished. [cut]: it never played, or stopped short, so it must be read again.
     */
    private class Asking(val card: Card, val question: String, val onPhone: String, val noOnly: String?) {
        var reasks = 0
        /** The phone was locked at selection or during this reading. Only denial of an approval is safe. */
        var readLocked = false
        var judging: Judging? = null
        var readAt: Long? = null
        var heardAt: Long? = null
        var readId: String? = null
        var started = false
        var cut = false
        /** When the reading was cut, and whether the call has asked to be woken when it may be read again. */
        var cutAt: Long? = null
        var rereadAsked = false
    }
    private class Judging(val questionId: String, val transcript: String, val askedAt: Long)

    /** A line waiting for quiet. [reading] is the card it reads out, if it is a reading; [cardId] ties it to a card. */
    private class Line(
        val bot: CallBot, val text: String, val cue: Cue? = null, val reading: Asking? = null,
        val cardId: String? = null, val report: Report? = null, val end: Corrections.End? = null,
        var quote: RunEvent.BotMessage? = null, val offer: () -> Boolean = { false },
        val stop: ReplacedRun? = null,
    ) {
        // A second finish can arrive during a phone hold, even after the job left the queue.
        val stopNotice get() = text == Corrections.SIGNALLED ||
            (text == Corrections.STOPPED && stop?.rival != true && end?.disputed != true)

        // The saved change can expire while this report waits for first audio.
        private val guidance get() = when {
            report == null -> ""
            report.recovery -> " " + Corrections.guide(CorrectionRules.FollowUp.Reset)
            offer() -> " I didn't send the change. " + Corrections.guide(CorrectionRules.FollowUp.Use)
            else -> " " + Corrections.askAgain(bot)
        }

        fun words(): String {
            if (stop?.rival == true) return if (report == null) Corrections.UNKNOWN
                else Corrections.UNKNOWN + " " + Corrections.askAgain(bot)
            if (stop?.competing == true) {
                val known = if (text == Corrections.STOPPED && end?.disputed != true) "One run stopped."
                    else Corrections.finished(null)
                return "$known Another run may still act." + guidance
            }
            if (end?.disputed == true) return Corrections.finished(null) +
                if (report == null) "" else " " + Corrections.askAgain(bot)
            return (quote?.let { Corrections.finished(it.text) } ?: text) + guidance
        }
    }

    /** An answer sent, waiting for the stream to say its card closed. */
    private data class Sent(val card: Card, val at: Long)

    /** True until the runtime says the phone was unlocked when the call started. */
    internal var startedLocked = true

    /** The phone is locked or its screen dark now, as the runtime last said (T-345). */
    internal var lockedNow = false
        set(value) {
            field = value
            // The player may already own the first frame. Until Finished, a lock
            // limits this reading even if the caller unlocks before answering.
            if (value) asking?.takeIf { it.readId != null && it.heardAt == null }?.readLocked = true
        }

    private var asking: Asking? = null
    /** Keep the next reply private even if the interrupted card closes during recognition. */
    private var interruptedCardId: String? = null
    private val pastReadings = mutableListOf<Pair<String, LongRange>>()
    // Closing a card retires its answer immediately. Its audio can outlast
    // the card, including when the first write won but Started is in flight.
    private class PromptAudio(val cardId: String, val utteranceId: String, val from: Long)
    private var promptAudio: PromptAudio? = null
    private class Retired(val at: Long, val firstReading: String?) {
        var withdrawn = false
    }
    private var retired: Retired? = null
    private val waiting = ArrayDeque<Card>()
    private val lines = ArrayDeque<Line>()

    /** Every card already announced, so a replayed event isn't read out twice. */
    private val announced = mutableSetOf<String>()
    // A request event may arrive after the stop, even after a fresh request has its own card. Keep the
    // old run's identity for the call, independently of the short window for holding a spoken yes.
    private class CardRun(val id: String, val client: String?)
    private val cardTurns = mutableMapOf<String, CardRun>()
    private val superseded = mutableSetOf<Pair<String, String>>()
    private class ReplacedRun(val id: String?) {
        var rival = false
        var competing = false
    }
    private val supersededClients = mutableMapOf<Pair<String, String>, ReplacedRun>()
    private val awaitingRunId = mutableMapOf<String, MutableSet<String>>()
    // Resolving the old stop cannot by itself validate another card
    // that was waiting while the stop had no run ID.
    private val needsOwner = mutableSetOf<String>()
    // The old start can arrive before the new card. Keep checking that
    // bot's cards through the answer, even once the stop has a target.
    private val resetBots = mutableSetOf<String>()

    /** Cards announced and not yet closed, by id: the bot each one's run waits on, and since when. */
    private val open = mutableMapOf<String, Pair<String, Long>>()

    /** A run's wait can time out without a close event. That never gives speech authority over a card. */
    internal fun hasOpenCard(botId: String): Boolean = open.values.any { it.first == botId }

    /** Cards answered by voice, waiting for the stream to say they closed: what the call answered. */
    private val sent = mutableMapOf<String, Sent>()

    /** Bots awaiting correction admission and the card last asked, even if it closes meanwhile. */
    private val heldBots = mutableMapOf<String, Card?>()
    private var judgeCount = 0

    /** [bot] asks for an approval or asks a question ([run]). */
    internal fun requested(at: Long, bot: CallBot, run: RunEvent): List<CallAction> {
        val card = when (run) {
            is RunEvent.ApprovalRequested -> Approval(bot, run.requestId, run.text.trim(), run.choices)
            is RunEvent.QuestionAsked -> Question(bot, run.requestId, run.text.trim(), run.choices, run.multiSelect)
            else -> return emptyList()
        }
        if (!announced.add(card.id)) return emptyList()
        val owner = when (run) {
            is RunEvent.ApprovalRequested -> run.turnId?.let { CardRun(it, run.clientTurnId) }
            is RunEvent.QuestionAsked -> run.turnId?.let { CardRun(it, run.clientTurnId) }
            else -> null
        }
        if (owner == null) {
            // A card we cannot tie to either version stays on the phone after a correction.
            if (supersededClients.keys.any { it.first == bot.id }) return emptyList()
        } else {
            if (bot.id to owner.id in superseded ||
                (owner.client != null && bot.id to owner.client in supersededClients)) return emptyList()
            cardTurns[card.id] = owner
        }
        if (bot.id in awaitingRunId || bot.id in resetBots) needsOwner.add(card.id)
        open[card.id] = bot.id to at
        waiting.addLast(card)
        return next(at)
    }

    /** Read [card] out. Asked if it can be answered by voice; otherwise only told, and the next card's turn comes. */
    private fun ask(at: Long, card: Card): List<CallAction> {
        val name = card.bot.name
        val (text, answerable) = when (card) {
            is Approval -> when {
                card.words.isEmpty() -> "$name needs your OK for something I can't read out. It's on the phone." to false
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
        val cue = if (card is Approval) Cue.NeedsYesOrNo else null
        if (!answerable) {
            lines.addLast(Line(card.bot, text, cue, cardId = card.id))
            return next(at)
        }
        val onPhone = when (card) {
            is Approval -> "$name wants to ${card.words}. Approve it on the phone."
            is Question -> "$name asks: ${card.text} Answer it on the phone."
        }
        // An approval read while the phone is locked invites only a no (T-345 item 3); a question asks nothing then.
        val noOnly = (card as? Approval)?.let { "$name wants to ${it.words}. It needs the phone to approve. Say no to turn it down." }
        val a = Asking(card, text, onPhone, noOnly)
        asking = a
        lines.addLast(Line(card.bot, text, cue, reading = a, cardId = card.id))
        return emptyList()
    }

    internal fun renewStopHold(startedAt: Long, at: Long) = hold.turn(startedAt, at)

    // A card can disappear before recognition identifies the speaker. Keep
    // the intervals separately so speech between two prompts doesn't count.
    private fun Asking.readingInterval(until: Long): LongRange? =
        if (judging != null) null else readAt?.let { it..minOf(cutAt ?: until, until) }

    private fun rememberReading(a: Asking, at: Long) {
        a.readingInterval(at)?.let { pastReadings.add(a.card.id to it) }
    }

    private fun stopAsking(a: Asking, at: Long) {
        rememberReading(a, at)
        asking = null
        lines.removeAll { it.reading === a }
    }

    /** A failed voice check breaks the link between an audible question and the caller's next turn. */
    internal fun otherVoice(startedAt: Long, endedAt: Long) {
        fun overlaps(interval: LongRange) =
            minOf(startedAt, endedAt) <= interval.last && maxOf(startedAt, endedAt) >= interval.first
        val a = asking
        if (a != null && a.readingInterval(Long.MAX_VALUE)?.let(::overlaps) == true) {
            interruptedCardId = a.card.id
            return
        }
        val audio = promptAudio
        if (audio != null && maxOf(startedAt, endedAt) >= audio.from) {
            interruptedCardId = audio.cardId
            return
        }
        val prior = pastReadings.lastOrNull { overlaps(it.second) } ?: return
        interruptedCardId = prior.first
    }

    /** Consume that turn without ever taking its words. Only a fresh reading can take another answer. */
    internal fun reaskAfterRoomSpeech(
        at: Long, spokenFrom: Long?, farewell: Boolean = false, namedCorrection: () -> Boolean = { false },
    ): List<CallAction>? {
        // Keep speech already in recognition private. If withdrawal won the
        // first frame, a later named correction still needs normal admission.
        // A room interruption always consumes a turn, even across a new reading.
        pastReadings.clear()
        retired?.let { old ->
            retired = null
            val heard = asking?.heardAt
            if (interruptedCardId == null && (heard == null || spokenFrom == null || spokenFrom < heard)) {
                val fresh = spokenFrom != null && spokenFrom > old.at
                if (!fresh || !(farewell || old.withdrawn && namedCorrection())) return emptyList()
            }
        }
        val interrupted = interruptedCardId ?: return null
        val a = asking?.takeIf { it.card.id == interrupted }
        if (a != null && a.card.bot.id in heldBots) return emptyList()
        interruptedCardId = null
        if (a == null) return emptyList()
        return askAgain(at, a, a.question)
    }

    /**
     * Burooj's turn [text], whose speech began at [spokenFrom]: the answer to the card being asked, or null when it is
     * a turn for the bot. Kept from the bot (an empty list, or the card read again) when it began over the reading.
     */
    internal fun heard(at: Long, text: String, spokenFrom: Long?): List<CallAction>? {
        val stopped = stoppedCard
        stoppedCard = null
        // Said with the stop, in the stretch that stopped the reading ("stop, yes"): not an answer to a card he didn't
        // hear whole, so an answer to it goes to neither; anything else is for the bot (PR #42 rounds 3 and 4).
        if (stopped != null && spokenFrom != null && spokenFrom <= stopped.stretchFrom) {
            return if (readsAsAnswer(stopped.card, text)) emptyList() else null
        }
        val a = asking ?: return null
        if (a.judging != null || a.card.bot.id in heldBots) return null
        val readAt = a.readAt ?: return null // not read out yet: he said it to the bot
        if (spokenFrom == null || spokenFrom < readAt) return null
        val cutAt = a.cutAt
        // Begun after the reading was cut, before it is read again: not said over it, and not an answer to a card he
        // never heard whole. An answer to it waits for the reading again; anything else is for the bot (T-345).
        if (a.cut && cutAt != null && spokenFrom > cutAt) return if (readsAsAnswer(a.card, text)) emptyList() else null
        val heardAt = a.heardAt
        if (heardAt == null || spokenFrom < heardAt) return askAgain(at, a, a.question) // said over the reading
        if (a.readLocked && a.card is Question) {
            asking = null
            lines.addLast(Line(a.card.bot, a.onPhone, cardId = a.card.id))
            return next(at)
        }
        return answer(at, a, text)
    }

    private fun answer(at: Long, a: Asking, text: String): List<CallAction> = when (val card = a.card) {
        is Approval -> askJudge(at, a, text)
        is Question -> if (yesAndNo(card.choices) != null) askJudge(at, a, text) else {
            val chosen = if (card.choices.isEmpty()) text.trim().takeUnless { isMumble(it) } else choiceIn(text, card.choices)
            if (chosen != null) send(at, card, CallAction.AnswerQuestion(card.bot.id, card.id, chosen))
            else askAgain(at, a, if (card.choices.isEmpty()) "Sorry, I didn't catch that. ${card.text}" else "Sorry, which one? ${listed(card.choices)}?")
        }
    }

    /** Ask the judge whether [text] is a clear yes or no. */
    private fun askJudge(at: Long, a: Asking, text: String): List<CallAction> {
        // The judge can lose punctuation. Read again before accepting a fresh yes or no.
        if (YesOrNoRules.questionOrQuote(text)) return askAgain(at, a, a.question)
        val questionId = "$callId-card-${++judgeCount}"
        a.judging = Judging(questionId, text, at)
        return listOf(CallAction.AskJudge(questionId, JudgeQuestion.YesOrNo(text)), CallAction.ScheduleTick(at + CallEngine.JUDGE_TIMEOUT_MS))
    }

    /** The judge answered [questionId]; null if it isn't one of the cards' questions. */
    internal fun judged(at: Long, questionId: String, answer: JudgeAnswer.YesOrNo): List<CallAction>? {
        val a = asking?.takeIf { it.judging?.questionId == questionId }
            // A question about a card that has closed since, or been replaced: nothing to answer (T-218, the stale check).
            ?: return if (questionId.startsWith("$callId-card-")) emptyList() else null
        return decided(at, a, answer)
    }

    /** Time passed: the judge took too long (the phone's own rule decides), or a confirmation never came. */
    internal fun tick(at: Long): List<CallAction> {
        val a = asking
        val judging = a?.judging?.takeIf { at - it.askedAt >= CallEngine.JUDGE_TIMEOUT_MS }
        if (a != null && judging != null) return decided(at, a, YesOrNoRules.judge(judging.transcript))
        return next(at)
    }

    private fun decided(at: Long, a: Asking, answer: JudgeAnswer.YesOrNo): List<CallAction> {
        a.judging = null
        // Never an answer from a call started on a locked phone, whatever asked for it (T-293 gap 7).
        if (startedLocked) return emptyList()
        return when (val card = a.card) {
            is Approval -> when (answer) {
                // Read while locked, it asked only for a no: a yes is refused, even if the phone was unlocked since.
                JudgeAnswer.YesOrNo.Yes -> if (a.readLocked) refusedYes(at, a) else send(at, card, CallAction.AnswerApproval(card.bot.id, card.id, approved = true))
                JudgeAnswer.YesOrNo.No -> send(at, card, CallAction.AnswerApproval(card.bot.id, card.id, approved = false))
                JudgeAnswer.YesOrNo.Unclear -> askAgain(at, a, "Sorry, was that a yes or a no? ${card.bot.name} wants to ${card.words}.")
            }
            is Question -> {
                val (yes, no) = yesAndNo(card.choices) ?: return emptyList()
                when (answer) {
                    JudgeAnswer.YesOrNo.Yes -> send(at, card, CallAction.AnswerQuestion(card.bot.id, card.id, yes))
                    JudgeAnswer.YesOrNo.No -> send(at, card, CallAction.AnswerQuestion(card.bot.id, card.id, no))
                    JudgeAnswer.YesOrNo.Unclear -> askAgain(at, a, "Sorry, was that a yes or a no? ${card.text}")
                }
            }
        }
    }

    /** A yes to an approval read while the phone was locked: nothing is sent, and the card stays on the phone. */
    private fun refusedYes(at: Long, a: Asking): List<CallAction> {
        asking = null
        lines.addLast(Line(a.card.bot, "The phone is locked, so I didn't approve it. It's on the phone."))
        return next(at)
    }

    /** Send [answer]. The next card waits for the confirmation, or [CLOSE_WAIT_MS] without one. */
    private fun send(at: Long, card: Card, answer: CallAction): List<CallAction> {
        asking = null
        if (!identified(card.bot.id, card.id)) return next(at)
        sent[card.id] = Sent(card, at)
        return listOf(answer, CallAction.ScheduleTick(at + CLOSE_WAIT_MS))
    }

    /** Read the card again as [text], to be answered after it; or, past [MAX_REASKS], leave it on the phone. */
    private fun askAgain(at: Long, a: Asking, text: String): List<CallAction> {
        if (a.cut) rememberReading(a, at)
        a.readAt = null
        a.heardAt = null
        a.readId = null
        a.started = false
        a.cut = false
        a.cutAt = null
        a.rereadAsked = false
        if (a.reasks >= MAX_REASKS) {
            asking = null
            lines.addLast(Line(a.card.bot, "I'll leave that one on the phone."))
            return next(at)
        }
        a.reasks++
        lines.addLast(Line(a.card.bot, text, reading = a, cardId = a.card.id))
        return emptyList()
    }

    // A reset leaves the original ID unresolved. Only the engine can establish
    // that this card belongs to a different active run of the same bot.
    private fun identified(bot: String, card: String): Boolean {
        val run = cardTurns[card] ?: return card !in needsOwner
        if (bot to run.id in superseded) return false
        if (card !in needsOwner) return true
        return currentRun(bot, run.id, open[card]?.second ?: return false, run.client)
    }

    // A later claim can change the owner while the prompt plays or a
    // yes is being judged. Discard that reading and its judge question.
    internal fun recheckOwner(at: Long, bot: String): List<CallAction> {
        if (needsOwner.isEmpty() && superseded.isEmpty()) return emptyList()
        val a = asking
        if (a != null && a.card.bot.id == bot && !identified(bot, a.card.id)) {
            stopAsking(a, at)
            if (a.readAt != null && a.judging == null) {
                // A cancelled re-reading cannot undo a prompt already heard.
                val first = a.reasks == 0 && !a.started && retired?.withdrawn != false
                retired = Retired(at, a.readId.takeIf { first })
            }
            if (cardTurns[a.card.id]?.let { bot to it.id in superseded } != true) waiting.addFirst(a.card)
        }
        return next(at)
    }

    /** The next card waiting, if none is being asked and no answer waits to be confirmed. */
    private fun next(at: Long): List<CallAction> {
        if (hold.holds(at)) return emptyList()
        if (asking != null || sent.values.any { at - it.at < CLOSE_WAIT_MS }) return emptyList()
        val card = waiting.firstOrNull { it.bot.id !in heldBots && identified(it.bot.id, it.id) } ?: return emptyList()
        waiting.remove(card)
        return ask(at, card)
    }

    /**
     * The call is quiet: nothing playing, and Burooj not mid-turn. Say the next line, if one waits; a reading starts
     * the clock its answer must come after.
     */
    internal fun quiet(at: Long): List<CallAction> {
        // A reading that wasn't heard, and that no answer of his has asked again: read it again once the pause is over
        // (the call is woken for it then), so it doesn't talk over the prompt that cut it.
        val cutReading = asking?.takeIf { a -> a.cut && a.card.id != interruptedCardId && lines.none { it.reading === a } }
        if (cutReading != null) {
            val due = (cutReading.cutAt ?: at) + REREAD_PAUSE_MS
            if (at < due) {
                if (cutReading.rereadAsked) return emptyList()
                cutReading.rereadAsked = true
                return listOf(CallAction.ScheduleTick(due))
            }
        }
        val again = cutReading?.let { askAgain(at, it, it.question) }.orEmpty()
        // A card's line waits out a stop's hold, even one queued before it (T-355); the call is woken at its end.
        // A phone-only notice can already be queued when the correction starts.
        // A held card cannot bury a correction report. Keep earlier notices in order.
        val reportDue = lines.any { it.report != null }
        val line = lines.firstOrNull { it.cardId == null || (!reportDue && identified(it.bot.id, it.cardId)) } ?: return again
        if (line.cardId != null && hold.holds(at)) return again
        lines.remove(line)
        val reading = line.reading?.takeIf { it === asking }
        val noOnly = reading?.noOnly?.takeIf { lockedNow }
        // A locked question is a phone-only notice. It still needs the
        // same playback reservation in case the card loses its owner.
        val onPhone = reading?.onPhone?.takeIf { lockedNow && noOnly == null }
        if (onPhone != null) asking = null
        val actions = line.cue?.let { mouth.cue(it) }.orEmpty() +
            mouth.say(at, line.bot, onPhone ?: noOnly ?: line.words(), reading = reading != null && onPhone == null)
        val speech = actions.filterIsInstance<CallAction.Speak>().lastOrNull()
        val id = speech?.utteranceId
        if (line.stopNotice) stopNoticeId = id
        line.report?.utterance = id
        if (line.cardId != null) cardLine = id
        reading?.takeIf { onPhone == null }?.let { a ->
            a.readAt = at
            a.readId = id
            a.readLocked = noOnly != null
            speech?.requiresUnlockedPhone = !a.readLocked
            promptAudio = id?.let { PromptAudio(a.card.id, it, at) }
        }
        val ready = if (speech != null && (line.end != null || line.stop != null || line.cardId != null)) {
            // A report or card can lose its owner during synthesis. Only
            // the version that actually starts belongs in the transcript.
            val append = actions.filterIsInstance<CallAction.AppendTranscript>().singleOrNull()
            preparing = Preparing(line, speech, append)
            actions.filterNot { it === append }
        } else actions
        return if (onPhone != null) again + ready + next(at) else again + ready
    }

    private class Preparing(val line: Line, val speech: CallAction.Speak, val append: CallAction.AppendTranscript?)
    private var preparing: Preparing? = null

    internal fun startedReading(id: String): CallAction.AppendTranscript? {
        val current = preparing?.takeIf { it.speech.utteranceId == id } ?: return null
        preparing = null
        return current.append
    }

    private fun Preparing.withdraw(): Boolean {
        if (!speech.deferReport()) return false
        if (promptAudio?.utteranceId == speech.utteranceId) promptAudio = null
        return true
    }

    internal fun cancelPreparation() {
        preparing?.withdraw()
        preparing = null
    }

    /** The audio front can win the first frame before its Started callback arrives. */
    internal fun withdrawStaleReading(): Boolean {
        val current = preparing ?: return false
        val line = current.line
        val stale = line.cardId?.let { it !in open || !identified(line.bot.id, it) }
            ?: (line.words() != current.speech.text)
        val restricted = line.reading?.takeIf {
            !stale && it === asking && it.readId == current.speech.utteranceId &&
                it.readLocked && current.speech.requiresUnlockedPhone
        }
        if ((!stale && restricted == null) || !current.withdraw()) return false
        retired?.takeIf { it.firstReading == current.speech.utteranceId }?.withdrawn = true
        preparing = null
        // Replace a still-owned invitation before first audio, without a
        // second cue. A closed or reassigned card must never be requeued.
        if (restricted != null) {
            restricted.readAt = null
            restricted.readId = null
            lines.addFirst(Line(line.bot, line.text, reading = restricted, cardId = line.cardId))
        } else if (line.cardId == null) {
            line.report?.utterance = null
            lines.addFirst(line)
        }
        return true
    }

    /**
     * Playback of [utteranceId] reached [state]. A reading that started and then finished has been heard whole. One
     * that ended without starting (another app had the audio, synthesis failed), or stopped (the output went, a reply
     * or his Talk cut it), wasn't: it is read again.
     */
    internal fun playback(at: Long, utteranceId: String, state: PlaybackState) {
        val audio = promptAudio
        if (state != PlaybackState.Started && audio?.utteranceId == utteranceId) {
            // A late speaker verdict still needs the interval after closure.
            if (asking?.readId != utteranceId) pastReadings.add(audio.cardId to (audio.from..at))
            promptAudio = null
        }
        val a = asking?.takeIf { it.readId == utteranceId } ?: return
        when {
            state == PlaybackState.Started -> a.started = true
            state == PlaybackState.Finished && a.started -> {
                a.heardAt = at
                // A card of the bot heard whole: what he says next answers it, not the request a correction replaced.
                replaced.remove(a.card.bot.id)
            }
            else -> {
                a.readId = null
                a.cut = true
                a.cutAt = at
                a.rereadAsked = false
            }
        }
    }

    /**
     * Burooj stopped [utteranceId] by speaking over it (T-217, PR #42 round 3). If it was the card's reading, the card
     * is left on the phone: not read again, and nothing he says next answers it. Its run still waits on it there.
     */
    internal fun stopped(at: Long, utteranceId: String, stretchFrom: Long) {
        val a = asking?.takeIf { it.readId == utteranceId }
        if (a != null) {
            stopAsking(a, at)
            stoppedCard = Stopped(a.card, stretchFrom)
        } else if (utteranceId != cardLine) {
            // A reply was cut. A card behind it may still be waiting or already queued as a line (T-361).
            if (waiting.isEmpty() && lines.none { it.cardId != null }) return
        }
        hold.stopped(at)
    }

    /**
     * The card whose reading he stopped, with when the stretch that stopped it began: only that stretch's own words
     * ("stop, yes") are checked against it, never a later turn of his (PR #42 round 4). Gone once any turn is heard,
     * or the card closes or its bot restarts.
     */
    private class Stopped(val card: Card, val stretchFrom: Long)
    private var stoppedCard: Stopped? = null

    /** Cards waiting aren't read while it holds: [STOP_HOLD_MS] after a stop, and after each turn of his since, at most
     *  [StopHold.CAP_MS] from the stop. A reading already queued waits too (T-355). */
    private val hold = StopHold()
    internal fun nextStopWake(at: Long) = hold.nextWake(at)

    // These fixed stop notices invite no yes/no. A result quoted by a correction report
    // can contain a question, so it must still invalidate an older card.
    private var stopNoticeId: String? = null

    /** The next answer could be for another speaker. Require a fresh reading before
     *  accepting it. Keep the card open so the first attempted answer requests that reading. */
    internal fun interveningReply(utteranceId: String? = null) {
        val a = asking ?: return
        if (utteranceId != null && (a.readId == utteranceId || stopNoticeId == utteranceId)) return
        a.heardAt = null
        // An overlapped reading may still report Started or Finished later.
        // Neither can count toward a new reading.
        a.readId = null
    }

    /** The last card line said, read out or only told: a stop over it holds the cards behind it (T-355). */
    private var cardLine: String? = null

    /** [requestId] stopped waiting, answered with [answer] or not at all. */
    internal fun closed(at: Long, botId: String, requestId: String, answer: String?): List<CallAction> {
        announced += requestId // closed before it was ever read out: a late request event mustn't ask it
        open.remove(requestId)
        needsOwner.remove(requestId)
        cardTurns.remove(requestId)
        if (stoppedCard?.card?.let { it.id == requestId && it.bot.id == botId } == true) stoppedCard = null
        waiting.removeAll { it.id == requestId && it.bot.id == botId }
        lines.removeAll { it.cardId == requestId }
        sent[requestId]?.takeIf { it.card.bot.id == botId }?.let { (card) ->
            sent.remove(requestId)
            // Said once the card has closed with the call's own answer: what was decided, as the bot that asked.
            val said = when {
                card is Approval && answer == ONCE -> "Approved."
                card is Approval && answer == DENY -> "Denied."
                card is Question && answer != null -> "Got it: $answer."
                else -> null
            }
            said?.let { lines.addLast(Line(card.bot, it)) }
            return next(at)
        }
        asking?.takeIf { it.card.id == requestId && it.card.bot.id == botId }?.let { stopAsking(it, at) }
        return next(at)
    }

    /**
     * The backend didn't take the call's answer to [requestId], or the runtime didn't send it because the phone was
     * [locked] at that moment: the card is the phone's now.
     */
    internal fun notTaken(at: Long, botId: String, requestId: String, locked: Boolean = false): List<CallAction> {
        val (card) = sent[requestId]?.takeIf { it.card.bot.id == botId } ?: return emptyList()
        sent.remove(requestId)
        val said = if (locked) "The phone is locked, so I didn't answer. It's on the phone." else "That didn't go through. It's on the phone."
        lines.addLast(Line(card.bot, said))
        return next(at)
    }

    /** [botId]'s backend restarted: its cards went with it. */
    internal fun restarted(at: Long, botId: String): List<CallAction> {
        // A restart cannot turn a stale answer into a fresh request.
        needsOwner.removeAll { open[it]?.first == botId }
        open.values.removeAll { it.first == botId }
        if (stoppedCard?.card?.bot?.id == botId) stoppedCard = null
        waiting.removeAll { it.bot.id == botId }
        sent.values.removeAll { it.card.bot.id == botId }
        lines.removeAll { it.bot.id == botId && it.cardId != null }
        asking?.takeIf { it.card.bot.id == botId }?.let { stopAsking(it, at) }
        return next(at)
    }

    /**
     * Bots whose request a correction replaced (T-313), with when. Until a card of the bot's is heard whole, or
     * [REPLACED_MS] pass, a clear yes or no is an answer to a card that
     * is gone: it answers nothing and never reaches the bot ([lateAnswer]).
     */
    private val replaced = mutableMapOf<String, Long>()

    /**
     * A correction replaced [botId]'s request (T-313): the cards its run asked for leave voice. Not read out, read
     * again or answered by voice; each stays on the phone until its run's stop closes it.
     */
    internal fun replaced(at: Long, botId: String, client: String, turnId: String?): List<CallAction> {
        replaced[botId] = at
        supersededClients[botId to client] = ReplacedRun(turnId)
        if (turnId == null) {
            // Hold tagged cards until a start or completion identifies this job.
            awaitingRunId.getOrPut(botId) { mutableSetOf() }.add(client)
            for ((id, request) in open) if (request.first == botId) needsOwner.add(id)
        } else {
            awaitingRunId[botId]?.let { ids ->
                ids.remove(client)
                if (ids.isEmpty()) awaitingRunId.remove(botId)
            }
            superseded += botId to turnId
        }
        fun obsolete(id: String) = cardTurns[id]?.let { it.id == turnId || it.client == client } ?: true
        waiting.removeAll { it.bot.id == botId && obsolete(it.id) }
        lines.removeAll { it.bot.id == botId && it.cardId != null && obsolete(it.cardId) }
        if (stoppedCard?.card?.let { it.bot.id == botId && obsolete(it.id) } == true) stoppedCard = null
        asking?.takeIf { it.card.bot.id == botId }?.let { a ->
            stopAsking(a, at)
            // A different job of the same bot still needs its answer. Read it again so a late
            // yes to the changed request cannot authorise that job either.
            if (!obsolete(a.card.id)) waiting.addFirst(a.card)
        }
        return next(at)
    }

    /** A different run was disputed before a single stop target emerged. */
    internal fun competingRun(bot: String, client: String) {
        supersededClients[bot to client]?.competing = true
    }

    /** The same run can also be claimed by a different request, even
     * after a restart cleared the engine's stream ownership records. */
    internal fun disputeOwners(bot: String, id: String, claimant: String?, retire: (String) -> Unit) {
        if (bot to id !in superseded) return
        for ((key, run) in supersededClients) {
            if (key.first != bot || run.id != id || key.second == claimant) continue
            run.rival = true
            retire(key.second)
        }
    }

    /** A late claimant can have an older plugin's card with only a run ID.
     * Keep the original stop binding after settlement, through the first audio write. */
    internal fun rivalRun(bot: String, client: String, id: String): Boolean {
        val original = supersededClients[bot to client] ?: return false
        if (original.id == null || original.id == id) return false
        original.rival = true
        excludeRun(bot, id)
        return true
    }

    /** A dispute can precede the correction verdict. Keep its ID even
     * if neither claimant ever repeats the event after admission. */
    internal fun excludeRun(bot: String, id: String) {
        if (!superseded.add(bot to id)) return
        fun matches(card: Card) = card.bot.id == bot && cardTurns[card.id]?.id == id
        waiting.removeAll(::matches)
        lines.removeAll { it.bot.id == bot && it.cardId != null && cardTurns[it.cardId]?.id == id }
        if (stoppedCard?.card?.let(::matches) == true) stoppedCard = null
    }

    internal val hasReplacements get() = replaced.isNotEmpty()

    internal fun staleAnswer(at: Long, bot: CallBot, text: String): Boolean {
        val since = replaced[bot.id] ?: return false
        return at - since <= REPLACED_MS && CorrectionRules.answerAfterCorrection(text, bot)
    }

    /** [text], said to [bot] after a correction replaced its request: kept, with word that nothing was approved, if it
     *  is a clear yes or no meant for the card that went (T-313: a late yes authorises neither version). Else null. */
    internal fun lateAnswer(at: Long, bot: CallBot, text: String, spokenFrom: Long?): List<CallAction>? {
        if (!staleAnswer(spokenFrom ?: at, bot, text)) return null
        // A correction may have switched bots while another bot's card was waiting.
        // Let heard() check that answer against the actual reading and the lock.
        val a = asking
        if (a != null && a.card.bot.id != bot.id && YesOrNoRules.judge(text) != JudgeAnswer.YesOrNo.Unclear &&
            a.card.bot.id !in heldBots && a.judging == null &&
            !a.cut && spokenFrom != null && a.heardAt?.let { spokenFrom >= it } == true && readsAsAnswer(a.card, text)) return null
        lines.addLast(Line(bot, CHANGED))
        return emptyList()
    }

    /** Say [text] as [bot] once the call is quiet, one line at a time with the cards' own (T-313). */
    internal fun tell(
        bot: CallBot, text: String, quote: RunEvent.BotMessage? = null, end: Corrections.End? = null, target: String? = null,
    ) {
        lines.addLast(Line(bot, text, quote = quote, end = end, stop = target?.let { supersededClients[bot.id to it] }))
    }

    internal fun hasQuote(matches: (RunEvent.BotMessage) -> Boolean) =
        preparing?.line?.quote?.let(matches) == true || lines.any { it.quote?.let(matches) == true }

    internal fun withdrawQuotes(matches: (RunEvent.BotMessage) -> Boolean) {
        preparing?.line?.let { if (it.quote?.let(matches) == true) it.quote = null }
        for (line in lines) if (line.quote?.let(matches) == true) line.quote = null
    }

    private class Report(val target: String?, val recovery: Boolean) {
        var utterance: String? = null
        var started = false
        var heardAt: Long? = null
        var needsName = true
    }
    private val reports = mutableMapOf<String, Report>()

    internal fun reportChange(
        bot: CallBot, outcome: String, target: String? = null, offer: () -> Boolean = { false },
        quote: RunEvent.BotMessage? = null, end: Corrections.End? = null,
    ) {
        val recovery = outcome == Corrections.RECOVERY
        val report = Report(target, recovery)
        reports[bot.id] = report
        lines.addLast(Line(bot, outcome, report = report, end = end,
            quote = quote, offer = offer,
            stop = target?.takeUnless { recovery }?.let { supersededClients[bot.id to it] }))
    }

    internal fun heardReport(botId: String, target: String): Long? =
        reports[botId]?.takeIf { it.target == target && it.needsName }?.heardAt

    /** A reset sends nothing. The next request must name the bot and start after the reset. */
    internal fun resetAfterWarning(bot: String, target: String, from: Long?, at: Long): Boolean {
        val report = reports[bot] ?: return false
        if (!report.recovery || target != report.target || from == null || from <= (report.heardAt ?: return false)) return false
        report.heardAt = at
        resetBots.add(bot)
        for ((id, request) in open) if (request.first == bot) needsOwner.add(id)
        return true
    }

    internal fun repeatWarning(bot: CallBot, from: Long?) {
        val report = reports[bot.id] ?: return
        if (!report.recovery || reportPending(bot.id)) return
        val heard = report.heardAt
        if (heard == null) reportChange(bot, Corrections.RECOVERY, report.target)
        else if (from != null && from > heard) tell(bot, "Still waiting. I didn't send that.")
    }

    internal val activePrompt: Boolean get() = asking != null || waiting.isNotEmpty()

    internal fun reportPlayback(event: CallEvent.Playback) {
        val report = reports.values.firstOrNull { it.utterance == event.utteranceId } ?: return
        if (event.state == PlaybackState.Started) report.started = true
        if (event.state == PlaybackState.Finished && report.started) report.heardAt = event.at
    }

    /** Keep the speech cutoff even after a fresh request. A delayed line must never cross it. */
    internal fun freshAfterReport(bot: CallBot, turn: JudgeQueue.Line, bots: List<CallBot>): Boolean {
        val report = reports[bot.id] ?: return true
        val heard = report.heardAt
        if (heard == null) {
            // A cut, unheard or missing report cannot invite a turn. Retry only on user speech.
            if (!reportPending(bot.id)) reportChange(bot, if (report.recovery)
                Corrections.RECOVERY else "The old request may have acted.", report.target)
            return false
        }
        if ((turn.spokenFrom ?: Long.MIN_VALUE) <= heard) return false
        if (!report.needsName) return true
        if (!CorrectionRules.freshRequest(turn, bot, bots)) return false
        report.needsName = false
        return true
    }

    internal fun reportPending(botId: String) = lines.any { it.report != null && it.bot.id == botId }

    /** Retire the reading and any answer still with the judge. On rejection only a fresh
     *  reading of a still-open card can take an answer. On acceptance [replaced] removes it. */
    internal fun hold(at: Long, botId: String) {
        if (botId in heldBots) return
        val prior = asking?.takeIf { it.card.bot.id == botId }
        heldBots[botId] = prior?.card
        if (prior != null) {
            stopAsking(prior, at)
            waiting.addFirst(prior.card)
        }
    }

    /** A stale answer is neither a card action nor a new turn. An open question accepts
     *  arbitrary words, so only an explicit address distinguishes a new request there. */
    internal fun suspendedAnswer(text: String, named: String?): Boolean {
        if (heldBots.isEmpty() || (named != null && named !in heldBots)) return false
        if (asking != null && named == null) return false // another bot's active card
        if (YesOrNoRules.judge(text) != JudgeAnswer.YesOrNo.Unclear) return true
        return heldBots.values.filterNotNull().any { card ->
            readsAsAnswer(card, text) || (card is Question && card.choices.isEmpty() && named == null)
        }
    }

    internal fun resumeSettled(at: Long, pending: (String) -> Boolean): List<CallAction> =
        heldBots.keys.filterNot(pending).flatMap { release(at, it) }

    internal fun release(at: Long, botId: String): List<CallAction> {
        heldBots -= botId
        return next(at)
    }

    /**
     * Whether [botId]'s run waits on a card the call knows of, read out or not, until it closes; at most
     * [CARD_WAIT_MS], so a close event that never arrives can't keep the run, and the call, waiting for ever.
     */
    internal fun holds(botId: String, at: Long): Boolean = open.values.any { (bot, since) -> bot == botId && at - since < CARD_WAIT_MS }

    companion object {
        /** The only answers voice gives an approval: once, or deny. */
        const val ONCE = "once"
        const val DENY = "deny"

        /** How often an unclear answer is asked again before the card is left on the phone. */
        const val MAX_REASKS = 2

        /**
         * After a stop over a reply or a reading, a waiting card is held 10 s from the stop and from the end of each
         * turn of his begun before the hold ran out, at most [StopHold.CAP_MS] from the stop (T-355). A stop ends
         * readings, so the next card waits for a gap in the call, not the moment after "stop"; 10 s is room for what he
         * stopped it to say. Its reply plays before the card only if it comes within the hold (a card is read only when
         * nothing plays); a slower one may follow the card.
         */
        const val STOP_HOLD_MS = StopHold.HOLD_MS

        /** How long after a correction a clear yes or no is still taken as meant for the card it replaced (T-313). */
        const val REPLACED_MS = 60_000L

        /** Said when a late yes or no is kept from the bot (T-313). */
        const val CHANGED = "That request changed, so I didn't approve anything."

        /** How long a reading that wasn't heard waits before it is read again. */
        const val REREAD_PAUSE_MS = 4_000L

        /**
         * How long a run waits on a card: Hermes Agent's approval wait (300 s, then it denies) and half a minute for
         * the close to reach the call. Past it, a card whose close was lost no longer holds the run.
         */
        const val CARD_WAIT_MS = 330_000L

        /** How long the next card waits for the last answer's confirmation before it is read anyway. */
        const val CLOSE_WAIT_MS = 10_000L

        /** The longest command read out; one longer, or on several lines, can't be heard whole, so it isn't read. */
        const val MAX_COMMAND_CHARS = 120
        private const val MAX_DESCRIPTION_CHARS = 80
        private const val MAX_SPOKEN_CHARS = 300

        /**
         * What a command approval asks, as words that follow "Otto wants to": "run rm -r /tmp/x, flagged as
         * recursive delete". Empty when the command can't be read out whole: Burooj must hear all of what he
         * approves, as Hermes Agent's own gate asks that he sees all of it.
         *
         * Nor when it holds anything but [READABLE] characters. A pipe, a redirect, a chain, a variable or a
         * substitution is read out as noise or not at all, so what he would approve isn't what he heard; such a
         * command stays on the phone. Provisional (T-218): the other way is to speak the symbols as words.
         */
        fun approvalWords(command: String, description: String): String {
            val c = command.trim()
            if (c.isEmpty() || c.length > MAX_COMMAND_CHARS || !READABLE.matches(c)) return ""
            val why = description.trim().takeIf { it.isNotEmpty() && '\n' !in it && it.length <= MAX_DESCRIPTION_CHARS }
            return "run $c" + (why?.let { ", flagged as $it" } ?: "")
        }

        /** ASCII letters, digits, spaces and / . _ - : = , @ + ' " (no line breaks): a look-alike letter isn't read. */
        private val READABLE = Regex("[A-Za-z0-9 /._\\-:=,@+'\"]+")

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
        /** Words that rule a choice out rather than name it: "not the evening", "anything except work". */
        private val NEGATIONS = setOf("not", "no", "don't", "dont", "except", "without", "never", "nothing", "isn't", "but")
        /** Words that name a choice by its number: "option 2", "number three". */
        private val BY_NUMBER = setOf("option", "number", "choice")

        private fun tokens(text: String): List<String> =
            WORD.findAll(text.lowercase().replace('’', '\'')).map { NUMBERS[it.value] ?: it.value }.toList()

        /**
         * The one choice [transcript] names, or null if it names none or several. A choice is named by all its
         * words, or by a word no other choice has ("evening", "nine" for "Evening 5-9"); "the first one" and "the
         * last one" name by place, and "option 2" by number. One that rules a choice out ("not work") names none.
         */
        fun choiceIn(transcript: String, choices: List<String>): String? {
            val said = tokens(transcript)
            val words = choices.map { tokens(it).filter { w -> w !in SMALL } }
            // A negation that isn't itself a choice's word ("no" is one when the choices are Yes and No).
            if (said.isEmpty() || said.any { it in NEGATIONS && words.none { own -> it in own } }) return null
            // By number: one number named, however often; two different ones ("option two or option three") name none.
            val numbered = said.windowed(2).filter { (w, n) -> w in BY_NUMBER && n.toIntOrNull() != null }.map { (_, n) -> n.toInt() }.distinct()
            if (numbered.size > 1) return null
            numbered.singleOrNull()?.let { return choices.getOrNull(it - 1) }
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

        /** The Yes choice and the No choice, when a question's choices are only those two. */
        private fun yesAndNo(choices: List<String>): Pair<String, String>? {
            if (choices.size != 2) return null
            val plain = choices.map { it.trim().trimEnd('.', '!').lowercase() }
            val yes = plain.indexOf("yes")
            val no = plain.indexOf("no")
            return if (yes >= 0 && no >= 0) choices[yes] to choices[no] else null
        }

        /** A possible answer must stay with the interrupted card even when it cannot authorize anything. */
        private fun readsAsAnswer(card: Card, text: String): Boolean = when {
            card is Approval || card is Question && yesAndNo(card.choices) != null -> YesOrNoRules.possibleAnswer(text)
            card is Question && card.choices.isNotEmpty() -> choiceIn(text, card.choices) != null
            else -> false
        }

        private fun isMumble(text: String): Boolean = tokens(text).all { it in YesOrNoRules.FILLERS }
    }
}

/**
 * The phone's own rule for "was that a clear yes or no?" (T-218), used when the judge chain doesn't answer (its
 * default). Clear means a short answer made only of a closed set of words: a yes ("yes", "okay", "do it", "go
 * ahead"), or a no ("no", "nope", "don't", "not now"), with "please", "thanks" or "thank you" at most. Anything
 * more, a dismissal ("fine, forget it"), a condition ("sure, after lunch"), a question with its "?" lost ("are you
 * sure", "you sure"), an acknowledgement ("oh, okay": a filler before "okay"), or a yes and a no together, is
 * [JudgeAnswer.YesOrNo.Unclear], so the call asks again rather than guess: an approval is a one-way door.
 */
object YesOrNoRules {
    internal val FILLERS = setOf("um", "uh", "er", "erm", "hmm", "hm", "mm", "mmm", "ah", "oh")
    private val YES = setOf("yes", "yeah", "yep", "yup", "yea", "sure", "ok", "okay", "approve", "approved", "affirmative")
    private val NO = setOf("no", "nope", "nah", "don't", "dont", "deny", "denied", "cancel", "stop", "negative")
    private val POLITE = setOf("please", "thanks")
    private val POLITE_PHRASES = listOf(listOf("thank", "you"))
    private val OKAY = setOf("ok", "okay")
    private val YES_PHRASES = listOf(listOf("go", "for", "it"), listOf("do", "it"), listOf("go", "ahead"))
    private val NO_PHRASES = listOf(listOf("don't", "do", "that"), listOf("don't", "do", "it"), listOf("do", "not"), listOf("not", "now"))
    private const val MAX_WORDS = 6
    private val WORD = Regex("[\\p{L}\\p{N}']+")

    // A reason to withhold a late turn only. Never use a prefix to answer
    // a card. “Stop the timer” and “cancel the timer” can be new commands.
    internal fun beginsAnswer(words: List<String>): Boolean {
        val first = words.firstOrNull() ?: return false
        return first in YES || (first in NO && first != "stop" && first != "cancel") ||
            YES_PHRASES.any { words.take(it.size) == it } || NO_PHRASES.any { words.take(it.size) == it }
    }

    /** Check the original words before a judge or the phone can reduce “Yes?” to “yes”. */
    internal fun questionOrQuote(text: String) =
        text.any { it in "?？؟¿⁇⁈⁉‽﹖" } || AddressingRules.unquoted(text) != text

    /** For routing only. A quoted or questioned answer may belong to the card but cannot answer it. */
    internal fun possibleAnswer(text: String) = wordsOnly(text.replace(QUOTE_EDGE, " ")) != JudgeAnswer.YesOrNo.Unclear

    // Preserve the apostrophe in "don't". Never strip quotes on the authorization path.
    private val QUOTE_EDGE = Regex("""(?<![\p{L}\p{N}])['’]|['’](?![\p{L}\p{N}])""")

    fun judge(transcript: String): JudgeAnswer.YesOrNo =
        if (questionOrQuote(transcript)) JudgeAnswer.YesOrNo.Unclear else wordsOnly(transcript)

    // A filler before “okay” can mean “I see”. Check the original words for
    // both a card and a hand-off before either parser drops those fillers.
    internal fun acknowledgement(said: List<String>, fillers: Set<String> = FILLERS): Boolean {
        val firstOkay = said.indexOfFirst { it in OKAY }
        return firstOkay > 0 && said.take(firstOkay).any { it in fillers }
    }

    private fun wordsOnly(transcript: String): JudgeAnswer.YesOrNo {
        val said = WORD.findAll(transcript.lowercase().replace('’', '\'')).map { it.value }.toList()
        if (acknowledgement(said)) return JudgeAnswer.YesOrNo.Unclear
        val words = said.filter { it !in FILLERS }
        if (words.isEmpty() || words.size > MAX_WORDS) return JudgeAnswer.YesOrNo.Unclear
        var yes = false
        var no = false
        var i = 0
        while (i < words.size) {
            val rest = words.subList(i, words.size)
            val noPhrase = NO_PHRASES.firstOrNull { rest.take(it.size) == it }
            val yesPhrase = YES_PHRASES.firstOrNull { rest.take(it.size) == it }
            val politePhrase = POLITE_PHRASES.firstOrNull { rest.take(it.size) == it }
            when {
                politePhrase != null -> i += politePhrase.size
                noPhrase != null -> { no = true; i += noPhrase.size }
                yesPhrase != null -> { yes = true; i += yesPhrase.size }
                words[i] in YES -> { yes = true; i++ }
                words[i] in NO -> { no = true; i++ }
                words[i] in POLITE -> i++
                else -> return JudgeAnswer.YesOrNo.Unclear // a word outside the closed set: more than a yes or a no
            }
        }
        return when {
            yes && !no -> JudgeAnswer.YesOrNo.Yes
            no && !yes -> JudgeAnswer.YesOrNo.No
            else -> JudgeAnswer.YesOrNo.Unclear
        }
    }
}
