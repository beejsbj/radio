package dev.burooj.cockpitradio.call

/**
 * The call engine (spec: Call engine): every voice rule of a call, as pure logic.
 *
 * Feed it [CallEvent]s in time order through [handle]; it answers with the [CallAction]s to take.
 * It has no clock, no threads and no Android: time arrives on the events, and the judge answers
 * through events too. [callId] makes the ids it hands out unique across calls. [status] says where
 * the call stands after the last event.
 *
 * Rules today (T-211, push-to-talk in direct mode):
 *  - Pressing talk opens the gate (and stops a reply that is playing); releasing it shuts the gate.
 *    A press while the last turn is still being recognised is ignored, so it can't lose that turn.
 *  - Only speech that began while the gate was open counts. When the audio front signals the end
 *    of the turn, what was heard goes to the current bot as one voice turn. If the front never
 *    signals it, the turn goes anyway [END_OF_TURN_TIMEOUT_MS] after the release.
 *  - When that turn completes, the bot's last message in it is spoken in the bot's voice.
 *  - A turn that fails, is cancelled, ends with nothing to say, can't be sent, is lost to a backend
 *    restart, or isn't started within [TURN_START_TIMEOUT_MS] (or goes [TURN_QUIET_TIMEOUT_MS]
 *    without a word once started) ends in [CallAction.NoAnswer]. The call carries on.
 *    A restart loses a running turn. A send still in flight can start on the new backend
 *    within the original start window, without a second send (T-276).
 *  - Both sides land in the call transcript. Nothing else is kept.
 *
 * Cues (T-219): the engine says what Burooj should hear by ear, as [CallAction.PlayCue], at the
 * state changes it already has. Heard you: a turn is sent. Working: the bot starts its first tool
 * in a turn. Done: that turn's reply is ready, if Working was cued. Switching: the judge says
 * Burooj addressed another bot of the call's roster (T-215 owns the rest of that rule). Needs a
 * yes or no: the bot asks for an approval. Switching to direct mode: live mode lost (T-225 owns
 * the rest of that rule). A Direct send that goes quiet may have reached the bot. Distinguish
 * that from a lost connection or a refusal before sending (T-309). With
 * [CallSettings.cues] off none is emitted.
 *
 * Hands-free calls (T-213, [CallSettings.handsFree]): the gate opens when the call starts, and
 * [HandsFreeTurns] decides when each turn ends (the turn model, "send now", "hold on", the pause
 * slider). The talk control then means "send now". An interruption, reported as the control's
 * release, shuts the gate and sends what was heard; the control then opens it again.
 *
 * Switching bots by name (T-215): a turn that names another bot of the call's roster waits while
 * the judge ([CallAction.AskJudge]) says whom Burooj spoke to. "Rose, what's for dinner" moves the
 * call to Rose ([CallAction.SwitchBot]), and the turn and every one after it go to her
 * conversation, her replies spoken in her voice; "tell Rose's sister I'm late" stays with the bot
 * the call is with. If the judge hasn't answered within [JUDGE_TIMEOUT_MS], the phone's own rules
 * ([AddressingRules]) decide. A turn that names no other bot is sent at once, without asking. Turns
 * Burooj finishes while the judge is deciding wait behind it, in order. The engine starts the move;
 * the live voice never does (ADR 0002).
 *
 * Ending a call (T-220): Burooj taps End call, says "bye" ([Goodbye]: a turn that is only a farewell,
 * which is never sent to the bot), or says nothing to a bot for [IDLE_END_MS] ([EndReason.Idle]).
 * The quiet is counted from the call's start, each turn sent, and the end of each reply, and never
 * while a turn is waiting for its bot or a reply plays. It is measured on [CallEvent.Tick]s, which the
 * app sends every second. A wake phrase, the side key, the tile and the lock-screen button only start
 * a call; none of them starts a hand-off (ADR 0002).
 *
 * Approvals and questions (T-218, [SpokenApprovals]): the call's own bot's card is read out in its voice
 * ("Otto wants to add 'buy cat food' to tududi. Yes or no?") once the call is quiet, and Burooj's next turn
 * answers it instead of going to the bot, if he began it after the reading finished: a clear yes or no as the
 * judge hears it, or the choice he names. A turn begun before the reading goes to the bot; one begun over it
 * answers nothing, and the card is read again. A call that started on a locked phone reads cards out and answers
 * none.
 *
 * Feel feedback (T-214):
 *  - "Radio, that felt off", with or without lead-in words ("Okay, Radio, …"), in either kind of
 *    call and even while a reply plays, emits [CallAction.MarkFeltOff]: the moment, the bot, the
 *    settings and timing only. The phrase comes off the
 *    turn, even split across a pause ([FeltOff.SPLIT_GAP_MS]) while the turn is unsent, so it
 *    never reaches the bot; the rest of the turn still goes. Not at a clause start ("on the radio,
 *    that felt off") it is Burooj's words. The keyword spotter's hit counts for the stretch it was
 *    heard in, whose transcript can overrule it (words, not the marker) but needn't confirm it (a recogniser
 *    can garble "Radio"); a hit with no stretch of its own is dropped (T-261).
 *  - Every turn sent emits one [CallAction.RecordTiming] once its fate is known: its reply played
 *    and stopped, never will play, went unanswered, or the call ended first. A switch to another bot
 *    keeps the timings of the turns already sent, each under the bot it went to. [WaitClock] adds the
 *    bot's start and end, the cues heard while waiting, the reply's stalls and how it stopped, and
 *    says which turn a mark is about (T-310).
 *
 * The own-voice gate (T-216, [OwnVoiceGate]), in a hands-free call whose [CallEvent.CallStarted]
 * says Burooj has enrolled his voice:
 *  - A stretch of speech the audio front didn't find to be his ([OwnVoice]) is dropped where it
 *    arrives: it adds nothing to the turn, ends no pause, marks nothing and is never sent, asked
 *    about, transcribed or kept. Live mode takes its turns from the same place, so the live voice
 *    never hears it either.
 *  - The gate is open from the call's start and while he talks
 *    with a bot; then any line for a bot goes. A line the judge hears as meant for someone in the room
 *    closes the gate, as does [CallSettings.gateQuietMs] of quiet; once closed, only a line that calls a
 *    bot by name goes, and opens it again.
 *  - On the raw [Admission.Fast] path (T-298, [JudgeQueue]), with the gate
 *    open and the bot not working on one of the call's turns, a turn that names no other bot is sent the
 *    moment it ends, and the judge is asked about it at the same time. Its reply waits for the answer,
 *    which is usually in before the reply. A "meant for the room" answer takes the turn back
 *    ([CallAction.TakeBackTurn]): its run is stopped, its reply never plays, its line leaves the
 *    transcript, and the gate closes. A turn that names another bot, one said while the gate is closed or
 *    while the bot still works on a turn of the call (the gateway would hand that turn over to it), and a
 *    "bye" wait for the judge before they are sent. Verdicts apply in the order the lines were said.
 *  - Enrolled hands-free Direct calls enforce [Admission.Isolated] and [WithoutJudge.NameOnly] (T-312).
 *    Without a clear address or positive verdict, even a first timeout holds the line. Each judge question
 *    has four seconds once asked. A name within ten seconds can claim one held turn. Overlapping holds
 *    require a new named request. Live retains the engine's [WithoutJudge.Open] default.
 *  - A reply never cuts another: one that is in while another plays waits for it to end. After a stop that cut
 *    what was playing, replies to turns sent before it wait out the stop's hold too ([StopHold], T-355).
 *  - The "no answer" chip clears when his own voice is heard, not at any sound (T-259, item 8).
 *  - Without an enrolled voice, or in push-to-talk, none of this applies: the call is as before.
 *
 * Live mode (T-225; [CallMode.Live]): each turn takes the same road as in direct mode (the own-voice gate,
 * the judge, a move to another bot) and is then given to the live voice as text ([CallAction.SendToLiveVoice])
 * instead of to the bot. The live voice is Radio, the app, not a bot: what it says lands in the transcript, and
 * each exchange in Radio's own conversation ([CallAction.KeepLiveExchange]), never a bot's. When the provider refuses ([LiveVoiceEvent.Refused],
 * or [CallEvent.Credit] says live mode is gone) or the live voice doesn't begin a reply within
 * [LIVE_REPLY_TIMEOUT_MS], the call switches to direct mode between turns: at once if the live voice is quiet,
 * else when it finishes its sentence, with [Cue.SwitchedToDirect]. In enrolled hands-free calls only authorized
 * unanswered requests transfer.
 *
 * Hand-offs (T-226; ADR 0002): before a turn reaches the live voice, the phone's rules ([AskOrChangeRules]) decide
 * whether it is an ask or a change, just talk, or unsure, and the turn goes with a silent note saying which
 * ([CallAction.SendToLiveVoice]'s note), which describes an attempt until a matching result arrives. An ask
 * starts one run of the bot the turn was for ([CallAction.StartHandOff]); only a line that names a bot is an ask
 * (PR #45 round 4). When the rules are unsure, the phone reads a fixed question. After playback,
 * Burooj's plain yes on his next turn ([AskOrChangeRules.confirmation]) makes the
 * engine start the run. While the run works, each tool it
 * starts is passed to the live voice silently ([CallAction.PassContextToLiveVoice]), with no cue over its voice; once the
 * run has finished, the phone reads the verified result and records it under the bot's name. The phone distinguishes
 * a refusal to start from an uncertain effect, including a failed run. A missing send receipt leaves
 * the hand-off open for run events, even past its timeout (T-356). If live mode is lost
 * meanwhile, the result is spoken in the bot's own voice, as in direct mode. Nothing the live voice says starts a
 * run or counts as one: its words are only its own line.
 */
