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
 * Feel feedback (T-214):
 *  - "Radio, that felt off", with or without lead-in words ("Okay, Radio, …"), in either kind of
 *    call and even while a reply plays, emits [CallAction.MarkFeltOff]: the moment, the bot, the
 *    settings, and the transcript of the [FeltOff.WINDOW_MS] before it. The phrase comes off the
 *    turn, even split across a pause ([FeltOff.SPLIT_GAP_MS]) while the turn is unsent, so it
 *    never reaches the bot; the rest of the turn still goes. Not at a clause start ("on the radio,
 *    that felt off") it is Burooj's words. The keyword spotter's hit counts for the stretch it was
 *    heard in, whose transcript can overrule it (words, not the marker) but needn't confirm it (a recogniser
 *    can garble "Radio"); a hit with no stretch of its own is dropped (T-261).
 *  - Every turn sent emits one [CallAction.RecordTiming] once its fate is known: its reply began to
 *    play, never will, went unanswered, or the call ended first. A switch to another bot keeps the
 *    timings of the turns already sent, each under the bot it went to.
 *
 * The own-voice gate (T-216, [OwnVoiceGate]), in a hands-free call whose [CallEvent.CallStarted]
 * says Burooj has enrolled his voice:
 *  - A stretch of speech the audio front didn't find to be his ([OwnVoice]) is dropped where it
 *    arrives: it adds nothing to the turn, ends no pause, marks nothing and is never sent, asked
 *    about, transcribed or kept. Live mode takes its turns from the same place, so the live voice
 *    never hears it either.
 *  - Each of his turns goes to the judge before it is sent. The gate is open from the call's start
 *    and while he talks with a bot; then any line for a bot goes. A line the judge hears as meant for
 *    someone in the room is dropped and closes the gate, as does [CallSettings.gateQuietMs] of quiet;
 *    once closed, only a line that calls a bot by name goes, and opens it again.
 *  - The "no answer" chip clears when his own voice is heard, not at any sound (T-259, item 8).
 *  - Without an enrolled voice, or in push-to-talk, none of this applies: the call is as before.
 */
class CallEngine(private val callId: String) {
    private var active = false
    private var ended = false
    private var bot: CallBot? = null
    private var mode = CallMode.Direct
    private var settings = CallSettings()
    private val handsFree = HandsFreeTurns(settings)

    /** The own-voice gate, when Burooj has enrolled his voice (T-216). */
    private var ownVoice: OwnVoiceGate? = null

    /** The gate in force: hands-free calls only. Push-to-talk's press is its own address. */
    private val gate: OwnVoiceGate? get() = ownVoice?.takeIf { settings.handsFree }

    /** The bots the call can move to (T-215). */
    private var roster = emptyList<CallBot>()

    /** A finished turn not sent yet, because it, or one before it, waits for the judge (T-215).
     *  [questionId] is set while the judge is deciding where it goes, since [askedAt]. [endedAt]
     *  and [speechEndedAt] are for its timings (T-214). */
    private class HeldTurn(
        val text: String,
        val endedAt: Long,
        val speechEndedAt: Long?,
        var questionId: String? = null,
        var askedAt: Long = 0,
    )

    private val held = ArrayDeque<HeldTurn>()
    private var questionCount = 0

    /** The current listening window: open from [windowOpenedAt] until [windowClosedAt]. While it
     *  is closed but [windowOpenedAt] is still set, the turn is being recognised. */
    private var gateOpen = false
    private var windowOpenedAt: Long? = null
    private var windowClosedAt: Long? = null
    private val heard = mutableListOf<String>()

    /** Push-to-talk: when the last speech [heard] holds ended (T-214's timings). */
    private var heardEndedAt: Long? = null

    /** Every line the call's transcript holds, for a mark's window (T-214). */
    private val lines = mutableListOf<TranscriptLine>()

    /** When the last "Radio, that felt off" was marked (T-214). */
    private var lastMarkAt: Long? = null

    /** The last stretch of speech, without any marker, for a marker split across a pause (T-214). */
    private var lastStretch: CallEvent.SpeechSegment? = null

