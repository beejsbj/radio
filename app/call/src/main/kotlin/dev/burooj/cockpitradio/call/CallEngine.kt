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
 */
class CallEngine(private val callId: String) {
    private var active = false
    private var ended = false
    private var bot: CallBot? = null
    private var mode = CallMode.Direct
    private var settings = CallSettings()
    private val handsFree = HandsFreeTurns(settings)

    /** The bots the call can move to (T-215). */
    private var roster = emptyList<CallBot>()

    /** A finished turn not sent yet, because it, or one before it, waits for the judge (T-215).
     *  [questionId] is set while the judge is deciding where it goes, since [askedAt]. */
    private class HeldTurn(val text: String, var questionId: String? = null, var askedAt: Long = 0)

    private val held = ArrayDeque<HeldTurn>()
    private var questionCount = 0

    /** The current listening window: open from [windowOpenedAt] until [windowClosedAt]. While it
     *  is closed but [windowOpenedAt] is still set, the turn is being recognised. */
    private var gateOpen = false
    private var windowOpenedAt: Long? = null
    private var windowClosedAt: Long? = null
    private val heard = mutableListOf<String>()

    private var turnCount = 0
    private var utteranceCount = 0

    /** A turn sent and not yet answered: who it went to, whether the backend started it, and when
     *  the call last heard anything about it. */
    private class SentTurn(val bot: CallBot, var started: Boolean, var lastHeardAt: Long)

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
            is CallEvent.SpeechStarted ->
                if (listening) {
                    // Burooj talks again: the last turn's missing answer is old news (push-to-talk clears it at the press).
                    if (playing == null) unanswered = null
                    apply(event.at, handsFree.speechStarted(event.at, replyPlaying = playing != null))
                } else emptyList()
            is CallEvent.TurnModelVerdict -> if (listening) apply(event.at, handsFree.verdict(event)) else emptyList()
            is CallEvent.KeywordHit -> if (listening) apply(event.at, handsFree.keyword(event.at, event.keyword, replyPlaying = playing != null)) else emptyList()
            // T-211's timeouts, and in a hands-free call the pause that may have run out.
            is CallEvent.Tick -> tick(event.at) + judgeTimedOut(event.at) + if (listening) apply(event.at, handsFree.tick(event.at)) else emptyList()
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
        bot = event.bot
        mode = event.mode
        settings = event.settings
        roster = event.roster
        handsFree.settings = settings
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
        step.turn?.let { actions += sendTurn(at, it) }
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
        if (settings.handsFree) return if (gateOpen) apply(event.at, handsFree.segment(event)) else emptyList()
        val opened = windowOpenedAt ?: return emptyList()
        val closed = windowClosedAt
        val inWindow = event.startedAt >= opened - SEGMENT_HEAD_MS && (closed == null || event.startedAt < closed)
        if (inWindow && event.transcript.isNotBlank()) heard += event.transcript.trim()
        return emptyList()
    }

    private fun endOfTurn(at: Long): List<CallAction> {
        if (settings.handsFree || gateOpen || windowOpenedAt == null) return emptyList()
        val text = heard.joinToString(" ").trim()
        heard.clear()
        windowOpenedAt = null
        windowClosedAt = null
        return sendTurn(at, text)
    }

    /**
     * Burooj's turn is over: send what he said to the current bot, unless it names another bot (or
     * an earlier turn still waits for the judge), in which case it waits its turn (T-215).
     */
    private fun sendTurn(at: Long, text: String): List<CallAction> {
        val to = bot ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        // Live mode sends turns to the live voice and starts hand-offs instead (T-225, T-226).
        if (mode != CallMode.Direct) return emptyList()
        if (held.isEmpty() && !AddressingRules.namesAnotherBot(text, to, roster)) return dispatch(at, to, text)
        held.addLast(HeldTurn(text))
        return nextHeld(at)
    }

    /** Send the held turns in order, until one names another bot: ask the judge about that one. */
    private fun nextHeld(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        while (held.isNotEmpty()) {
            val head = held.first()
            if (head.questionId != null) break
            val current = bot ?: break
            if (AddressingRules.namesAnotherBot(head.text, current, roster)) {
                val questionId = "$callId-judge-${++questionCount}"
                head.questionId = questionId
                head.askedAt = at
                actions += CallAction.AskJudge(questionId, JudgeQuestion.Addressed(head.text, current.id, roster))
                actions += CallAction.ScheduleTick(at + JUDGE_TIMEOUT_MS)
                break
            }
            held.removeFirst()
            actions += dispatch(at, current, head.text)
        }
        return actions
    }

    private fun judgeAnswered(event: CallEvent.JudgeAnswered): List<CallAction> {
        val answer = event.answer as? JudgeAnswer.Addressed ?: return emptyList()
        val head = held.firstOrNull()?.takeIf { it.questionId == event.questionId } ?: return emptyList()
        return decided(event.at, head, answer.botId)
    }

    /** The judge took too long: the phone's own rules say where the waiting turn goes. */
    private fun judgeTimedOut(at: Long): List<CallAction> {
        val head = held.firstOrNull()?.takeIf { it.questionId != null && at - it.askedAt >= JUDGE_TIMEOUT_MS }
            ?: return emptyList()
        val current = bot ?: return emptyList()
        return decided(at, head, AddressingRules.addressed(head.text, current.id, roster).botId)
    }

    /** [head] was spoken to [botId] (null: to no bot by name). Move the call if that is another bot
     *  of the roster, send the turn, then the turns held behind it. */
    private fun decided(at: Long, head: HeldTurn, botId: String?): List<CallAction> {
        held.removeFirst()
        val actions = mutableListOf<CallAction>()
        val to = roster.firstOrNull { it.id == botId }
        if (to != null && to.id != bot?.id) {
            bot = to
            actions += CallAction.SwitchBot(to)
        }
        bot?.let { actions += dispatch(at, it, head.text) }
        return actions + nextHeld(at)
    }

    /** Send every held turn now, each to the bot the phone's rules say it calls, or else the call's. */
    private fun sendHeldByTheRules(at: Long): List<CallAction> {
        val current = bot ?: return emptyList()
        val actions = mutableListOf<CallAction>()
        while (held.isNotEmpty()) {
            val text = held.removeFirst().text
            val botId = AddressingRules.addressed(text, current.id, roster).botId
            actions += dispatch(at, roster.firstOrNull { it.id == botId } ?: current, text)
        }
        return actions
    }

    /** Send [text] to [to] as one voice turn. */
    private fun dispatch(at: Long, to: CallBot, text: String): List<CallAction> {
        val clientTurnId = "$callId-turn-${++turnCount}"
        sentTurns[clientTurnId] = SentTurn(to, started = false, lastHeardAt = at)
        return listOf(
            CallAction.AppendTranscript(TranscriptLine(at, Speaker.Burooj, text)),
            CallAction.SendVoiceTurn(to, text, clientTurnId),
        )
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
            is RunEvent.BackendRestarted -> sentTurns.keys.toList().flatMap { noAnswer(it) }
            else -> emptyList()
        }

    private fun turnCompleted(at: Long, run: RunEvent.TurnCompleted): List<CallAction> {
        run.turnId?.let { earlyMessages.remove(it) }
        val client = run.clientTurnId?.takeIf { it in sentTurns } ?: run.turnId?.let { backendTurns[it] }
            ?: return emptyList()
        val reply = replies[client]
        if (run.outcome != "success" || reply.isNullOrBlank()) return noAnswer(client)
        val to = forget(client) ?: return emptyList()
        val utteranceId = "$callId-say-${++utteranceCount}"
        playing = utteranceId
        unanswered = null
        return listOf(
            CallAction.AppendTranscript(TranscriptLine(at, Speaker.Bot(to.id), reply)),
            CallAction.Speak(utteranceId, reply, to.voice),
        )
    }

    private fun tick(at: Long): List<CallAction> {
        val actions = mutableListOf<CallAction>()
        // The audio front never said the turn was over: send what was heard.
        val closed = windowClosedAt
        if (!gateOpen && closed != null && at - closed >= END_OF_TURN_TIMEOUT_MS) actions += endOfTurn(at)
        for ((client, turn) in sentTurns.entries.toList()) {
            val limit = if (turn.started) TURN_QUIET_TIMEOUT_MS else TURN_START_TIMEOUT_MS
            if (at - turn.lastHeardAt >= limit) actions += noAnswer(client)
        }
        return actions
    }

    private fun noAnswer(client: String): List<CallAction> {
        val to = forget(client) ?: return emptyList()
        unanswered = to
        return listOf(CallAction.NoAnswer(to, client))
    }

    /** Stops tracking [client]'s turn; anything that arrives for it later is ignored. */
    private fun forget(client: String): CallBot? {
        val turn = sentTurns.remove(client) ?: return null
        backendTurns.values.removeAll { it == client }
        replies.remove(client)
        return turn.bot
    }

    private fun playback(event: CallEvent.Playback): List<CallAction> {
        if (event.state != PlaybackState.Started && event.utteranceId == playing) playing = null
        return emptyList()
    }

    private fun end(at: Long, reason: EndReason): List<CallAction> {
        // Turns still waiting for the judge are not dropped: each goes where the phone's rules say,
        // before the call ends, without moving the call (Haiku review 8, PR #25).
        val actions = sendHeldByTheRules(at).toMutableList()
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
    }
}
