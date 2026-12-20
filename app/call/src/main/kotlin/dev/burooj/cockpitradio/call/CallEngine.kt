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
 *  - Both sides land in the call transcript. Nothing else is kept.
 *
 * Cues (T-219): the engine says what Burooj should hear by ear, as [CallAction.PlayCue], at the
 * state changes it already has. Heard you: a turn is sent. Working: the bot starts its first tool
 * in a turn. Done: that turn's reply is ready, if Working was cued. Switching: the judge says
 * Burooj addressed another bot of the call's roster (T-215 owns the rest of that rule). Needs a
 * yes or no: the bot asks for an approval. Switching to direct mode: live mode lost (T-225 owns
 * the rest of that rule). No signal: the network went, or a turn got no answer. With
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
 * unanswered requests transfer. Nothing the live voice says starts a hand-off (ADR 0002; T-226 adds
 * hand-offs, started by the engine through the judge).
 */
class CallEngine(private val callId: String) {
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

    private fun currentRun(botId: String, turnId: String): Boolean {
        val client = backendTurns[turnId] ?: return false
        return sentTurns[client]?.bot?.id == botId && corrections.of(client) == null && corrections.waiting(botId) == null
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
        if (correctionChange(request, owner) == null) return null
        return HandsFreeTurns.StopPrefix(prefix.botName.takeIf { named == null }, "wait")
    }

    // A known judge can require a name even with Open selected for a missing chain.
    private fun separateCompletedTurn(): Boolean =
        mode == CallMode.Direct && guarded && (judgeHeard || settings.withoutJudge != WithoutJudge.Open)

    /** Requests being corrected while their runs still go (T-313). */
    private val corrections = Corrections()

    // The phrase requests another normal turn. It can never answer a bot's question or approval.
    private class Proposal(val target: String, val bot: CallBot, val words: String)
    private var proposal: Proposal? = null