    /** A keyword-spotter hit for the marker, waiting for its stretch's transcript (T-214). A
     *  stretch that began after it shows it had none, and drops it (T-261). */
    private var spottedMarkAt: Long? = null

    /** The last stretch whose transcript is in, and whether it said the phrase as Burooj's words,
     *  for a spotter hit that comes after it (T-261). */
    private var lastHeard: Heard? = null

    private class Heard(val startedAt: Long, val endedAt: Long, val saidAsWords: Boolean)

    /** When the latest stretch of speech began: one that began after [lastHeard] ended has no
     *  transcript yet, and a spotter hit then belongs to it (PR #35 round 2). */
    private var speechStartedAt: Long? = null

    /** The line of the reply playing now, for a mark made while it plays (T-214). */
    private var playingLine: TranscriptLine? = null

    private var turnCount = 0
    private var utteranceCount = 0

    /** A turn sent and not yet answered: who it went to, whether the backend started it, and when
     *  the call last heard anything about it. [timing] is its timings so far (T-214). */
    private class SentTurn(val bot: CallBot, var started: Boolean, var lastHeardAt: Long, val timing: TurnTiming)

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
    private val earlyMessages = mutableMapOf<String, String>()

    private var playing: String? = null
    private var unanswered: CallBot? = null

    /** When something last passed between Burooj and a bot: the call's start, a turn sent, a reply
     *  begun or ended, a turn given up on. The idle end counts from here (T-220). */
    private var lastActiveAt = 0L

    /** Whether the microphone is on: Burooj's gate is open. A hands-free call's gate stays open
     *  while a reply is awaited or plays, when [status] says something else. */
    val micOpen: Boolean get() = active && gateOpen

    val status: CallStatus
        get() = when {
            !active -> CallStatus()
            // Hands-free the gate stays open, so listening is what's left when nothing else is on.
            settings.handsFree && gateOpen -> when {
                playing != null -> CallStatus(speaking = true)
                sentTurns.isNotEmpty() || held.isNotEmpty() -> CallStatus(asking = true)
                // Until Burooj speaks again ([CallEvent.SpeechStarted]).
                unanswered != null -> CallStatus(unanswered = unanswered)
                gate?.open == false -> CallStatus(gateClosed = true)
                else -> CallStatus(talking = true)
            }
            gateOpen -> CallStatus(talking = true)
            windowOpenedAt != null -> CallStatus(recognising = true)
            playing != null -> CallStatus(speaking = true)
            sentTurns.isNotEmpty() || held.isNotEmpty() -> CallStatus(asking = true)
            else -> CallStatus(unanswered = unanswered)
        }

    fun handle(event: CallEvent): List<CallAction> {
        if (ended) return emptyList()
        if (!active && event !is CallEvent.CallStarted) return emptyList()
        return when (event) {
            is CallEvent.CallStarted -> start(event)
            is CallEvent.TalkPressed -> talkPressed(event)
            is CallEvent.TalkReleased -> talkReleased(event)
            is CallEvent.SpeechSegment -> segment(event)
            is CallEvent.EndOfTurn -> endOfTurn(event.at)
            is CallEvent.Run -> run(event)
            is CallEvent.Playback -> playback(event)
            is CallEvent.EndRequested -> end(event.at, EndReason.Burooj)
            is CallEvent.SpeechStarted -> {
                speechStartedAt = event.at
                if (listening) {
                    // Burooj talks again: the last turn's missing answer is old news (push-to-talk clears it at the press).
                    // With the own-voice gate, only once the stretch proves to be his ([segment]).
                    if (playing == null && gate == null) unanswered = null
                    apply(event.at, handsFree.speechStarted(event.at, replyPlaying = playing != null))
                } else emptyList()
            }
            is CallEvent.TurnModelVerdict -> if (listening) apply(event.at, handsFree.verdict(event)) else emptyList()
            is CallEvent.KeywordHit -> when {
                // Heard in a stretch that wasn't Burooj's (T-216): someone else's command or marker,
                // whether it comes before that stretch's segment or after it.
                gate?.othersHit(event.at, speechStartedAt) == true -> emptyList()
                event.keyword == Keyword.ThatFeltOff -> spottedFeltOff(event.at)
                listening -> apply(event.at, handsFree.keyword(event.at, event.keyword, replyPlaying = playing != null))
                else -> emptyList()
            }
            // T-211's timeouts, and in a hands-free call the pause that may have run out.
            is CallEvent.Tick -> {
                gateQuiet(event.at)
                // Turns that are due to end or be sent go first, so they count as activity; only then is the call
                // asked whether ten minutes have passed with nothing happening (T-220).
                val due = tick(event.at) + judgeTimedOut(event.at) + if (listening) apply(event.at, handsFree.tick(event.at)) else emptyList()
                due + if (due.any { it is CallAction.EndCall }) emptyList() else idleEnd(event.at)
            }
            is CallEvent.SettingsChanged -> settingsChanged(event)
            is CallEvent.Roster -> {
                roster = event.bots
                emptyList()
            }
            is CallEvent.JudgeAnswered -> judgeAnswered(event)
            // Rules for these arrive with later tickets (see CallEvent).
            is CallEvent.LiveVoice,
            is CallEvent.Connectivity,
            is CallEvent.Credit,
            -> emptyList()
        }
    }