class CallEngine(
    private val callId: String,
    /** On the call queue, withdraw an ordinary turn only while it still awaits its first stream. */
    private val withdrawUnsentDirect: (String) -> Boolean = { false },
    private val correctionPermit: (String) -> CorrectionPermit? = { CorrectionPermit() },
) {
    private var active = false
    private var ended = false
    private var bot: CallBot? = null
    private var mode = CallMode.Direct
    private var settings = CallSettings()
    private var protectDirect = false

    // Set once at launch. A cue refresh carries the original settings and must never loosen admission.
    private fun effective(value: CallSettings) = if (protectDirect && mode == CallMode.Direct)
        value.copy(handsFree = true, admission = Admission.Isolated, withoutJudge = WithoutJudge.NameOnly)
    else value

    /** The network is down and Burooj has been told so; reset when it comes back. */
    private var offline = false

    /** Approvals and questions, read out and answered by voice (T-218): [SpokenApprovals]. */
    private val cards = SpokenApprovals(callId, object : SpokenApprovals.Mouth {
        override fun say(at: Long, bot: CallBot, text: String, reading: Boolean) = speak(at, bot, text, cutIfDucked = reading)
        override fun cue(cue: Cue) = this@CallEngine.cue(cue)
    }, ::currentRun)

    private fun currentRun(botId: String, turnId: String, requestedAt: Long, cardClient: String?): Boolean {
        val key = botId to turnId
        if (key !in startedRuns || key in runEnds) return false
        val client = runOwners[key] ?: return false
        val turn = sentTurns[client] ?: return false
        // Receipt time cannot distinguish a delayed old card from a new one.
        // With an older plugin, wait for the two jobs to be distinguishable.
        if (cardClient != null) {
            if (cardClient != client) return false
        } else if (corrections.awaitingStart(botId).isNotEmpty() || directRun(botId, client) != turnId) return false
        // A card already on the phone cannot belong to a later request.
        return turn.bot.id == botId && turn.sentAt <= requestedAt && uniqueRun(botId, client) == turnId &&
            corrections.of(client) == null && corrections.waiting(botId) == null
    }

    private val handsFree = HandsFreeTurns(settings, ::separateCompletedTurn, ::continueCorrection) {
        CorrectionRules.unfinishedNegation(it, botNames())
    }

    // A separate stretch must identify the request, not merely follow a playback stop. A completed
    // pause never lends its bot name to new words. A different bot gets no correction from this stop.
    private fun continueCorrection(prefix: HandsFreeTurns.StopPrefix, text: String, unfinished: Boolean): HandsFreeTurns.StopPrefix? {
        val current = bot ?: return null
        val bots = botsFor(current)
        val owner = prefix.botName?.let { name -> bots.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null } ?: current
        // Keep a split playback stop out of the normal turn and card-answer paths.
        if (CorrectionRules.stopsPlaybackOnly(text, botNames())) return prefix
        val named = AddressingRules.addressed(text, current.id, bots).botId
        if (named != null && named != owner.id) return null
        if (named == null && (!unfinished || prefix.botName == null)) return null
        val request = CorrectionRules.playbackRequest("wait", text, botNames()) ?: return null
        if (correctionChange(request, owner, turnFrom ?: now) == null) return null
        return HandsFreeTurns.StopPrefix(prefix.botName.takeIf { named == null }, "wait")
    }

    // A known judge can require a name even with Open selected for a missing chain.
    private fun separateCompletedTurn(): Boolean =
        mode == CallMode.Direct && guarded && (judgeHeard || settings.withoutJudge != WithoutJudge.Open)

    /** Requests being corrected while their runs still go (T-313). */
    private val corrections = Corrections()

    // The phrase requests another normal turn. It can never answer a bot's question or approval.
    private class Proposal(val target: String, val bot: CallBot, val words: String) {
        var end: Corrections.End? = null
    }

    // A change can wait for a name past the original reply's playback.
    // Only a fresh send can establish continuity after a missing boundary.
    private val uninterruptedRequests = mutableMapOf<Pair<String, String>, CorrectionPermit>()
    private val queuedChanges = mutableMapOf<String, Proposal>()
    private val Proposal.permit get() = uninterruptedRequests[bot.id to target]

    // A later finish can dispute the same object even after the offer played.
    private fun Proposal.canReuse(): Boolean {
        val result = end ?: return false
        return permit?.valid == true && !result.disputed && result.botId == bot.id &&
            bot.id to target !in disputedClients &&
            runEnds[bot.id to result.turnId] === result && directRun(bot.id, target) == result.turnId
    }
    private var proposal: Proposal? = null

    private fun expireProposal(event: CallEvent) {
        val saved = proposal ?: return
        val heard = cards.heardReport(saved.bot.id, saved.target)
        if (saved.permit?.valid != true || cards.activePrompt || (heard != null && event.at > heard + Corrections.REUSE_MS) || when (event) {
            is CallEvent.PhoneHold, is CallEvent.EndRequested, is CallEvent.TalkReleased,
            is CallEvent.SettingsChanged, is CallEvent.Connectivity -> true
            is CallEvent.Roster -> roster != event.bots
            // A short pause can split the instruction inside one turn. Keep only an exact
            // prefix from the same voice. Dispatch still checks the complete named turn.
            is CallEvent.SpeechSegment -> event.ownVoice != OwnVoice.Burooj || heard == null || event.startedAt <= heard ||
                event.transcript.isBlank() || !CorrectionRules.FollowUp.Use.begins("${handsFree.pending()} ${event.transcript}", saved.bot)
            is CallEvent.Run -> event.event is RunEvent.BackendRestarted
            else -> false
        }) proposal = null
    }

    /** The own-voice gate, when Burooj has enrolled his voice (T-216). */
    private var ownVoice: OwnVoiceGate? = null

    /** The gate in force: hands-free calls only. Push-to-talk's press is its own address. */
    private val gate: OwnVoiceGate? get() = ownVoice?.takeIf { settings.handsFree }

    /** Whether the call may hold a line that doesn't call a bot by name (T-312): with the gate, the judge on and
     *  [Admission.Isolated], or the judge off and [CallSettings.withoutJudge] stricter than [WithoutJudge.Open]. Then
     *  a named line goes unwatched, a spoken card answer must pass the gate, and a mark keeps unplaced lines out. */
    private val guarded: Boolean get() = gate != null &&
        (if (judgeOff) settings.withoutJudge != WithoutJudge.Open else settings.admission == Admission.Isolated)

    // The starting bot can predate the first roster. A successful lookup,
    // even an empty one, rules out any recipient it doesn't include.
    private var knownRoster: List<CallBot>? = null
    private val roster get() = knownRoster.orEmpty()
    private fun availableForLive(target: CallBot) = knownRoster?.let { AddressingRules.uniqueRecipient(target, it) } != false

    private fun unclearRecipient(text: String) = (mode == CallMode.Live || leftLiveAt != null) &&
        AddressingRules.ambiguousName(text, roster)

    private fun repeatRecipient(): List<CallAction> {
        question?.retire()
        asides.clear()
        gate?.close()
        return cue(Cue.RepeatRequest)
    }

    /** Burooj's lines waiting on the judge, held or watched, in the order he said them (T-215, T-298). */
    private val verdicts = JudgeQueue()
    /** The judge's chain is off for this call: a verdict came back [Fallback.NoJudge] (T-312). */
    private var judgeOff = false
    /** The judge's chain has answered a line of this call itself, or said `judge_failed`, so it is on (#48 rounds 1
     *  and 2). Until then, or until [judgeOff], only strict admission holds an unnamed line on a missing verdict. */
    private var judgeHeard = false
    /** Speech over a reply, being decided (T-217). */
    private val bargeIn = BargeIn()
    /** Turns taken back before the backend started them: stopped once their TurnStarted gives their id (T-301). */
    private val takenBack = mutableMapOf<String, CallBot>()
    /** Lines held back with no authority, waiting for a bot's name (T-312). */
    private val asides = AsideGuard()
    // After an ambiguous interruption, keep only the normal claim deadline, never the words.
    private var repeatStopUntil = Long.MIN_VALUE
    /** Why a line has no verdict, when none came in time: the judge is off if the call knows it, else it failed
     *  (#48 round 3, Codex P2), so a known [WithoutJudge] policy holds at the end of the call as well. */
    private val noVerdict: Fallback get() = if (judgeOff) Fallback.NoJudge else Fallback.Failed
    /** The backend id of a watched turn that was started after the call stopped tracking it (its send was reported failed
     *  though the backend took it): kept until the judge's verdict, so a "for the room" can still stop its run (T-342). */
    private val untrackedStarts = mutableMapOf<String, String>()
    /** The no-answer timing of a watched turn, held until the judge says whether it was for a bot: a line taken back was
     *  never one, so its timing is dropped, not exported (T-342). */
    private val heldTimings = mutableMapOf<String, TurnTiming>()
    private var questionCount = 0

    /** Outcomes and provisional warnings waiting for the speaker or Talk, in arrival order. */
    private val readyReplies = ArrayDeque<String>()

    // The row is updated at the deadline. Only its sound waits for a busy speaker.
    private val deferredNotices = ArrayDeque<CallAction.PlayCue>()
    private var lastSegmentEnd = Long.MIN_VALUE
    /** Recheck the same quiet break for a warning still waiting on the serial cue player. */
    var deliveryWindowOpen = false
        private set

    /** Recovered results and notices are spoken one at a time in the bot's voice. */
    private class LostResult(
        val bot: CallBot, val text: String, val sentAt: Long,
        val reply: RunEvent.BotMessage? = null, val refusal: String? = null, val readingId: String? = null,
        val warning: JobKey? = null,
    )
    private val lostResults = ArrayDeque<LostResult>()

    /** After a stop, earlier replies wait for a gap (T-355). */
    private val replyHold = StopHold()
    // Include Direct requests already spoken but still waiting for the judge at the cut (T-367).
    private var quietThrough = Long.MIN_VALUE
    private var quietAfterComplaint = false

    /** The current listening window: open from [windowOpenedAt] until [windowClosedAt]. While it
     *  is closed but [windowOpenedAt] is still set, the turn is being recognised. */
    private var gateOpen = false
    private var windowOpenedAt: Long? = null

    /** Hands-free: when the speech of the turn being said began, so a card knows whether it was said after its reading (T-218). */
    private var turnFrom: Long? = null
    private var windowClosedAt: Long? = null
    private val heard = mutableListOf<String>()
    // An earlier switch may settle while Talk is down. It cannot claim an unnamed press.
    private var talkStartedWith: CallBot? = null

    /** Push-to-talk: when the last speech [heard] holds ended (T-214's timings). */
    private var heardEndedAt: Long? = null

    /** When the last "Radio, that felt off" was marked (T-214). */
    private var markedStretch: Long? = null

    // Only a verified shortcut while its possible attribution is unfinished. Never part of feedback.
    private var possibleExample: String? = null
    /** The last stretch of speech for a marker split across a pause (T-214). */
    private var lastStretch: CallEvent.SpeechSegment? = null
    private var quotedThrough = Long.MIN_VALUE
    private var wordsBlockedThrough = Long.MIN_VALUE
    private var discardedThrough = Long.MIN_VALUE

    /** Speech over playback can be absent from the pending turn. Keep its boundary for consent. */
    private var consentAfter = Long.MIN_VALUE
    private var phraseStart = Long.MIN_VALUE
    private var placedEnd: Long? = null
    private val incompleteEnds = ArrayDeque<Long>()
    private var completeAt: Long? = null
    private class WordsRequest(val startedAt: Long, val endedAt: Long, val liveTurnId: String?)
    private var pendingWords: WordsRequest? = null

    /** A keyword-spotter hit for the marker, waiting for its stretch's transcript (T-214). A
     *  stretch that began after it shows it had none, and drops it (T-261). */
    private var spottedMarkAt: Long? = null

    /** The last stretch whose transcript is in, and whether it said the phrase as Burooj's words,
     *  for a spotter hit that comes after it (T-261). */
    private var lastHeard: Heard? = null

    private class Heard(
        val startedAt: Long, val endedAt: Long, val saidAsWords: Boolean, val verified: Boolean,
        val saidAt: Long = startedAt,
    )

    /** When the latest stretch of speech began: one that began after [lastHeard] ended has no
     *  transcript yet, and a spotter hit then belongs to it (PR #35 round 2). */
    private val speechStarts = ArrayDeque<Long>()
    private val speechStartedAt get() = speechStarts.lastOrNull()

    /** The reply playing now, for the barge-in echo check. */
    private var playingLine: TranscriptLine? = null

    private var turnCount = 0
    // The judge can release an original and its correction together. Neither has
    // reached the runtime while this event's actions are still being assembled.
    private val outgoing = mutableSetOf<String>()
    private var utteranceCount = 0

    private enum class MissingResult { Failed, Unconfirmed }
    private enum class Evidence { Intact, NeedsFreshStart, Incomplete }

    /** A turn sent and not yet answered: who it went to, whether the backend started it, and when
     *  the call last heard anything about it. [timing] is its timings so far (T-214). [quiet]: made only
     *  of what a cue's echo can be, so no cue is played for it (T-219). */
    private class SentTurn(
        val bot: CallBot,
        /** What was asked: a correction names its request by these words (T-313). */
        val text: String,
        var backendId: String? = null,
        var lastHeardAt: Long,
        /** Null for a hand-off: the live turn it came from has the timings (T-226). */
        val timing: TurnTiming?,
        // A Live hand-off has no timing record. Its start still predates a later spoken stop.
        val sentAt: Long = lastHeardAt,
        var working: Boolean = false,
        val quiet: Boolean = false,
        /** Started by the engine from a live turn the judge heard as an ask (T-226). */
        val job: JobKey? = null,
        /** The send may still be in flight, or its response lost. Never retry it (T-356). */
        var awaitingReceipt: Boolean = job != null,
        /** Never warn twice. A matching start or progress can still revive this job. */
        var warned: Boolean = false,
        /** Its outcome is in and waits for the judge, Talk, a stop or another reply. */
        var parked: Boolean = false,
        var completion: Corrections.End? = null,
        /** A completed Direct reply checked just before its backend epoch ended. */
        var settledBeforeRestart: Boolean = false,
        /** A Direct send crossed a restart. A finish alone can no longer identify its run. */
        var needsDirectStart: Boolean = false,
        /** Several runs claim the Direct request. Keep resolving them across the judge's verdict. */
        var awaitingOwner: Boolean = false,
        /** Retain a local refusal for the notice only. It cannot settle a correction or a disputed run. */
        var refusedBeforeStart: Boolean = false,
        /** Why no reply can play. Keep the distinction through speech, a pending correction or a restart. */
        var missingResult: MissingResult? = null,
        var evidence: Evidence = Evidence.Intact,
    ) {
        val handOff get() = job != null
        fun startExpired(at: Long) = at - sentAt >= TURN_START_TIMEOUT_MS
    }

    // Direct corrections can still receive the first run id after a stream delay. Keep their
    // running-turn limit so a stop can still be addressed to the original job.
    private fun SentTurn.silentAt(at: Long, client: String): Boolean {
        if (needsDirectStart && corrections.of(client) == null) return startExpired(at)
        val limit = if (backendId != null || awaitingOwner || corrections.of(client) != null)
            TURN_QUIET_TIMEOUT_MS else TURN_START_TIMEOUT_MS
        return at - lastHeardAt >= limit
    }

    /** Replies asked to play, by utterance id, with their turn's timing, until the first audio (T-214). */
    private val awaitingAudio = linkedMapOf<String, TurnTiming>()

    /** Turns sent and not yet completed, by client turn id. */
    private val sentTurns = linkedMapOf<String, SentTurn>()

    // A timeout ends speech and delivery work. Only IDs remain to settle the notice
    // if a final message and its successful finish straddle that deadline.
    private data class LateMessage(val id: String, val seq: Long?)
    private data class TimedOut(val botId: String, val run: String?, val messageAtTimeout: LateMessage?)
    private val timedOut = mutableMapOf<String, TimedOut>()

    private fun CompleteReply.finalId(): LateMessage? = latest?.takeIf {
        !ambiguous && it.complete && it.messageId.isNotBlank() && it.text.isNotBlank()
    }?.let { LateMessage(it.messageId, it.seq) }

    // A provisional finish can close an ordinary Direct reply. It cannot verify a hand-off or an effect.
    private fun directReplyOutcome(outcome: String) = outcome == "success" || outcome == "provisional"

    private fun lateReply(run: RunEvent.TurnCompleted): List<CallAction> {
        val id = run.turnId ?: return emptyList()
        val key = run.botId to id
        val client = runOwners[key] ?: return emptyList()
        val prior = timedOut[client] ?: return emptyList()
        if (prior.botId != run.botId || (prior.run != null && prior.run != id)) return emptyList()
        timedOut.remove(client)
        if (key !in startedRuns || !directReplyOutcome(run.outcome) || runEnds[key]?.disputed != false ||
            run.botId to client in disputedClients || directRun(run.botId, client) != id) return emptyList()
        val later = earlyMessages[key]
        val message = (if (later == null) prior.messageAtTimeout else later.finalId()) ?: return emptyList()
        if (run.botId to message.id in withdrawn || (prior.messageAtTimeout != null && message != prior.messageAtTimeout) ||
            (run.verifiedResultSeq != null && run.verifiedResultSeq != message.seq) ||
            (run.seq != null && message.seq != null && run.seq <= message.seq)) return emptyList()
        // A reply is evidence of a response, never proof of the requested effect.
        deferredNotices.removeAll { it.warningFor == client }
        if (unansweredTurn == client) unanswered = null
        return listOf(CallAction.LateDirectReply(client))
    }

    /** A backend turn belongs to one bot. Only its own messages and completion can answer it. */
    private fun clientFor(botId: String, turnId: String): String? =
        sentTurns.entries.firstOrNull { it.value.bot.id == botId && it.value.backendId == turnId }?.key

    private val awaitingReply: Boolean get() = sentTurns.values.any { !it.warned }

    // The adapter can flush an older open message after finalizing a newer one.
    // Only replacements of the same ID have a defined order (contract v0).
    private class CompleteReply(message: RunEvent.BotMessage, previous: CompleteReply? = null) {
        var latest: RunEvent.BotMessage? = message
            private set
        var ambiguous: Boolean = previous?.conflictsWith(message) == true
            private set

        private fun conflictsWith(next: RunEvent.BotMessage): Boolean {
            val prior = latest ?: return ambiguous
            return ambiguous || prior.messageId != next.messageId || prior.disputedBy(next) ||
                (prior.seq != null && next.seq != null && next.seq < prior.seq)
        }

        // A finish fixes the reply for ordinary playback. A conflicting draft
        // prevents quoting it as an outcome, even when it reuses the same ID.
        fun checkLateDraft(next: RunEvent.BotMessage) {
            val prior = latest ?: return
            if (prior.messageId != next.messageId || prior.text != next.text.trim()) ambiguous = true
        }

        // Keep the empty slot and any dispute, never the withdrawn words. A new
        // reply can fill the slot before the finish, but not after it.
        fun withdraw(deletion: RunEvent.MessageDeleted, disputed: Boolean) {
            val reply = latest ?: return
            if (reply.botId != deletion.botId || reply.messageId != deletion.messageId) return
            latest = null
            if (disputed) ambiguous = true
        }
    }

    private val replies = mutableMapOf<String, CompleteReply>()
    // Keep only identities for the call. A stale replay must not restore withdrawn words.
    private val withdrawn = mutableSetOf<Pair<String, String>>()

    /** Complete messages for backend turns not (yet) known to be this call's: the stream may carry
     *  a turn's message before its TurnStarted. Keep it across a clientless finish while
     *  a request can still claim it, including while a correction is being decided. */
    private val earlyMessages = mutableMapOf<Pair<String, String>, CompleteReply>()

    // A rival start can make an unfinished Direct request look bound even
    // after the judge has rejected its correction. Keep the early reply until
    // the request resolves, then discard any unclaimed finished replies.
    private fun discardUnclaimedReplies(botId: String) {
        val canClaim = sentTurns.values.any {
            it.bot.id == botId && !it.parked && (!it.handOff || it.backendId == null)
        }
        if (canClaim || corrections.waiting(botId) != null) return
        earlyMessages.keys.removeAll { it.first == botId && it in runEnds }
    }

    // Starts and explicit finishes both identify a run. A disputed or unidentified
    // owner stays unknown for this bot's epoch, even on replay.
    private val runOwners = mutableMapOf<Pair<String, String>, String?>()
    // Losing a disputed run can leave a single stop target again. It cannot
    // prove that the other run did no work. Client IDs last for the call,
    // so a restart cannot make the saved words safe to reuse either.
    private val disputedClients = mutableSetOf<Pair<String, String>>()

    // Keep the overlap through NoAnswer. A run known before the second
    // send separates the jobs only while its ownership remains intact.
    private class Overlap(val earlier: String, val later: String, val priorRun: String?, val reset: Boolean = false) {
        fun peer(client: String) = when (client) {
            earlier -> later
            later -> earlier
            else -> null
        }
    }

    private val overlaps = mutableMapOf<String, MutableList<Overlap>>()

    private fun trackOverlap(botId: String, client: String) {
        // Reset releases the caller, not the run identity. Even after
        // NoAnswer either job's start could be attributed to the other.
        for (stop in corrections.awaitingStart(botId)) {
            if (stop.released) overlaps.getOrPut(botId) { mutableListOf() }.add(
                Overlap(stop.target, client, null, reset = true)
            )
        }
        for ((other, turn) in sentTurns) {
            if (turn.bot.id != botId || turn.handOff || turn.parked || corrections.of(other)?.released == true) continue
            overlaps.getOrPut(botId) { mutableListOf() }.add(Overlap(other, client, turn.backendId))
        }
    }

    private val startedRuns = mutableSetOf<Pair<String, String>>()
    private val addressedEnds = mutableSetOf<Pair<String, String>>()

    private fun recordOwner(key: Pair<String, String>, client: String?): Boolean {
        // The stop route addresses a run, not a client. A second run for
        // that client makes even an already-finished response ambiguous.
        if (client != null && cards.rivalRun(key.first, client, key.second)) disputeStop(client)
        if (key !in runOwners) {
            runOwners[key] = client
            cards.disputeOwners(key.first, key.second, client, ::disputeStop)
        }
        if (runOwners[key] == client) return true
        disputeRun(key, client)
        return false
    }

    private fun disputeStop(target: String) {
        corrections.of(target)?.disputeTarget()
        if (proposal?.target == target) proposal = null
    }

    private fun disputeRun(key: Pair<String, String>, claimant: String? = null) {
        runOwners[key]?.let { disputedClients.add(key.first to it) }
        if (claimant != null) disputedClients.add(key.first to claimant)
        runOwners[key] = null
        cards.excludeRun(key.first, key.second)
        runEnds[key]?.dispute()
        cards.disputeOwners(key.first, key.second, null, ::disputeStop)
        // Retire the binding immediately. A clientless message or finish can
        // arrive before the surviving start, even after a rejected correction.
        val client = clientFor(key.first, key.second) ?: return
        val turn = sentTurns.getValue(client)
        if (!turn.handOff && corrections.of(client) == null) {
            // An end for someone else's run cannot settle this request. Keep
            // listening for its own start, even if a silent end was queued.
            turn.unpark(client)
            turn.awaitingOwner = true
            turn.retireDisputedStart(client)
        }
    }

    private fun SentTurn.unpark(client: String) {
        if (!parked) return
        readyReplies.remove(client)
        parked = false
        completion = null
        missingResult = null
    }

    // A valid successor can arrive before the judge admits a correction. Only
    // replace an unfinished Direct binding, never an end or a stop already sent.
    private fun SentTurn.retireDisputedStart(client: String) {
        val id = backendId ?: return
        if (handOff || completion != null || corrections.of(client) != null || runOwners[bot.id to id] == client) return
        backendId = null
        replies.remove(client)
    }

    // Resolve ownership before testing liveness. An end does not disqualify its
    // run in favour of some other start. The epoch's ownership record survives
    // NoAnswer without retaining the request or its reply for the stop.
    private fun uniqueRun(botId: String, client: String) =
        runOwners.entries.singleOrNull { it.key.first == botId && it.value == client }?.key?.second

    private fun directRun(botId: String, client: String): String? {
        val id = uniqueRun(botId, client) ?: return null
        for (overlap in overlaps[botId].orEmpty()) {
            val peer = overlap.peer(client) ?: continue
            val prior = overlap.priorRun
            if (prior != null && uniqueRun(botId, overlap.earlier) == prior) continue
            // The old start may never arrive. An independently addressed
            // finish agreeing with the fresh start can release its own reply.
            val key = botId to id
            if (overlap.reset && client == overlap.later && key in startedRuns && key in addressedEnds) continue
            // An end or message on a disputed run cannot identify the peer.
            // Both requests need their own undisputed run, even after timeout.
            if (uniqueRun(botId, peer) == null) return null
            if (awaitingAdmission(peer) && (botId to id) !in startedRuns) return null
        }
        return id
    }

    private fun bindDirectRun(client: String, id: String?) {
        val turn = sentTurns[client] ?: return
        if (turn.backendId == id) return
        // Dropping the binding can lose a draft. A later draft cannot then
        // establish agreement, even when we recover the same run's finish.
        if (turn.backendId != null) {
            turn.evidence = Evidence.Incomplete
            corrections.of(client)?.canQuote = false
        }
        replies.remove(client)
        turn.backendId = id
        if (id != null) earlyMessages.remove(turn.bot.id to id)?.let { replies[client] = it }
    }

    // A finish can identify a request without a start. Only a start can create
    // an ownership record that has no end and can therefore receive a stop.
    private fun stopOrReport(correction: Corrections.Pending, id: String): List<CallAction> {
        val end = runEnds[correction.bot.id to id]
        correction.turnId = id
        if (end != null) return reportCompletion(correction, end, replies[correction.target])
        return listOf(CallAction.StopBotTurn(correction.bot, id))
    }

    // A competing owner can resolve the ambiguity after admission, without
    // replay of the surviving run. Recheck only stops with no target yet.
    private fun resolveOwners(event: CallEvent.Run): List<CallAction> {
        val run = event.event
        if (run !is RunEvent.TurnStarted && run !is RunEvent.TurnCompleted) return emptyList()
        val stops = corrections.awaitingStart(run.botId).flatMap { correction ->
            val client = correction.target
            val id = directRun(run.botId, client) ?: return@flatMap emptyList<CallAction>()
            bindDirectRun(client, id)
            cards.replaced(event.at, run.botId, client, id) + stopOrReport(correction, id)
        }
        return stops + resolveReplies(event.at, run.botId)
    }

    // A rejected correction never becomes a stop. Give the surviving end
    // back to normal reply handling, which waits for any outstanding verdict.
    private fun resolveReplies(at: Long, botId: String): List<CallAction> {
        val waiting = sentTurns.filter { (client, turn) ->
            turn.bot.id == botId && turn.awaitingOwner && corrections.of(client) == null
        }
        return waiting.flatMap { (client, turn) ->
            val id = directRun(botId, client) ?: return@flatMap emptyList<CallAction>()
            // Restore the binding even if the judge's verdict beat the finish.
            // The next message or finish may carry only the backend run ID.
            bindDirectRun(client, id)
            turn.awaitingOwner = false
            val end = runEnds[botId to id] ?: return@flatMap emptyList<CallAction>()
            turn.completion = end
            completeReply(at, client, turn, end.outcome)
        }
    }

    // A finish may arrive before either its start or its client is known.
    // Keep only finish metadata, never the caller's words, through this bot's epoch.
    private val finishes = mutableMapOf<Pair<String, Long>, RunEvent.TurnCompleted>()
    private val runEnds = mutableMapOf<Pair<String, String>, Corrections.End>()

    // Keep the message identity until Direct playback ends, including after transfer.
    private class DirectReport(val action: CallAction.Speak, val result: LostResult)
    private var playingReport: DirectReport? = null
    private var playingJob: Pair<String, SentTurn>? = null
    private var playingWarning: JobKey? = null
    // A request to synthesize is not audio. Only a matching first frame can leave an echo.
    private var directAudioStarted = false
    private var lastReplyEnd: Long? = null
    private fun replyTail(at: Long) = lastReplyEnd?.takeIf { at - it in 0..ECHO_TAIL_MS }

    private var playing: String? = null
        set(value) {
            if (directAudioStarted) lastReplyEnd = now
            directAudioStarted = false
            playingJob = null
            // Keep a warning's job only for speech that overlapped it, even if
            // recognition finishes after a cut. Its repeat guard is independent.
            playingWarning?.let { readDuringTurn[it] = now }
            playingWarning = null
            cards.cancelPreparation()
            playingReport?.action?.deferReport()
            playingReport = null
            field = value
        }

    /** Live turns awaiting playback, oldest first. A [relay] is a local reading with no [timing].
     *  [handedOff] prevents another send, including while a job waits for its bot. */
    private class LiveTurn(
        val id: String,
        val bot: CallBot,
        val text: String,
        val sentAt: Long,
        val timing: TurnTiming?,
        val spokenFrom: Long = sentAt,
        val line: TranscriptLine? = null,
        val route: LiveTurnRoute = LiveTurnRoute(),
        var mayTransfer: Boolean = true,
        var heard: Boolean = false,
        val relay: Relay? = null,
        var handedOff: Boolean = false,
        /** A closed question or revoked report can no longer transfer to Direct. */
        var retired: Boolean = false,
        /** History uses this turn's admission and the decision on its whole line, never a clause after consent. */
        val admitted: Boolean = false,
        var decision: AskVerdict? = null,
    )

    /** A hand-off's result, failure or warning. A warning never becomes a failure at fallback. */
    private class Relay(val reply: RunEvent.BotMessage?, val warning: JobKey?, val pending: PendingLiveResult)

    private val liveTurns = ArrayDeque<LiveTurn>()
    private var liveCount = 0
    private var liveReadTools = emptySet<String>()

    /** A line the rules were unsure of ([line]), whose question the phone reads for [replyTo]. Burooj's
     *  next turn answers it only once that reply [asked] it (T-226; PR #45 rounds 2 and 4). */
    private class Question(val line: LiveTurn, val replyTo: String, val namedPrompt: String? = null) {
        var asked = false
        var finishedAt: Long? = null

        fun retire() {
            line.retired = true
            asked = false
        }

        // Recognition can omit the comma. Only the exact name and answer are local
        // to this offer. Do not loosen addressing for any other hands-free speech.
        fun namedAnswer(text: String, bots: List<CallBot>): Boolean {
            if (namedPrompt == null || bots.singleOrNull { it.name.equals(line.bot.name, true) }?.id != line.bot.id)
                return false
            return Regex("""${Regex.escape(line.bot.name)},?\s+(yes|no)[.!]?""", RegexOption.IGNORE_CASE)
                .matches(text.trim())
        }
    }

    private var question: Question? = null
    private var interruptedQuestion: Pair<Long, String>? = null

    /** Hand-offs waiting for their bot's run before them to end: the gateway's `busy_input_mode: interrupt` would cut
     *  that run short for a new voice turn (PR #45 round 3, N3). Started in order, one at a time per bot. */
    private val queuedHandOffs = ArrayDeque<CallAction.StartHandOff>()
    private var handOffCount = 0
    // A restart or a success without words releases the queue, but repeating the same job is still unsafe.
    private val unconfirmedJobs = mutableSetOf<JobKey>()
    // A completed job frees its bot, but not its own retry key. Keep it through
    // fallback. A cut, failed or withdrawn reading may leave the caller unaware.
    private val unreadJobs = mutableMapOf<String, JobKey>()
    private var startedReading: String? = null
    // Recognition and the interruption or address verdict can outlast a reading.
    // Only a request begun after the reading can deliberately repeat that job.
    private val readDuringTurn = mutableMapOf<JobKey, Long>()

    /** The live voice's audio is playing. */
    private var liveSpeaking = false
        set(value) {
            if (field && !value) lastReplyEnd = now
            field = value
        }

    /** When the live voice last finished a reply: a turn queued behind it waits from here, not from when it was sent. */
    private var liveQuietSince = 0L

    /** The provider refused: the call moves to direct mode at the next gap between turns. */
    private var liveLost = false
    private var leftLiveAt: Long? = null

    /** A reply of either kind is being heard: the bot's, or the live voice's. */
    private val speaking: Boolean get() = playing != null || liveSpeaking

    private var unanswered: CallBot? = null
    // The last Direct request owns the header even after its reply leaves sentTurns.
    private var latestDirectTurn: String? = null
    /** The turn whose missing answer [unanswered] shows: a take-back of it clears the chip too (T-298). */
    private var unansweredTurn: String? = null

    /** When something last passed between Burooj and a bot: the call's start, a turn sent, a reply
     *  begun or ended, a turn given up on. The idle end counts from here (T-220). */
    private var lastActiveAt = 0L

    /** When a phone call took the call's audio, while it still has it: nobody can speak to a bot meanwhile, so the idle
     *  end doesn't count that time (PR #8, round 3). */
    private var heldSince: Long? = null

    // Talk-on's own clock for its ceiling: the press, moved later by any phone hold since. Not [windowOpenedAt], which
    // also decides which speech belongs to the turn (#27 round 3).
    private var talkOnFrom = 0L

    /** Whether the microphone is on: Burooj's gate is open. A hands-free call's gate stays open
     *  while a reply is awaited or plays, when [status] says something else. */
    val micOpen: Boolean get() = active && gateOpen

    /** A card can start before a delayed interruption admits a Live question. Wait for its speaker. */
    val livePlaybackAllowed: Boolean get() = active && mode == CallMode.Live && playing == null && !talking() &&
        !(settings.handsFree && handsFree.inProgress)

    val status: CallStatus
        get() = when {
            !active -> CallStatus()
            // Hands-free the gate stays open, so listening is what's left when nothing else is on.
            settings.handsFree && gateOpen -> when {
                speaking -> CallStatus(speaking = true)
                awaitingReply || verdicts.holding || liveTurns.isNotEmpty() -> CallStatus(asking = true)
                // Until Burooj speaks again ([CallEvent.SpeechStarted]).
                unanswered != null -> CallStatus(unanswered = unanswered)
                gate?.open == false -> CallStatus(gateClosed = true)
                else -> CallStatus(talking = true)
            }
            gateOpen -> CallStatus(talking = true)
            windowOpenedAt != null -> CallStatus(recognising = true)
            speaking -> CallStatus(speaking = true)
            awaitingReply || verdicts.holding || liveTurns.isNotEmpty() -> CallStatus(asking = true)
            else -> CallStatus(unanswered = unanswered)
        }

    /** The wait Burooj hears, added to timings and marks from what goes in and comes out (T-310). */
    private val waits = WaitClock()

    // Corrections already suspend their own cards. A different bot keeps its eligible answers.
    private val placementPending: Boolean get() =
        verdicts.all.any { it.sent == null && it.correctionBotId == null } || asides.holding
    private var cardBlockedThrough = Long.MIN_VALUE

    // T-362: hold only the placed metadata while the spotter can still time this stretch.
    // A continuation can still identify the shortcut as an example. End commits only an unambiguous mark before teardown.
    private var pendingMark: CallAction.MarkFeltOff? = null
    private var markDeadline = Long.MIN_VALUE
    private var unclearMark = false
    private var resolvedThrough = Long.MIN_VALUE
    private fun continuing() = speechStarts.any { it > resolvedThrough && it in (markDeadline - FeltOff.SPOT_LAG_MS) until markDeadline }

    fun handle(event: CallEvent): List<CallAction> {
        deliveryWindowOpen = false
        if (ended) return emptyList()
        if (!active && event !is CallEvent.CallStarted) return emptyList()
        if (event is CallEvent.Tick) event.locked?.let { cards.lockedNow = it }
        if (event is CallEvent.SpeechSegment) lastSegmentEnd = maxOf(lastSegmentEnd, event.endedAt)
        now = event.at
        expireProposal(event)
        // Remember the overlap before a verdict or card close. Recognition can finish after either.
        if (mode == CallMode.Direct && guarded && placementPending && bot?.let { cards.hasOpenCard(it.id) } == true)
            cardBlockedThrough = maxOf(cardBlockedThrough, event.at)
        val prior = pendingMark
        val next = (event as? CallEvent.SpeechSegment)?.takeIf { prior != null && heldSince == null &&
            it.startedAt in (markDeadline - FeltOff.SPOT_LAG_MS) until markDeadline }
        // A rejected stretch resolves a start but cannot decide what the caller meant.
        val ambiguous = next != null && next.ownVoice != OwnVoice.SomeoneElse && FeltOff.ambiguous(next.transcript)
        val ignored = next != null && !ambiguous && (next.ownVoice == OwnVoice.SomeoneElse ||
            next.ownVoice == OwnVoice.Unjudged || next.transcript.isBlank())
        if (next != null && ignored) resolvedThrough = next.endedAt
        val waiting = prior != null && continuing()
        val flush = prior != null && (event.at > markDeadline && !waiting ||
            event is CallEvent.SpeechSegment && !ignored || event is CallEvent.EndRequested)
        val prefix = lastStretch?.takeIf { ambiguous && next?.ownVoice == OwnVoice.Burooj && gate != null &&
            it.startedAt == markedStretch && it.ownVoice == OwnVoice.Burooj && FeltOff.strip(it.transcript) == ("" to true) }
        if (flush) {
            pendingMark = null
            if (lastStretch?.startedAt == markedStretch) lastStretch = null
        }
        if (ambiguous) {
            unclearMark = true
            quotedThrough = maxOf(quotedThrough, markDeadline)
        }
        // Only verified dictation can regain the shortcut. Attachment eligibility is a separate decision.
        val attributed = next != null && FeltOff.attribution(next.transcript)
        if (event is CallEvent.SpeechSegment || event is CallEvent.PhoneHold || event is CallEvent.TalkReleased) {
            val phrase = possibleExample
            possibleExample = prefix?.transcript?.takeUnless { attributed }
            val last = lastStretch
            if (phrase != null && last?.ownVoice == OwnVoice.Burooj && heldSince == null &&
                event is CallEvent.SpeechSegment && event.ownVoice == OwnVoice.Burooj &&
                event.startedAt - last.endedAt in 0..FeltOff.SPLIT_GAP_MS && FeltOff.attribution("${last.transcript} ${event.transcript}"))
                handsFree.editLast { if (it == last.transcript.trim()) "$phrase $it" else it }
        }
        val input = if (attributed && prefix != null && event is CallEvent.SpeechSegment)
            event.copy(transcript = "${prefix.transcript} ${event.transcript}") else event
        val words = settleWords(event)
        val before = turnCount
        val batch = rules(input)
        val ready = if (turnCount == before) batch else batch.filterNot {
            it is CallAction.SendVoiceTurn && it.clientTurnId !in outgoing
        }
        for (action in ready) if (action is CallAction.SendVoiceTurn) latestDirectTurn = action.clientTurnId
        outgoing.clear()
        val actions = words + waits.saw(event, ready)
        if (readDuringTurn.isNotEmpty() && !bargeIn.active && !handsFree.inProgress && !talking() &&
            !placementPending && question == null) readDuringTurn.clear()
        if (flush) return listOfNotNull(prior.takeUnless { ambiguous || waiting && event is CallEvent.EndRequested }) + deferMark(event, actions)
        // Mark first so a switch invalidates its words target even if its spotter timer was pending.
        if (pendingMark != null && (ended || actions.any { it is CallAction.SwitchMode || it is CallAction.SwitchBot })) {
            pendingMark = null
            return listOfNotNull(prior.takeUnless { waiting }) + actions
        }
        return deferMark(event, actions)
    }

    private fun canIncludeWords() = !unclearMark && listening && heldSince == null && !offline && gate?.open == true &&
        !asides.holding && verdicts.all.isEmpty()

    // A continuation such as "only if I confirm" can start before its transcript arrives.
    // Hold only a timestamp and Live turn id. A refusal consumes the original target.
    private fun settleWords(event: CallEvent): List<CallAction> {
        if (event is CallEvent.TurnModelVerdict) {
            if (event.complete) completeAt = event.pausedAt else {
                // The next verdict can arrive before its transcript. Keep the preceding pause too.
                if (incompleteEnds.size == 16) incompleteEnds.removeFirst()
                incompleteEnds.addLast(event.pausedAt)
            }
        }
        if (event is CallEvent.Connectivity || event is CallEvent.PhoneHold || event is CallEvent.TalkReleased)
            consentAfter = maxOf(consentAfter, event.at)
        val request = pendingWords ?: return emptyList()
        val due = event is CallEvent.Tick && event.at > request.endedAt + FeltOff.SPLIT_GAP_MS
        val cancel = event is CallEvent.SpeechStarted || event is CallEvent.SpeechSegment ||
            event is CallEvent.KeywordHit || event is CallEvent.TalkReleased || event is CallEvent.PhoneHold ||
            event is CallEvent.EndRequested || event is CallEvent.Connectivity && !event.online ||
            request.endedAt in incompleteEnds || !canIncludeWords()
        if (!cancel && !due) return emptyList()
        pendingWords = null
        val finished = settings.endOfTurn == EndOfTurnMethod.Pause || completeAt == request.endedAt
        return listOf(CallAction.IncludeFeedbackWords(!cancel && finished, request.liveTurnId, request.startedAt))
    }

    private fun deferMark(event: CallEvent, actions: List<CallAction>): List<CallAction> {
        val mark = actions.singleOrNull { it is CallAction.MarkFeltOff } as? CallAction.MarkFeltOff ?: return actions
        if (ended || event.at > markDeadline && !continuing()) return actions
        pendingMark = mark
        return if (event.at > markDeadline) actions - mark else actions - mark + CallAction.ScheduleTick(markDeadline + 1)
    }

    private fun rules(event: CallEvent): List<CallAction> {
        // The first-frame clock resumes when the local player or the caller releases the floor.
        // Include the event that releases it, even if that event also checks the timeout.
        if (mode == CallMode.Live && (playing != null || (settings.handsFree && handsFree.inProgress)))
            liveQuietSince = event.at
        val actions = when (event) {
            is CallEvent.CallStarted -> start(event)
            is CallEvent.TalkPressed -> talkPressed(event)
            is CallEvent.TalkReleased -> talkReleased(event)
            is CallEvent.SpeechSegment -> segment(event)
            is CallEvent.EndOfTurn -> endOfTurn(event.at)
            is CallEvent.Run -> run(event) + resolveOwners(event) + cards.recheckOwner(event.at, event.event.botId)
            is CallEvent.Playback -> playback(event)
            is CallEvent.EndRequested -> end(event.at, EndReason.Burooj)
            is CallEvent.PhoneHold -> phoneHold(event)
            is CallEvent.PhoneLocked -> {
                cards.lockedNow = event.locked
                emptyList()
            }
            is CallEvent.Connectivity -> connectivity(event)
            is CallEvent.Credit -> credit(event)
            is CallEvent.SpeechStarted -> {
                // Match the voice front's bounded backlog. A later start must not hide a pending attribution.
                if (speechStarts.size == 16) speechStarts.removeFirst()
                speechStarts.addLast(event.at)
                if (listening) {
                    // Burooj talks again: the last turn's missing answer is old news (push-to-talk clears it at the press).
                    // With the own-voice gate, only once the stretch proves to be his ([segment]).
                    // Neither a direct reply nor the live voice is playing (PR #45 merge of #36: `speaking` counts both).
                    if (!speaking && gate == null) unanswered = null
                    // Over a direct reply: duck it, or cut it (T-217), before the turn rules see the stretch. Not over the
                    // live voice: it plays through its own player, which the duck and the cut don't reach (noted on T-217).
                    val over = speechOverReply(event.at)
                    // A reply is audible, direct or live: a stretch that starts now may be its own voice coming back.
                    over + apply(event.at, handsFree.speechStarted(event.at, replyPlaying = speaking, reply = playing.takeIf { mode == CallMode.Direct && gate != null }))
                } else emptyList()
            }
            is CallEvent.TurnModelVerdict -> if (listening) apply(event.at, handsFree.verdict(event)) else emptyList()
            is CallEvent.KeywordHit -> when {
                // Heard in a stretch that wasn't Burooj's (T-216): someone else's command or marker,
                // whether it comes before that stretch's segment or after it.
                gate?.othersHit(event.at, speechStartedAt) == true -> emptyList()
                event.keyword == Keyword.ThatFeltOff -> spottedFeltOff(event.at)
                // A lagging hit has no speaker verdict. Do not let it release or hold older words.
                // A real follow-up still gets its transcript and voice check, and Talk still works.
                listening -> apply(event.at, handsFree.keyword(event.at, event.keyword,
                    replyPlaying = speaking, cueSince = cueWindowStart(event.at), replyEndedAt = replyTail(event.at)))
                else -> emptyList()
            }
            // T-211's timeouts, and in a hands-free call the pause that may have run out.
            is CallEvent.Tick -> {
                gateQuiet(event.at)
                // Turns that are due to end or be sent go first, so they count as activity; only then is the call
                // asked whether ten minutes have passed with nothing happening (T-220). Once one of them has ended the
                // call ("bye"), nothing more is due: no turn goes unanswered after the end (CodeRabbit, PR #8).
                val due = tick(event.at).let {
                    if (ended) return@let it
                    // A delayed tick can expire both a farewell and a spoken approval.
                    // Once the farewell ends the call, no card may use that same tick.
                    val judged = it + judgeTimedOut(event.at)
                    if (ended) return@let judged
                    val actions = judged + liveTimedOut(event.at) + cards.tick(event.at) + duckWatchdog(event.at)
                    val settled = corrections.expiredFinishes(event.at).flatMap { finishCorrection(it, Corrections.finished(null)) }
                    stopsUnanswered(event.at)
                    actions + settled + nextReply(event.at)
                }.let { if (!ended && listening) it + apply(event.at, handsFree.tick(event.at)) else it }
                due + if (ended) emptyList() else idleEnd(event.at)
            }
            is CallEvent.SettingsChanged -> settingsChanged(event)
            is CallEvent.CueSounding -> cueSounding(event)
            is CallEvent.Roster -> {
                if (roster != event.bots) handsFree.breakCorrection(event.at)
                knownRoster = event.bots
                // Refresh the active name for future addresses only. Earlier offers
                // and queued work retain their original recipient for the checks below.
                event.bots.singleOrNull { it.id == bot?.id }?.let { bot = it }
                question?.let { if (!availableForLive(it.line.bot)) it.retire() }
                // An accepted job can still be waiting on the phone. Rejoining
                // must not revive it. Keep tracking the job that actually went out.
                val removed = queuedHandOffs.filterNot { availableForLive(it.bot) }
                queuedHandOffs.removeAll(removed.toSet())
                val unsent = event.unsentHandOffIds.mapNotNull { id ->
                    val turn = sentTurns[id] ?: return@mapNotNull null
                    if (turn.handOff && !availableForLive(turn.bot)) forget(id) else null
                }
                for (target in (removed.map { it.bot } + unsent).distinct()) {
                    lostResults.addLast(LostResult(target,
                        "I didn't send the work waiting for ${target.name}. I couldn't identify one bot.", event.at))
                }
                emptyList()
            }
            is CallEvent.JudgeAnswered -> judgeAnswered(event)
            is CallEvent.TurnStopped ->
                corrections.byTurn(event.botId, event.turnId)?.takeUnless { it.answered }?.let { resolve(it, event.outcome, event.at) }.orEmpty()
            is CallEvent.LiveVoice -> liveVoice(event)
        }
        if (!bargeIn.active && !decidingSpeech(event.at)) answeredDuringSpeech.clear()
        // Recheck ownership until transport admission. The worker only
        // touches the permit, never the engine's mutable run records.
        queuedChanges.entries.removeAll { (client, change) ->
            if (!ended && client in sentTurns && change.canReuse()) false else {
                change.permit?.revoke()
                true
            }
        }
        // Both stream evidence and local events such as a phone hold can
        // invalidate the instructions in a reading that hasn't started yet.
        val withdrawn = if (!ended && cards.withdrawStaleReading()) {
            playing = null
            listOf(CallAction.StopPlayback())
        } else emptyList()
        // A phone resume, a verdict or the end of speech can release a hand-off between ticks.
        // Drain after processing the event so a deletion or new run evidence takes effect first.
        val waiting = handOffCount > 0 && (readyReplies.isNotEmpty() || lostResults.isNotEmpty())
        val released = if (!ended && waiting && !holdHandOff()) nextReply(event.at) else emptyList()
        val result = actions + withdrawn + released + whenQuiet(event.at)
        if (ended) return result
        // A finished turn can renew either hold, even before a waiting card
        // has a line to read. One tick wakes both if their deadlines match.
        val reply = replyHold.nextWake(event.at, turnUnderWaySince())
        val card = cards.nextStopWake(event.at)
        if (reply == null && card == null) return result
        return result + listOfNotNull(reply, card).distinct().map { CallAction.ScheduleTick(it) }
    }

    /**
     * Once the call is quiet (nothing playing, Burooj not mid-turn), the cards say their next line (T-218): a card is
     * never read over his turn or over another line, the live voice's included, and a confirmation never cuts the next
     * card's reading. A live reply owed but not yet begun counts as speaking: its audio would start over the card
     * (T-339). The first-audio deadlines in [liveTimedOut] bound that wait, except while another app has the audio.
     */
    private fun whenQuiet(at: Long): List<CallAction> {
        if (!active || ended || heldSince != null || speaking || liveTurns.any { !it.heard }) return emptyList()
        // A turn waiting for its addressee can still start a Live reply over the card.
        if (mode == CallMode.Live && verdicts.holding) return emptyList()
        if (settings.handsFree) {
            if (handsFree.inProgress) return emptyList()
            if (handsFree.pending().isEmpty()) turnFrom = null
        } else if (gateOpen || windowOpenedAt != null) return emptyList()
        // A stale answer can start before the addressing verdict and finish after it.
        // Keep its card suspended until that speech has also passed through sendTurn.
        val resumed = cards.resumeSettled(at) { id ->
            verdicts.all.any { it.correctionBotId == id } || asides.holdingCorrection(id)
        }
        val prompts = resumed + cards.quiet(at)
        if (!settings.cues || prompts.isNotEmpty() || cards.activePrompt || offline ||
            waitingForSpeech(at) || replyHold.holds(at) || replyHold.during(at, turnUnderWaySince()))
            return prompts
        deliveryWindowOpen = true
        if (deferredNotices.isEmpty()) return prompts
        val notices = deferredNotices.toList()
        deferredNotices.clear()
        return notices
    }

    /** A cue that sounded (or sounds now): what it said, and when it started and stopped. */
    private class SoundedCue(val phrase: String, val startedAt: Long, var endedAt: Long? = null) {
        /** Until it stopped, or [CUE_MAX_MS] if the stop was never reported, and a moment more for what the recogniser hears late. */
        fun windowEnd() = (endedAt ?: (startedAt + CUE_MAX_MS)) + ECHO_TAIL_MS

        fun covers(at: Long) = at >= startedAt && at <= windowEnd()
    }

    private val soundedCues = ArrayDeque<SoundedCue>()
    // A tone may cause a blank noise detection. It has no words, and cannot evict or
    // change the interpretation of a spoken cue still waiting for recognition.
    private val soundedTones = ArrayDeque<SoundedCue>()

    private fun cueSounding(event: CallEvent.CueSounding): List<CallAction> {
        val recent = if (event.tone) soundedTones else soundedCues
        if (event.sounding) {
            // The player stamps this before starting the track. A request may sit in
            // its queue while the caller finishes speaking, or never play at all.
            recent += SoundedCue(event.phrase, event.at)
            while (recent.size > RECENT_CUES) recent.removeFirst()
        } else {
            // The cue whose stop this is, not the first left open: an older cue's lost stop report must not close it.
            (recent.firstOrNull { it.endedAt == null && it.phrase == event.phrase } ?: recent.firstOrNull { it.endedAt == null })
                ?.endedAt = event.at
        }
        return emptyList()
    }

    /** When the cue sounding at [at] (or just over) started; null if none. */
    private fun cueWindowStart(at: Long): Long? = soundedCues.lastOrNull { it.covers(at) }?.startedAt

    /** A spoken cue can account for words only if it had already started at speech onset. */
    private fun withoutCueWords(event: CallEvent.SpeechSegment): String {
        val cues = soundedCues.filter { it.phrase.isNotBlank() && it.covers(event.startedAt) }
        val words = cues.fold(event.transcript) { text, cue -> CueEcho.strip(text, cue.phrase) }
        // Keep a possible network condition on a real request. Only a whole local
        // control can stand alone beside the cue, including during a reply.
        val signal = Cue.NoSignal.phrase()
        if (cues.any { it.phrase == signal }) {
            val control = CueEcho.strip(words, signal, keepCondition = false)
            if (HandsFreeTurns.phraseAlone(control) != null ||
                (handsFree.pending().isBlank() && Goodbye.isGoodbye(control, bot, roster))) return control
        }
        return words
    }

    /** A hands-free call whose microphone is on: its turns are [handsFree]'s to end. */
    private val listening: Boolean get() = settings.handsFree && gateOpen

    private fun start(event: CallEvent.CallStarted): List<CallAction> {
        if (active) return emptyList()
        active = true
        lastActiveAt = event.at
        bot = event.bot
        mode = event.mode
        liveReadTools = event.liveReadTools
        protectDirect = event.protectDirect && event.ownVoice && event.settings.handsFree
        settings = effective(event.settings)
        knownRoster = event.roster.takeIf { it.isNotEmpty() }
        handsFree.settings = settings
        if (event.ownVoice) ownVoice = OwnVoiceGate(settings.gateQuietMs).also { it.heard(event.at) }
        cards.startedLocked = event.startedLocked
        return if (settings.handsFree) openHandsFreeGate(event.at) else emptyList()
    }

    /** Hands-free: the gate stays open for the call (T-216 will narrow it to Burooj's own voice). */
    private fun openHandsFreeGate(at: Long): List<CallAction> {
        if (gateOpen) return emptyList()
        gateOpen = true
        // The gate's quiet clock runs only while the microphone is on, so the time it was off (a phone call's
        // hold, hands-free switched on mid-call) is not quiet: the conversation carries on from here (T-283).
        // This restarts the clock only; a gate the judge or the quiet closed stays closed until a name opens it.
        gate?.heard(at)
        windowOpenedAt = at
        windowClosedAt = null
        heard.clear()
        handsFree.reset()
        return listOf(CallAction.OpenGate)
    }

    private fun settingsChanged(event: CallEvent.SettingsChanged): List<CallAction> {
        val was = settings.handsFree
        val style = settings.bargeIn
        val updated = effective(event.settings)
        // Stop even a cue that has left the engine and is waiting in the audio player.
        val mute = if (settings.cues && !updated.cues) listOf(CallAction.StopCues) else emptyList()
        if (settings != updated) handsFree.breakCorrection(event.at)
        if (talking() && updated.handsFree) liveQuietSince = event.at
        settings = updated
        if (!settings.cues) deferredNotices.clear()
        handsFree.settings = settings
        ownVoice?.quietMs = settings.gateQuietMs
        // A stretch over a reply being decided under the old settings is dropped, and the reply's volume comes back
        // (PR #42 round 2): its verdict would otherwise wait for a segment that never comes, and claim a later line.
        val resumed = if (bargeIn.active && (!settings.handsFree || settings.bargeIn != style)) restore() else emptyList()
        return mute + resumed + when {
            // Replies held for push-to-talk's Talk are free to play now (Opus on #53, N2).
            settings.handsFree && !was -> openHandsFreeGate(event.at) + nextReply(event.at)
            !settings.handsFree && was && gateOpen -> {
                gateOpen = false
                windowOpenedAt = null
                handsFree.reset()
                listOf(CallAction.CloseGate)
            }
            else -> emptyList()
        }
    }

    private fun apply(at: Long, steps: List<HandsFreeTurns.Step>, interrupted: CallEvent.SpeechSegment? = null): List<CallAction> =
        steps.flatMap { if (ended) emptyList() else apply(at, it, interrupted) }

    private fun apply(at: Long, step: HandsFreeTurns.Step, interrupted: CallEvent.SpeechSegment? = null): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        if (step.pressedParts.isNotEmpty()) separatePress(at, step)?.let { return it }
        if (step.repeatRequest) {
            turnFrom = null
            if (lastStretch?.endedAt == step.speechEndedAt) lastStretch = null
            repeatStopUntil = at + AsideGuard.CLAIM_MS
            return repeatRecipient()
        }
        step.tickAt?.let { actions += CallAction.ScheduleTick(it) }
        step.turn?.let { actions += sendTurn(at, it, step.speechEndedAt, quiet = step.quiet, spokenFrom = turnFrom ?: interrupted?.startedAt,
            addressingText = step.addressingText ?: CorrectionRules.afterMarker(step.correctionMarker, it), correctionMarker = step.correctionMarker, joinedNegation = step.joinedNegation,
            saidAt = interrupted?.takeIf { segment -> segment.endedAt == step.speechEndedAt && segment.transcript == it }?.at ?: at) }
        return actions
    }

    // Wait for a qualifier already under way at a tap, but do not let a new address
    // claim the preceding request. Each request goes through ordinary admission.
    private fun separatePress(at: Long, step: HandsFreeTurns.Step): List<CallAction>? {
        val current = bot ?: return null
        val parts = step.pressedParts
        val bots = botsFor(current)
        val boundary = AddressingRules.pressBoundary(parts.map { it.address() }, bots)
        if (boundary == AddressingRules.PressBoundary.Continuation) return null
        val unclear = boundary == AddressingRules.PressBoundary.Unclear || step.joinedNegation || parts.any {
            it.prefix?.correctionMarker != null || AddressingRules.ambiguousName(it.address(), bots) ||
                AsideGuard.bareName(it.address(), bots) != null
        }
        if (unclear) return apply(at, HandsFreeTurns.Step(repeatRequest = true, speechEndedAt = step.speechEndedAt))
        return parts.flatMap { part ->
            if (ended) emptyList() else sendTurn(at, part.text, part.end, quiet = step.quiet,
                spokenFrom = part.start, addressingText = part.address())
        }
    }

    /** [cue] as an action, unless the cues switch is off. */
    private fun cue(cue: Cue, bot: CallBot? = null): List<CallAction> {
        if (!settings.cues) return emptyList()
        return listOf(CallAction.PlayCue(cue, bot))
    }

    /** The time of the event being handled. */
    private var now = 0L

    private fun connectivity(event: CallEvent.Connectivity): List<CallAction> {
        if (event.online) {
            offline = false
            return emptyList()
        }
        if (offline) return emptyList()
        offline = true
        return cue(Cue.NoSignal)
    }

    /** Live mode ran out of credit: carry on in direct mode, between turns (T-225). Coming back doesn't move a
     *  call back to live mode: the next call starts in it. */
    private fun credit(event: CallEvent.Credit): List<CallAction> =
        if (event.liveAvailable) emptyList() else liveLost(event.at)

    /** What the live voice did (T-225). */
    private fun liveVoice(event: CallEvent.LiveVoice): List<CallAction> {
        val at = event.at
        return when (val live = event.event) {
            is LiveVoiceEvent.Speaking -> if (live.started) {
                // Audio that trails the switch to direct mode is the closed session's: the call isn't speaking.
                if (mode != CallMode.Live) return emptyList()
                liveSpeaking = true
                // Even an answer to a quiet turn can ask a new question. Only this
                // reply's own completed prompt can arm a hand-off again.
                question?.asked = false
                cards.interveningReply()
                lastActiveAt = at
                // Its first audio answers the oldest turn not yet answered: that turn's time to first audio.
                val turn = liveTurns.firstOrNull { !it.heard } ?: return emptyList()
                turn.heard = true
                if (turn.relay != null) waits.readingStarted(turn.id, at)
                listOfNotNull(turn.timing?.let { CallAction.RecordTiming(it.copy(firstAudioAt = at)) })
            } else {
                liveSpeaking = false
                lastActiveAt = at
                liveQuietSince = at
                // The transcript may arrive during playback. Only the audible end arms consent.
                question?.takeIf { it.asked && it.finishedAt == null }?.finishedAt = at
                // The report keeps its slot. Once focus returns it is read from its start, here or in Direct.
                if (live.unread) liveTurns.firstOrNull()?.heard = false
                if (liveLost) return switchToDirectIfLost(at)
                if (liveTurns.firstOrNull()?.heard == true) releaseInterruptedTurn() else emptyList()
            }
            LiveVoiceEvent.InterruptedBeforeStart -> {
                if (mode != CallMode.Live) return emptyList()
                question?.asked = false
                cards.interveningReply()
                liveQuietSince = at
                releaseInterruptedTurn()
            }
            is LiveVoiceEvent.Said -> {
                if (mode != CallMode.Live || live.text.isBlank()) return emptyList()
                val next = liveTurns.firstOrNull()
                // A late callback for a cut reply must not consume the next caller's slot.
                if (live.turnId != null && live.turnId != next?.id) return emptyList()
                if (live.localQuestion != null && live.localQuestion !== next?.route) return emptyList()
                lastActiveAt = at
                // Even a verbatim provider transcript cannot discharge an unread result.
                val result = next?.relay?.takeIf { it.reply != null }?.pending
                val turn = if (result === live.localResult) liveTurns.removeFirstOrNull() else null
                val id = turn?.id?.takeIf { live.readyAt == null || live.turnId == it }
                val said = TranscriptLine(at, Speaker.Radio, live.text.trim(), id, live.readyAt)
                val shown = append(said)
                if (id != null && result != null && turn?.heard == true && !turn.retired) finishedReading(turn.id, at)
                // The reply that was to ask whether to pass a line on: his next yes answers it only if it did (round 4).
                // One that didn't leaves the question unasked, so a yes to it is told as not passed (round 5).
                if (turn?.relay != null) question?.asked = false
                question?.takeIf { id == it.replyTo }?.let { q ->
                    q.asked = heldSince == null && turn != null && turn.heard && !q.line.retired &&
                        live.localQuestion === turn.route && turn.route.question == live.text
                }
                // A local report has no caller line. The bot's result is already recorded under its name.
                val asked = turn?.takeIf { it.relay == null }?.callerLine()
                val lines = listOfNotNull(asked, said)
                val retry = turn != null && turn.heard && live.turnId == turn.id && turn.eligibleForHistory()
                listOf(shown, CallAction.KeepLiveExchange(turn?.id ?: "$callId-live-said-${++liveCount}", lines, retryEligible = retry))
            }
            is LiveVoiceEvent.Refused -> liveLost(at)
        }
    }

    /** Keep the caller's line but never arm a question or credit the next reply to this turn. */
    private fun releaseInterruptedTurn(): List<CallAction> {
        val cut = liveTurns.removeFirstOrNull() ?: return emptyList()
        if (cut.relay != null) return emptyList() // The result is already in the transcript.
        return listOf(cut.keepCaller())
    }

    private fun LiveTurn.callerLine() = TranscriptLine(timing?.turnEndedAt ?: sentAt, Speaker.Burooj, text)

    // The original Live admission still governs a pending line while the switch drains the queue.
    private fun LiveTurn.eligibleForHistory() = admitted && decision == AskVerdict.Talk &&
        !retired && !handedOff && relay == null && route.reading == null

    private fun LiveTurn.keepCaller() = CallAction.KeepLiveExchange(id, listOf(callerLine()), retryEligible = eligibleForHistory())

    /** The live voice is lost: switch to direct mode now if it is quiet, else when its sentence ends. */
    private fun liveLost(at: Long): List<CallAction> {
        if (mode != CallMode.Live) return emptyList()
        liveLost = true
        return switchToDirectIfLost(at)
    }

    private fun answersPassQuestion(text: String, name: String) =
        AskOrChangeRules.confirmation(text, name).reply != AskOrChangeRules.Reply.Neither ||
            AskOrChangeRules.withdrawn(text)

    /** Between turns, transfer unanswered Live requests once. A guess that was good enough for Live cannot
     *  authorize a bot or enter a later Direct mark. The original Live exchange cannot be withdrawn. */
    private fun switchToDirectIfLost(at: Long): List<CallAction> {
        if (!liveLost || mode != CallMode.Live || liveSpeaking) return emptyList()
        liveLost = false
        leftLiveAt = at
        mode = CallMode.Direct
        settings = effective(settings)
        handsFree.settings = settings
        // Recognition can finish after the socket drops. A pending verdict already
        // has words, so an unrelated aside cannot retire an authorized request.
        question?.let { pending ->
            val name = pending.line.bot.name
            // A failed write or drain can leave a caller answering a partial prompt
            // after the switch. Keep that answer out of Direct too.
            interruptedQuestion = at to name
            val answering = verdicts.all.any { it.sent == null && !it.quiet && answersPassQuestion(it.text, name) }
            if (talking() || handsFree.inProgress || answering) {
                pending.line.retired = true
            }
        }
        // A result already earned is a reading, not another request to a departed bot.
        val unanswered = liveTurns.filterNot { it.retired }
        val selected = unanswered.filterTo(mutableSetOf()) { turn ->
            turn.mayTransfer && (turn.relay != null || availableForLive(turn.bot)) &&
                (turn.handedOff || turn.relay != null || turn.route.beginTransfer())
        }
        liveTurns.clear()
        val pending = question
        question = null
        val actions = mutableListOf<CallAction>(CallAction.SwitchMode(CallMode.Direct))
        actions += cue(Cue.SwitchedToDirect)
        if (selected.size < unanswered.size) {
            actions += cue(Cue.RepeatRequest)
        }
        for (turn in unanswered) {
            val relay = turn.relay
            when {
                turn !in selected -> if (turn.eligibleForHistory() && availableForLive(turn.bot)) actions += turn.keepCaller()
                // A refusal needs the same pause as a result. A cue during a phone hold is dropped.
                relay?.warning != null -> lostResults.addLast(LostResult(turn.bot, checkFirst(turn.bot), turn.sentAt, warning = relay.warning))
                relay?.reply != null -> lostResults.addLast(LostResult(turn.bot, relay.reply.text, turn.sentAt, relay.reply, readingId = turn.id))
                relay != null -> lostResults.addLast(refusal(turn.bot, turn.id, turn.sentAt))
                // Its run is under way, and answers in the bot's voice: sending it again would be a second run.
                turn.handedOff -> if (pending?.replyTo == turn.id && pending.line !== turn) {
                    // The first job was sent, but the question about the rest never reached him.
                    lostResults.addLast(LostResult(pending.line.bot, "Please ask again about: ${pending.line.text}", turn.sentAt))
                }
                else -> {
                    val timing = turn.timing ?: continue
                    val again = JudgeQueue.Line(turn.text, endedAt = timing.turnEndedAt, speechEndedAt = timing.speechEndedAt,
                        spokenFrom = turn.spokenFrom)
                    val direct = dispatch(at, turn.bot, again, transferredLine = turn.line)
                    actions += direct
                    // Winning the race with a Live read only permits dispatch. A busy hand-off, for
                    // example, can still leave this exact line without a Direct request.
                    val sent = direct.any { it is CallAction.SendVoiceTurn && it.transferredLine === turn.line }
                    if (!sent && turn.eligibleForHistory()) actions += turn.keepCaller()
                }
            }
        }
        return actions + nextReply(at)
    }

    /** A local reading can spend longer producing the first audio buffer than a streamed reply. */
    private fun liveTimedOut(at: Long): List<CallAction> {
        if (!livePlaybackAllowed || heldSince != null) return emptyList()
        if (liveTurns.any { it.relay?.pending?.awaitingAudio == true }) {
            liveQuietSince = at
            return emptyList()
        }
        val waiting = liveTurns.firstOrNull() ?: return emptyList()
        // Counted from when the live voice was free to answer it: a turn queued behind a long reply isn't late.
        val since = maxOf(waiting.sentAt, liveQuietSince)
        val local = waiting.route.rendering || waiting.relay?.pending?.claimed == true
        val timeout = if (local) LOCAL_SPEECH_TIMEOUT_MS else LIVE_REPLY_TIMEOUT_MS
        if (at - since < timeout) return emptyList()
        if (liveSpeaking || waiting.heard) {
            // A report owns feedback during the first write. If the device is still
            // blocked, SwitchMode closes the player before Direct reads the result.
            if (!waiting.heard || waiting.relay?.pending?.expireFirstWrite() != true) return emptyList()
            liveSpeaking = false
        }
        return liveLost(at)
    }

    /**
     * The engine decides whether [turn] starts work for [to] before the provider can answer.
     * When consent is needed the phone reads the question locally. Only a fresh yes after
     * playback can authorize the offer. A quiet turn may be a cue echo and cannot start work.
     */
    private fun liveDispatch(
        at: Long, to: CallBot, turn: JudgeQueue.Line, claimed: Boolean? = null, settledAddress: JudgeAnswer.Addressed? = null,
    ): List<CallAction> {
        val id = "$callId-live-${++liveCount}"
        lastActiveAt = at
        val timing = TurnTiming(id, to.id, turn.speechEndedAt, turn.endedAt, sentAt = at, firstAudioAt = null,
            outcome = TimingOutcome.Spoken)
        // Record authority against the original roster. A later bot switch cannot supply it.
        val verdict = turn.answer
        val namedAnswer = !turn.quiet && claimed == null && question?.line?.bot?.id == to.id &&
            question?.namedAnswer(turn.text, botsFor(to)) == true
        val placed = when {
            !protectDirect -> true
            claimed != null -> claimed
            namedAnswer && verdict?.fallback == Fallback.NoJudge -> true
            verdict != null && verdict.fallback == null -> verdict.toABot && (verdict.botId == null || verdict.botId == to.id)
            else -> AddressingRules.addressed(turn.text, to.id, botsFor(to)).botId == to.id
        }
        // While the bot works, an unplaced line may be an aside to a customer. Once
        // sent to the provider or appended, a later rejection cannot keep it private.
        val names = (roster + to).map { it.name }
        if ((!placed && sentTurns.values.any { it.handOff }) || AskOrChangeRules.diverted(turn.text, names)) {
            if (turn.quiet) return emptyList()
            question?.line?.retired = true
            question = null
            return cue(Cue.RepeatRequest)
        }
        // A Live fallback guess or a later claim can permit delivery without permitting feedback.
        val verified = claimed == null && placed && !namedAnswer && eligibleForWords(turn, to)
        // A press can wait for a switch or an earlier verdict. Never borrow a later press or infer one
        // from the current mode. Use the address that settled this line, including the phone's timeout verdict.
        val pressed = turn.talkRecipient == to && (turn.questionId == null ||
            settledAddress != null && settledAddress.toABot && (settledAddress.botId == null || settledAddress.botId == to.id))
        val line = TranscriptLine(at, Speaker.Burooj, turn.text, id.takeIf { verified })
        if (line.turnId != null) placedEnd = turn.speechEndedAt
        val original = placed && !namedAnswer && !turn.quiet && !AskOrChangeRules.withdrawn(turn.text)
        val live = LiveTurn(id, to, turn.text, sentAt = at, timing = timing, line = line,
            spokenFrom = turn.spokenFrom ?: turn.spokenAt, mayTransfer = original, admitted = original && (pressed || verified))
        liveTurns.addLast(live)
        val actions = mutableListOf<CallAction>(append(line))
        // A quiet turn (likely a cue's echo) answers nothing, so it leaves a question standing.
        val pending = if (turn.quiet) null else question
        // Removing a recipient ends the offer in Talk too. Rejoining cannot revive
        // it or turn a second instruction attached to a stale yes into a new job.
        val expired = pending != null && (pending.line.retired || at - pending.line.sentAt > CONFIRM_MS)
        pending?.let {
            question = null
            it.line.retired = true
        }
        val note = when {
            !availableForLive(to) -> {
                live.mayTransfer = false
                notPassed(to)
            }
            // With no judge, a bare yes could be addressed to somebody in the room.
            // Do not treat an answer to an old offer as an independent Direct request.
            pending?.namedPrompt != null && answersPassQuestion(live.text, pending.line.bot.name) && (!placed || !namedAnswer) -> {
                live.mayTransfer = false
                "The app has passed nothing on. Ask him to repeat the full request and name the bot before saying yes."
            }
            // An unnamed request in an open conversation can get an offer, never a send.
            // A failed judge, a held line and a possible echo cannot create such an offer.
            !placed && !turn.quiet && pending == null && claimed == null && verdict?.fallback == Fallback.NoJudge &&
                gate?.open == true && AskOrChangeRules.decide(turn.text, names, to.name, liveReadTools) == AskVerdict.Unsure ->
                offer(at, live, live.text, also = false)
            turn.quiet || !placed -> notPassed(to)
            expired && answersPassQuestion(live.text, pending.line.bot.name) -> {
                live.mayTransfer = false
                "The question expired. The app passed nothing on. Ask him to repeat the full request."
            }
            pending == null || expired -> decided(at, live, live.text, names, actions)
            pending.asked && pending.finishedAt?.let { (turn.spokenFrom ?: Long.MIN_VALUE) > it } == true ->
                answered(at, pending.line, live, names, actions)
            else -> unasked(at, pending.line, live, names, actions) ?: decided(at, live, live.text, names, actions)
        }
        // Bind the exact prompt to this reply. A provider transcript cannot attest to its own audio.
        question?.takeIf { it.replyTo == id }?.let {
            live.route.question = it.namedPrompt ?: "Want me to pass that to ${it.line.bot.name}?"
        }
        actions += CallAction.SendToLiveVoice(turn.text, id, note.takeIf { live.route.reading == null }, live.route)
        return actions
    }

    /**
     * [live] is Burooj's answer to "Want me to pass [asked] to Otto?" (PR #45 round 3, B1): a plain yes passes [asked],
     * in its own words, and never the answer; what follows the yes or no is a line of its own. The note says what the
     * app did with each, so the voice claims nothing it didn't do.
     */
    private fun answered(at: Long, asked: LiveTurn, live: LiveTurn, names: List<String>, actions: MutableList<CallAction>): String {
        val bot = asked.bot.name
        val (reply, rest) = AskOrChangeRules.answerToOffer(live.text, asked.bot.name, asked.text)
        // His words answered the question: they never go to the bot as a turn of their own, whatever follows them
        // (Sonnet, round 3; Opus B2, round 4). A run his answer starts is a hand-off of its own.
        if (reply != AskOrChangeRules.Reply.Neither) live.handedOff = true
        // What follows the answer is decided after it, so a run it starts goes after the asked line's.
        val then = { if (rest.isEmpty()) "" else " As for what he said after that: " + decided(at, live, rest, names, actions, also = true) }
        return when (reply) {
            AskOrChangeRules.Reply.Yes -> {
                val repeated = alreadySent(asked.bot, asked.text, asked.spokenFrom)
                val queued = handOffBusy(asked.bot)
                if (!repeated) actions += startHandOff(at, asked)
                // A plain answer needs no provider response. Only a separate clause
                // may call for more conversation or a new question on this turn.
                if (rest.isEmpty()) {
                    live.route.notice = when {
                        repeated -> "Nothing sent again. Please check the earlier request with $bot."
                        queued -> "Queued on this phone for $bot. Ending the call discards waiting jobs."
                        else -> "Trying $bot."
                    }
                    return ""
                }
                if (repeated) return duplicate(asked.bot) + then()
                "Burooj said yes: " + jobNotice(asked.bot, queued, "his earlier line", also = false).replaceFirstChar { it.lowercase() } +
                    "Say so in a few words. ${notDoneYet(asked.bot)}${then()}"
            }
            AskOrChangeRules.Reply.No -> if (rest.isEmpty()) {
                live.route.notice = "Nothing was passed to $bot."
                ""
            } else "Burooj said no: the app has passed nothing from his earlier line to $bot. " +
                "Don't say anything will be done about it.${then()}"
            AskOrChangeRules.Reply.Changed -> "Burooj didn't give a plain yes. " +
                "The app has NOT passed his earlier line to $bot, nor anything he said now. Tell him so in a few words, " +
                "and ask him for one complete request naming $bot."
            AskOrChangeRules.Reply.Neither -> "Burooj didn't say yes: the app has NOT passed his earlier line to $bot, " +
                "and never will unless he asks again. Never say it was passed. As for this line: " + decided(at, live, live.text, names, actions)
        }
    }

    /** A yes without a completed local question cannot authorize the earlier request.
     *  A separate request gets its own decision. */
    private fun unasked(at: Long, asked: LiveTurn, live: LiveTurn, names: List<String>, actions: MutableList<CallAction>): String? {
        val (reply, rest) = AskOrChangeRules.answerToOffer(live.text, asked.bot.name, asked.text)
        if (reply == AskOrChangeRules.Reply.No || reply == AskOrChangeRules.Reply.Changed)
            return answered(at, asked, live, names, actions)
        if (reply == AskOrChangeRules.Reply.Neither) return null
        live.handedOff = true
        return "Burooj said yes, but not to the app's question (\"Want me to pass that to ${asked.bot.name}?\"), so the app " +
            "has NOT passed his earlier line to ${asked.bot.name}. Tell him so in a few words, and that he can say it " +
            "again, naming ${asked.bot.name}." +
            (if (rest.isEmpty()) "" else " As for what he said after that: " + decided(at, live, rest, names, actions, also = true))
    }

    /**
     * What the rules make of [text], one of Burooj's lines (or the rest of one, [also]): an ask starts its run, an unsure
     * line is asked about, talk is left to the live voice. The note for the live voice.
     */
    private fun decided(
        at: Long, live: LiveTurn, text: String, names: List<String>, actions: MutableList<CallAction>, also: Boolean = false,
    ): String {
        val to = live.bot
        val which = if (also) "that" else "this line of Burooj's"
        val verdict = AskOrChangeRules.decide(text, names, to.name, liveReadTools)
        // Keep the original decision across roster changes and out of a later Direct mark.
        // An answer with more words already has its own fallback path.
        if (!also) {
            live.decision = verdict
            if (needsFreshRequest(verdict, text, to)) live.mayTransfer = false
        }
        return when (verdict) {
            AskVerdict.Ask -> {
                if (alreadySent(to, text, live.spokenFrom)) {
                    live.handedOff = true
                    return duplicate(to)
                }
                val queued = handOffBusy(to)
                actions += if (also) handOff(at, to, text) else startHandOff(at, live)
                jobNotice(to, queued, which, also) +
                    "Say so in a few words. ${notDoneYet(to)}"
            }
            AskVerdict.Choice -> "The app passed nothing to ${to.name}. Ask for one complete request " +
                "naming the bot and the intended target. Do not ask for a yes."
            AskVerdict.Unsure, AskVerdict.Mixed -> offer(at, live, text, also)
            AskVerdict.Talk -> if (also) "the app has passed nothing of it to ${to.name}." else notPassed(to)
        }
    }

    private fun offer(at: Long, live: LiveTurn, text: String, also: Boolean): String {
        val to = live.bot
        val prompt = if (protectDirect && judgeOff) "Say the name before yes. Want me to pass that to ${to.name}?" else null
        val asked = if (also) LiveTurn(live.id, to, text, sentAt = at, timing = null, spokenFrom = live.spokenFrom) else live
        question = Question(asked, replyTo = live.id, namedPrompt = prompt)
        return "" // A local question has no provider note.
    }

    private fun jobNotice(to: CallBot, queued: Boolean, which: String, also: Boolean): String {
        val job = if (also) "a second job" else "a job"
        if (!queued) return "The app is trying to pass $which to ${to.name} as $job. " +
            "Say only that you're trying. Delivery and work have not been confirmed. "
        val why = if (sentTurns.values.any { it.bot.id == to.id && it.warned }) {
            "The app is still waiting for confirmation of the earlier job. "
        } else "It can start once the job before it is done. "
        return "The app queued $which as $job for ${to.name} on the phone. It has not sent it. " +
            why + "Tell Burooj that ending the call discards waiting jobs. "
    }

    // The first roster may rename the bot after the POST. Either name can be
    // repeated, but neither grants authority to send to a different bot.
    private data class JobKey(val client: String, val id: String, val name: String, val payload: String) {
        fun matches(to: CallBot, text: String) = id == to.id &&
            payload == AskOrChangeRules.jobKey(to.name, text, id, name)
    }

    private fun jobKey(action: CallAction.StartHandOff) = with(action) {
        JobKey(clientTurnId, bot.id, bot.name, AskOrChangeRules.jobKey(bot.name, text, bot.id))
    }

    private fun finishedReading(id: String, at: Long) {
        unreadJobs.remove(id)?.let { readDuringTurn[it] = at }
    }

    private fun unreadWhenSpoken(to: CallBot, text: String, began: Long) =
        unreadJobs.values.any { it.matches(to, text) } ||
            readDuringTurn.any { (job, end) -> began <= end && job.matches(to, text) }

    private fun alreadySent(to: CallBot, text: String, began: Long) =
        unconfirmedJobs.any { it.matches(to, text) } || unreadWhenSpoken(to, text, began) ||
            sentTurns.values.any { it.job?.matches(to, text) == true } ||
            queuedHandOffs.any { jobKey(it).matches(to, text) }

    private fun duplicate(to: CallBot) =
        "The app already tried to pass this job to ${to.name}. It hasn't sent it again. Ask him to check before repeating it."

    private fun notPassed(to: CallBot) =
        "The app has passed nothing from this line of Burooj's to ${to.name}. Don't say you are passing it on, or that " +
            "anything will be done."

    private fun notDoneYet(to: CallBot) = "Never say it is done. Only the phone reads ${to.name}'s result. You have no final status."

    private fun refused(to: CallBot) = "${to.name} didn't accept that job. It didn't start."

    private fun refusal(to: CallBot, id: String, at: Long) =
        LostResult(to, refused(to), at, refusal = id)

    private fun readResult(at: Long, result: LostResult): List<CallAction> {
        val reading = speakReply(at, result.bot, result.text, timing = null, worked = false,
            inTranscript = false, report = result.reply)
        playingWarning = result.warning
        result.readingId?.let { unreadJobs.remove(it) }?.let { unreadJobs[checkNotNull(playing)] = it }
        val id = result.refusal ?: return reading
        unanswered = result.bot
        unansweredTurn = id
        return listOf(CallAction.NoAnswer(result.bot, id)) + reading
    }

    /** Only the engine can request a run (ADR 0002). The phone reads a verified result locally. */
    private fun startHandOff(at: Long, turn: LiveTurn): List<CallAction> {
        if (turn.handedOff) return emptyList()
        turn.handedOff = true
        return handOff(at, turn.bot, turn.text)
    }

    /** One run of [bot] with [text]; queued while [bot] still works on a turn of this call ([queuedHandOffs]). */
    private fun handOff(at: Long, bot: CallBot, text: String): List<CallAction> {
        val action = CallAction.StartHandOff(bot, text, "$callId-handoff-${++handOffCount}")
        lastActiveAt = at
        if (handOffBusy(bot)) {
            queuedHandOffs.addLast(action)
            return emptyList()
        }
        return start(at, action)
    }

    private fun start(at: Long, action: CallAction.StartHandOff): List<CallAction> {
        sentTurns[action.clientTurnId] = SentTurn(action.bot, action.text, lastHeardAt = at, timing = null, job = jobKey(action))
        return listOf(action)
    }

    /** Whether [bot] still works on a turn of this call, or has hand-offs waiting already. */
    private fun handOffBusy(bot: CallBot): Boolean =
        sentTurns.values.any { it.bot.id == bot.id } || hasQueuedHandOff(bot)

    private fun hasQueuedHandOff(bot: CallBot) = queuedHandOffs.any { it.bot.id == bot.id }

    private fun blocksDirectForHandOff(bot: CallBot) =
        hasQueuedHandOff(bot) || sentTurns.values.any { it.handOff && !it.parked && it.bot.id == bot.id }

    /** [bot]'s turn has ended: start its next queued hand-off, if it has no other turn running. */
    private fun nextHandOff(at: Long, bot: CallBot): List<CallAction> {
        if (sentTurns.values.any { it.bot.id == bot.id }) return emptyList()
        val next = queuedHandOffs.firstOrNull { it.bot.id == bot.id } ?: return emptyList()
        queuedHandOffs.remove(next)
        return start(at, next)
    }

    /** Queue the phone's reading in the same order as the Live conversation. */
    private fun relay(at: Long, to: CallBot, reply: RunEvent.BotMessage?, warning: JobKey? = null): List<CallAction> {
        // Read the actual outcome on the phone. A completed provider response
        // cannot establish that the caller heard the bot's words.
        val reading = when {
            warning != null -> checkFirst(to)
            reply != null -> "${to.name} says: ${reply.text}"
            else -> refused(to)
        }
        val relay = Relay(reply, warning, PendingLiveResult(reading, verifiedResult = reply != null && warning == null))
        val id = "$callId-live-${++liveCount}"
        liveTurns.addLast(LiveTurn(id, to, reading, sentAt = at, timing = null, relay = relay))
        return listOf(CallAction.PassContextToLiveVoice(reading, spoken = true, relayTurnId = id, pendingResult = relay.pending))
    }

    private fun talkPressed(event: CallEvent.TalkPressed): List<CallAction> {
        if (settings.handsFree) {
            // After an interruption the control starts listening again; otherwise it sends now.
            return if (gateOpen) apply(event.at, handsFree.sendNowPressed(event.at, event.pressedAt)) else openHandsFreeGate(event.at)
        }
        // Already talking, or the last turn is still being recognised: a re-tap must not reopen the
        // window and drop what that turn heard.
        if (gateOpen || windowOpenedAt != null) return emptyList()
        val actions = mutableListOf<CallAction>()
        // Push-to-talk's barge-in: talking over a reply cuts it, the live voice's too (Codex, PR #45 round 5).
        // T-217 replaces this with duck-then-judge for hands-free calls.
        if (playing != null || liveSpeaking) {
            playing = null
            actions += CallAction.StopPlayback()
        }
        unanswered = null
        // The press is Burooj using the call; Talk left on then holds the end off, up to its ceiling (T-293).
        lastActiveAt = event.at
        talkOnFrom = event.at
        talkStartedWith = bot
        gateOpen = true
        windowOpenedAt = event.at
        windowClosedAt = null
        heard.clear()
        heardEndedAt = null
        actions += CallAction.OpenGate
        return actions
    }

    private fun talkReleased(event: CallEvent.TalkReleased): List<CallAction> {
        if (!gateOpen) return emptyList()
        if (settings.handsFree) {
            // Hands-free, only an interruption releases the control (a phone call, another app's
            // audio, a dead microphone): stop listening, and send what was heard so far.
            gateOpen = false
            windowOpenedAt = null
            windowClosedAt = null
            // A stretch over a reply being decided goes with the gate, and the reply's volume comes back (PR #42 round 2).
            return restore() + listOf(CallAction.CloseGate) + apply(event.at, handsFree.flush())
        }
        gateOpen = false
        windowClosedAt = event.at
        return listOf(CallAction.CloseGate)
    }

    private fun segment(event: CallEvent.SpeechSegment): List<CallAction> {
        // Even a stretch too short to verify or transcribe could be "don't". Count
        // every pause before discarding speech. A marker alone ends that ambiguity.
        val separateRequest = event.startedAt > consentAfter
        val placed = lastStretch?.endedAt?.let { it < event.startedAt && it == placedEnd } == true
        if (separateRequest || placed) phraseStart = event.startedAt
        consentAfter = maxOf(event.startedAt, event.endedAt) + FeltOff.SPLIT_GAP_MS
        // Only quiet ends a quotation. Discarded speech can extend it without keeping any words.
        val quoting = event.startedAt <= quotedThrough
        // A completed report may permit a timing mark. Never relax the quotation guard on its words.
        val wordsBlocked = event.startedAt <= wordsBlockedThrough || FeltOff.quoting(event.transcript) && !FeltOff.includeWords(event.transcript)
        if (wordsBlocked) wordsBlockedThrough = maxOf(wordsBlockedThrough, consentAfter)
        if (quoting) quotedThrough = maxOf(quotedThrough, consentAfter)
        // The stretch that ducked a reply is the barge-in's, not a turn's (T-217).
        val barged = listening && bargeIn.owns(event)
        // A phone hold can begin after capture but before the speaker verdict.
        // A rejected stretch still breaks consent even when we discard all words.
        val rejected = gate?.takeUnless { it.admitted(event.ownVoice) }
        if (rejected != null) {
            question?.retire()
            cards.otherVoice(event.startedAt, event.endedAt)
            discardedThrough = maxOf(discardedThrough, consentAfter)
            rejected.dropped(event.startedAt, event.endedAt)
        }
        if (heldSince != null || rejected != null) {
            // Neither suspended nor rejected speech can supply a turn or a feedback marker.
            spottedMarkAt = null
            if (heldSince != null || pendingMark == null) lastStretch = null
            lastHeard = null
            val resumed = if (barged) restore() else emptyList()
            if (!listening) return resumed
            return resumed + apply(event.at, handsFree.otherVoice(event.at,
                maxOf(event.startedAt, event.endedAt), minOf(event.startedAt, event.endedAt)))
        }
        gate?.let { g ->
            if (event.transcript.isNotBlank()) {
                // His own voice is him using the call, even in a line not for a bot (a mark, a line kept back): it
                // restarts the idle quiet. Talk the gate turns away (above) doesn't (T-293, #27 round 2).
                lastActiveAt = event.at
                g.heard(event.endedAt)
                if (!speaking) unanswered = null
            }
        }
        val previous = lastStretch?.takeIf { event.startedAt - it.endedAt in 0..FeltOff.SPLIT_GAP_MS }?.transcript
        val verified = gate != null && event.ownVoice == OwnVoice.Burooj
        val ambiguous = quoting || event.startedAt <= discardedThrough
        val unfinished = previous != null && incompleteEnds.any { it == lastStretch?.endedAt } && !previous.trimEnd().endsWith('?')
        val standalone = !ambiguous && !unfinished && handsFree.pending().isBlank()
        val include = !quoting && FeltOff.includeWords(event.transcript)
        val interrupted = waits.replyAt(event.startedAt, "otto")
        val overOtto = gate?.open == true && !placementPending && interrupted != null
        val complaint = verified && standalone && bot?.id == "otto" &&
            FeltOff.complaint(event.transcript, overOtto)
        if (include && !listening) {
            spottedMarkAt = null
            lastHeard = null
            return listOf(CallAction.IncludeFeedbackWords(false, null, event.startedAt))
        }
        if (listening && (include || complaint)) {
            lastStretch = null
            lastHeard = Heard(event.startedAt, event.endedAt, saidAsWords = true, verified = verified && separateRequest && !wordsBlocked)
            spottedMarkAt = null
            // Consume the control locally without releasing a held turn or sending it to a judge.
            val prior = handsFree.segment(event.copy(transcript = ""), echo = true)
            if (include) {
                val resumed = speechStartedAt?.let { it >= event.endedAt } == true
                val control = if (verified && !wordsBlocked && standalone && separateRequest && !resumed &&
                    event.endedAt !in incompleteEnds && canIncludeWords()) {
                    pendingWords = WordsRequest(event.startedAt, event.endedAt, liveTurns.firstOrNull()?.takeIf { it.heard }?.id)
                    CallAction.ScheduleTick(event.endedAt + FeltOff.SPLIT_GAP_MS + 1)
                } else CallAction.IncludeFeedbackWords(false, null, event.startedAt)
                return (if (barged) restore() else emptyList()) + control + apply(event.at, prior)
            }
            consentAfter = event.endedAt
            // Recognition may finish after another reply has started. Mark the interruption
            // where it happened without stopping a different answer or a card.
            if (interrupted != null && speaking && interrupted != waits.replyAt(event.at, "otto")) {
                return restore() + markFeltOff(event.at, spotted = false, interruption = true) + apply(event.at, prior)
            }
            return giveRoom(event) + apply(event.at, prior)
        }
        // "Radio, that felt off" comes off the stretch before any turn rule sees it (T-214), and
        // a start of it the last stretch ended with comes off the turn's words too.
        // Test the boundary before stripping anything. A split shortcut can complete its own first half.
        val continued = unfinished && previous != null && FeltOff.splitAt(previous, event.transcript) == 0
        val suppressed = ambiguous || continued || event.ownVoice == OwnVoice.SomeoneElse || event.ownVoice == OwnVoice.Unjudged
        var (text, marked) = if (suppressed) event.transcript to false else FeltOff.strip(event.transcript)
        val before = previous.takeUnless { suppressed }
        var split = 0
        if (!marked && before != null) {
            split = FeltOff.splitAt(before, text)
            if (split > 0) {
                text = FeltOff.withoutTail(text, split)
                marked = true
            }
        }
        if (continued) unclearMark = true
        if (ambiguous || continued && FeltOff.markerHead(text) || FeltOff.introducesQuote(text))
            quotedThrough = maxOf(quotedThrough, consentAfter)
        val midSentence = suppressed || !marked && (FeltOff.quoting(event.transcript) || FeltOff.saidMidSentence(event.transcript) ||
            before != null && FeltOff.saidMidSentence("$before ${event.transcript}"))
        // A pause inside the marker cannot make new words eligible. Keep spotter timing on the current stretch.
        val saidAt = if (split > 0) checkNotNull(lastStretch).startedAt else event.startedAt
        // Keep only the existing standalone command in the turn parser, never in a feedback record.
        lastStretch = when {
            !marked || text.isBlank() && split == 0 -> event
            text.isBlank() && before != null && FeltOff.withoutHead(before, split).isBlank() ->
                event.copy(transcript = "$before ${event.transcript}")
            else -> null
        }
        if (marked && text.isBlank() && saidAt == phraseStart) consentAfter = event.endedAt
        lastHeard = Heard(event.startedAt, event.endedAt, midSentence, verified && marked && saidAt == phraseStart && !wordsBlocked, saidAt)
        // The spotter's hit counts if it was heard in this stretch, unless its transcript has the
        // words as Burooj's own. A hit from before this stretch began had no stretch: it goes.
        val held = spottedMarkAt
        val spotted = held?.takeIf { it >= event.startedAt && it <= event.endedAt + FeltOff.SPOT_LAG_MS }
        if (held != null && (spotted != null || held < event.startedAt)) spottedMarkAt = null
        if (!marked && spotted != null && spotted <= markDeadline) unclearMark = true
        val markAt = if (marked) spotted ?: event.at else spotted?.takeUnless {
            midSentence || it <= markDeadline || it - event.startedAt < HandsFreeTurns.MIN_PHRASE_MS
        }
        val stretch = if (text != event.transcript) event.copy(transcript = text) else event
        if (settings.handsFree) {
            if (!gateOpen) return emptyList()
            if (split > 0) handsFree.editLast { FeltOff.withoutHead(it, split) }
            val words = withoutCueWords(stretch)
            // Short as well as inside a cue's window: his requests are longer than any cue, so a real
            // follow-up that starts as "heard you" sounds is still acknowledged.
            val duringCue = soundedCues.any { it.covers(event.startedAt) } && words.trim().split(Regex("\\s+")).size <= MAX_ECHO_WORDS
            // Only the cue's own words were heard: not Burooj speaking, so it leaves no trace. A stretch
            // the recogniser wrote nothing for, that began while a cue sounded, is the cue as well (not
            // one that was only the marker: that was said).
            val noise = event.transcript.isBlank() && (duringCue || soundedTones.any { it.covers(event.startedAt) })
            val echo = words.isBlank() && (stretch.transcript.isNotBlank() || noise)
            if (words.isNotBlank() && turnFrom == null) turnFrom = event.startedAt
            val actions = apply(event.at, handsFree.segment(stretch.copy(transcript = words), echo = echo, duringCue = duringCue)) +
                if (barged) bargedIn(event.at, stretch.copy(transcript = words), cueWordsOnly = duringCue && cueWordsOnly(words, event.startedAt)) else emptyList()
            return if (markAt != null) actions + markFeltOff(markAt, spotted = spotted != null) else actions
        }
        val opened = windowOpenedAt ?: return emptyList()
        val closed = windowClosedAt
        val inWindow = event.startedAt >= opened - SEGMENT_HEAD_MS && (closed == null || event.startedAt < closed)
        if (!inWindow) return emptyList()
        if (split > 0 && heard.isNotEmpty()) {
            val edited = FeltOff.withoutHead(heard.last(), split)
            if (edited.isEmpty()) heard.removeAt(heard.lastIndex) else heard[heard.lastIndex] = edited
        }
        if (stretch.transcript.isNotBlank()) {
            if (event.ownVoice == OwnVoice.SomeoneElse || event.ownVoice == OwnVoice.Unjudged) talkStartedWith = null
            heard += stretch.transcript.trim()
            heardEndedAt = event.endedAt
        }
        return if (markAt != null) markFeltOff(markAt, spotted = spotted != null) else emptyList()
    }

    /** Yield playback on this event, including offline. The task and later calls are untouched. */
    private fun giveRoom(event: CallEvent.SpeechSegment): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        if (mode == CallMode.Direct && settings.cues) actions += CallAction.StopCues
        val utterance = playing
        bargeIn.clear()
        if (speaking) {
            playing = null
            if (liveSpeaking) {
                // The player's queue can be ahead of this event queue. Never issue an
                // untargeted Live stop when the reply at this moment cannot be identified.
                waits.replyAt(event.at, "otto")?.let { actions += CallAction.StopPlayback(it) }
            } else actions += CallAction.StopPlayback()
            if (utterance != null) cards.stopped(event.at, utterance, event.startedAt)
        }
        holdReplies(event.at, event.startedAt, complaint = true)
        actions += markFeltOff(event.at, spotted = false, interruption = true)
        // A later bare name cannot claim an earlier aside. Give the judge time to
        // place a separate request, though: yielding the floor doesn't cancel it.
        asides.stopped(event.startedAt, direct = mode == CallMode.Direct)
        return actions
    }

    private fun endOfTurn(at: Long): List<CallAction> {
        if (settings.handsFree || gateOpen || windowOpenedAt == null) return emptyList()
        val text = heard.joinToString(" ").trim()
        val speechEndedAt = heardEndedAt
        val pressedAt = windowOpenedAt
        heard.clear()
        heardEndedAt = null
        windowOpenedAt = null
        windowClosedAt = null
        liveQuietSince = at
        return sendTurn(at, text, speechEndedAt, spokenFrom = pressedAt, pressedWith = talkStartedWith) + nextReply(at)
    }

    /** The keyword spotter heard the marker at [at]. If the stretch it was said in is already
     *  transcribed, that transcript decides now; otherwise the hit waits for it (T-261). */
    private fun spottedFeltOff(at: Long): List<CallAction> {
        val newer = speechStartedAt
        val heard = lastHeard?.takeIf { at >= it.startedAt && at <= it.endedAt + FeltOff.SPOT_LAG_MS }
            ?.takeUnless { newer != null && newer > it.endedAt && newer <= at }
        if (heard == null) {
            spottedMarkAt = at
            return emptyList()
        }
        if (heard.saidAsWords) return emptyList()
        pendingMark?.let {
            if (it.mark.spotted) return emptyList()
            pendingMark = null
            // WaitClock places the replacement at the hit, including across a playback boundary.
            return listOf(CallAction.MarkFeltOff(it.mark.copy(at = at, spotted = true)))
        }
        if (at <= markDeadline && heard.startedAt != markedStretch) unclearMark = true
        return if (at <= markDeadline) emptyList() else markFeltOff(at, spotted = true)
    }

    /** A private moment. The spotter and the transcript may describe the same one. */
    private fun markFeltOff(at: Long, spotted: Boolean, interruption: Boolean = false): List<CallAction> {
        val current = bot ?: return emptyList()
        // Keep the full lag after flushing. Only a second transcript match can distinguish overlapping markers.
        val heard = lastHeard ?: return emptyList()
        if (heard.startedAt == markedStretch) return emptyList()
        markedStretch = heard.startedAt
        unclearMark = !heard.verified
        markDeadline = heard.endedAt + FeltOff.SPOT_LAG_MS
        return listOf(CallAction.MarkFeltOff(FeltOffMark(
            at, current.id, settings, spotted = spotted, interruption = interruption,
            saidAt = heard.saidAt, verified = heard.verified && gate?.open == true && !asides.holding && verdicts.all.isEmpty(),
        )))
    }

    /**
     * Burooj's turn is over: send what he said to the current bot, unless it must wait for the judge, or a line
     * before it still waits, in which case it waits its turn (T-215, T-298).
     */
    private fun sendTurn(
        at: Long, text: String, speechEndedAt: Long? = null, quiet: Boolean = false, spokenFrom: Long? = null,
        addressingText: String = text, saidAt: Long = at, correctionMarker: String? = null,
        joinedNegation: Boolean = false, pressedWith: CallBot? = null,
    ): List<CallAction> {
        turnFrom = null
        val to = bot ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        if (at <= repeatStopUntil && mode == CallMode.Direct && guarded) {
            if (AsideGuard.bareName(text, botsFor(to)) != null) return emptyList()
            repeatStopUntil = Long.MIN_VALUE
        }
        // Only a finished turn reaches here. An unfinished hands-free stretch can still acquire words.
        if (correctionMarker != null && CorrectionRules.stopsPlaybackOnly(text, botNames())) return emptyList()
        if (mode == CallMode.Direct && CorrectionRules.incompleteChange(text, botNames())) return emptyList()
        // His turn begun inside a stop's hold renews it for the replies queued before the stop (T-355).
        replyHold.turn(spokenFrom ?: at, at)
        // A turn can renew the quiet even when the gate prevents it from answering a card (T-361).
        cards.renewStopHold(spokenFrom ?: at, at)
        // The caller may be answering the other speaker. Keep this turn out of
        // the transcript, feedback, the judge and both send paths, even after fallback.
        val isFarewell = Goodbye.isGoodbye(text, to, roster)
        fun addressedBot() = AddressingRules.addressed(addressingText, to.id, botsFor(to)).botId
        cards.reaskAfterRoomSpeech(at, spokenFrom, isFarewell) {
            val named = addressedBot()
            val owner = botsFor(to).firstOrNull { it.id == named }
            mode == CallMode.Direct && owner != null && correctionChange(text, owner, spokenFrom ?: at) != null
        }?.let { return it }
        if (unclearRecipient(text)) return repeatRecipient()
        // "Bye" ends the call; it is never sent to the bot (T-220). With a voice enrolled it is one more line
        // the own-voice gate must pass, or a goodbye to someone in the room would end the call (PR #8, round 3).
        if (isFarewell) {
            if (gate == null) return farewell(at, text)
            verdicts.add(JudgeQueue.Line(text, endedAt = at, speechEndedAt = speechEndedAt, quiet = quiet, farewell = true,
                addressingText = addressingText))
            return drain(at)
        }
        // A pause can end after the stop even though the last word came before it.
        if (mode == CallMode.Direct && guarded && asides.retired(speechEndedAt ?: at, at)) return emptyList()
        // A card being asked takes this turn as its answer if it was said after the card was heard; one said over the
        // reading is kept from the bot too. Either way it never goes to the bot (T-218). Push-to-talk's speech began at
        // the press; hands-free's at its first stretch with words.
        // A correction of a request still going is never a card's answer (T-313): it replaces that request, card and all.
        // A clear yes or no meant for a card a correction replaced answers nothing, and isn't the bot's either.
        // A name may point back to a bot whose job is still running after a switch. Freeze
        // that candidate now, but only the addressing verdict in dispatch can authorise its stop.
        val pending = guarded && placementPending
        val blocked = mode == CallMode.Direct && guarded &&
            ((spokenFrom ?: speechEndedAt ?: saidAt) <= cardBlockedThrough || (pending && cards.hasOpenCard(to.id)))
        val named = if (blocked || sentTurns.isNotEmpty() || answeredDuringSpeech.isNotEmpty() ||
            playingWarning != null || unreadJobs.isNotEmpty() || readDuringTurn.isNotEmpty() || cards.hasReplacements)
            addressedBot() else null
        val claim = guarded && (asides.holding || verdicts.holding) && AsideGuard.bareName(text, botsFor(to)) != null
        // Even an unclear answer to an approval could enter a mark. Never admit overlapping unnamed speech.
        // An explicit address still takes the normal ordered path instead of becoming dictation.
        if (blocked && named == null && !claim) return emptyList()
        val owner = roster.firstOrNull { it.id == named } ?: to
        val request = if (correctionMarker == null) text else
            CorrectionRules.playbackRequest(correctionMarker, text, botNames()) ?: return emptyList()
        val command = if (mode == CallMode.Direct) CorrectionRules.followUp(text) else null
        // If the pause ended the turn, a partial confirmation is neither new work nor
        // permission to combine separate turns.
        if (command == null && proposal?.let { CorrectionRules.FollowUp.Use.begins(text, it.bot) } == true) {
            proposal = null
            return cue(Cue.RepeatRequest)
        }
        val reserved = command != null
        val reuse = command == CorrectionRules.FollowUp.Use
        if (reserved && ((reuse && (!guarded || proposal == null || cards.activePrompt)) || claim || blocked || pending ||
            correctionMarker != null || offline || quiet || addressingText != text || asides.holding || verdicts.holding)) {
            proposal = null
            return cue(Cue.RepeatRequest)
        }
        val change = if (mode == CallMode.Direct && !reserved)
            correctionChange(request, owner, spokenFrom ?: speechEndedAt ?: saidAt) else null
        // A completed "Otto, don't" cannot lend its address to a second thought.
        // Keep an identified correction, never use the join to start work or answer a card.
        if (joinedNegation && change?.target == null) return emptyList()
        if (mode == CallMode.Direct && change == null && CorrectionRules.bareCancellation(request, botNames())) return emptyList()
        if (change != null) {
            cards.hold(at, owner.id)
        } else if (!reserved) {
            // Keep the gate's answer guard, and hold questions as well as approvals.
            // A name claiming a hold must survive even a free-text question.
            if (!claim && cards.suspendedAnswer(text, named)) return emptyList()
            if (pending && cards.holds(to.id, at) && YesOrNoRules.possibleAnswer(text)) return emptyList()
            if (!blocked && !claim && (!guarded || gate?.open == true)) {
                (cards.lateAnswer(at, owner, text, spokenFrom) ?: cards.heard(at, text, spokenFrom))?.let { answered ->
                    lastActiveAt = at
                    question = null
                    return listOf(append(TranscriptLine(at, Speaker.Burooj, text))) + answered
                }
            }
        }
        val talkRecipient = if (pressedWith != null && mode == CallMode.Live) {
            val address = addressedBot()
            if (address == null) pressedWith else roster.singleOrNull { it.id == address }
        } else null
        val line = JudgeQueue.Line(text, endedAt = saidAt, speechEndedAt = speechEndedAt, quiet = quiet,
            spokenFrom = spokenFrom, addressingText = addressingText, correctionText = request, correction = change?.target,
            correctionBotId = change?.let { owner.id }, mentioned = change?.mentioned, talkRecipient = talkRecipient)
        // A name said while another line still waits for its verdict waits behind it, and claims once that line is
        // placed or held, so Radio doesn't ask again for it (#48 round 2, Sonnet N3).
        if (guarded && asides.holding && !verdicts.holding) claim(at, line, to)?.let { return it }
        if (!verdicts.holding && !waitsForJudge(line, to)) {
            val actions = dispatch(at, to, line, watch = gate != null && !guarded)
            if (line.sent != null) verdicts.add(line)
            return actions
        }
        verdicts.add(line)
        return drain(at)
    }

    /** The call ends by "bye": the line goes in the transcript, not to the bot. */
    private fun farewell(at: Long, text: String): List<CallAction> =
        listOf(append(TranscriptLine(at, Speaker.Burooj, text))) + end(at, EndReason.Bye)

    /**
     * Apply the verdicts that are in, from the front, in the order the lines were said (PR #34 round 2): a watched
     * line is taken back or its reply let go; a held one is dropped, or sent to the bot it was for. A held line at the
     * front that needn't wait any more is sent. Then the first held line, if it must wait, is asked about.
     */
    private fun drain(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        // "Who was that for?" asked in this pass: withdrawn if a name queued behind the held line answers it at once.
        val askedNow = mutableListOf<CallAction>()
        while (!ended) {
            val head = verdicts.front ?: break
            val current = bot ?: break
            if (head.questionId == null) {
                // A bare name that waited behind a line still waiting for its verdict claims that line, once it is
                // held (#48 round 1, Sonnet 4); it is never a turn of its own.
                if (guarded && asides.holding && !head.farewell) {
                    // By when the name was said, not when the verdict ahead of it came in (#48 round 3, Opus B).
                    claim(at, head, current)?.let { claimed ->
                        verdicts.removeFront()
                        actions.removeAll(askedNow)
                        actions += claimed
                        continue
                    }
                }
                if (waitsForJudge(head, current)) break
                verdicts.removeFront()
                // A farewell is never a turn for a bot, even if the gate is gone by now (hands-free turned off).
                if (head.farewell) {
                    actions += farewell(at, head.text)
                    break
                }
                actions += dispatch(at, current, head, watch = gate != null && !guarded)
                if (head.sent != null) verdicts.putBack(head)
                continue
            }
            val answer = head.answer
                ?: if (at - head.askedAt >= JUDGE_TIMEOUT_MS) byTheRules(head, current).copy(fallback = noVerdict) else break
            verdicts.removeFront()
            val done = if (head.sent != null) watchDecided(at, head, head.sent!!, answer) else decided(at, head, answer)
            askedNow += done.filter { (it as? CallAction.PlayCue)?.cue == Cue.WhoFor }
            actions += done
            // A named correction may belong to a bot we left earlier.
            if (!ended && head.correction != null) actions += resolveReplies(at, head.correctionBotId ?: current.id)
        }
        if (!ended) actions += askFirstHeld(at)
        return actions
    }

    /** Ask the judge about the first held line, if it hasn't been and must wait for it. */
    private fun askFirstHeld(at: Long): List<CallAction> {
        val line = verdicts.firstHeld?.takeIf { it.questionId == null } ?: return emptyList()
        val current = bot ?: return emptyList()
        if (!waitsForJudge(line, current)) return emptyList()
        return ask(at, line, current)
    }

    private fun ask(at: Long, line: JudgeQueue.Line, about: CallBot): List<CallAction> {
        val questionId = "$callId-judge-${++questionCount}"
        line.questionId = questionId
        line.askedAt = at
        return listOf(
            CallAction.AskJudge(questionId, JudgeQuestion.Addressed(line.addressingText, about.id, botsFor(about))),
            CallAction.ScheduleTick(at + JUDGE_TIMEOUT_MS),
        )
    }

    /** The phone's own rules' answer about [line], when the judge took too long. */
    private fun byTheRules(line: JudgeQueue.Line, current: CallBot): JudgeAnswer.Addressed {
        val about = line.sent?.bot ?: current
        return AddressingRules.addressed(line.addressingText, about.id, botsFor(about))
    }

    /**
     * Whether a line must wait for the judge before it is sent: it names another bot (T-215), or the own-voice gate
     * is closed and only the judge can say it calls a bot (T-216). With the gate, a "bye" waits too (ending the call
     * can't be taken back), and so does any line said while the bot still works on one of the call's turns: the
     * gateway's interrupt mode would hand that turn over to it, and a line meant for the room must never do that
     * (PR #34 round 2, Opus B2; provisional). In live mode every line with the gate waits, as T-225 has it: it goes
     * to the live voice, whose words can't be taken back the way a bot's run can (merge of #36 into #34). Otherwise,
     * with the gate open, it goes at once and the judge watches it, unless the [guarded] call keeps asides on the
     * phone: then a line that calls no bot by name waits too (T-312).
     */
    private fun waitsForJudge(line: JudgeQueue.Line, current: CallBot): Boolean =
        gate?.open == false || AddressingRules.namesAnotherBot(line.addressingText, current, roster) ||
            (gate != null && (mode == CallMode.Live || beganInLive(line) || line.farewell || line.correctionBotId != null || working(current))) || mustBePlaced(line, current)

    /**
     * Whether, with the gate, [line] must be placed by the judge before it goes, because it doesn't call a bot by name
     * (T-312): always with the judge on and [Admission.Isolated]; with the judge off, as [CallSettings.withoutJudge] says.
     * "Otto, ..." and "hey Otto ..." call him; "tell Otto I said hi" only mentions him.
     */
    private fun mustBePlaced(line: JudgeQueue.Line, current: CallBot): Boolean {
        if (gate == null || callsByName(line.addressingText, current)) return false
        if (!judgeOff) return settings.admission == Admission.Isolated
        return needsName(current)
    }

    private fun needsName(current: CallBot): Boolean = when (settings.withoutJudge) {
        WithoutJudge.Open -> false
        WithoutJudge.NameOnly -> true
        WithoutJudge.NameWhileBusy -> busy(current)
    }

    private fun callsByName(text: String, current: CallBot): Boolean =
        AddressingRules.addressed(text, current.id, botsFor(current)).botId != null

    /** [bot] is working on one of the call's turns, or a reply is playing. */
    private fun busy(bot: CallBot): Boolean = working(bot) || playing != null

    /**
     * Whether a line the phone's rules placed as [answer], not the judge, is held (T-312): a line that calls a bot by
     * name never is. Otherwise, when the judge failed or was too slow it is with [Admission.Isolated], and with the judge off it is as
     * [CallSettings.withoutJudge] says. A hold closes the gate.
     */
    private fun heldBack(answer: JudgeAnswer.Addressed, current: CallBot, sent: JudgeQueue.Sent? = null): Boolean {
        if (gate == null || answer.botId != null) return false
        return when (answer.fallback) {
            null -> false
            // Strict free admission needs a name even before the first no_judge, including at End (T-314).
            Fallback.Failed -> settings.admission == Admission.Isolated &&
                (judgeHeard || settings.withoutJudge == WithoutJudge.NameOnly)
            // judge_failed comes only from a chain that is on (#48 round 2): hold, as for a failure once it is known on.
            Fallback.ChainFailed -> settings.admission == Admission.Isolated
            Fallback.NoJudge -> sent?.neededName ?: needsName(current)
        }
    }

    /** [line] couldn't be placed (T-312): it stays on the phone, the gate closes, and Radio asks once who it was for.
     *  A bot's name within [AsideGuard.CLAIM_MS] sends it ([claim]). */
    private fun holdBack(at: Long, line: JudgeQueue.Line): List<CallAction> {
        gate?.close()
        val first = asides.held(line, at)
        return (if (first) cue(Cue.WhoFor) else emptyList()) + CallAction.ScheduleTick(at + AsideGuard.CLAIM_MS + 1)
    }

    /**
     * A name can claim one Direct turn. With several, ask for a fresh request before opening the gate,
     * switching bots or starting any work. A full address always stands on its own.
     * Null when [line] is not a claim and goes its own way.
     */
    private fun claim(at: Long, line: JudgeQueue.Line, current: CallBot): List<CallAction>? {
        val text = line.text
        val saidAt = if (mode == CallMode.Direct) line.spokenAt else line.endedAt
        // A tick may have waited for recognition. A late word cannot extend a hold.
        if (mode == CallMode.Direct) asides.expired(saidAt)
        val bots = botsFor(current)
        val named = AsideGuard.bareName(text, bots)
        if (named == null) {
            if (AddressingRules.addressed(text, current.id, bots).botId != null) asides.clear()
            return null
        }
        if (mode == CallMode.Direct && asides.ambiguous) {
            asides.clear()
            return cue(Cue.RepeatRequest)
        }
        val single = !asides.ambiguous
        val held = asides.claimed(saidAt).takeIf { it.isNotEmpty() } ?: return null
        if (mode == CallMode.Direct && protectDirect && held.any { gate?.interruptedSince(it.spokenAt) == true }) {
            return cue(Cue.RepeatRequest)
        }
        gate?.admitsTurn(JudgeAnswer.Addressed(named.id), at)
        val actions = mutableListOf<CallAction>()
        if (named.id != current.id) {
            handsFree.breakCorrection(at)
            bot = named
            actions += CallAction.SwitchBot(named)
            actions += cue(Cue.Switching, named)
        }
        // Preserve the original turn on a Direct claim. Live still receives one ordered turn.
        val turn = if (mode == CallMode.Direct) held.single() else JudgeQueue.Line(
            held.joinToString(" ") { it.text }, endedAt = held.last().endedAt,
            speechEndedAt = held.last().speechEndedAt, quiet = held.all { it.quiet },
            spokenFrom = held.first().spokenFrom ?: held.first().spokenAt,
        )
        actions += if (mode == CallMode.Live) liveDispatch(at, named, turn, claimed = single)
        else dispatch(at, named, turn, claimed = true)
        return actions
    }

    /** Whether [bot] is still working on a turn of this call: sent, and its reply not in yet. */
    private fun working(bot: CallBot): Boolean = sentTurns.values.any { it.bot.id == bot.id && !it.parked }

    /** The bots a line may call: the roster, with the gate also the call's own bot, so that calling
     *  it by name opens a closed gate even before the bot list has come. */
    private fun botsFor(current: CallBot): List<CallBot> =
        if (gate != null && roster.none { it.id == current.id }) roster + current else roster

    private fun judgeAnswered(event: CallEvent.JudgeAnswered): List<CallAction> {
        (event.answer as? JudgeAnswer.Interruption)?.let { answer ->
            return bargeIn.answered(event.questionId)?.let { interrupted(event.at, it, answer) }.orEmpty()
        }
        (event.answer as? JudgeAnswer.YesOrNo)?.let { return cards.judged(event.at, event.questionId, it).orEmpty() }
        val answer = event.answer as? JudgeAnswer.Addressed ?: return emptyList()
        // A line already settled by timeout cannot change admission for a newer turn.
        if (!verdicts.answered(event.questionId, answer)) return emptyList()
        // T-312: the call has no judge, so a line stops waiting on it.
        if (answer.fallback == Fallback.NoJudge) judgeOff = true
        // A verdict, or the plugin's judge_failed, says the chain is on (#48 round 2).
        if (answer.fallback == null || answer.fallback == Fallback.ChainFailed) judgeHeard = true
        return drain(event.at)
    }

    /** The judge took too long: the phone's own rules decide, still in order. */
    private fun judgeTimedOut(at: Long): List<CallAction> {
        val actions = drain(at)
        if (ended) return actions
        val due = bargeIn.timedOut(at) ?: return actions
        val stretch = due.stretch
        return actions + interrupted(at, due, InterruptionRules.interruption(stretch.transcript, botNames(), verified(stretch)))
    }

    /**
     * Burooj began speaking at [at] while a reply plays, in a hands-free call (T-217). By [CallSettings.bargeIn]: the
     * reply ducks and the stretch waits for its words (then the judge, or with "stop at once" a cut), or nothing
     * happens (as before). The own-voice gate can't help here: it knows whose voice it was only once the stretch has
     * ended.
     */
    private fun speechOverReply(at: Long): List<CallAction> {
        // Direct replies only: the live voice (T-225) plays through its own player, which duck and cut don't reach.
        // Until that player can, speech over it is left to the turn rules, as before T-217 (noted on T-217).
        val reply = playing ?: return emptyList()
        // Before the first frame there is nothing to interrupt. Keep the
        // reading revocable and its job unread until the caller has finished.
        val report = playingReport
        if (report != null && startedReading != reply && report.action.deferReport()) {
            lostResults.addFirst(report.result)
            playing = null
            return listOf(CallAction.StopPlayback())
        }
        return when (settings.bargeIn) {
            BargeInStyle.Off -> emptyList()
            BargeInStyle.DuckThenJudge, BargeInStyle.StopAtOnce ->
                if (bargeIn.started(at, reply, playingLine?.text.orEmpty())) {
                    // The caller may be correcting the result now playing. Its job is
                    // finished and cannot be replaced by a different outstanding job.
                    if (!handsFree.mayCorrect(at)) answeredDuringSpeech.clear()
                    interruptedJobs = sentTurns.keys.toSet()
                    playingJob?.let { (id, turn) -> answeredDuringSpeech[id] = turn }
                    listOf(CallAction.DuckPlayback, CallAction.ScheduleTick(at + BargeIn.DUCK_WATCHDOG_MS))
                } else emptyList()
        }
    }

    /** The stretch that ducked the reply is in, Burooj's own as far as the gate knows: [stretch] holds his words
     *  only. Nothing said, or only the reply's or a sounding cue's own words heard back ([cueWordsOnly], a part of a
     *  cue that [CueEcho] leaves, T-219), restore it. Anything else goes to the judge, or with "stop at once" cuts
     *  the reply at once (PR #42 round 2: the same guard as the judge's). */
    private fun bargedIn(at: Long, heard: CallEvent.SpeechSegment, cueWordsOnly: Boolean): List<CallAction> {
        val names = botNames()
        var stretch = heard
        // “No signal” may be a condition on a real request. Resolve an overlapping network
        // cue only for playback controls. Never make a new instruction from the remainder.
        val signal = Cue.NoSignal.phrase()
        if (mode == CallMode.Direct && soundedCues.any { it.phrase == signal && it.covers(heard.startedAt) }) {
            val control = CueEcho.strip(heard.transcript, signal, keepCondition = false)
            if (control != heard.transcript && control.isNotBlank()) {
                // Both the network cue and a few words from the playing reply can leak
                // into one segment. Only a verified caller can claim the reply's echo.
                if (InterruptionRules.echoOf(control, bargeIn.replyText, names, verified(heard))) return restore()
                if (InterruptionRules.backchannel(control)) {
                    // Acknowledgements cannot become a card answer or a new request.
                    if (settings.bargeIn != BargeInStyle.StopAtOnce) return restore()
                    stretch = heard.copy(transcript = "")
                } else {
                    networkStop(heard.transcript, signal, control, names)?.let { stretch = heard.copy(transcript = it) }
                }
            }
        }
        // With a voice enrolled, the gate has let only his voice this far: his words are never the reply's echo (round 3).
        val own = if (mode == CallMode.Live) gate != null else verified(stretch)
        if (heard.transcript.isBlank() || cueWordsOnly ||
            InterruptionRules.echoOf(stretch.transcript, bargeIn.replyText, names, own)) return restore()
        // Even an immediate cut can have a second stretch awaiting its own voice check.
        if (mode == CallMode.Direct) handsFree.awaitingInterruption(bargeIn.utterance)
        if (settings.bargeIn == BargeInStyle.StopAtOnce) {
            val decided = BargeIn.Decided(stretch, bargeIn.utterance, bargeIn.ducked)
            bargeIn.clear()
            return interrupted(at, decided, JudgeAnswer.Interruption.Stop)
        }
        val questionId = "$callId-judge-${++questionCount}"
        bargeIn.asked(questionId, at, stretch)
        return listOf(
            CallAction.AskJudge(questionId, JudgeQuestion.Interruption(stretch.transcript, names, verified(stretch))),
            CallAction.ScheduleTick(at + JUDGE_TIMEOUT_MS),
        )
    }

    // The recognizer can omit the cue's punctuation. Match its words, but keep a
    // network condition attached to a request (“Restart if there is no signal”).
    private fun networkStop(heard: String, signal: String, control: String, names: List<String>): String? {
        val end = InterruptionRules.stopPrefixLength(control, names)
        if (end == 0) return null
        val rest = InterruptionRules.withoutStop(control, names)
        if (rest.isBlank()) return control
        // “Stop the backup” is one instruction. A separate clause or a direct
        // question such as “stop what about Friday” can follow a playback stop.
        val separate = control.take(end).trimEnd().last() in ".,!?:;-"
        val followUp = cueWords(rest)
        val question = followUp.firstOrNull() in setOf("what", "who", "where", "why", "how", "which")
        if (!separate && !question) return null
        val cue = cueWords(signal)
        val words = heard.trim().split(Regex("\\s+"))
        if (cueWords(heard).take(cue.size) == cue) {
            // Remove just the leading cue. A second occurrence can be part of the question.
            return words.drop(cue.size).joinToString(" ")
        }
        if (cueWords(heard).takeLast(cue.size) != cue) return null
        if (control.last() in ".!?") return control
        // Without punctuation, a question can still stand alone. Never cut off
        // its condition or the object of a linking word (“what happens with …”).
        if (!question || followUp.size < 2 || followUp.any { it in setOf("if", "unless", "when") }) return null
        return control.takeUnless { followUp.last() in setOf("is", "has", "with", "shows", "about", "of", "for") }
    }

    /** Whether the own-voice gate has said [stretch] is Burooj's: a voice is enrolled, and the check heard his. */
    private fun verified(stretch: CallEvent.SpeechSegment): Boolean =
        mode == CallMode.Direct && gate != null && stretch.ownVoice == OwnVoice.Burooj

    /** The names a stop may come after ("Otto, stop"): the call's bots. */
    private fun botNames(): List<String> = (roster.map { it.name } + listOfNotNull(bot?.name)).distinct()

    private fun cueWords(text: String) = text.lowercase().split(Regex("\\s+"))
        .map { word -> word.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }

    /** Even a fragment of a spoken clip should not cut an unrelated reply. */
    private fun cueWordsOnly(words: String, startedAt: Long): Boolean {
        val said = soundedCues.filter { it.covers(startedAt) }.flatMap { cueWords(it.phrase) }.toSet()
        return cueWords(words).let { it.isNotEmpty() && said.containsAll(it) }
    }

    /** The reply's volume comes back, if it is the one that ducked; the stretch over it was nothing to act on. */
    private fun restore(): List<CallAction> {
        if (!bargeIn.active) return emptyList()
        val ducked = bargeIn.utterance.takeIf { bargeIn.ducked }
        bargeIn.clear()
        val resumed = if (playing != null && playing == ducked) listOf(CallAction.ResumePlayback) else emptyList()
        return if (mode == CallMode.Live) resumed else resumed + apply(now, handsFree.interruptionDecided(now))
    }

    /** A duck whose stretch's words never came: the reply's volume comes back ([BargeIn.DUCK_WATCHDOG_MS]). */
    private fun duckWatchdog(at: Long): List<CallAction> {
        val reply = bargeIn.watchdog(at) ?: return emptyList()
        return if (playing != null && playing == reply) listOf(CallAction.ResumePlayback) else emptyList()
    }

    /**
     * The judge (or the phone's rules, or "stop at once") said what [decided], spoken over a reply, was. "Stop" cuts
     * that reply if it still plays (never one that began after it), and what he asked for after the stop phrase is
     * his turn, as if said with no reply playing; anything else restores it.
     */
    private fun interrupted(at: Long, decided: BargeIn.Decided, answer: JudgeAnswer.Interruption): List<CallAction> {
        if (answer != JudgeAnswer.Interruption.Stop) {
            val resumed = if (decided.ducked && playing != null && playing == decided.utterance) listOf(CallAction.ResumePlayback) else emptyList()
            return if (mode == CallMode.Live) resumed else resumed + apply(at, handsFree.interruptionDecided(at))
        }
        val actions = mutableListOf<CallAction>()
        if (playing != null && playing == decided.utterance) {
            playing = null
            actions += CallAction.StopPlayback()
            holdReplies(at, decided.stretch.startedAt, complaint = false)
            // A card's reading he stopped is left on the phone, not read again (round 3).
            decided.utterance?.let { cards.stopped(at, it, decided.stretch.startedAt) }
        }
        // A verified name alone can interrupt playback and claim a hold. Only an actual stop
        // phrase retires the holds, including ones whose verdict is still outstanding.
        val stretch = decided.stretch
        val names = botNames()
        val speechOnly = mode == CallMode.Direct && CorrectionRules.stopsPlaybackOnly(stretch.transcript, names)
        val saidStop = mode == CallMode.Live || speechOnly || InterruptionRules.beginsWithStop(stretch.transcript, names)
        if (saidStop) {
            asides.stopped(stretch.startedAt, direct = mode == CallMode.Direct)
            if (mode == CallMode.Direct && guarded && verdicts.retireThrough(stretch.startedAt)) {
                // The old verdict can no longer send at End or settle a newer line. Let the new head proceed.
                actions += drain(at)
                if (ended) return actions
            }
        }
        if (!listening) return actions
        if (speechOnly) return actions + apply(at, handsFree.interruptionDecided(at, stretch), stretch)
        val stripped = InterruptionRules.withoutStop(stretch.transcript, names)
        val change = if (saidStop && mode == CallMode.Direct)
            CorrectionRules.playbackChange(stretch.transcript, names, stripped) else null
        val rest = change?.words ?: stripped
        // A stop's name cannot claim an earlier aside. Even a bare stop must release the
        // interruption wait and let subsequent speech be decided on its own merits.
        val marker = change?.marker
        val after = CorrectionRules.afterMarker(marker, rest)
        val nameOnly = saidStop && guarded && bot?.let { AsideGuard.bareName(after, botsFor(it)) } != null
        val words = if (nameOnly || after.isBlank()) "" else rest
        // The judge can finish after the report. Compare any repeat with when speech began.
        if (words.isNotBlank() && readDuringTurn.isNotEmpty()) turnFrom = minOf(turnFrom ?: stretch.startedAt, stretch.startedAt)
        if (mode == CallMode.Live) return if (words.isBlank()) actions
            else actions + apply(at, handsFree.admit(at, stretch.startedAt, stretch.endedAt, words))
        // Keep the owner even without a voice print. Removing the stop phrase must not
        // turn a correction for another bot into a stop of the bot reading this reply.
        val name = InterruptionRules.namedBeforeStop(stretch.transcript, names)
        // A verified address cuts a reply even without a stop phrase. Its name belongs to this request only.
        val protectTail = protectDirect && verified(stretch) &&
            (saidStop || bot?.let { callsByName(stretch.transcript, it) } == true)
        // The marker selects a job. It must not hide a following address ("no wait, Otto, ...").
        val prefix = HandsFreeTurns.StopPrefix(name, marker.takeUnless { nameOnly }, protectedStop = protectTail)
        return actions + apply(at, handsFree.interruptionDecided(at, stretch, words, prefix), stretch)
    }

    private fun awaitingAdmission(client: String): Boolean = verdicts.all.any { it.correction == client }

    private fun decidingSpeech(at: Long) = mode == CallMode.Direct && settings.handsFree &&
        (bargeIn.pendingSpeechAt != null || handsFree.mayCorrect(at))

    // A name may still claim a held change. Keep its target even across a lost start.
    private fun awaitingCorrection(client: String, at: Long) =
        awaitingAdmission(client) || asides.holdingTarget(client) || (sentTurns[client]?.handOff == false && decidingSpeech(at))

    // An answer must still play on time. Keep the job it answered in the candidate set
    // for the overlapping speech only. Never stop it or redirect its change to a survivor.
    private var interruptedJobs = emptySet<String>()
    private val answeredDuringSpeech = mutableMapOf<String, SentTurn>()

    private fun correctionChange(text: String, to: CallBot, began: Long): CorrectionRules.Change<String>? {
        val jobs = (sentTurns + answeredDuringSpeech).filter { it.value.bot.id == to.id && corrections.of(it.key) == null }
        val requests = jobs.mapValuesTo(mutableMapOf()) { it.value.text }
        // Fallback can move a report between playback IDs. Match the original job across
        // that move and a late verdict, but never stop a hand-off or reuse its correction.
        fun include(job: JobKey) {
            if (job.id == to.id) requests[job.client] = job.payload
        }
        playingWarning?.let(::include)
        unreadJobs.values.forEach(::include)
        readDuringTurn.forEach { (job, end) -> if (began <= end) include(job) }
        if (requests.isEmpty()) return null
        val names = botNames()
        val request = if (jobs.values.all { it.handOff }) CorrectionRules.afterRepeatedWait(text, names) else text
        val change = CorrectionRules.change(request, requests, names) ?: return null
        return if (change.target != null && sentTurns[change.target]?.handOff != false)
            CorrectionRules.Change(null) else change
    }

    /**
     * [turn] corrects [target], a request of [to]'s still going (T-313): its cards leave voice, and its run is stopped
     * by its id (one not yet started is stopped when it starts). A terminal event ends the wait.
     * It never authorises an automatic retry or replacement.
     */
    private fun correct(at: Long, to: CallBot, turn: JudgeQueue.Line, target: String, inTranscript: Boolean): List<CallAction> {
        lastActiveAt = at
        val actions = mutableListOf<CallAction>()
        if (!inTranscript) actions += append(TranscriptLine(at, Speaker.Burooj, turn.text))
        val pending = sentTurns[target]
        val finished = turn.finishedTarget ?: pending?.takeIf { it.settledBeforeRestart }?.completion?.let {
            JudgeQueue.FinishedTarget(it, null)
        }
        val current = directRun(to.id, target)
        val runId = finished?.run?.turnId ?: current
        if (finished == null) {
            if (runId == null) pending?.unpark(target)
            bindDirectRun(target, runId)
        }
        // Only admission takes the job. Later lines already waiting on this same job
        // must not become independent requests when its stop settles before their verdicts.
        for (line in verdicts.all) {
            if (line.correction == target || line.mentioned == target) line.correctionSuperseded = true
        }
        // A reply may already have played while the correction waited for a name.
        // Its cached end must still belong to this request in this stream epoch.
        val competing = to.id to target in disputedClients
        val disputed = finished != null && (current != finished.run.turnId || competing ||
            runEnds[to.id to finished.run.turnId] !== finished.run)
        if (disputed) {
            for ((key, owner) in runOwners) {
                if (key.first == to.id && owner == target) cards.excludeRun(to.id, key.second)
            }
        }
        actions += cards.replaced(at, to.id, target, runId)
        val correction = corrections.start(target, to, !CorrectionRules.cancelOnly(turn.correctionText, botNames()), at)
        // The recipient may still be connecting. In that case there is nothing to stop
        // and no completed run that could authorize use of a saved change.
        if (runId == null && (outgoing.remove(target) || withdrawUnsentDirect(target))) {
            proposal = null
            return actions + finishCorrection(correction, "I didn't send the original request.")
        }
        correction.canQuote = pending?.evidence == Evidence.Intact
        proposal = if (!disputed && !competing && protectDirect && guarded && correction.change && !offline && !cards.activePrompt &&
            to == bot && !turn.quiet && !verdicts.holding && !asides.holding) {
            Proposal(target, to, turn.text)
        } else null
        if (disputed) {
            // Never redirect this stop to a competing start. Keep the ordinary
            // warning and explicit reset path, even if the old finish replays.
            pending?.unpark(target)
            correction.turnId = runId
            correction.disputeTarget()
        } else if (finished != null) {
            val report = if (finished.announced && finished.run.outcome == "success") Corrections.FINISHED else Corrections.report(finished.run.outcome)
            return actions + finishCorrection(correction, report, end = finished.run)
        } else if (runId != null) {
            actions += stopOrReport(correction, runId)
            if (corrections.of(target) == null) return actions
        }
        return actions + CallAction.ScheduleTick(at + STOP_WAIT_MS) + CallAction.ScheduleTick(at + Corrections.RECOVERY_MS)
    }

    /** Only the service's record that the run is over can settle a correction here.
     * A signal can arrive while a tool is still acting. Keep tracking the original and exclude its cards. */
    private fun resolve(correction: Corrections.Pending, outcome: TurnStopOutcome, at: Long): List<CallAction> {
        if (correction.disputedTarget) return emptyList()
        correction.answered = true
        if (correction.timedOut && outcome != TurnStopOutcome.AlreadyFinished) return emptyList()
        when (outcome) {
            TurnStopOutcome.AlreadyFinished -> {
                // An unrelated notification can share the retired run's ID. Give the stream
                // one stop interval to attribute cached words before reporting without them.
                val early = correction.turnId?.let { earlyMessages[correction.bot.id to it] }
                if ((replies[correction.target] ?: early)?.latest?.text.isNullOrBlank())
                    return finishCorrection(correction, Corrections.finished(null))
                val deadline = at + STOP_WAIT_MS
                correction.finishDeadline = deadline
                return listOf(CallAction.ScheduleTick(deadline))
            }
            TurnStopOutcome.Stopping -> cards.tell(correction.bot, Corrections.SIGNALLED)
            TurnStopOutcome.Unknown -> cards.tell(correction.bot, Corrections.UNKNOWN)
        }
        return emptyList()
    }

    private fun reportCompletion(correction: Corrections.Pending, end: Corrections.End, reply: CompleteReply?): List<CallAction> {
        // A second start can dispute the run while the judge is still considering the change.
        val quote = reply?.takeIf { !end.disputed && end.outcome == "success" && correction.canQuote && !it.ambiguous }?.latest
            ?.takeIf { it.turnId != null && runOwners[it.botId to it.turnId] == correction.target }
        return finishCorrection(correction, Corrections.report(end.outcome), quote, end)
    }

    private fun finishCorrection(
        correction: Corrections.Pending, report: String, quote: RunEvent.BotMessage? = null,
        end: Corrections.End? = null,
    ): List<CallAction> {
        // A rival can lose its owner while we wait for the stop target.
        // The surviving run's end says nothing about that rival's effects.
        if (correction.bot.id to correction.target in disputedClients)
            cards.competingRun(correction.bot.id, correction.target)
        proposal?.takeIf { it.target == correction.target }?.let { saved ->
            saved.end = end
            if (!saved.canReuse()) proposal = null
        }
        // A late result still matters, but cannot replace a newer warning or reopen old instructions.
        if (correction.released || !correction.change) cards.tell(correction.bot, report, quote, end, correction.target)
        else cards.reportChange(correction.bot, report, correction.target, quote = quote, end = end,
            offer = { !cards.activePrompt && proposal?.let { it.target == correction.target && it.canReuse() } == true })
        // Its run's later words, its reply included, are never spoken.
        correction.turnId?.let { earlyMessages.remove(correction.bot.id to it) }
        val timing = sentTurns[correction.target]?.timing
        forget(correction.target)
        readyReplies.remove(correction.target)
        corrections.done(correction)
        discardUnclaimedReplies(correction.bot.id)
        return listOfNotNull(timing?.let { CallAction.RecordTiming(it.copy(outcome = TimingOutcome.Unspoken)) })
    }

    /** Stops with no answer after [STOP_WAIT_MS]: their outcome isn't known (T-313). */
    private fun stopsUnanswered(at: Long) {
        for (pending in corrections.missing(at)) {
            pending.warned = true
            if (proposal?.target == pending.target) proposal = null
            cards.reportChange(pending.bot, Corrections.RECOVERY, pending.target)
        }
        for (pending in corrections.overdue(at, STOP_WAIT_MS)) {
            pending.timedOut = true
            cards.tell(pending.bot, Corrections.UNKNOWN)
        }
    }

    /** A watched line is decided (T-298): one the gate turns away is taken back; one it lets through is acknowledged
     *  now ("heard you" waited for this, so it never plays for a line taken back), and has its reply spoken if that
     *  is already in. */
    private fun watchDecided(at: Long, line: JudgeQueue.Line, sent: JudgeQueue.Sent, answer: JudgeAnswer.Addressed): List<CallAction> {
        // A line that reached the bot is taken back, never held: its tool may have run, so no claim sends it again
        // (#48 round 1, Opus N3).
        if (heldBack(answer, sent.bot, sent)) return takeBack(sent)
        if (gate?.admitsTurn(answer, at) == false) return takeBack(sent)
        val heard = if (line.quiet) emptyList() else cue(Cue.HeardYou)
        val timing = heldTimings.remove(sent.clientTurnId)?.let { listOf(CallAction.RecordTiming(it)) }.orEmpty()
        untrackedStarts.remove(sent.clientTurnId)
        return heard + timing + if (sentTurns[sent.clientTurnId]?.parked == true) speakReply(at, sent.clientTurnId) else emptyList()
    }

    /** [sent]'s turn was meant for someone in the room: stop its run, drop its reply and its line (T-298). Not a
     *  turn for a bot, so it has no timing. */
    private fun takeBack(sent: JudgeQueue.Sent): List<CallAction> {
        // Its run is stopped by its id (T-301). Even once completed: a completion may be a follow-up's (T-320), and
        // "already finished" is the route's own answer. Not yet started: stopped when it starts.
        val turnId = (sentTurns[sent.clientTurnId]?.backendId ?: untrackedStarts[sent.clientTurnId])
            ?.takeIf { runOwners[sent.bot.id to it] == sent.clientTurnId }
        // No id yet, tracked or not (a send reported failed may still have been taken): stopped when it starts (T-342).
        val stop = if (turnId != null) listOf(CallAction.StopBotTurn(sent.bot, turnId))
        else emptyList<CallAction>().also { takenBack[sent.clientTurnId] = sent.bot }
        untrackedStarts.remove(sent.clientTurnId)
        heldTimings.remove(sent.clientTurnId)
        timedOut.remove(sent.clientTurnId)
        forget(sent.clientTurnId)
        // Its own "no answer" goes with it: the line it was about is off the screen (N5).
        if (unansweredTurn == sent.clientTurnId) unanswered = null
        return listOf(CallAction.TakeBackTurn(sent.bot, sent.clientTurnId, sent.line)) + stop
    }

    // A bot can leave the roster after the question went out. Its answer grants no
    // authority to the current bot. The current bot itself can predate the first roster.
    private fun unavailableAddress(answer: JudgeAnswer.Addressed): Boolean =
        mode == CallMode.Direct && guarded && answer.botId != null && answer.botId != bot?.id &&
            roster.none { it.id == answer.botId }

    /** [head], held, was spoken to [answer]'s bot (null: to no bot by name). Move the call if that is another bot of
     *  the roster, and send the turn. With the own-voice gate, a turn it turns away is dropped instead (T-216). */
    private fun decided(at: Long, head: JudgeQueue.Line, answer: JudgeAnswer.Addressed): List<CallAction> {
        if (excludedAtFallback(head)) return emptyList()
        // The roster may have changed while the judge was placing this line.
        if (unclearRecipient(head.text)) return repeatRecipient()
        if (unavailableAddress(answer)) {
            asides.clear()
            gate?.close()
            return if (answer.toABot) cue(Cue.RepeatRequest) else emptyList()
        }
        // Held with the gate open, or while lines are already held: "who was that for?" covers his run of words.
        if (!head.farewell && (gate?.open == true || asides.holding) && bot?.let { heldBack(answer, it) } == true) {
            question?.retire()
            return holdBack(at, head)
        }
        if (gate?.admitsTurn(answer, at) == false) {
            question?.retire()
            return emptyList()
        }
        if (head.farewell) return farewell(at, head.text)
        val botId = answer.botId
        val actions = mutableListOf<CallAction>()
        val to = roster.firstOrNull { it.id == botId }
        if (to != null && to.id != bot?.id) {
            handsFree.breakCorrection(at)
            bot = to
            actions += CallAction.SwitchBot(to)
            actions += cue(Cue.Switching, to)
        }
        // A line placed for a bot says what it wants itself: the held lines go, as for a named one (#48 round 3, Sonnet).
        asides.clear()
        bot?.let {
            actions += if (mode == CallMode.Live) liveDispatch(at, it, head, settledAddress = answer)
            else dispatch(at, it, head)
        }
        return actions
    }

    /**
     * Settle Direct lines as before. End cannot supply a missing Live address verdict
     * or hand a new job to the sender. Return the number of requests to report as unsent.
     */
    private fun settleForTheEnd(at: Long, actions: MutableList<CallAction>): Int {
        val current = bot ?: return 0
        // Where an unnamed line goes: the bot the last request went to. Null once a line for another bot
        // stays here, until a named one goes. No earlier bot may get words that followed that name.
        var recipient: CallBot? = current
        var unsent = 0
        var awaitingName = asides.holding
        for (line in verdicts.all.toList()) {
            val sent = line.sent
            if (sent != null) {
                val answer = line.answer ?: continue
                if (gate?.admitsTurn(answer, at) == false) actions += takeBack(sent)
                continue
            }
            // The judge's word if it is in (a "for the room" waiting behind an earlier verdict: Opus N3), else the rules'.
            // The judge never answered: only a line that calls a bot by name goes (T-312).
            val answer = line.answer
                ?: byTheRules(line, current).copy(fallback = noVerdict)
            if (unavailableAddress(answer)) {
                recipient = null
                continue
            }
            if (!line.farewell && heldBack(answer, current)) {
                awaitingName = true
                continue
            }
            // End cannot promote a name still queued behind a possible aside to an independent turn.
            if (mode == CallMode.Direct && guarded && awaitingName && AsideGuard.bareName(line.text, botsFor(current)) != null) {
                recipient = null
                continue
            }
            // The gate still decides whether it goes at all (T-216).
            if (gate?.admitsTurn(answer, at) == false) continue
            val addressed = roster.firstOrNull { it.id == answer.botId } ?: current
            if (answer.botId != null && addressed.id != recipient?.id) recipient = null
            // The call is ending anyway: a held farewell only keeps its place in the transcript.
            if (line.farewell) {
                actions += append(TranscriptLine(at, Speaker.Burooj, line.text))
                continue
            }
            if (mode == CallMode.Live || beganInLive(line)) {
                if (!line.quiet && AskOrChangeRules.decide(line.text, (roster + addressed).map { it.name },
                        addressed.name, liveReadTools) == AskVerdict.Ask) unsent++
                continue
            }
            val to = if (answer.botId == null) recipient else addressed
            if (to == null) {
                if (!line.quiet) unsent++
                continue
            }
            // Never turn a held correction into an independent request on End.
            if (line.correctionBotId != null || blocksEndCorrection(line, addressed)) continue
            // What the current bot could not take as an answer or a repeat cannot go to another bot instead.
            if (to.id != addressed.id && (blocksEndCorrection(line, to) || blocksEndRedirect(at, line, addressed))) continue
            val dispatched = dispatch(at, to, line, correcting = false)
            actions += dispatched
            if (dispatched.any { it is CallAction.SendVoiceTurn }) recipient = to
        }
        return unsent
    }

    private fun blocksEndCorrection(line: JudgeQueue.Line, to: CallBot): Boolean =
        corrections.waiting(to.id) != null ||
            correctionChange(line.correctionText, to, line.spokenFrom ?: line.spokenAt) != null

    private fun blocksEndRedirect(at: Long, line: JudgeQueue.Line, to: CallBot): Boolean =
        blocksDirectForHandOff(to) || alreadySent(to, line.text, line.spokenFrom ?: line.spokenAt) ||
            cards.staleAnswer(line.spokenFrom ?: at, to, line.text) ||
            !cards.freshAfterReport(to, line, botsFor(to))

    /** Recognition or the addressing verdict can settle a Live line after the switch. */
    private fun beganInLive(turn: JudgeQueue.Line) =
        leftLiveAt?.let { (turn.spokenFrom ?: turn.spokenAt) <= it } == true

    private fun needsFreshRequest(verdict: AskVerdict, text: String, to: CallBot) = when (verdict) {
        AskVerdict.Ask -> AskOrChangeRules.containsOptionalLookup(text) || AddressingRules.unquoted(text) != text
        AskVerdict.Talk -> !AskOrChangeRules.canTransferConversation(text, to.name)
        AskVerdict.Unsure, AskVerdict.Mixed, AskVerdict.Choice -> true
    }

    private fun excludedAtFallback(turn: JudgeQueue.Line) =
        beganInLive(turn) && (turn.quiet || AskOrChangeRules.withdrawn(turn.text))

    /** Send [turn] to [to] as one voice turn, or in live mode to the live voice (T-225). With [watch], the judge is
     *  asked about it as it goes (T-298); never in live mode, where nothing goes to the bot to take back.
     *  [transferredLine] is the existing transcript entry when an unanswered Live turn falls back to Direct. */
    private fun dispatch(
        at: Long, to: CallBot, turn: JudgeQueue.Line, watch: Boolean = false, transferredLine: TranscriptLine? = null,
        correcting: Boolean = true, claimed: Boolean = false,
    ): List<CallAction> {
        val inTranscript = transferredLine != null
        if (mode == CallMode.Live) return liveDispatch(at, to, turn)
        if (excludedAtFallback(turn)) return emptyList()
        if (beganInLive(turn) && !availableForLive(to)) return cue(Cue.RepeatRequest)
        if (!inTranscript) interruptedQuestion?.let { (lostAt, name) ->
            val start = turn.spokenFrom ?: turn.spokenAt
            // Only a new turn retires the lost prompt. A quiet echo or a long pause cannot do so.
            if (start > lostAt && !turn.quiet) interruptedQuestion = null
            if (answersPassQuestion(turn.text, name)) return cue(Cue.RepeatRequest)
        }
        val liveAsk = if (beganInLive(turn)) {
            val names = (roster + to).map { it.name }
            val verdict = AskOrChangeRules.decide(turn.text, names, to.name, liveReadTools)
            if (needsFreshRequest(verdict, turn.text, to)) return cue(Cue.RepeatRequest)
            verdict == AskVerdict.Ask
        } else false
        // After fallback, Direct must not re-submit a Live job that may already have taken effect.
        val began = turn.spokenFrom ?: turn.spokenAt
        if (alreadySent(to, turn.text, began)) {
            val notice = if (unreadWhenSpoken(to, turn.text, began))
                "I didn't send that again. Please check the earlier result." else checkFirst(to)
            lostResults.addLast(LostResult(to, notice, at))
            return nextReply(at)
        }
        // A Direct turn can interrupt the running job or overtake the next one while
        // the previous result waits for Talk to finish. Ask for a fresh request in both cases.
        if (blocksDirectForHandOff(to)) {
            if (turn.quiet) return emptyList()
            val notice = "${to.name} may still be working. I didn't send that. Please ask again once the job finishes."
            lostResults.addLast(LostResult(to, notice, at))
            return nextReply(at)
        }
        val waiting = corrections.waiting(to.id)
        val saved = proposal
        proposal = null
        val command = CorrectionRules.followUp(turn.text)
        if (command != null && (!correcting || !command.named(turn.text, to) || offline || turn.quiet ||
                gate?.open == false || turn.addressingText != turn.text)) return cue(Cue.RepeatRequest)
        if (waiting != null) {
            // Keep the client id for late starts and cards. Reset is local and never starts work.
            if (command == CorrectionRules.FollowUp.Reset && waiting.warned &&
                cards.resetAfterWarning(to.id, waiting.target, turn.spokenFrom, at)) {
                waiting.released = true
                cards.tell(to, "I didn't send anything. Name me with a new request.")
            } else if (waiting.warned) {
                cards.repeatWarning(to, turn.spokenFrom)
            } else cards.tell(to, "I'm still waiting on that stop. I didn't send another request.")
            return emptyList()
        }
        if (command == CorrectionRules.FollowUp.Reset) return cue(Cue.RepeatRequest)
        if (turn.correctionSuperseded) {
            cards.tell(to, "I didn't apply that second change to the earlier request. Please say what you want now.")
            return emptyList()
        }
        val reuse = command == CorrectionRules.FollowUp.Use
        if (reuse && (saved == null || saved.bot != to || !saved.canReuse() || watch || !guarded || !listening ||
                cards.activePrompt || cards.hasOpenCard(to.id) || working(to) ||
                cards.heardReport(to.id, saved.target)?.let { heard ->
                    turn.spokenFrom != null && turn.spokenFrom > heard && at <= heard + Corrections.REUSE_MS
                } != true)) return cue(Cue.RepeatRequest)
        if (correcting && !reuse) {
            // Preserve ambiguity through the addressing verdict or a name claim. Sending
            // this as an ordinary turn could itself interrupt the running job.
            val change = if (turn.correctionBotId != null) CorrectionRules.Change(turn.correction)
                else correctionChange(turn.correctionText, to, began)
            if (change != null && (change.target == null || watch)) {
                cards.tell(to, "I didn't stop or send anything. Say which request you want to change.")
                return emptyList()
            }
            val target = change?.target
            if (target != null) {
                // A missing or different job is never permission to start a separate request.
                if (sentTurns[target]?.bot?.id != to.id && turn.finishedTarget?.run?.botId != to.id) return cue(Cue.RepeatRequest)
                return correct(at, to, turn, target, inTranscript)
            }
        }
        // Also covers a late verdict, a held line claimed by a bare name and settlement at End.
        if (cards.staleAnswer(turn.spokenFrom ?: at, to, turn.text)) return emptyList()
        if (!cards.freshAfterReport(to, turn, botsFor(to))) return emptyList()
        val payload = if (reuse) checkNotNull(saved).words else turn.text
        // The speaker changed during recognition or admission. Keep an admitted Live
        // job on its one-shot transport and reconcile its result under the same id.
        if (liveAsk) {
            val record = if (inTranscript) emptyList() else listOf(append(TranscriptLine(at, Speaker.Burooj, turn.text)))
            return record + handOff(at, to, payload)
        }
        // A watched line must not count its own run as earlier work on a no_judge verdict.
        val neededName = watch && needsName(to)
        val clientTurnId = "$callId-turn-${++turnCount}"
        outgoing += clientTurnId
        lastActiveAt = at
        val timing = TurnTiming(clientTurnId, to.id, turn.speechEndedAt, turn.endedAt, sentAt = at,
            firstAudioAt = null, outcome = TimingOutcome.Spoken)
        if (protectDirect) correctionPermit(to.id)?.let { uninterruptedRequests[to.id to clientTurnId] = it }
        val permit = if (reuse) {
            val change = checkNotNull(saved)
            queuedChanges[clientTurnId] = change
            checkNotNull(change.permit)
        } else null
        trackOverlap(to.id, clientTurnId)
        sentTurns[clientTurnId] = SentTurn(to, payload, lastHeardAt = at, timing = timing, quiet = turn.quiet)
        val line = TranscriptLine(at, Speaker.Burooj, turn.text, clientTurnId.takeIf { !claimed && eligibleForWords(turn, to) },
            directRequestId = clientTurnId)
        if (line.turnId != null) placedEnd = turn.speechEndedAt
        // [quiet]: made only of speech heard while a cue sounded, so likely the cue itself: no "heard you" for it.
        // A watched line's "heard you" waits for its verdict ([watchDecided]).
        val actions = (if (turn.quiet || watch) emptyList() else cue(Cue.HeardYou)) + listOfNotNull(
            if (inTranscript) null else append(line),
            CallAction.SendVoiceTurn(to, payload, clientTurnId, permit, transferredLine),
        )
        if (!watch) return actions
        turn.sent = JudgeQueue.Sent(clientTurnId, to, line, neededName)
        return actions + ask(at, turn, to)
    }

    // Only a named turn or a positive, non-fallback verdict can supply words. A failed or
    // disabled judge can let an unnamed line through in Live without ever establishing its target.
    private fun eligibleForWords(turn: JudgeQueue.Line, to: CallBot): Boolean {
        if (gate == null || turn.quiet) return false
        val verdict = turn.answer
        if (verdict != null && verdict.fallback == null)
            return verdict.toABot && (verdict.botId == null || verdict.botId == to.id)
        return AddressingRules.addressed(turn.text, to.id, botsFor(to)).botId == to.id
    }

    private fun append(line: TranscriptLine): CallAction = CallAction.AppendTranscript(line)

    private fun conflictingOwner(edit: RunEvent.BotMessage): Boolean {
        fun conflicts(m: RunEvent.BotMessage?) = m != null && m.botId == edit.botId &&
            m.messageId == edit.messageId && m.turnId != edit.turnId
        return cards.hasQuote(::conflicts) || replies.values.any { conflicts(it.latest) } ||
            earlyMessages.values.any { conflicts(it.latest) } ||
            timedOut.values.any {
                it.botId == edit.botId && it.messageAtTimeout?.id == edit.messageId && it.run != edit.turnId
            } ||
            liveTurns.any { conflicts(it.relay?.reply) } || lostResults.any { conflicts(it.reply) } || conflicts(playingReport?.result?.reply)
    }

    private fun withdraw(deletion: RunEvent.MessageDeleted, disputed: Boolean = false): List<CallAction> {
        withdrawn += deletion.botId to deletion.messageId
        fun matches(m: RunEvent.BotMessage?) = m?.botId == deletion.botId && m.messageId == deletion.messageId
        earlyMessages.values.forEach { it.withdraw(deletion, disputed) }
        replies.values.forEach { it.withdraw(deletion, disputed) }
        return revokeReadings(::matches)
    }

    private fun revokeReadings(matches: (RunEvent.BotMessage?) -> Boolean): List<CallAction> {
        cards.withdrawQuotes(matches)
        return revokeHandOffReadings(matches)
    }

    private fun revokeHandOffReadings(matches: (RunEvent.BotMessage?) -> Boolean): List<CallAction> {
        // Leave the parked turn in order. Without its words it will warn before a retry.
        replies.entries.removeAll { (client, reply) ->
            val turn = sentTurns[client]
            turn?.handOff == true && turn.parked && matches(reply.latest)
        }
        // A claimed reading keeps its callback slot. It cannot clear repeat protection
        // or create a second reading if Live fails while synthesizing the first.
        liveTurns.removeAll { turn ->
            val relay = turn.relay ?: return@removeAll false
            if (!matches(relay.reply)) return@removeAll false
            turn.retired = true
            relay.pending.withdraw()
        }
        lostResults.removeAll { matches(it.reply) }
        if (!matches(playingReport?.result?.reply)) return emptyList()
        // A late Finished for this utterance must never release its retry key.
        playing = null
        startedReading = null
        return listOf(CallAction.StopPlayback())
    }

    // A missed withdrawal can invalidate words even when the finish is confirmed.
    // Cover both sides of correction admission. Ordinary Direct conversation is unchanged.
    private fun lostEvidence(botId: String, completeNewEpoch: Boolean = false): List<CallAction> {
        timedOut.entries.removeAll { it.value.botId == botId }
        uninterruptedRequests.entries.removeAll { (key, permit) ->
            if (key.first != botId) false else {
                permit.revoke()
                true
            }
        }
        if (proposal?.bot?.id == botId) proposal = null
        for (turn in sentTurns.values) {
            if (turn.bot.id != botId) continue
            // A replay from zero covers the new process only. A hand-off still in transit
            // may reach it, but no unread result from the old process can carry over.
            turn.evidence = if (completeNewEpoch && turn.handOff && !turn.parked &&
                turn.backendId == null && turn.evidence != Evidence.Incomplete
            ) Evidence.NeedsFreshStart else Evidence.Incomplete
        }
        corrections.replayGap(botId)
        return revokeReadings { it?.botId == botId }
    }

    private fun run(event: CallEvent.Run): List<CallAction> {
        return when (val run = event.event) {
            is RunEvent.HandOffAccepted -> {
                sentTurns[run.clientTurnId]?.takeIf { it.bot.id == run.botId && it.awaitingReceipt && !it.parked }?.let {
                    it.awaitingReceipt = false
                    if (it.backendId == null) progress(run.clientTurnId, it, event.at)
                }
                emptyList()
            }
            is RunEvent.TurnStarted -> {
                if (run.turnId.isBlank()) return emptyList()
                val client = run.clientTurnId
                val key = run.botId to run.turnId
                if (!recordOwner(key, client)) {
                    fun belongs(m: RunEvent.BotMessage?) = m?.botId == run.botId && m.turnId == run.turnId
                    clientFor(run.botId, run.turnId)?.let { bound ->
                        if (sentTurns[bound]?.handOff == true) replies.remove(bound)
                    }
                    // A stop addresses only bot and run. Never route one on a disputed start.
                    return revokeReadings(::belongs)
                }
                if (client != null) startedRuns.add(key)
                // A turn taken back before it started: stop it now that it has an id (T-301).
                client?.let { takenBack[it] }?.takeIf { it.id == run.botId }?.let { bot ->
                    takenBack.remove(client)
                    earlyMessages.remove(key)
                    return listOf(CallAction.StopBotTurn(bot, run.turnId))
                }
                val turn = client?.let { sentTurns[it] }
                if (turn != null) {
                    if (turn.bot.id != run.botId || turn.parked) return emptyList()
                    turn.retireDisputedStart(client)
                    if (!turn.handOff && turn.backendId != null && turn.backendId != run.turnId) turn.awaitingOwner = true
                    if (turn.backendId != null || clientFor(run.botId, run.turnId) != null) return emptyList()
                    if (turn.needsDirectStart) {
                        // A start can race the next tick. A pending stop still needs its target.
                        if (turn.startExpired(event.at) && !awaitingCorrection(client, event.at) &&
                            corrections.of(client) == null) return unansweredRun(event.at, client, turn)
                        earlyMessages.remove(key)
                        turn.needsDirectStart = false
                    }
                    turn.backendId = run.turnId
                    turn.refusedBeforeStart = false
                    // A clientless finish may have arrived before this start.
                    // Resolve its saved reply even if the rival has already gone.
                    if (!turn.handOff && key in runEnds) turn.awaitingOwner = true
                    if (turn.evidence == Evidence.NeedsFreshStart) turn.evidence = Evidence.Intact
                    progress(client, turn, event.at)
                    earlyMessages.remove(key)?.let { replies[client] = it }
                } else if (client != null && verdicts.watching(client)) {
                    untrackedStarts[client] = run.turnId
                }
                emptyList()
            }
            is RunEvent.MessageDeleted -> withdraw(run)
            is RunEvent.BotMessage -> {
                if (run.botId to run.messageId in withdrawn) return emptyList()
                // Chat replaces a completed message by bot and message ID. A change
                // of run (including loss of the ID) disqualifies both versions.
                if (run.complete && conflictingOwner(run)) {
                    return withdraw(RunEvent.MessageDeleted(run.botId, run.messageId), disputed = true)
                }
                val turnId = run.turnId?.takeIf { it.isNotBlank() } ?: return emptyList()
                val client = clientFor(run.botId, turnId)
                // A later revision cannot earn the earlier observation. It can
                // still invalidate that report anywhere before playback finishes.
                val revoked = if (run.complete) revokeReadings { prior ->
                    prior?.botId == run.botId && prior.turnId == turnId &&
                        (prior.messageId != run.messageId || run.seq == null || run.seq <= 0 ||
                            prior.seq == null || run.seq > prior.seq || prior.disputedBy(run))
                } else emptyList()
                val key = run.botId to turnId
                val previous = if (client != null) replies[client] else earlyMessages[key]
                // The finish fixes the reply, including silence, even when it
                // precedes the start. Later drafts can only invalidate a quote.
                if (key in runEnds) {
                    if (run.complete) previous?.checkLateDraft(run)
                    return revoked
                }
                if (client != null) {
                    val turn = sentTurns.getValue(client)
                    if (turn.parked) return revoked
                    progress(client, turn, event.at)
                }
                if (run.complete) {
                    // Even an empty first revision occupies its position. A later replay
                    // cannot fill that position with an independently unobserved claim.
                    if (previous?.latest == null || run.text.isNotBlank() || previous.latest?.messageId == run.messageId) {
                        val reply = CompleteReply(run.copy(text = run.text.trim()), previous)
                        if (client != null) replies[client] = reply else earlyMessages[key] = reply
                    }
                }
                revoked
            }
            is RunEvent.Tool -> toolRan(event.at, run)
            // Only the call's own bot's cards are read out; another bot's wait on the phone (T-218).
            is RunEvent.ApprovalRequested, is RunEvent.QuestionAsked ->
                bot?.takeIf { it.id == run.botId }?.let { cards.requested(event.at, it, run) }.orEmpty()
            is RunEvent.CardClosed -> cards.closed(event.at, run.botId, run.requestId, run.answer)
            is RunEvent.AnswerNotTaken -> cards.notTaken(event.at, run.botId, run.requestId, run.locked)
            is RunEvent.TurnCompleted -> {
                val turn = run.clientTurnId?.let { sentTurns[it] }
                if (run.turnId != null && turn?.needsDirectStart == true && turn.bot.id == run.botId) {
                    // Don't claim an unstarted run. A rival claim can still dispute an existing owner.
                    return if (run.botId to run.turnId in runOwners) checkFinish(run) else emptyList()
                }
                val revoked = checkFinish(run)
                revoked + lateReply(run) + turnCompleted(event.at, run)
            }
            is RunEvent.ReplayGap -> lostEvidence(run.botId)
            is RunEvent.BackendRestarted -> {
                // A complete Direct reply may be waiting on the judge or the
                // speaker. Check it before clearing the old ownership records.
                // Detach its run ID so reuse cannot claim a new job or its words.
                for ((client, turn) in sentTurns) {
                    if (turn.bot.id != run.botId || turn.handOff) continue
                    if (!turn.parked) {
                        turn.needsDirectStart = turn.backendId == null && !turn.awaitingOwner &&
                            corrections.of(client) == null && client !in queuedChanges && !turn.startExpired(event.at)
                        continue
                    }
                    if (!turn.settledBeforeRestart) {
                        turn.settledBeforeRestart = !run.replayGap && turn.evidence == Evidence.Intact &&
                            replyForRelease(client) != null
                        if (!turn.settledBeforeRestart) replies.remove(client)
                    }
                    turn.backendId = null
                }
                earlyMessages.keys.removeAll { it.first == run.botId }
                runOwners.keys.removeAll { it.first == run.botId }
                finishes.keys.removeAll { it.first == run.botId }
                runEnds.keys.removeAll { it.first == run.botId }
                overlaps.remove(run.botId)
                startedRuns.removeAll { it.first == run.botId }
                addressedEnds.removeAll { it.first == run.botId }
                for (turn in sentTurns.values) if (turn.bot.id == run.botId) turn.awaitingOwner = false
                val revoked = lostEvidence(run.botId, completeNewEpoch = !run.replayGap)
                revoked + cards.restarted(event.at, run.botId) + sentTurns.filter { (client, turn) ->
                    turn.bot.id == run.botId && !turn.parked && !turn.needsDirectStart && !awaitingCorrection(client, event.at)
                }
                    .flatMap { (client, turn) ->
                        // A known run ended with that backend. A request still in flight might reach the new one.
                        if (turn.handOff && turn.backendId != null) return@flatMap noAnswer(event.at, client, MissingResult.Unconfirmed)
                        unansweredRun(event.at, client, turn)
                    }
            }
        }
    }

    /** Fresh evidence supersedes a warning that has not yet been spoken. Only unfinished turns
     *  get here, so a result already queued for playback keeps its place. */
    private fun progress(client: String, turn: SentTurn, at: Long) {
        turn.lastHeardAt = at
        // A matching run also proves receipt when the HTTP answer was lost.
        turn.awaitingReceipt = false
        if (turn.handOff) {
            readyReplies.remove(client)
            if (turn.backendId != null) lastActiveAt = at
        }
    }

    /**
     * Any tool event keeps its turn alive (a bot can run tools for minutes without a message). The
     * first tool a turn starts says "working", later ones don't repeat it; with cues off it says
     * nothing and the turn isn't marked, so a "done" never follows a "working" that wasn't heard.
     */
    private fun toolRan(at: Long, run: RunEvent.Tool): List<CallAction> {
        val client = run.turnId?.let { clientFor(run.botId, it) } ?: return emptyList()
        val turn = sentTurns.getValue(client)
        if (turn.parked) return emptyList()
        progress(client, turn, at)
        // A hand-off's progress goes to the live voice silently, with no cue over its voice (T-226).
        if (turn.handOff && mode == CallMode.Live) {
            return if (run.finished) emptyList() else listOf(CallAction.PassContextToLiveVoice("${turn.bot.name} is working.", spoken = false))
        }
        // A quiet turn (likely a cue's own echo) says nothing, not even "working": the bot's tool would be
        // heard again as the next turn, one backend turn per loop.
        if (run.finished || !settings.cues || turn.working || turn.quiet) return emptyList()
        // Not for a line the judge may yet hear as meant for the room (PR #34 round 2, N2).
        if (verdicts.watching(client)) return emptyList()
        turn.working = true
        return cue(Cue.Working)
    }

    /** Say [text] in [to]'s voice, as that bot (T-218: a card read out). */
    private fun speak(at: Long, to: CallBot, text: String, cutIfDucked: Boolean = false): List<CallAction> {
        val utteranceId = "$callId-say-${++utteranceCount}"
        playing = utteranceId
        lastActiveAt = at
        val line = TranscriptLine(at, Speaker.Bot(to.id), text)
        playingLine = line
        return listOf(append(line), CallAction.Speak(utteranceId, text, to.voice, cutIfDucked))
    }

    private fun checkFinish(run: RunEvent.TurnCompleted): List<CallAction> {
        val id = run.turnId?.takeIf { it.isNotBlank() } ?: return emptyList()
        // A finish rejected for routing can still dispute the owner before admission.
        // A finish without a client ID relies on the existing binding.
        val key = run.botId to id
        val disputed = run.clientTurnId != null && !recordOwner(key, run.clientTurnId)
        if (run.clientTurnId != null && !disputed) addressedEnds.add(key)
        val prior = run.seq?.let { finishes.putIfAbsent(run.botId to it, run) }
        val conflict = prior != null && prior != run
        if (conflict) {
            // Neither version can establish ownership. Keep the dispute through
            // a late start or an identical replay of the first finish.
            prior?.turnId?.let { disputeRun(run.botId to it) }
            disputeRun(key)
        }
        // Direct can quote a bot's words without the destination evidence needed
        // for a marked report. A matching replay must not remove that quotation.
        fun invalidates(report: RunEvent.BotMessage) = report.botId == run.botId && when (report.turnId) {
            id -> conflict || disputed || run.outcome != "success"
            else -> conflict && report.turnId == prior?.turnId
        }
        // Observe both orders before routing can discard a second end for a parked
        // or retired turn. Rejection can release only an undisputed reply.
        val end = runEnds.getOrPut(key) { Corrections.End(run.botId, id, run.outcome) }
        if (end.outcome != run.outcome || (key in runOwners && runOwners[key] == null)) end.dispute()
        if (end.disputed && proposal?.end === end) proposal = null
        cards.withdrawQuotes(::invalidates)
        if (mode != CallMode.Live && handOffCount == 0) return emptyList()
        return revokeHandOffReadings { report ->
            report != null && (invalidates(report) || (report.botId == run.botId &&
                report.turnId == id && run.verifiedResultSeq != report.seq))
        }
    }

    private fun turnCompleted(at: Long, run: RunEvent.TurnCompleted): List<CallAction> {
        // Only a local send failure can end a turn without a backend ID.
        if (run.turnId?.isBlank() == true) return emptyList()
        if (run.turnId == null && run.outcome != "failure") return emptyList()
        // Completion can beat start or arrive after the ordinary reply wait. Check
        // both identities before consuming an early message or releasing a correction.
        val mapped = run.turnId?.let { corrections.byTurn(run.botId, it)?.target ?: clientFor(run.botId, it) }
        // A competing start may have arrived second and never become the
        // active binding. Its finish still belongs in the ownership decision.
        val client = run.clientTurnId ?: mapped ?: run.turnId?.let { runOwners[run.botId to it] }?.takeIf {
            sentTurns[it]?.handOff == false
        }
        if (mapped != null && mapped != client) return emptyList()
        val correction = client?.let { corrections.of(it) }
        if (correction?.disputedTarget == true) return emptyList()
        val turn = client?.let { sentTurns[it] }
        if (client == null || (turn == null && correction == null)) {
            discardUnclaimedReplies(run.botId)
            return emptyList()
        }
        if ((correction?.bot ?: turn?.bot)?.id != run.botId || turn?.parked == true) return emptyList()
        if (run.turnId == null) {
            // A local failure cannot stop a correction or undo the evidence of a Live start.
            if (correction != null || (turn?.handOff == true && turn.backendId != null)) return emptyList()
            if (awaitingCorrection(client, at)) {
                if (turn != null && !turn.handOff && turn.backendId == null && !turn.awaitingOwner)
                    turn.refusedBeforeStart = true
                return emptyList()
            }
        } else {
            val key = run.botId to run.turnId
            val owned = runOwners[key] == client
            if (owned && correction?.turnId == null && turn?.handOff != true &&
                directRun(run.botId, client) != run.turnId) {
                turn?.awaitingOwner = true
                return emptyList()
            }
            if (owned) turn?.retireDisputedStart(client)
            val expected = correction?.turnId ?: turn?.backendId
            if (expected != null && expected != run.turnId) return emptyList()
            if (!owned) {
                if (turn?.handOff == true) return unansweredRun(at, client, turn)
                // A dispute after a confirmed end can withdraw its words. An
                // already disputed run cannot supply that end in the first place.
                if (correction != null && correction.turnId == null) return emptyList()
                // Legacy Direct can receive an explicitly addressed answer
                // before its start. Never infer that address from a disputed
                // binding, or let it settle a correction or overlapping work.
                if (correction == null && (run.clientTurnId == null || key !in earlyMessages ||
                        turn?.backendId != null || turn?.awaitingOwner == true || awaitingCorrection(client, at) ||
                        overlaps[run.botId].orEmpty().any { it.peer(client) != null })) return emptyList()
            }
            turn?.backendId = run.turnId
        }
        val end = run.turnId?.let { runEnds.getValue(run.botId to it) }
        val early = run.turnId?.let { earlyMessages.remove(run.botId to it) }
        if (correction == null) {
            if (turn?.handOff == true) readyReplies.remove(client)
            else {
                turn?.awaitingOwner = false
                // An explicitly addressed legacy answer can play immediately
                // without a binding, but cannot establish a reusable finish.
                turn?.completion = end?.takeIf { runOwners[it.botId to it.turnId] == client }
            }
            if (early != null) replies.putIfAbsent(client, early)
            return completed(at, run, client)
        }
        // The same result settles the correction whether it beats or follows the stop response.
        // Completion can identify the job before turn.started. Release only the other jobs' cards.
        if (end == null) return emptyList()
        val ready = if (correction.turnId == null) cards.replaced(at, run.botId, client, end.turnId) else emptyList()
        return ready + reportCompletion(correction, end, replies[client] ?: early)
    }

    private fun completed(at: Long, run: RunEvent.TurnCompleted, client: String): List<CallAction> {
        val turn = sentTurns.getValue(client)
        if (turn.handOff) {
            val reply = replies[client]
            // A failed run with an ID may have left effects behind.
            if (run.outcome != "success") return noAnswer(at, client,
                if (run.turnId != null) MissingResult.Unconfirmed else MissingResult.Failed)
            if (turn.evidence != Evidence.Intact) return noAnswer(at, client, MissingResult.Unconfirmed)
            val finalMessage = reply?.latest
            if (finalMessage == null || finalMessage.text.isBlank() || reply.ambiguous ||
                run.verifiedResultSeq == null || run.verifiedResultSeq <= 0 || run.verifiedResultSeq != finalMessage.seq
            ) {
                return noAnswer(at, client, MissingResult.Unconfirmed)
            }
        }
        return completeReply(at, client, turn, run.outcome)
    }

    private fun completeReply(at: Long, client: String, turn: SentTurn, outcome: String): List<CallAction> {
        val reply = replies[client]?.latest?.text
        // Ordinary Direct still plays v0 replies. Keep the actual outcome for any pending correction.
        if (!directReplyOutcome(outcome) || reply.isNullOrBlank()) {
            // Only a local refusal has no run. Once the bot started it could already have acted,
            // even if it then failed or finished with no words.
            val missing = if (turn.backendId == null) MissingResult.Failed else MissingResult.Unconfirmed
            if (!awaitingAdmission(client) && !decidingSpeech(at)) return noAnswer(at, client, missing)
            // As for a parked reply, admission needs the actual result. On rejection the
            // original gets its usual NoAnswer instead, once, through nextReply.
            turn.parked = true
            turn.missingResult = missing
            if (client !in readyReplies) readyReplies.addLast(client)
            return emptyList()
        }
        // The judge hasn't yet said the turn was for a bot: its reply waits (T-298).
        if (verdicts.watching(client)) {
            sentTurns[client]?.parked = true
            return emptyList()
        }
        return speakReply(at, client)
    }

    /** A new hand-off outcome always joins the queue, even if it can play in this same event. */
    private fun queueReply(client: String): List<CallAction> {
        if (client !in readyReplies) readyReplies.addLast(client)
        return emptyList()
    }

    // Another start or finish can dispute the binding while the words
    // wait behind another speaker. End and playback must agree on attribution.
    private fun replyForRelease(client: String): RunEvent.BotMessage? {
        val turn = sentTurns[client] ?: return null
        val message = replies[client]?.latest ?: return null
        if (turn.missingResult != null || turn.completion?.disputed == true) return null
        if (turn.parked && !turn.handOff && !turn.settledBeforeRestart) {
            val id = message.turnId ?: return null
            if (turn.completion == null) return null
            if (runEnds[turn.bot.id to id] !== turn.completion || directRun(turn.bot.id, client) != id) return null
        }
        return message
    }

    /** Speak [client]'s turn's reply, which is in; after the reply playing now, if one is (N1: never cut it). */
    private fun speakReply(at: Long, client: String): List<CallAction> {
        // A deletion between completion and the next pause leaves no answer to read.
        val message = replyForRelease(client) ?: return noAnswer(at, client, MissingResult.Unconfirmed)
        val reply = message.text
        val turn = sentTurns[client] ?: return emptyList()
        if (playing != null || talking() || heldBack(at, client) ||
            awaitingAdmission(client) || reportPending(client) || (turn.handOff && !turn.parked)) {
            turn.parked = true
            return queueReply(client)
        }
        // The phone reads a hand-off's result only once its run has finished (T-226).
        if (turn.handOff && mode == CallMode.Live) {
            val to = forget(client) ?: return emptyList()
            unanswered = null
            lastActiveAt = at
            val reading = relay(at, to, message)
            turn.job?.let { unreadJobs[liveTurns.last().id] = it }
            return listOf(append(TranscriptLine(at, Speaker.Bot(to.id), reply))) + reading + nextHandOff(at, to)
        }
        val utteranceId = "$callId-say-${++utteranceCount}"
        if (!turn.handOff && decidingSpeech(at)) answeredDuringSpeech[client] = turn
        val to = forget(client, utteranceId) ?: return emptyList()
        turn.job?.let { unreadJobs[utteranceId] = it }
        val actions = speakReply(at, to, reply, turn.timing, turn.working, utteranceId = utteranceId, report = message.takeIf { turn.handOff })
        if (!turn.handOff && (protectDirect || CorrectionRules.tracksAction(turn.text, botNames()))) playingJob = client to turn
        return actions + nextHandOff(at, to)
    }

    /** Say [reply] in [to]'s voice, and put it in the transcript under its name unless it is there ([inTranscript]). */
    private fun speakReply(
        at: Long, to: CallBot, reply: String, timing: TurnTiming?, worked: Boolean, inTranscript: Boolean = true,
        utteranceId: String = "$callId-say-${++utteranceCount}",
        report: RunEvent.BotMessage? = null,
    ): List<CallAction> {
        playing = utteranceId
        val speech = CallAction.Speak(utteranceId, reply, to.voice, verifiedResult = report != null)
        if (report != null) playingReport = DirectReport(speech, LostResult(to, reply, at, report, readingId = utteranceId))
        if (timing == null || timing.clientTurnId == latestDirectTurn) unanswered = null
        lastActiveAt = at
        // Only an ordinary Direct reply has a matching turn. A warning or recovered Live
        // result cannot supply feedback words for the preceding exchange.
        val line = TranscriptLine(at, Speaker.Bot(to.id), reply, timing?.clientTurnId)
        playingLine = line
        if (timing != null) awaitingAudio[utteranceId] = timing
        else waits.directReading(utteranceId, to.id, at)
        // "Done" closes a "working": a quick answer has neither.
        return (if (worked && report == null) cue(Cue.Done) else emptyList()) + listOfNotNull(
            if (inTranscript) append(line) else null,
            speech,
        )
    }

    /** The own-voice gate closes once the conversation has been quiet long enough (T-216). A turn
     *  being said, held, sent or answered, or a reply playing, is not quiet. */
    private fun gateQuiet(at: Long) {
        if (!listening) return
        val busy = speaking || awaitingReply || verdicts.holding || liveTurns.isNotEmpty() || handsFree.pending().isNotEmpty()
        gate?.quiet(at, busy)
    }

    /**
     * Ten minutes with nothing said to a bot: the call is forgotten (T-293; provisional). What restarts the quiet: a
     * turn sent and awaited, a reply playing, the press of Talk, a push-to-talk turn being recognised, the turn being
     * said in a hands-free call with no voice enrolled, and, with one enrolled, any stretch the own-voice gate admits
     * as his (in [segment]). Speech the gate hasn't judged yet, and a turn waiting for the judge, hold the end off
     * until they are decided, without restarting it; talk the gate turns away doesn't count at all. One exception: a
     * line sent at once and only then turned away (T-298) counted while it was out, a few seconds at most.
     *
     * Push-to-talk with Talk on: the front reports nothing between the press and the release, so talk and a forgotten
     * Talk look the same. Talk on holds the end off for [TALK_ON_CEILING_MS] of live time after the press, then the
     * call ends. A phone call's hold stops both clocks, until [HOLD_CEILING_MS].
     */
    private fun idleEnd(at: Long): List<CallAction> {
        heldSince?.let { since -> return if (at - since >= HOLD_CEILING_MS) end(at, EndReason.Idle) else emptyList() }
        val talkOn = !settings.handsFree && gateOpen
        val talkOnFor = if (talkOn) at - talkOnFrom else 0L
        val turnUnderWay = when {
            settings.handsFree -> gate == null && handsFree.inProgress
            talkOn -> talkOnFor < TALK_ON_CEILING_MS
            else -> windowOpenedAt != null
        }
        // Talk can hold a warning as well as a result. Silence counts from the last evidence,
        // even if the caller never releases Talk to let the warning play (T-293).
        val sentInUse = sentTurns.any { (client, turn) ->
            if (talkOn || turn.warned) !turn.parked && !turn.awaitingReceipt && !turn.silentAt(at, client)
            else true
        }
        // A queued Live reply cannot progress behind a forgotten Talk.
        if (sentInUse || (!talkOn && liveTurns.isNotEmpty()) || speaking || turnUnderWay) {
            // The call is being used: the quiet starts again when this is over.
            lastActiveAt = at
            return emptyList()
        }
        if (talkOn) return end(at, EndReason.Idle)
        val undecided = verdicts.holding || (settings.handsFree && handsFree.inProgress)
        return if (!undecided && at - lastActiveAt >= IDLE_END_MS) end(at, EndReason.Idle) else emptyList()
    }

    private fun phoneHold(event: CallEvent.PhoneHold): List<CallAction> {
        val since = heldSince
        if (event.held) {
            // A yes after another conversation cannot answer the offer heard before it.
            question?.takeIf { it.asked }?.retire()
            if (since == null) heldSince = event.at
        } else if (since != null) {
            // The quiet starts again where the hold found it: the live quiet before the hold, or none if something
            // (a reply finishing) happened during it. Counting it from lastActiveAt + the hold would count twice.
            lastActiveAt = event.at - (since - lastActiveAt).coerceAtLeast(0)
            // Talk-on's ceiling counts live time only: the part of the hold since the press doesn't count.
            talkOnFrom += (event.at - maxOf(since, talkOnFrom)).coerceAtLeast(0)
            heldSince = null
            liveQuietSince = event.at
        }
        return emptyList()
    }

    private fun tick(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        // Keep context through recognition and queued verdicts. Only the time of the
        // last spoken word decides eligibility in claim().
        val queued = verdicts.firstHeld
        val through = if (mode == CallMode.Direct) {
            minOf(at, queued?.spokenAt ?: at, turnUnderWaySince() ?: at, bargeIn.pendingSpeechAt ?: at)
        } else minOf(at, queued?.endedAt ?: at, bargeIn.pendingAt ?: at)
        asides.expired(through)
        // The audio front never said the turn was over: send what was heard.
        val closed = windowClosedAt
        if (!gateOpen && closed != null && at - closed >= END_OF_TURN_TIMEOUT_MS) actions += endOfTurn(at)
        // That turn was a "bye": the call is over, and its turns still out were timed as its end.
        if (ended) return actions
        for ((client, turn) in sentTurns.entries.toList()) {
            // A pending correction needs the original's identity even across a start or
            // quiet timeout. On rejection the unchanged deadline applies at the next tick.
            if (turn.parked || awaitingCorrection(client, at)) continue
            // A run waiting on Burooj's answer to a card is waiting on him, not lost (T-218).
            if (!turn.needsDirectStart && cards.holds(turn.bot.id, at)) {
                turn.lastHeardAt = at
                continue
            }
            if (turn.silentAt(at, client)) actions += unansweredRun(at, client, turn)
        }
        return actions
    }

    /** Silence cannot prove failure, even after a receipt. Wait for matching evidence without resending. */
    private fun unansweredRun(at: Long, client: String, turn: SentTurn): List<CallAction> {
        if (!turn.handOff) {
            // The POST can outlast the start window. Only a request still waiting for the
            // first stream can be withdrawn here. Corrections have their own delivery reports.
            val uncertain = !turn.refusedBeforeStart && corrections.of(client) == null && client !in queuedChanges &&
                (turn.backendId != null || !withdrawUnsentDirect(client))
            if (uncertain && turn.evidence == Evidence.Intact && !turn.awaitingOwner && !turn.needsDirectStart) {
                timedOut[client] = TimedOut(turn.bot.id, turn.backendId, replies[client]?.finalId())
            }
            return noAnswer(at, client, if (uncertain) MissingResult.Unconfirmed else MissingResult.Failed)
        }
        if (turn.warned) return emptyList()
        // Leave the run open to evidence while its warning waits behind the card or Talk.
        return queueReply(client)
    }

    private fun checkFirst(to: CallBot) =
        "I can't confirm whether ${to.name} finished that job. Please check before repeating it."

    private fun warn(at: Long, to: CallBot, job: JobKey): List<CallAction> =
        if (mode == CallMode.Live) relay(at, to, reply = null, warning = job)
        else readResult(at, LostResult(to, checkFirst(to), at, warning = job))

    private fun noAnswer(at: Long, client: String, result: MissingResult): List<CallAction> {
        lastActiveAt = at
        // A turn the judge still watches may yet be taken back, and forgetting it forgets its run's id: keep the id (B1).
        if (verdicts.watching(client)) sentTurns[client]?.backendId?.let { untrackedStarts[client] = it }
        // A quiet turn (likely a cue's echo) plays no cue at all: its "no signal" would leak back as the next
        // quiet turn, and so on for as long as the backend keeps failing.
        val quiet = sentTurns[client]?.quiet == true
        val timing = sentTurns[client]?.timing
        val handOff = sentTurns[client]?.handOff == true
        // Choose the output only when the hand-off can be heard.
        val held = sentTurns[client]?.takeIf { handOff && !it.parked }
        if (held != null) {
            held.missingResult = result
            held.parked = true
            return queueReply(client)
        }
        val warned = sentTurns[client]?.warned == true
        val holdCue = heldBack(at, client)
        val uncertainJob = if (result == MissingResult.Unconfirmed) sentTurns.getValue(client).job else null
        if (uncertainJob != null) unconfirmedJobs += uncertainJob
        // A restart or quiet timeout can fall between the final text and the matching completion.
        corrections.of(client)?.let { pending ->
            val id = pending.turnId
            if (id != null) replies[client]?.let { earlyMessages[pending.bot.id to id] = it }
        }
        val to = forget(client) ?: return emptyList()
        if (uncertainJob != null) {
            val warning = if (warned) emptyList() else warn(at, to, uncertainJob)
            return warning + nextHandOff(at, to)
        }
        // Only a definitive refusal before a hand-off started reaches this branch.
        if (handOff) {
            val report = if (mode == CallMode.Live) relay(at, to, reply = null) else readResult(at, refusal(to, client, at))
            return report + nextHandOff(at, to)
        }
        if (client == latestDirectTurn) {
            unanswered = to
            unansweredTurn = client
        }
        val actions = mutableListOf<CallAction>()
        if (result == MissingResult.Unconfirmed) actions += CallAction.CheckBeforeRepeating(client)
        actions += CallAction.NoAnswer(to, client)
        timing?.let {
            val noAnswer = it.copy(outcome = TimingOutcome.NoAnswer)
            if (verdicts.watching(client)) heldTimings[client] = noAnswer else actions += CallAction.RecordTiming(noAnswer)
        }
        // Talk can already be recording when the deadline fires. Keep the notice on its row
        // without playing into that microphone, over another reply or over a locked card.
        val silent = holdCue && quietAfterComplaint
        if (settings.cues && !offline && !quiet && !talking() && !cards.activePrompt && !silent) {
            val notice = if (result == MissingResult.Unconfirmed)
                CallAction.PlayCue(Cue.DeliveryUncertain, warningFor = client)
            else CallAction.PlayCue(Cue.NoSignal, warningFor = client)
            if (holdCue || speaking || waitingForSpeech(at)) deferredNotices.addLast(notice)
            else actions += notice
        }
        return actions + nextHandOff(at, to)
    }

    /** Stops tracking [client]'s turn; anything that arrives for it later is ignored. */
    private fun forget(client: String, utteranceId: String? = null): CallBot? {
        val turn = sentTurns.remove(client) ?: return null
        if (!turn.handOff && bargeIn.active && client in interruptedJobs) answeredDuringSpeech[client] = turn
        turn.completion?.let { asides.finished(client, JudgeQueue.FinishedTarget(it, utteranceId)) }
        replies.remove(client)
        discardUnclaimedReplies(turn.bot.id)
        return turn.bot
    }

    // A delayed verdict on an earlier stretch can clear the turn buffer while the
    // next stretch is still being said. A missing segment has the usual upper bound.
    private fun waitingForSpeech(at: Long) = bargeIn.pendingSpeechAt != null ||
        (settings.handsFree && speechStartedAt?.let { it > lastSegmentEnd && at - it < BargeIn.DUCK_WATCHDOG_MS } == true)

    private fun playback(event: CallEvent.Playback): List<CallAction> {
        // A reply beginning or ending is the exchange still going: the idle quiet counts from it (T-220).
        lastActiveAt = event.at
        var reading: CallAction.AppendTranscript? = null
        if (event.utteranceId == playing) {
            asides.playback(event)
            cards.reportPlayback(event)
            if (event.state == PlaybackState.Started) {
                directAudioStarted = true
                reading = cards.startedReading(event.utteranceId)
                if (event.utteranceId in unreadJobs) startedReading = event.utteranceId
                question?.asked = false
                // A yes can now be for this reply. Only the card's own reading
                // can arm it, regardless of which mode the call started in.
                cards.interveningReply(event.utteranceId)
            } else {
                if (event.state == PlaybackState.Finished && startedReading == event.utteranceId)
                    finishedReading(event.utteranceId, event.at)
                startedReading = null
                playing = null
            }
        }
        cards.playback(event.at, event.utteranceId, event.state)
        // The reply's first audio, or its end without any: its turn's timings are complete.
        val recorded = awaitingAudio.remove(event.utteranceId)?.let { timing ->
            listOf(CallAction.RecordTiming(
                if (event.state == PlaybackState.Started) timing.copy(firstAudioAt = event.at)
                else timing.copy(outcome = TimingOutcome.Unspoken),
            ))
        }.orEmpty()
        return listOfNotNull(reading) + recorded + nextReply(event.at)
    }

    /** Push-to-talk, and Burooj has the talk control down or the turn he said is still being recognised: no reply plays over
     *  him; the ones in wait until [endOfTurn] (T-342, N4). Hands-free is not held: its gate stays open the whole call, and a playing reply is ducked when he speaks (T-217). */
    private fun talking(): Boolean = !settings.handsFree && (gateOpen || windowOpenedAt != null)

    // A protected Live turn can still be waiting for its addressee after the microphone buffer clears.
    private fun holdHandOff() = speaking || talking() || heldSince != null || (settings.handsFree && handsFree.inProgress) ||
        (mode == CallMode.Live && protectDirect && verdicts.holding)

    // A replacement can finish while the stop warning is playing. Its answer cannot
    // overtake the original outcome, or “that run failed” sounds like the new job.
    private fun reportPending(client: String) = sentTurns[client]?.let { cards.reportPending(it.bot.id) } == true

    /** The next reply that was waiting for the one playing to end (N1). */
    private fun nextReply(at: Long): List<CallAction> {
        if (!holdHandOff() && liveTurns.isEmpty()) lostResults.firstOrNull { !heldBack(at, it.sentAt) }?.let { result ->
            lostResults.remove(result)
            return readResult(at, result)
        }
        // Local reports use the Live playback queue. A Direct reading owns the speaker until it ends.
        val actions = mutableListOf<CallAction>()
        while (playing == null && !talking()) {
            // One held back by a stop keeps its place; a later one may play first (T-355).
            val client = readyReplies.firstOrNull { id ->
                val turn = sentTurns[id] ?: return@firstOrNull true
                !heldBack(at, id) && !awaitingAdmission(id) && !reportPending(id) &&
                    (if (turn.handOff) !holdHandOff() else turn.missingResult == null || !decidingSpeech(at))
            } ?: break
            readyReplies.remove(client)
            val turn = sentTurns[client] ?: continue
            // An unfinished run has only a warning here. Its message alone cannot establish success.
            val missing = turn.missingResult
            actions += when {
                !turn.parked && turn.job != null -> {
                    turn.warned = true
                    lastActiveAt = at
                    warn(at, turn.bot, turn.job)
                }
                missing != null -> noAnswer(at, client, missing)
                else -> speakReply(at, client)
            }
        }
        return actions
    }

    private fun holdReplies(at: Long, startedAt: Long, complaint: Boolean) {
        replyHold.stopped(at)
        quietAfterComplaint = complaint
        if (mode == CallMode.Direct) {
            quietThrough = maxOf(quietThrough, startedAt)
            // StopCues cancels sounds on the player. A complaint also cancels any still here.
            if (complaint) deferredNotices.clear()
        }
    }

    /**
     * A reply waits if its request was sent before a cut or finished before the interruption started.
     * Compare speech to the start: “stop, what about Friday?” ends later and can get its answer immediately.
     * A turn begun inside the hold keeps a waiting reply back until it renews the hold, up to the minute cap.
     */
    private fun heldBack(at: Long, client: String): Boolean {
        val turn = sentTurns[client] ?: return false
        val spokenAt = turn.timing?.let { it.speechEndedAt ?: it.turnEndedAt }
        return heldBack(at, turn.sentAt, spokenAt)
    }

    private fun heldBack(at: Long, sentAt: Long, spokenAt: Long? = null): Boolean =
        (sentAt < replyHold.stoppedAt || (spokenAt != null && spokenAt <= quietThrough)) &&
            (replyHold.holds(at) || replyHold.during(at, turnUnderWaySince()))

    /** When the hands-free turn Burooj is saying now began, or null when he isn't mid-turn. */
    private fun turnUnderWaySince(): Long? = when {
        !settings.handsFree -> null
        handsFree.wordsPending -> turnFrom ?: handsFree.stretchSince
        else -> handsFree.stretchSince
    }

    private fun end(at: Long, reason: EndReason): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        val heldJobs = settleForTheEnd(at, actions)
        asides.clear()
        // A live turn the voice was asking about starts nothing: only Burooj's yes would have started it (T-226).
        question = null
        // End cannot release several jobs into an interruptible bot or reorder their POSTs.
        // Already started jobs continue. The phone reports only the count of those left behind.
        val unsent = queuedHandOffs.size + heldJobs
        queuedHandOffs.clear()
        // Keep queued replies on the screen. Only these Direct replies are known never to
        // have gone to the speaker. Leave them unlinked to feedback, as before.
        readyReplies.forEach { client ->
            val turn = sentTurns[client]?.takeIf { it.parked && it.missingResult == null } ?: return@forEach
            replyForRelease(client)?.let {
                actions += append(TranscriptLine(at, Speaker.Bot(turn.bot.id), it.text, unplayedAtEnd = !turn.handOff))
            }
        }
        // Turns whose reply hasn't begun to play keep their timings too (T-214).
        sentTurns.values.forEach { turn -> turn.timing?.let { actions += CallAction.RecordTiming(it.copy(outcome = TimingOutcome.CallEnded)) } }
        liveTurns.filter { !it.heard }.forEach { turn -> turn.timing?.let { actions += CallAction.RecordTiming(it.copy(outcome = TimingOutcome.CallEnded)) } }
        awaitingAudio.values.forEach { actions += CallAction.RecordTiming(it.copy(outcome = TimingOutcome.CallEnded)) }
        awaitingAudio.clear()
        // A watched turn's verdict never came: it counts as it was (T-342).
        heldTimings.values.forEach { actions += CallAction.RecordTiming(it) }
        heldTimings.clear()
        if (gateOpen) {
            gateOpen = false
            actions += CallAction.CloseGate
        }
        if (playing != null) {
            playing = null
            actions += CallAction.StopPlayback()
        }
        // Said and cuts already removed their slots. First audio alone supplies no words to save.
        for (turn in liveTurns) if (turn.eligibleForHistory()) actions += turn.keepCaller()
        liveTurns.clear()
        actions += CallAction.EndCall(reason, unsent)
        // Replies held for Talk or a stop are dropped with the call, their words already in the transcript above: the
        // engine says nothing after the end (Opus on #53, N1).
        readyReplies.clear()
        ended = true
        active = false
        return actions
    }

    companion object {
        // A stream position identifies one revision. A replay may repeat its words, never change them.
        private fun RunEvent.BotMessage.disputedBy(copy: RunEvent.BotMessage) =
            seq != null && seq == copy.seq && text != copy.text.trim()

        /** The audio front keeps a little audio from before speech onset (soniqo's pre-speech
         *  ring), so a segment may start up to this long before the gate opened. */
        const val SEGMENT_HEAD_MS = 600L

        /** How long after the release the turn is sent without the audio front's end-of-turn
         *  signal. The front's own settle wait is about 6 s at most. */
        const val END_OF_TURN_TIMEOUT_MS = 10_000L

        /** How long the backend has to start a sent turn before it counts as unanswered. */
        const val TURN_START_TIMEOUT_MS = 20_000L

        /** How long a started turn may go without any event before it counts as unanswered.
         *  Generous, because a bot can run tools for a while without a message. */
        const val TURN_QUIET_TIMEOUT_MS = 180_000L

        /** The longest a cue is taken to sound without reporting its end (the longest is about 2 s). */
        const val CUE_MAX_MS = 4_000L

        /** How long after a cue or reply the recogniser may still hear it (speech detection and spotter lag). */
        const val ECHO_TAIL_MS = 600L
        const val RECENT_CUES = 4

        /**
         * A stretch longer than this is not a cue's echo. The longest cue, "Needs a yes or no.", has five
         * words, but the limit stays four: five would also take a real five-word request that begins in a
         * cue window for an echo, and it would get no cues; the whole five-word cue is matched by [CueEcho]
         * on its own words, whatever this limit is.
         */
        const val MAX_ECHO_WORDS = 4

        /** How long a turn that names another bot waits for the judge before the phone's rules
         *  decide where it goes (T-215). */
        const val JUDGE_TIMEOUT_MS = 4_000L

        /** How long a correction waits for its stop's answer before it counts as not known (T-313). Provisional. */
        const val STOP_WAIT_MS = 3_000L

        /** How long the live voice has to begin its reply before the call counts it as refused, for want of a
         *  network, and carries on in direct mode (T-225). Provisional. */
        const val LIVE_REPLY_TIMEOUT_MS = 8_000L

        /** A whole local buffer can take over 20 s on a locked phone (T-212).
         *  Bound a stalled render separately. This never extends consent. */
        private const val LOCAL_SPEECH_TIMEOUT_MS = 30_000L

        /**
         * How long "Want me to pass that to Otto?" stands, from the line it is about (PR #45 round 3). The voice asks
         * within a few seconds of that line and he answers in his next turn; 30 s covers a long reply before the
         * question and a pause before his answer, and no more: a yes later than that is about something else.
         */
        const val CONFIRM_MS = 30_000L

        /** Ten minutes with nothing said to a bot ends the call (T-220; spec user story 10). */
        const val IDLE_END_MS = 10 * 60 * 1_000L

        /** A phone call that holds the call this long ends it, as a forgotten call, with no warning (T-293; provisional). */
        const val HOLD_CEILING_MS = 2 * 60 * 60 * 1_000L

        /** Push-to-talk's Talk left on this long after its press ends the call, as a forgotten call (T-293; provisional). */
        const val TALK_ON_CEILING_MS = 30 * 60 * 1_000L
    }
}