    private fun expireProposal(event: CallEvent) {
        val saved = proposal ?: return
        val heard = cards.heardReport(saved.bot.id, saved.target)
        if (cards.activePrompt || (heard != null && event.at > heard + Corrections.REUSE_MS) || when (event) {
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

    /** The bots the call can move to (T-215). */
    private var roster = emptyList<CallBot>()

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

    /** Turns whose reply is in and may be spoken, waiting for the reply playing now to end (PR #34 round 2, N1). */
    private val readyReplies = ArrayDeque<String>()

    /** After a stop, replies to turns sent before it wait for a gap (T-355): he stopped one, and likely wants quiet. */
    private val replyHold = StopHold()

    /** The current listening window: open from [windowOpenedAt] until [windowClosedAt]. While it
     *  is closed but [windowOpenedAt] is still set, the turn is being recognised. */
    private var gateOpen = false
    private var windowOpenedAt: Long? = null

    /** Hands-free: when the speech of the turn being said began, so a card knows whether it was said after its reading (T-218). */
    private var turnFrom: Long? = null
    private var windowClosedAt: Long? = null
    private val heard = mutableListOf<String>()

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
    private var utteranceCount = 0

    /** A turn sent and not yet answered: who it went to, whether the backend started it, and when
     *  the call last heard anything about it. [timing] is its timings so far (T-214). [quiet]: made only
     *  of what a cue's echo can be, so no cue is played for it (T-219). */
    private class SentTurn(
        val bot: CallBot,
        /** What was asked: a correction names its request by these words (T-313). */
        val text: String,
        var started: Boolean,
        var lastHeardAt: Long,
        val timing: TurnTiming,
        var working: Boolean = false,
        val quiet: Boolean = false,
        /** Its reply is in, and waits for the judge's answer about the turn before it is spoken (T-298). */
        var parked: Boolean = false,
        /** A real completion without speech, retained only until a correction is decided. */
        var silentOutcome: String? = null,
        var completion: RunEvent.TurnCompleted? = null,
    )

    /** Replies asked to play, by utterance id, with their turn's timing, until the first audio (T-214). */
    private val awaitingAudio = linkedMapOf<String, TurnTiming>()

    /** Turns sent and not yet completed, by client turn id. */
    private val sentTurns = linkedMapOf<String, SentTurn>()

    /** Backend turn id to client turn id, for the turns this call sent. */
    private val backendTurns = mutableMapOf<String, String>()

    /** The latest complete bot message of each of this call's turns, by client turn id. */
    private val replies = mutableMapOf<String, String>()

    /** Complete messages for backend turns not (yet) known to be this call's: the stream may carry
     *  a turn's message before its TurnStarted. Dropped when such a turn completes. */
    private val earlyMessages = mutableMapOf<Pair<String, String>, String>()

    private var playingJob: Pair<String, SentTurn>? = null
    private var playing: String? = null
        set(value) {
            playingJob = null
            field = value
        }

    /** Live mode (T-225): turns given to the live voice and not yet answered in words, oldest first. */
    private class LiveTurn(
        val id: String, val bot: CallBot, val line: TranscriptLine, val timing: TurnTiming,
        val mayTransfer: Boolean, val listed: Boolean,
    ) {
        val text get() = line.text
        var heard = false
    }

    private val liveTurns = ArrayDeque<LiveTurn>()
    private var liveCount = 0

    /** The live voice's audio is playing. */
    private var liveSpeaking = false

    /** When the live voice last finished a reply: a turn queued behind it waits from here, not from when it was sent. */
    private var liveQuietSince = 0L

    /** The provider refused: the call moves to direct mode at the next gap between turns. */
    private var liveLost = false

    /** A reply of either kind is being heard: the bot's, or the live voice's. */
    private val speaking: Boolean get() = playing != null || liveSpeaking

    private var unanswered: CallBot? = null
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

    val status: CallStatus
        get() = when {
            !active -> CallStatus()
            // Hands-free the gate stays open, so listening is what's left when nothing else is on.
            settings.handsFree && gateOpen -> when {
                speaking -> CallStatus(speaking = true)
                sentTurns.isNotEmpty() || verdicts.holding || liveTurns.isNotEmpty() -> CallStatus(asking = true)
                // Until Burooj speaks again ([CallEvent.SpeechStarted]).
                unanswered != null -> CallStatus(unanswered = unanswered)
                gate?.open == false -> CallStatus(gateClosed = true)
                else -> CallStatus(talking = true)
            }
            gateOpen -> CallStatus(talking = true)
            windowOpenedAt != null -> CallStatus(recognising = true)
            speaking -> CallStatus(speaking = true)
            sentTurns.isNotEmpty() || verdicts.holding || liveTurns.isNotEmpty() -> CallStatus(asking = true)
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
        if (ended) return emptyList()
        if (!active && event !is CallEvent.CallStarted) return emptyList()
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
        val actions = words + waits.saw(event, rules(input))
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
        val actions = when (event) {
            is CallEvent.CallStarted -> start(event)
            is CallEvent.TalkPressed -> talkPressed(event)
            is CallEvent.TalkReleased -> talkReleased(event)
            is CallEvent.SpeechSegment -> segment(event)
            is CallEvent.EndOfTurn -> endOfTurn(event.at)
            is CallEvent.Run -> run(event)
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
                    if (playing == null && gate == null) unanswered = null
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
                listening -> apply(event.at, handsFree.keyword(event.at, event.keyword, replyPlaying = speaking, cueSince = cueWindowStart(event.at)))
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
                    val actions = it + judgeTimedOut(event.at) + liveTimedOut(event.at) + cards.tick(event.at) + duckWatchdog(event.at)
                    stopsUnanswered(event.at)
                    actions + nextReply(event.at)
                }.let { if (!ended && listening) it + apply(event.at, handsFree.tick(event.at)) else it }
                due + if (ended) emptyList() else idleEnd(event.at)
            }
            is CallEvent.SettingsChanged -> settingsChanged(event)
            is CallEvent.CueSounding -> cueSounding(event)
            is CallEvent.Roster -> {
                if (roster != event.bots) handsFree.breakCorrection(event.at)
                roster = event.bots
                emptyList()
            }
            is CallEvent.JudgeAnswered -> judgeAnswered(event)
            is CallEvent.TurnStopped ->
                corrections.byTurn(event.botId, event.turnId)?.takeUnless { it.answered }?.let { resolve(it, event.outcome) }.orEmpty()
            is CallEvent.LiveVoice -> liveVoice(event)
        }
        if (!bargeIn.active && !decidingSpeech(event.at)) answeredDuringSpeech.clear()
        return actions + whenQuiet(event.at)
    }

    /**
     * Once the call is quiet (nothing playing, Burooj not mid-turn), the cards say their next line (T-218): a card is
     * never read over his turn or over another line, the live voice's included, and a confirmation never cuts the next
     * card's reading.
     */
    private fun whenQuiet(at: Long): List<CallAction> {
        if (!active || ended || speaking) return emptyList()
        if (settings.handsFree) {
            if (handsFree.inProgress) return emptyList()
            if (handsFree.pending().isEmpty()) turnFrom = null
        } else if (gateOpen || windowOpenedAt != null) return emptyList()
        // A stale answer can start before the addressing verdict and finish after it.
        // Keep its card suspended until that speech has also passed through sendTurn.
        val resumed = cards.resumeSettled(at) { id ->
            verdicts.all.any { it.correctionBotId == id } || asides.holdingCorrection(id)
        }
        return resumed + cards.quiet(at)
    }

    /** A cue that sounded (or sounds now): what it said, and when it started and stopped. */
    private class SoundedCue(val phrase: String, val startedAt: Long, var endedAt: Long? = null) {
        /** Until it stopped, or [CUE_MAX_MS] if the stop was never reported, and a moment more for what the recogniser hears late. */
        fun windowEnd() = (endedAt ?: (startedAt + CUE_MAX_MS)) + ECHO_TAIL_MS

        fun covers(at: Long) = at >= startedAt && at <= windowEnd()
    }

    private val soundedCues = ArrayDeque<SoundedCue>()

    private fun cueSounding(event: CallEvent.CueSounding): List<CallAction> {
        if (event.sounding) {
            // The report is stamped when the runtime's queue reaches it, which under load is after speech
            // the cue caused was stamped: the cue began no later than the engine asked for it.
            val asked = askedCues.firstOrNull { it.phrase == event.phrase }?.also { askedCues.remove(it) }
            soundedCues += SoundedCue(event.phrase, minOf(event.at, asked?.at ?: event.at))
            while (soundedCues.size > RECENT_CUES) soundedCues.removeFirst()
        } else {
            // The cue whose stop this is, not the first left open: an older cue's lost stop report must not close it.
            (soundedCues.firstOrNull { it.endedAt == null && it.phrase == event.phrase } ?: soundedCues.firstOrNull { it.endedAt == null })
                ?.endedAt = event.at
        }
        return emptyList()
    }

    /** When the cue sounding at [at] (or just over) started; null if none. */
    private fun cueWindowStart(at: Long): Long? = soundedCues.lastOrNull { it.covers(at) }?.startedAt

    /**
     * A stretch's transcript without the words of any cue that sounded when it began. Only speech that
     * began after a cue did can be its echo, and only the cue's own words are taken out: what Burooj
     * says as a cue plays is his (T-213: losing his words is worse than anything a cue could cost).
     */
    private fun withoutCueWords(event: CallEvent.SpeechSegment): String =
        soundedCues.filter { it.phrase.isNotBlank() && it.covers(event.startedAt) }
            .fold(event.transcript) { text, cue -> CueEcho.strip(text, cue.phrase) }

    /** A hands-free call whose microphone is on: its turns are [handsFree]'s to end. */
    private val listening: Boolean get() = settings.handsFree && gateOpen

    private fun start(event: CallEvent.CallStarted): List<CallAction> {
        if (active) return emptyList()
        active = true
        lastActiveAt = event.at
        bot = event.bot
        mode = event.mode
        protectDirect = event.protectDirect && event.ownVoice && event.settings.handsFree
        settings = effective(event.settings)
        roster = event.roster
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
        if (settings != updated) handsFree.breakCorrection(event.at)
        settings = updated
        handsFree.settings = settings
        ownVoice?.quietMs = settings.gateQuietMs
        // A stretch over a reply being decided under the old settings is dropped, and the reply's volume comes back
        // (PR #42 round 2): its verdict would otherwise wait for a segment that never comes, and claim a later line.
        val resumed = if (bargeIn.active && (!settings.handsFree || settings.bargeIn != style)) restore() else emptyList()
        return resumed + when {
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
        step.tickAt?.let { actions += CallAction.ScheduleTick(it) }
        step.turn?.let { actions += sendTurn(at, it, step.speechEndedAt, quiet = step.quiet, spokenFrom = turnFrom ?: interrupted?.startedAt,
            addressingText = step.addressingText ?: CorrectionRules.afterMarker(step.correctionMarker, it), correctionMarker = step.correctionMarker, joinedNegation = step.joinedNegation,
            saidAt = interrupted?.takeIf { segment -> segment.endedAt == step.speechEndedAt && segment.transcript == it }?.at ?: at) }
        return actions
    }

    /** [cue] as an action, unless the cues switch is off. */
    private fun cue(cue: Cue, bot: CallBot? = null): List<CallAction> {
        if (!settings.cues) return emptyList()
        // Only the newest ask of a phrase: one the player skipped (held, not rendered) never reports,
        // and must not pair with the next report of the same words.
        val phrase = cue.phrase(bot?.name)
        askedCues.removeAll { it.phrase == phrase }
        askedCues += AskedCue(phrase, now)
        while (askedCues.size > RECENT_CUES * 2) askedCues.removeFirst()
        return listOf(CallAction.PlayCue(cue, bot))
    }

    /** A cue the engine asked for, and when; the player's report that it sounds may be stamped later. */
    private class AskedCue(val phrase: String, val at: Long)

    private val askedCues = ArrayDeque<AskedCue>()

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
                lastActiveAt = at
                // Its first audio answers the oldest turn not yet answered: that turn's time to first audio.
                val turn = liveTurns.firstOrNull { !it.heard } ?: return emptyList()
                turn.heard = true
                listOf(CallAction.RecordTiming(turn.timing.copy(firstAudioAt = at)))
            } else {
                liveSpeaking = false
                lastActiveAt = at
                liveQuietSince = at
                if (liveLost) return switchToDirectIfLost(at)
                // A reply that ended without its words (cut short): its turn is released, so the next reply's words
                // go with the turn they answer. Burooj's line is still kept in Radio's conversation.
                val cut = liveTurns.firstOrNull()?.takeIf { it.heard } ?: return emptyList()
                liveTurns.removeFirst()
                listOf(CallAction.KeepLiveExchange(cut.id, listOf(TranscriptLine(cut.timing.turnEndedAt, Speaker.Burooj, cut.text))))
            }
            is LiveVoiceEvent.Said -> {
                if (mode != CallMode.Live || live.text.isBlank()) return emptyList()
                lastActiveAt = at
                val turn = liveTurns.removeFirstOrNull()
                val id = turn?.id?.takeIf { live.readyAt == null || live.turnId == it }
                val said = TranscriptLine(at, Speaker.Hermes, live.text.trim(), id, live.readyAt)
                val shown = append(said)
                val lines = listOfNotNull(turn?.let { TranscriptLine(it.timing.turnEndedAt, Speaker.Burooj, it.text) }, said)
                listOf(shown, CallAction.KeepLiveExchange(turn?.id ?: "$callId-live-said-${++liveCount}", lines))
            }
            is LiveVoiceEvent.Refused -> liveLost(at)
        }
    }

    /** The live voice is lost: switch to direct mode now if it is quiet, else when its sentence ends. */
    private fun liveLost(at: Long): List<CallAction> {
        if (mode != CallMode.Live) return emptyList()
        liveLost = true
        return switchToDirectIfLost(at)
    }

    /** Between turns, transfer unanswered Live requests once. A guess that was good enough for Live cannot
     *  authorize a bot or enter a later Direct mark. The original Live exchange cannot be withdrawn. */
    private fun switchToDirectIfLost(at: Long): List<CallAction> {
        if (!liveLost || mode != CallMode.Live || liveSpeaking) return emptyList()
        liveLost = false
        mode = CallMode.Direct
        settings = effective(settings)
        handsFree.settings = settings
        // The starting bot can predate the roster. A listed target that left it cannot receive the turn.
        val (unanswered, skipped) = liveTurns.partition { turn ->
            turn.mayTransfer && (!turn.listed || roster.any { it.id == turn.bot.id })
        }
        liveTurns.clear()
        val actions = mutableListOf<CallAction>(CallAction.SwitchMode(CallMode.Direct))
        actions += cue(Cue.SwitchedToDirect)
        if (skipped.isNotEmpty()) {
            actions += cue(Cue.RepeatRequest)
        }
        for (turn in unanswered) {
            val again = JudgeQueue.Line(turn.text, endedAt = turn.timing.turnEndedAt, speechEndedAt = turn.timing.speechEndedAt)
            actions += dispatch(at, turn.bot, again, inTranscript = true)
        }
        return actions
    }

    /** The live voice hasn't begun a reply for too long: as good as refused, for want of a network. */
    private fun liveTimedOut(at: Long): List<CallAction> {
        val waiting = liveTurns.firstOrNull { !it.heard } ?: return emptyList()
        // Counted from when the live voice was free to answer it: a turn queued behind a long reply isn't late.
        val since = maxOf(waiting.timing.sentAt, liveQuietSince)
        return if (!liveSpeaking && at - since >= LIVE_REPLY_TIMEOUT_MS) liveLost(at) else emptyList()
    }

    /** Live mode: give [turn] to the live voice, as text, instead of to [to]. */
    private fun liveDispatch(at: Long, to: CallBot, turn: JudgeQueue.Line, claimed: Boolean? = null): List<CallAction> {
        val id = "$callId-live-${++liveCount}"
        lastActiveAt = at
        val timing = TurnTiming(id, to.id, turn.speechEndedAt, turn.endedAt, sentAt = at, firstAudioAt = null,
            outcome = TimingOutcome.Spoken)
        // Record authority against the original roster. A later bot switch cannot supply it.
        val verdict = turn.answer
        val placed = when {
            !protectDirect -> true
            claimed != null -> claimed
            verdict != null && verdict.fallback == null -> verdict.toABot && (verdict.botId == null || verdict.botId == to.id)
            else -> AddressingRules.addressed(turn.text, to.id, botsFor(to)).botId == to.id
        }
        // A Live fallback guess or a later claim can permit delivery without permitting feedback.
        val line = TranscriptLine(at, Speaker.Burooj, turn.text, id.takeIf {
            claimed == null && placed && eligibleForWords(turn, to)
        })
        if (line.turnId != null) placedEnd = turn.speechEndedAt
        liveTurns.addLast(LiveTurn(id, to, line, timing, placed, listed = protectDirect && roster.any { it.id == to.id }))
        return listOf(append(line), CallAction.SendToLiveVoice(turn.text, id))
    }

    private fun talkPressed(event: CallEvent.TalkPressed): List<CallAction> {
        if (settings.handsFree) {
            // After an interruption the control starts listening again; otherwise it sends now.
            return if (gateOpen) apply(event.at, handsFree.sendNowPressed(event.at)) else openHandsFreeGate(event.at)
        }
        // Already talking, or the last turn is still being recognised: a re-tap must not reopen the
        // window and drop what that turn heard.
        if (gateOpen || windowOpenedAt != null) return emptyList()
        val actions = mutableListOf<CallAction>()
        // Push-to-talk's barge-in: talking over a reply cuts it. T-217 replaces this with
        // duck-then-judge for hands-free calls.
        if (playing != null) {
            playing = null
            actions += CallAction.StopPlayback()
        }
        unanswered = null
        // The press is Burooj using the call; Talk left on then holds the end off, up to its ceiling (T-293).
        lastActiveAt = event.at
        talkOnFrom = event.at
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
        if (heldSince != null) {
            // A late callback from a suspended microphone cannot authorize feedback or supply a turn.
            spottedMarkAt = null
            lastStretch = null
            lastHeard = null
            return (if (barged) restore() else emptyList()) +
                if (listening) apply(event.at, handsFree.otherVoice(event.at, event.endedAt)) else emptyList()
        }
        gate?.let { g ->
            if (!g.admitted(event.ownVoice)) {
                // Another voice over the reply: the volume comes back, and nothing is asked.
                val resumed = if (barged) restore() else emptyList()
                // Not Burooj's voice (T-216): it never leaves the phone, and it isn't kept. A marker
                // the spotter heard in it is someone else's too, and so is one that comes later.
                spottedMarkAt = null
                if (pendingMark == null) lastStretch = null
                lastHeard = null
                discardedThrough = maxOf(discardedThrough, consentAfter)
                g.dropped(event.startedAt, event.endedAt)
                return resumed + if (gateOpen) apply(event.at, handsFree.otherVoice(event.at, maxOf(event.startedAt, event.endedAt), minOf(event.startedAt, event.endedAt))) else emptyList()
            }
            if (event.transcript.isNotBlank()) {
                // His own voice is him using the call, even in a line not for a bot (a mark, a line kept back): it
                // restarts the idle quiet. Talk the gate turns away (above) doesn't (T-293, #27 round 2).
                lastActiveAt = event.at
                g.heard(event.endedAt)
                if (playing == null) unanswered = null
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
            val echo = words.isBlank() && (stretch.transcript.isNotBlank() || (event.transcript.isBlank() && duringCue))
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
            heard += stretch.transcript.trim()
            heardEndedAt = event.endedAt
        }
        return if (markAt != null) markFeltOff(markAt, spotted = spotted != null) else emptyList()
    }

    /** Yield playback on this event, including offline. The task and later calls are untouched. */
    private fun giveRoom(event: CallEvent.SpeechSegment): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        val utterance = playing
        bargeIn.clear()
        if (speaking) {
            playing = null
            if (liveSpeaking) {
                // The player's queue can be ahead of this event queue. Never issue an
                // untargeted Live stop when the reply at this moment cannot be identified.
                waits.replyAt(event.at, "otto")?.let { actions += CallAction.StopPlayback(it) }
            } else actions += CallAction.StopPlayback()
            if (utterance != null) actions += cards.stopped(event.at, utterance, event.startedAt)
        }
        replyHold.stopped(event.at)
        actions += CallAction.ScheduleTick(replyHold.until)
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
        return sendTurn(at, text, speechEndedAt, spokenFrom = pressedAt) + nextReply(at)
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
        joinedNegation: Boolean = false,
    ): List<CallAction> {
        turnFrom = null
        val to = bot ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        // Only a finished turn reaches here. An unfinished hands-free stretch can still acquire words.
        if (correctionMarker != null && CorrectionRules.stopsPlaybackOnly(text, botNames())) return emptyList()
        if (mode == CallMode.Direct && CorrectionRules.incompleteChange(text, botNames())) return emptyList()
        // His turn begun inside a stop's hold renews it for the replies queued before the stop (T-355).
        replyHold.turn(spokenFrom ?: at, at)
        // A turn can renew the quiet even when the gate prevents it from answering a card (T-361).
        cards.renewStopHold(spokenFrom ?: at, at)
        // "Bye" ends the call; it is never sent to the bot (T-220). With a voice enrolled it is one more line
        // the own-voice gate must pass, or a goodbye to someone in the room would end the call (PR #8, round 3).
        if (Goodbye.isGoodbye(text, to, roster)) {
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
        val named = if (blocked || sentTurns.isNotEmpty() || answeredDuringSpeech.isNotEmpty() || cards.hasReplacements)
            AddressingRules.addressed(addressingText, to.id, botsFor(to)).botId else null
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
        val change = if (mode == CallMode.Direct && !reserved) correctionChange(request, owner) else null
        // A completed "Otto, don't" cannot lend its address to a second thought.
        // Keep an identified correction, never use the join to start work or answer a card.
        if (joinedNegation && change?.target == null) return emptyList()
        if (mode == CallMode.Direct && change == null && CorrectionRules.bareCancellation(request, botNames())) return emptyList()
        if (change != null) {
            cards.hold(owner.id)
        } else if (!reserved) {
            // Keep the gate's answer guard, and hold questions as well as approvals.
            // A name claiming a hold must survive even a free-text question.
            if (!claim && cards.suspendedAnswer(text, named)) return emptyList()
            if (pending && cards.holds(to.id, at) && YesOrNoRules.judge(text) != JudgeAnswer.YesOrNo.Unclear) return emptyList()
            if (!blocked && !claim && (!guarded || gate?.open == true)) {
                (cards.lateAnswer(at, owner, text, spokenFrom) ?: cards.heard(at, text, spokenFrom))?.let { answered ->
                    lastActiveAt = at
                    return listOf(append(TranscriptLine(at, Speaker.Burooj, text))) + answered
                }
            }
        }
        val line = JudgeQueue.Line(text, endedAt = saidAt, speechEndedAt = speechEndedAt, quiet = quiet,
            addressingText = addressingText, correctionText = request, correction = change?.target,
            correctionBotId = change?.let { owner.id }, mentioned = change?.mentioned, spokenFrom = spokenFrom)
        // Live mode takes the same road, the gate's judge step included; [dispatch] gives the turn to the live voice.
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
            (gate != null && (mode == CallMode.Live || line.farewell || line.correctionBotId != null || working(current))) || mustBePlaced(line, current)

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
    private fun judgeTimedOut(at: Long): List<CallAction> =
        drain(at) + bargeIn.timedOut(at)?.let { interrupted(at, it, InterruptionRules.interruption(it.stretch.transcript, botNames(), verified(it.stretch))) }.orEmpty()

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
    private fun bargedIn(at: Long, stretch: CallEvent.SpeechSegment, cueWordsOnly: Boolean): List<CallAction> {
        val names = botNames()
        // With a voice enrolled, the gate has let only his voice this far: his words are never the reply's echo (round 3).
        val own = if (mode == CallMode.Live) gate != null else verified(stretch)
        if (stretch.transcript.isBlank() || cueWordsOnly ||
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

    /** Whether the own-voice gate has said [stretch] is Burooj's: a voice is enrolled, and the check heard his. */
    private fun verified(stretch: CallEvent.SpeechSegment): Boolean =
        mode == CallMode.Direct && gate != null && stretch.ownVoice == OwnVoice.Burooj

    /** The names a stop may come after ("Otto, stop"): the call's bots. */
    private fun botNames(): List<String> = (roster.map { it.name } + listOfNotNull(bot?.name)).distinct()

    /** Whether every word of [words] is a word of a cue that sounded when the stretch began at [startedAt]. */
    private fun cueWordsOnly(words: String, startedAt: Long): Boolean {
        fun split(text: String) = text.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
        val said = soundedCues.filter { it.covers(startedAt) }.flatMap { split(it.phrase) }.toSet()
        return split(words).let { it.isNotEmpty() && said.containsAll(it) }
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
            replyHold.stopped(at)
            actions += CallAction.ScheduleTick(replyHold.until)
            // A card's reading he stopped is left on the phone, not read again (round 3).
            actions += decided.utterance?.let { cards.stopped(at, it, decided.stretch.startedAt) }.orEmpty()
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
        if (mode == CallMode.Live) return if (words.isBlank()) actions
            else actions + apply(at, handsFree.admit(at, stretch.startedAt, stretch.endedAt, words))
        // Keep the owner even without a voice print. Removing the stop phrase must not
        // turn a correction for another bot into a stop of the bot reading this reply.
        val name = InterruptionRules.namedBeforeStop(stretch.transcript, names)
        // The marker selects a job. It must not hide a following address ("no wait, Otto, ...").
        val prefix = HandsFreeTurns.StopPrefix(name, marker.takeUnless { nameOnly })
        return actions + apply(at, handsFree.interruptionDecided(at, stretch, words, prefix), stretch)
    }

    private fun awaitingAdmission(client: String): Boolean = verdicts.all.any { it.correction == client }

    private fun decidingSpeech(at: Long) = mode == CallMode.Direct && settings.handsFree &&
        (bargeIn.pendingSpeechAt != null || handsFree.mayCorrect(at))

    // A name may still claim a held change. Keep its target even across a lost start.
    private fun awaitingCorrection(client: String, at: Long) =
        awaitingAdmission(client) || decidingSpeech(at) || asides.holdingTarget(client)

    // An answer must still play on time. Keep the job it answered in the candidate set
    // for the overlapping speech only. Never stop it or redirect its change to a survivor.
    private var interruptedJobs = emptySet<String>()
    private val answeredDuringSpeech = mutableMapOf<String, SentTurn>()

    private fun correctionChange(text: String, to: CallBot): CorrectionRules.Change<String>? {
        val jobs = (sentTurns + answeredDuringSpeech).filter { it.value.bot.id == to.id && corrections.of(it.key) == null }
        val change = CorrectionRules.change(text, jobs.mapValues { it.value.text }, botNames()) ?: return null
        return if (change.target in answeredDuringSpeech) CorrectionRules.Change(null) else change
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
        val finished = turn.finishedTarget
        val runId = finished?.run?.turnId ?: backendTurns.entries.firstOrNull { it.value == target }?.key
        // Only admission takes the job. Later lines already waiting on this same job
        // must not become independent requests when its stop settles before their verdicts.
        for (line in verdicts.all) {
            if (line.correction == target || line.mentioned == target) line.correctionSuperseded = true
        }
        actions += cards.replaced(at, to.id, target, runId)
        val correction = corrections.start(target, to, !CorrectionRules.cancelOnly(turn.correctionText, botNames()), at)
        proposal = if (protectDirect && guarded && correction.change && !offline && !cards.activePrompt &&
            to == bot && !turn.quiet && !verdicts.holding && !asides.holding) {
            Proposal(target, to, turn.text)
        } else null
        if (finished != null) {
            val report = if (finished.announced) Corrections.FINISHED else Corrections.report(finished.run.outcome, null)
            return actions + finishCorrection(correction, report)
        }
        sentTurns[target]?.completion?.let {
            return actions + finishCorrection(correction, Corrections.report(it.outcome, replies[target]))
        }
        runId?.let { turnId ->
            correction.turnId = turnId
            actions += CallAction.StopBotTurn(to, turnId)
        }
        return actions + CallAction.ScheduleTick(at + STOP_WAIT_MS) + CallAction.ScheduleTick(at + Corrections.RECOVERY_MS)
    }

    /** Only the service's record that the run is over can settle a correction here.
     * A signal can arrive while a tool is still acting. Keep tracking the original and exclude its cards. */
    private fun resolve(correction: Corrections.Pending, outcome: TurnStopOutcome): List<CallAction> {
        correction.answered = true
        if (correction.timedOut && outcome != TurnStopOutcome.AlreadyFinished) return emptyList()
        when (outcome) {
            TurnStopOutcome.AlreadyFinished -> {
                val early = correction.turnId?.let { earlyMessages.remove(correction.bot.id to it) }
                return finishCorrection(correction, Corrections.finished(replies[correction.target] ?: early))
            }
            TurnStopOutcome.Stopping -> cards.tell(correction.bot, Corrections.SIGNALLED)
            TurnStopOutcome.Unknown -> cards.tell(correction.bot, Corrections.UNKNOWN)
        }
        return emptyList()
    }

    private fun finishCorrection(correction: Corrections.Pending, report: String): List<CallAction> {
        // A late result still matters, but cannot replace a newer warning or reopen old instructions.
        if (correction.released || !correction.change) cards.tell(correction.bot, report)
        else cards.reportChange(correction.bot, report, correction.target, offer = proposal?.target == correction.target)
        // Its run's later words, its reply included, are never spoken.
        val timing = sentTurns[correction.target]?.timing
        forget(correction.target)
        readyReplies.remove(correction.target)
        corrections.done(correction)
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
        val turnId = backendTurns.entries.firstOrNull { it.value == sent.clientTurnId }?.key ?: untrackedStarts[sent.clientTurnId]
        // No id yet, tracked or not (a send reported failed may still have been taken): stopped when it starts (T-342).
        val stop = if (turnId != null) listOf(CallAction.StopBotTurn(sent.bot, turnId))
        else emptyList<CallAction>().also { takenBack[sent.clientTurnId] = sent.bot }
        untrackedStarts.remove(sent.clientTurnId)
        heldTimings.remove(sent.clientTurnId)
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
        if (unavailableAddress(answer)) {
            asides.clear()
            gate?.close()
            return if (answer.toABot) cue(Cue.RepeatRequest) else emptyList()
        }
        // Held with the gate open, or while lines are already held: "who was that for?" covers his run of words.
        if (!head.farewell && (gate?.open == true || asides.holding) && bot?.let { heldBack(answer, it) } == true) {
            return holdBack(at, head)
        }
        if (gate?.admitsTurn(answer, at) == false) return emptyList()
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
        bot?.let { actions += dispatch(at, it, head) }
        return actions
    }

    /**
     * The call is ending: every line still waiting is settled now. A watched line whose verdict is in but not yet
     * applied is taken back if the gate turns it away (N3); one with no verdict keeps its place. A held line goes by its
     * verdict if that is in, though not yet applied (round 5, Opus N3), else where the phone's rules say it calls, or
     * else to the call's bot.
     */
    private fun settleForTheEnd(at: Long): List<CallAction> {
        val current = bot ?: return emptyList()
        val actions = mutableListOf<CallAction>()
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
                ?: AddressingRules.addressed(line.addressingText, current.id, botsFor(current)).copy(fallback = noVerdict)
            if (unavailableAddress(answer)) continue
            if (!line.farewell && heldBack(answer, current)) {
                awaitingName = true
                continue
            }
            // End cannot promote a name still queued behind a possible aside to an independent turn.
            if (mode == CallMode.Direct && guarded && awaitingName && AsideGuard.bareName(line.text, botsFor(current)) != null) continue
            // The gate still decides whether it goes at all (T-216).
            if (gate?.admitsTurn(answer, at) == false) continue
            // The call is ending anyway: a held farewell only keeps its place in the transcript.
            if (line.farewell) {
                actions += append(TranscriptLine(at, Speaker.Burooj, line.text))
                continue
            }
            val botId = answer.botId
            // Never turn a held correction into an independent request on End.
            val to = roster.firstOrNull { it.id == botId } ?: current
            if (line.correctionBotId == null && correctionChange(line.correctionText, to) == null && corrections.waiting(to.id) == null) {
                actions += dispatch(at, to, line, correcting = false)
            }
        }
        return actions
    }

    /** Send [turn] to [to] as one voice turn, or in live mode to the live voice (T-225). With [watch], the judge is
     *  asked about it as it goes (T-298); never in live mode, where nothing goes to the bot to take back. [inTranscript]:
     *  its line is already in the call's transcript (a live turn that fell back to direct mode). */
    private fun dispatch(
        at: Long, to: CallBot, turn: JudgeQueue.Line, watch: Boolean = false, inTranscript: Boolean = false,
        correcting: Boolean = true, claimed: Boolean = false,
    ): List<CallAction> {
        if (mode == CallMode.Live) return liveDispatch(at, to, turn)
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
        if (reuse && (saved == null || saved.bot != to || watch || !guarded || !listening ||
                cards.activePrompt || cards.hasOpenCard(to.id) || working(to) ||
                cards.heardReport(to.id, saved.target)?.let { heard ->
                    turn.spokenFrom != null && turn.spokenFrom > heard && at <= heard + Corrections.REUSE_MS
                } != true)) return cue(Cue.RepeatRequest)
        if (correcting && !reuse) {
            // Preserve ambiguity through the addressing verdict or a name claim. Sending
            // this as an ordinary turn could itself interrupt the running job.
            val change = if (turn.correctionBotId != null) CorrectionRules.Change(turn.correction)
                else correctionChange(turn.correctionText, to)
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
        // A watched line must not count its own run as earlier work on a no_judge verdict.
        val neededName = watch && needsName(to)
        val clientTurnId = "$callId-turn-${++turnCount}"
        lastActiveAt = at
        val timing = TurnTiming(clientTurnId, to.id, turn.speechEndedAt, turn.endedAt, sentAt = at,
            firstAudioAt = null, outcome = TimingOutcome.Spoken)
        val payload = if (reuse) checkNotNull(saved).words else turn.text
        sentTurns[clientTurnId] = SentTurn(to, payload, started = false, lastHeardAt = at, timing = timing, quiet = turn.quiet)
        val line = TranscriptLine(at, Speaker.Burooj, turn.text, clientTurnId.takeIf { !claimed && eligibleForWords(turn, to) })
        if (line.turnId != null) placedEnd = turn.speechEndedAt
        // [quiet]: made only of speech heard while a cue sounded, so likely the cue itself: no "heard you" for it.
        // A watched line's "heard you" waits for its verdict ([watchDecided]).
        val actions = (if (turn.quiet || watch) emptyList() else cue(Cue.HeardYou)) + listOfNotNull(
            if (inTranscript) null else append(line),
            CallAction.SendVoiceTurn(to, payload, clientTurnId),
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

    private fun run(event: CallEvent.Run): List<CallAction> =
        when (val run = event.event) {
            is RunEvent.TurnStarted -> {
                val client = run.clientTurnId
                // A turn taken back before it started: stop it now that it has an id (T-301).
                client?.let { takenBack.remove(it) }?.let { bot ->
                    earlyMessages.remove(run.botId to run.turnId)
                    return listOf(CallAction.StopBotTurn(bot, run.turnId))
                }
                val turn = client?.let { sentTurns[it] }
                if (turn != null) {
                    if (turn.bot.id != run.botId || backendTurns[run.turnId]?.let { it != client } == true) return emptyList()
                    // A replay must not attribute a second run's card to this request.
                    if (backendTurns.any { (id, owner) -> owner == client && id != run.turnId }) return emptyList()
                    backendTurns[run.turnId] = client
                    turn.started = true
                    turn.lastHeardAt = event.at
                    earlyMessages.remove(run.botId to run.turnId)?.let { replies[client] = it }
                } else if (client != null && verdicts.watching(client)) {
                    untrackedStarts[client] = run.turnId
                }
                // Even after NoAnswer, issue the first stop and exclude the run's late cards.
                // A late already-finished answer or the matching completion can still settle it.
                client?.let { corrections.of(it) }?.takeIf { it.turnId == null && it.bot.id == run.botId }?.let { correction ->
                    correction.turnId = run.turnId
                    return cards.replaced(event.at, run.botId, correction.target, run.turnId) + CallAction.StopBotTurn(correction.bot, run.turnId)
                }
                if (turn != null) cards.runIdentified(event.at, run.botId) else emptyList()
            }
            is RunEvent.BotMessage -> {
                val turnId = run.turnId
                val client = turnId?.let { backendTurns[it] }
                if (client != null && sentTurns[client]?.bot?.id != run.botId) return emptyList()
                if (client != null) sentTurns[client]?.lastHeardAt = event.at
                if (run.complete && run.text.isNotBlank()) {
                    when {
                        client != null -> replies[client] = run.text.trim()
                        turnId != null -> earlyMessages[run.botId to turnId] = run.text.trim()
                    }
                }
                emptyList()
            }
            is RunEvent.Tool -> toolRan(event.at, run)
            // Only the call's own bot's cards are read out; another bot's wait on the phone (T-218).
            is RunEvent.ApprovalRequested, is RunEvent.QuestionAsked ->
                bot?.takeIf { it.id == run.botId }?.let { cards.requested(event.at, it, run) }.orEmpty()
            is RunEvent.CardClosed -> cards.closed(event.at, run.botId, run.requestId, run.answer)
            is RunEvent.AnswerNotTaken -> cards.notTaken(event.at, run.botId, run.requestId, run.locked)
            is RunEvent.TurnCompleted -> turnCompleted(event.at, run)
            is RunEvent.BackendRestarted ->
                // A reply already in (parked: waiting for the judge or for the reply playing) is still spoken (T-342, N5).
                cards.restarted(event.at, run.botId) + sentTurns.filter { (client, turn) ->
                    turn.bot.id == run.botId && !turn.parked && !awaitingCorrection(client, event.at)
                }.keys.flatMap { noAnswer(event.at, it) }
            else -> emptyList()
        }

    /**
     * Any tool event keeps its turn alive (a bot can run tools for minutes without a message). The
     * first tool a turn starts says "working", later ones don't repeat it; with cues off it says
     * nothing and the turn isn't marked, so a "done" never follows a "working" that wasn't heard.
     */
    private fun toolRan(at: Long, run: RunEvent.Tool): List<CallAction> {
        val turn = run.turnId?.let { backendTurns[it] }?.let { sentTurns[it] } ?: return emptyList()
        turn.lastHeardAt = at
        // A quiet turn (likely a cue's own echo) says nothing, not even "working": the bot's tool would be
        // heard again as the next turn, one backend turn per loop.
        if (run.finished || !settings.cues || turn.working || turn.quiet) return emptyList()
        // Not for a line the judge may yet hear as meant for the room (PR #34 round 2, N2).
        val client = run.turnId?.let { backendTurns[it] }
        if (client != null && verdicts.watching(client)) return emptyList()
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

    private fun turnCompleted(at: Long, run: RunEvent.TurnCompleted): List<CallAction> {
        // Completion may arrive before start. Check both identities before consuming
        // a buffered result, including after the ordinary reply wait has expired.
        val mapped = run.turnId?.let { corrections.byTurn(run.botId, it)?.target ?: backendTurns[it] }
        val client = run.clientTurnId ?: mapped ?: return emptyList()
        if (mapped != null && mapped != client) return emptyList()
        val correction = corrections.of(client)
        if ((correction?.bot ?: sentTurns[client]?.bot)?.id != run.botId) return emptyList()
        if (run.turnId == null) {
            // A local send failure is no proof that the backend stopped (T-342).
            if (correction != null || awaitingCorrection(client, at)) return emptyList()
        } else {
            val expected = correction?.turnId ?: backendTurns.entries.firstOrNull { it.value == client }?.key
            if (expected != null && expected != run.turnId) return emptyList()
        }
        val early = run.turnId?.let { earlyMessages.remove(run.botId to it) }
        if (correction == null) {
            if (early != null) replies.putIfAbsent(client, early)
            return completed(at, run, client)
        }
        // The same result settles the correction whether it beats or follows the stop response.
        // Completion can identify the job before turn.started. Release only the other jobs' cards.
        val ready = if (correction.turnId == null) cards.replaced(at, run.botId, client, run.turnId) else emptyList()
        return ready + finishCorrection(correction, Corrections.report(run.outcome, replies[client] ?: early))
    }

    private fun completed(at: Long, run: RunEvent.TurnCompleted, client: String): List<CallAction> {
        if (run.turnId != null) sentTurns[client]?.completion = run
        val reply = replies[client]
        if (run.outcome != "success" || reply.isNullOrBlank()) {
            if (!awaitingAdmission(client) && !decidingSpeech(at)) return noAnswer(at, client)
            // As for a parked reply, admission needs the actual result. On rejection the
            // original gets its usual NoAnswer instead, once, through nextReply.
            val turn = sentTurns.getValue(client)
            turn.parked = true
            turn.silentOutcome = run.outcome
            run.turnId?.let { backendTurns[it] = client }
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

    /** Speak [client]'s turn's reply, which is in; after the reply playing now, if one is (N1: never cut it). */
    private fun speakReply(at: Long, client: String): List<CallAction> {
        val reply = replies[client] ?: return emptyList()
        val held = heldBack(at, client)
        if (playing != null || talking() || held || awaitingAdmission(client) || reportPending(client)) {
            sentTurns[client]?.parked = true
            if (client !in readyReplies) readyReplies.addLast(client)
            return if (held) listOf(CallAction.ScheduleTick(replyHold.releaseAt(at))) else emptyList()
        }
        val turn = sentTurns[client] ?: return emptyList()
        val worked = turn.working
        val timing = turn.timing
        val utteranceId = "$callId-say-${++utteranceCount}"
        if (decidingSpeech(at)) answeredDuringSpeech[client] = turn
        val to = forget(client, utteranceId) ?: return emptyList()
        playing = utteranceId
        // Protected Direct always keeps the interrupted identity. In other calls
        // retain recognised actions without treating ordinary answers as jobs.
        if (protectDirect || CorrectionRules.tracksAction(turn.text, botNames())) playingJob = client to turn
        unanswered = null
        lastActiveAt = at
        val line = TranscriptLine(at, Speaker.Bot(to.id), reply, client)
        playingLine = line
        timing?.let { awaitingAudio[utteranceId] = it }
        // "Done" closes a "working": a quick answer has neither.
        return (if (worked) cue(Cue.Done) else emptyList()) + listOf(
            append(line),
            CallAction.Speak(utteranceId, reply, to.voice),
        )
    }

    /** The own-voice gate closes once the conversation has been quiet long enough (T-216). A turn
     *  being said, held, sent or answered, or a reply playing, is not quiet. */
    private fun gateQuiet(at: Long) {
        if (!listening) return
        val busy = speaking || sentTurns.isNotEmpty() || verdicts.holding || liveTurns.isNotEmpty() || handsFree.pending().isNotEmpty()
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
        // With Talk on, a reply held for it is not use of the call: a forgotten Talk still ends it (T-293).
        val sentInUse = sentTurns.values.any { !(talkOn && it.parked) }
        if (sentInUse || liveTurns.isNotEmpty() || speaking || turnUnderWay) {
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
            if (since == null) heldSince = event.at
        } else if (since != null) {
            // The quiet starts again where the hold found it: the live quiet before the hold, or none if something
            // (a reply finishing) happened during it. Counting it from lastActiveAt + the hold would count twice.
            lastActiveAt = event.at - (since - lastActiveAt).coerceAtLeast(0)
            // Talk-on's ceiling counts live time only: the part of the hold since the press doesn't count.
            talkOnFrom += (event.at - maxOf(since, talkOnFrom)).coerceAtLeast(0)
            heldSince = null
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
            if (cards.holds(turn.bot.id, at)) {
                turn.lastHeardAt = at
                continue
            }
            // A corrected turn may still receive its first run id after a stream delay. Keep the
            // same finite quiet limit as for running work so its stop can still be addressed.
            val limit = if (turn.started || corrections.of(client) != null) TURN_QUIET_TIMEOUT_MS else TURN_START_TIMEOUT_MS
            if (at - turn.lastHeardAt >= limit) actions += noAnswer(at, client)
        }
        return actions
    }

    private fun noAnswer(at: Long, client: String): List<CallAction> {
        lastActiveAt = at
        // A turn the judge still watches may yet be taken back, and forgetting it forgets its run's id: keep the id (B1).
        if (verdicts.watching(client)) backendTurns.entries.firstOrNull { it.value == client }?.key?.let { untrackedStarts[client] = it }
        // A quiet turn (likely a cue's echo) plays no cue at all: its "no signal" would leak back as the next
        // quiet turn, and so on for as long as the backend keeps failing.
        val quiet = sentTurns[client]?.quiet == true
        val timing = sentTurns[client]?.timing
        // A restart or quiet timeout can fall between the final text and the matching completion.
        corrections.of(client)?.let { pending ->
            val id = pending.turnId
            if (id != null) replies[client]?.let { earlyMessages[pending.bot.id to id] = it }
        }
        val to = forget(client) ?: return emptyList()
        unanswered = to
        unansweredTurn = client
        val actions = mutableListOf<CallAction>(CallAction.NoAnswer(to, client))
        timing?.let {
            val noAnswer = it.copy(outcome = TimingOutcome.NoAnswer)
            if (verdicts.watching(client)) heldTimings[client] = noAnswer else actions += CallAction.RecordTiming(noAnswer)
        }
        // Burooj hears no signal, unless he already has: the network going is what he was told.
        if (!offline && !quiet) actions += cue(Cue.NoSignal)
        return actions
    }

    /** Stops tracking [client]'s turn; anything that arrives for it later is ignored. */
    private fun forget(client: String, utteranceId: String? = null): CallBot? {
        val turn = sentTurns.remove(client) ?: return null
        // Restoring volume does not release the stretch. Remember even a silent
        // completion until its transcript arrives without keeping audio on hold.
        if (bargeIn.active && client in interruptedJobs) answeredDuringSpeech[client] = turn
        turn.completion?.let { asides.finished(client, JudgeQueue.FinishedTarget(it, utteranceId)) }
        backendTurns.values.removeAll { it == client }
        replies.remove(client)
        return turn.bot
    }

    private fun playback(event: CallEvent.Playback): List<CallAction> {
        // A reply beginning or ending is the exchange still going: the idle quiet counts from it (T-220).
        lastActiveAt = event.at
        if (event.utteranceId == playing) {
            asides.playback(event)
            cards.reportPlayback(event)
            if (event.state == PlaybackState.Started) cards.interveningReply(event.utteranceId)
            else playing = null
        }
        cards.playback(event.at, event.utteranceId, event.state)
        // The reply's first audio, or its end without any: its turn's timings are complete.
        val recorded = awaitingAudio.remove(event.utteranceId)?.let { timing ->
            listOf(CallAction.RecordTiming(
                if (event.state == PlaybackState.Started) timing.copy(firstAudioAt = event.at)
                else timing.copy(outcome = TimingOutcome.Unspoken),
            ))
        }.orEmpty()
        return recorded + nextReply(event.at)
    }

    /** Push-to-talk, and Burooj has the talk control down or the turn he said is still being recognised: no reply plays over
     *  him; the ones in wait until [endOfTurn] (T-342, N4). Hands-free is not held: its gate stays open the whole call, and a playing reply is ducked when he speaks (T-217). */
    private fun talking(): Boolean = !settings.handsFree && (gateOpen || windowOpenedAt != null)

    // A replacement can finish while the stop warning is playing. Its answer cannot
    // overtake the original outcome, or “that run failed” sounds like the new job.
    private fun reportPending(client: String) = sentTurns[client]?.let { cards.reportPending(it.bot.id) } == true

    /** The next reply that was waiting for the one playing to end (N1). */
    private fun nextReply(at: Long): List<CallAction> {
        while (playing == null && !talking()) {
            // One held back by a stop keeps its place; a later one may play first (T-355).
            val client = readyReplies.firstOrNull { id ->
                val turn = sentTurns[id] ?: return@firstOrNull true
                !heldBack(at, id) && !awaitingAdmission(id) && !reportPending(id) &&
                    (turn.silentOutcome == null || !decidingSpeech(at))
            } ?: break
            readyReplies.remove(client)
            if (sentTurns[client]?.silentOutcome != null) return noAnswer(at, client)
            if (client in sentTurns) return speakReply(at, client)
        }
        return emptyList()
    }

    /**
     * Whether [client]'s reply waits out a stop's hold: its turn was sent before the stop (T-355). It waits, too, while
     * a turn of his that began inside the hold is still being said, as a card does, but never past the hold's minute
     * (PR #56 round 1): once that turn is sent, it renews the hold.
     */
    private fun heldBack(at: Long, client: String): Boolean =
        (sentTurns[client]?.timing?.sentAt ?: Long.MAX_VALUE) < replyHold.stoppedAt &&
            (replyHold.holds(at) || replyHold.during(at, turnUnderWaySince()))

    /** When the hands-free turn Burooj is saying now began, or null when he isn't mid-turn. */
    private fun turnUnderWaySince(): Long? = when {
        !settings.handsFree -> null
        handsFree.wordsPending -> turnFrom ?: handsFree.stretchSince
        else -> handsFree.stretchSince
    }

    private fun end(at: Long, reason: EndReason): List<CallAction> {
        // Turns still waiting for the judge are not dropped: each goes where the phone's rules say,
        // before the call ends, without moving the call (Haiku review 8, PR #25).
        val actions = settleForTheEnd(at).toMutableList()
        asides.clear()
        // A reply that is in but waits (behind another, or held by a stop) is never played now; its words still reach
        // the call's transcript, so the screen shows what was said to him (PR #56 round 1).
        readyReplies.forEach { client ->
            val bot = sentTurns[client]?.bot ?: return@forEach
            replies[client]?.let { actions += append(TranscriptLine(at, Speaker.Bot(bot.id), it)) }
        }
        // Turns whose reply hasn't begun to play keep their timings too (T-214).
        sentTurns.values.forEach { actions += CallAction.RecordTiming(it.timing.copy(outcome = TimingOutcome.CallEnded)) }
        liveTurns.filter { !it.heard }.forEach { actions += CallAction.RecordTiming(it.timing.copy(outcome = TimingOutcome.CallEnded)) }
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
        actions += CallAction.EndCall(reason)
        // Replies held for Talk or a stop are dropped with the call, their words already in the transcript above: the
        // engine says nothing after the end (Opus on #53, N1).
        readyReplies.clear()
        ended = true
        active = false
        return actions
    }

    companion object {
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

        /** How long after a cue the recogniser may still be hearing it (the speech detector's start, the spotter's lag). */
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

        /** Ten minutes with nothing said to a bot ends the call (T-220; spec user story 10). */
        const val IDLE_END_MS = 10 * 60 * 1_000L

        /** A phone call that holds the call this long ends it, as a forgotten call, with no warning (T-293; provisional). */
        const val HOLD_CEILING_MS = 2 * 60 * 60 * 1_000L

        /** Push-to-talk's Talk left on this long after its press ends the call, as a forgotten call (T-293; provisional). */
        const val TALK_ON_CEILING_MS = 30 * 60 * 1_000L
    }
}