    /** A hands-free call whose microphone is on: its turns are [handsFree]'s to end. */
    private val listening: Boolean get() = settings.handsFree && gateOpen

    private fun start(event: CallEvent.CallStarted): List<CallAction> {
        if (active) return emptyList()
        active = true
        lastActiveAt = event.at
        bot = event.bot
        mode = event.mode
        settings = event.settings
        roster = event.roster
        handsFree.settings = settings
        if (event.ownVoice) ownVoice = OwnVoiceGate(settings.gateQuietMs).also { it.heard(event.at) }
        return if (settings.handsFree) openHandsFreeGate(event.at) else emptyList()
    }

    /** Hands-free: the gate stays open for the call (T-216 will narrow it to Burooj's own voice). */
    private fun openHandsFreeGate(at: Long): List<CallAction> {
        if (gateOpen) return emptyList()
        gateOpen = true
        windowOpenedAt = at
        windowClosedAt = null
        heard.clear()
        handsFree.reset()
        return listOf(CallAction.OpenGate)
    }

    private fun settingsChanged(event: CallEvent.SettingsChanged): List<CallAction> {
        val was = settings.handsFree
        settings = event.settings
        handsFree.settings = settings
        ownVoice?.quietMs = settings.gateQuietMs
        return when {
            settings.handsFree && !was -> openHandsFreeGate(event.at)
            !settings.handsFree && was && gateOpen -> {
                gateOpen = false
                windowOpenedAt = null
                handsFree.reset()
                listOf(CallAction.CloseGate)
            }
            else -> emptyList()
        }
    }

    private fun apply(at: Long, step: HandsFreeTurns.Step): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        step.tickAt?.let { actions += CallAction.ScheduleTick(it) }
        step.turn?.let { actions += sendTurn(at, it, step.speechEndedAt) }
        return actions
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
            actions += CallAction.StopPlayback
        }
        unanswered = null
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
            return listOf(CallAction.CloseGate) + apply(event.at, handsFree.flush())
        }
        gateOpen = false
        windowClosedAt = event.at
        return listOf(CallAction.CloseGate)
    }

    private fun segment(event: CallEvent.SpeechSegment): List<CallAction> {
        gate?.let { g ->
            if (!g.admitted(event.ownVoice)) {
                // Not Burooj's voice (T-216): it never leaves the phone, and it isn't kept. A marker
                // the spotter heard in it is someone else's too, and so is one that comes later.
                spottedMarkAt = null
                g.dropped(event.startedAt, event.endedAt)
                return if (gateOpen) apply(event.at, handsFree.otherVoice(event.at, maxOf(event.startedAt, event.endedAt))) else emptyList()
            }
            if (event.transcript.isNotBlank()) {
                g.heard(event.endedAt)
                if (playing == null) unanswered = null
            }
        }
        // "Radio, that felt off" comes off the stretch before any turn rule sees it (T-214), and
        // a start of it the last stretch ended with comes off the turn's words too.
        var (text, marked) = FeltOff.strip(event.transcript)
        val before = lastStretch?.takeIf { event.startedAt - it.endedAt <= FeltOff.SPLIT_GAP_MS }?.transcript
        var split = 0
        if (!marked && before != null) {
            split = FeltOff.splitAt(before, text)
            if (split > 0) {
                text = FeltOff.withoutTail(text, split)
                marked = true
            }
        }
        val midSentence = !marked && (FeltOff.saidMidSentence(event.transcript) ||
            before != null && FeltOff.saidMidSentence("$before ${event.transcript}"))
        lastStretch = if (marked) null else event.copy(transcript = text)
        lastHeard = Heard(event.startedAt, event.endedAt, saidAsWords = midSentence)
        // The spotter's hit counts if it was heard in this stretch, unless its transcript has the
        // words as Burooj's own. A hit from before this stretch began had no stretch: it goes.
        val held = spottedMarkAt
        val spotted = held?.takeIf { it >= event.startedAt && it <= event.endedAt + FeltOff.SPOT_LAG_MS }
        if (held != null && (spotted != null || held < event.startedAt)) spottedMarkAt = null
        val markAt = if (marked) spotted ?: event.at else spotted?.takeUnless { midSentence }
        val stretch = if (text != event.transcript) event.copy(transcript = text) else event
        if (settings.handsFree) {
            if (!gateOpen) return emptyList()
            if (split > 0) handsFree.editLast { FeltOff.withoutHead(it, split) }
            // Marked after the turn rules, so the mark holds what they just sent or kept.
            val actions = apply(event.at, handsFree.segment(stretch))
            return if (markAt != null) actions + markFeltOff(markAt) else actions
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
        return if (markAt != null) markFeltOff(markAt) else emptyList()
    }

    private fun endOfTurn(at: Long): List<CallAction> {
        if (settings.handsFree || gateOpen || windowOpenedAt == null) return emptyList()
        val text = heard.joinToString(" ").trim()
        val speechEndedAt = heardEndedAt
        heard.clear()
        heardEndedAt = null
        windowOpenedAt = null
        windowClosedAt = null
        return sendTurn(at, text, speechEndedAt)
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
        return if (heard.saidAsWords) emptyList() else markFeltOff(at)
    }

    /**
     * "Radio, that felt off" at [at]: the moment, with the call's bot and settings and the
     * transcript of the [FeltOff.WINDOW_MS] before it (T-214). The same words heard twice (the
     * spotter's hit, then the transcript) make one mark.
     */
    private fun markFeltOff(at: Long): List<CallAction> {
        val current = bot ?: return emptyList()
        lastMarkAt?.let { if (at - it < FeltOff.SAME_MARK_MS) return emptyList() }
        lastMarkAt = at
        val window = lines.filter { it.at >= at - FeltOff.WINDOW_MS }.toMutableList()
        // The reply being heard is what the mark is most likely about, however long ago it began.
        playingLine?.takeIf { playing != null && it !in window }?.let { window.add(0, it) }
        val unsent = if (settings.handsFree) handsFree.pending() else heard.joinToString(" ")
        held.forEach { window += TranscriptLine(it.endedAt, Speaker.Burooj, it.text) }
        if (unsent.isNotBlank()) window += TranscriptLine(at, Speaker.Burooj, unsent.trim())
        return listOf(CallAction.MarkFeltOff(FeltOffMark(at, current.id, settings, window)))
    }

    /**
     * Burooj's turn is over: send what he said to the current bot, unless it names another bot (or
     * an earlier turn still waits for the judge), in which case it waits its turn (T-215).
     */
    private fun sendTurn(at: Long, text: String, speechEndedAt: Long? = null): List<CallAction> {
        val to = bot ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        // "Bye" ends the call; it is never sent to the bot (T-220).
        if (Goodbye.isGoodbye(text, to, roster)) {
            val line = TranscriptLine(at, Speaker.Burooj, text)
            return listOf(append(line)) + end(at, EndReason.Bye)
        }
        // Live mode sends turns to the live voice and starts hand-offs instead (T-225, T-226).
        if (mode != CallMode.Direct) return emptyList()
        val turn = HeldTurn(text, endedAt = at, speechEndedAt = speechEndedAt)
        if (held.isEmpty() && !mustAsk(text, to)) return dispatch(at, to, turn)
        held.addLast(turn)
        return nextHeld(at)
    }

    /** Send the held turns in order, until one names another bot: ask the judge about that one. */
    private fun nextHeld(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        while (held.isNotEmpty()) {
            val head = held.first()
            if (head.questionId != null) break
            val current = bot ?: break
            if (mustAsk(head.text, current)) {
                val questionId = "$callId-judge-${++questionCount}"
                head.questionId = questionId
                head.askedAt = at
                actions += CallAction.AskJudge(questionId, JudgeQuestion.Addressed(head.text, current.id, botsFor(current)))
                actions += CallAction.ScheduleTick(at + JUDGE_TIMEOUT_MS)
                break
            }
            held.removeFirst()
            actions += dispatch(at, current, head)
        }
        return actions
    }

    /** Whether a turn must wait for the judge: it names another bot (T-215), or the own-voice gate
     *  wants to know it was meant for a bot at all (T-216). */
    private fun mustAsk(text: String, current: CallBot): Boolean =
        gate != null || AddressingRules.namesAnotherBot(text, current, roster)

    /** The bots a line may call: the roster, with the gate also the call's own bot, so that calling
     *  it by name opens a closed gate even before the bot list has come. */
    private fun botsFor(current: CallBot): List<CallBot> =
        if (gate != null && roster.none { it.id == current.id }) roster + current else roster

    private fun judgeAnswered(event: CallEvent.JudgeAnswered): List<CallAction> {
        val answer = event.answer as? JudgeAnswer.Addressed ?: return emptyList()
        val head = held.firstOrNull()?.takeIf { it.questionId == event.questionId } ?: return emptyList()
        return decided(event.at, head, answer)
    }

    /** The judge took too long: the phone's own rules say where the waiting turn goes. */
    private fun judgeTimedOut(at: Long): List<CallAction> {
        val head = held.firstOrNull()?.takeIf { it.questionId != null && at - it.askedAt >= JUDGE_TIMEOUT_MS }
            ?: return emptyList()
        val current = bot ?: return emptyList()
        return decided(at, head, AddressingRules.addressed(head.text, current.id, botsFor(current)))
    }

    /** [head] was spoken to [answer]'s bot (null: to no bot by name). Move the call if that is another
     *  bot of the roster, send the turn, then the turns held behind it. With the own-voice gate, a
     *  turn it turns away is dropped instead (T-216). */
    private fun decided(at: Long, head: HeldTurn, answer: JudgeAnswer.Addressed): List<CallAction> {
        held.removeFirst()
        if (gate?.admitsTurn(answer, at) == false) return nextHeld(at)
        val botId = answer.botId
        val actions = mutableListOf<CallAction>()
        val to = roster.firstOrNull { it.id == botId }
        if (to != null && to.id != bot?.id) {
            bot = to
            actions += CallAction.SwitchBot(to)
        }
        bot?.let { actions += dispatch(at, it, head) }
        return actions + nextHeld(at)
    }

    /** Send every held turn now, each to the bot the phone's rules say it calls, or else the call's. */
    private fun sendHeldByTheRules(at: Long): List<CallAction> {
        val current = bot ?: return emptyList()
        val actions = mutableListOf<CallAction>()
        while (held.isNotEmpty()) {
            val turn = held.removeFirst()
            val answer = AddressingRules.addressed(turn.text, current.id, botsFor(current))
            // The gate still decides whether it goes at all (T-216).
            if (gate?.admitsTurn(answer, at) == false) continue
            val botId = answer.botId
            actions += dispatch(at, roster.firstOrNull { it.id == botId } ?: current, turn)
        }
        return actions
    }

    /** Send [turn] to [to] as one voice turn. */
    private fun dispatch(at: Long, to: CallBot, turn: HeldTurn): List<CallAction> {
        val clientTurnId = "$callId-turn-${++turnCount}"
        lastActiveAt = at
        val timing = TurnTiming(clientTurnId, to.id, turn.speechEndedAt, turn.endedAt, sentAt = at,
            firstAudioAt = null, outcome = TimingOutcome.Spoken)
        sentTurns[clientTurnId] = SentTurn(to, started = false, lastHeardAt = at, timing = timing)
        return listOf(
            append(TranscriptLine(at, Speaker.Burooj, turn.text)),
            CallAction.SendVoiceTurn(to, turn.text, clientTurnId),
        )
    }

    /** Add [line] to the call's transcript, and keep it for marks (T-214). */
    private fun append(line: TranscriptLine): CallAction {
        lines += line
        // Only the window is ever asked for: drop what has long left it.
        while (lines.size > MAX_LINES_KEPT) lines.removeAt(0)
        return CallAction.AppendTranscript(line)
    }

    private fun run(event: CallEvent.Run): List<CallAction> =
        when (val run = event.event) {
            is RunEvent.TurnStarted -> {
                val client = run.clientTurnId
                val turn = client?.let { sentTurns[it] }
                if (turn != null) {
                    backendTurns[run.turnId] = client
                    turn.started = true
                    turn.lastHeardAt = event.at
                    earlyMessages.remove(run.turnId)?.let { replies[client] = it }
                }
                emptyList()
            }
            is RunEvent.BotMessage -> {
                val turnId = run.turnId
                val client = turnId?.let { backendTurns[it] }
                if (client != null) sentTurns[client]?.lastHeardAt = event.at
                if (run.complete && run.text.isNotBlank()) {
                    when {
                        client != null -> replies[client] = run.text.trim()
                        turnId != null -> earlyMessages[turnId] = run.text.trim()
                    }
                }
                emptyList()
            }
            is RunEvent.TurnCompleted -> turnCompleted(event.at, run)
            is RunEvent.BackendRestarted -> sentTurns.keys.toList().flatMap { noAnswer(event.at, it) }
            else -> emptyList()
        }

    private fun turnCompleted(at: Long, run: RunEvent.TurnCompleted): List<CallAction> {
        run.turnId?.let { earlyMessages.remove(it) }
        val client = run.clientTurnId?.takeIf { it in sentTurns } ?: run.turnId?.let { backendTurns[it] }
            ?: return emptyList()
        val reply = replies[client]
        if (run.outcome != "success" || reply.isNullOrBlank()) return noAnswer(at, client)
        val timing = sentTurns[client]?.timing
        val to = forget(client) ?: return emptyList()
        val utteranceId = "$callId-say-${++utteranceCount}"
        playing = utteranceId
        unanswered = null
        lastActiveAt = at
        val line = TranscriptLine(at, Speaker.Bot(to.id), reply)
        playingLine = line
        timing?.let { awaitingAudio[utteranceId] = it }
        return listOf(
            append(line),
            CallAction.Speak(utteranceId, reply, to.voice),
        )
    }

    /** The own-voice gate closes once the conversation has been quiet long enough (T-216). A turn
     *  being said, held, sent or answered, or a reply playing, is not quiet. */
    private fun gateQuiet(at: Long) {
        if (!listening) return
        val busy = playing != null || sentTurns.isNotEmpty() || held.isNotEmpty() || handsFree.pending().isNotEmpty()
        gate?.quiet(at, busy)
    }

    /**
     * Ten minutes with nothing said to a bot and nothing under way: the call is forgotten. "Under way" is a turn
     * being said or waiting to end (either way of talking), a turn sent or held for the judge, and a reply playing.
     */
    private fun idleEnd(at: Long): List<CallAction> {
        // A hands-free call's gate and window are open all call long; what is under way there is Burooj speaking, or
        // words heard that haven't been sent. Push-to-talk: the key held, the turn being recognised, words not yet sent.
        val turnUnderWay = if (settings.handsFree) handsFree.inProgress else gateOpen || windowOpenedAt != null || heard.isNotEmpty()
        val underWay = sentTurns.isNotEmpty() || held.isNotEmpty() || playing != null || turnUnderWay
        if (underWay) {
            // Whatever is going on counts as the call being used: the quiet starts again when it is over.
            lastActiveAt = at
            return emptyList()
        }
        return if (at - lastActiveAt >= IDLE_END_MS) end(at, EndReason.Idle) else emptyList()
    }

    private fun tick(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        // The audio front never said the turn was over: send what was heard.
        val closed = windowClosedAt
        if (!gateOpen && closed != null && at - closed >= END_OF_TURN_TIMEOUT_MS) actions += endOfTurn(at)
        for ((client, turn) in sentTurns.entries.toList()) {
            val limit = if (turn.started) TURN_QUIET_TIMEOUT_MS else TURN_START_TIMEOUT_MS
            if (at - turn.lastHeardAt >= limit) actions += noAnswer(at, client)
        }
        return actions
    }

    private fun noAnswer(at: Long, client: String): List<CallAction> {
        lastActiveAt = at
        val timing = sentTurns[client]?.timing
        val to = forget(client) ?: return emptyList()
        unanswered = to
        val actions = mutableListOf<CallAction>(CallAction.NoAnswer(to, client))
        timing?.let { actions += CallAction.RecordTiming(it.copy(outcome = TimingOutcome.NoAnswer)) }
        return actions
    }

    /** Stops tracking [client]'s turn; anything that arrives for it later is ignored. */
    private fun forget(client: String): CallBot? {
        val turn = sentTurns.remove(client) ?: return null
        backendTurns.values.removeAll { it == client }
        replies.remove(client)
        return turn.bot
    }

    private fun playback(event: CallEvent.Playback): List<CallAction> {
        // A reply beginning or ending is the exchange still going: the idle quiet counts from it (T-220).
        lastActiveAt = event.at
        if (event.state != PlaybackState.Started && event.utteranceId == playing) playing = null
        // The reply's first audio, or its end without any: its turn's timings are complete.
        val timing = awaitingAudio.remove(event.utteranceId) ?: return emptyList()
        return listOf(CallAction.RecordTiming(
            if (event.state == PlaybackState.Started) timing.copy(firstAudioAt = event.at)
            else timing.copy(outcome = TimingOutcome.Unspoken),
        ))
    }

    private fun end(at: Long, reason: EndReason): List<CallAction> {
        // Turns still waiting for the judge are not dropped: each goes where the phone's rules say,
        // before the call ends, without moving the call (Haiku review 8, PR #25).
        val actions = sendHeldByTheRules(at).toMutableList()
        // Turns whose reply hasn't begun to play keep their timings too (T-214).
        sentTurns.values.forEach { actions += CallAction.RecordTiming(it.timing.copy(outcome = TimingOutcome.CallEnded)) }
        awaitingAudio.values.forEach { actions += CallAction.RecordTiming(it.copy(outcome = TimingOutcome.CallEnded)) }
        awaitingAudio.clear()
        if (gateOpen) {
            gateOpen = false
            actions += CallAction.CloseGate
        }
        if (playing != null) {
            playing = null
            actions += CallAction.StopPlayback
        }
        actions += CallAction.EndCall(reason)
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

        /** How long a turn that names another bot waits for the judge before the phone's rules
         *  decide where it goes (T-215). */
        const val JUDGE_TIMEOUT_MS = 4_000L

        /** Ten minutes with nothing said to a bot ends the call (T-220; spec user story 10). */
        const val IDLE_END_MS = 10 * 60 * 1_000L

        /** How many transcript lines the engine keeps for a mark's window (T-214). A window holds
         *  a few; this only bounds a very long call. */
        private const val MAX_LINES_KEPT = 200
    }
}
