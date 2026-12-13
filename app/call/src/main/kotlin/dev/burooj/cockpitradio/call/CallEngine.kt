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
 */
class CallEngine(private val callId: String) {
    private var active = false
    private var ended = false
    private var bot: CallBot? = null
    private var mode = CallMode.Direct
    private var settings = CallSettings()
    private var roster = emptyList<CallBot>()

    /** The network is down and Burooj has been told so; reset when it comes back. */
    private var offline = false

    /** Approval requests already announced, so a replayed event doesn't cue twice. */
    private val announcedApprovals = mutableSetOf<String>()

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
    private class SentTurn(val bot: CallBot, var started: Boolean, var lastHeardAt: Long, var working: Boolean = false)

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

    val status: CallStatus
        get() = when {
            !active -> CallStatus()
            gateOpen -> CallStatus(talking = true)
            windowOpenedAt != null -> CallStatus(recognising = true)
            playing != null -> CallStatus(speaking = true)
            sentTurns.isNotEmpty() -> CallStatus(asking = true)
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
            is CallEvent.EndRequested -> end(EndReason.Burooj)
            is CallEvent.Tick -> tick(event.at)
            is CallEvent.JudgeAnswered -> judgeAnswered(event)
            is CallEvent.Connectivity -> connectivity(event)
            is CallEvent.Credit -> credit(event)
            is CallEvent.SettingsChanged -> {
                settings = event.settings
                emptyList()
            }
            // Rules for these arrive with later tickets (see CallEvent).
            is CallEvent.KeywordHit,
            is CallEvent.LiveVoice,
            -> emptyList()
        }
    }

    private fun start(event: CallEvent.CallStarted): List<CallAction> {
        if (active) return emptyList()
        active = true
        bot = event.bot
        mode = event.mode
        settings = event.settings
        roster = event.roster
        return emptyList()
    }

    /** [cue] as an action, unless the cues switch is off. */
    private fun cue(cue: Cue, bot: CallBot? = null): List<CallAction> =
        if (settings.cues) listOf(CallAction.PlayCue(cue, bot)) else emptyList()

    /**
     * Burooj addressed another bot. T-215 puts the judge's question and the rest of the rule here;
     * today an answer naming a bot of the roster other than the current one moves the call.
     */
    private fun judgeAnswered(event: CallEvent.JudgeAnswered): List<CallAction> {
        val answer = event.answer as? JudgeAnswer.Addressed ?: return emptyList()
        val to = roster.firstOrNull { it.id == answer.botId } ?: return emptyList()
        if (to.id == bot?.id) return emptyList()
        bot = to
        return listOf<CallAction>(CallAction.SwitchBot(to)) + cue(Cue.Switching, to)
    }

    private fun connectivity(event: CallEvent.Connectivity): List<CallAction> {
        if (event.online) {
            offline = false
            return emptyList()
        }
        if (offline) return emptyList()
        offline = true
        return cue(Cue.NoSignal)
    }

    /**
     * Live mode ran out of credit: carry on in direct mode. T-225 adds the rest of the rule
     * (between turns, never mid-sentence).
     */
    private fun credit(event: CallEvent.Credit): List<CallAction> {
        if (event.liveAvailable || mode != CallMode.Live) return emptyList()
        mode = CallMode.Direct
        return listOf<CallAction>(CallAction.SwitchMode(CallMode.Direct)) + cue(Cue.SwitchedToDirect)
    }

    private fun talkPressed(event: CallEvent.TalkPressed): List<CallAction> {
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
        gateOpen = false
        windowClosedAt = event.at
        return listOf(CallAction.CloseGate)
    }

    private fun segment(event: CallEvent.SpeechSegment): List<CallAction> {
        val opened = windowOpenedAt ?: return emptyList()
        val closed = windowClosedAt
        val inWindow = event.startedAt >= opened - SEGMENT_HEAD_MS && (closed == null || event.startedAt < closed)
        if (inWindow && event.transcript.isNotBlank()) heard += event.transcript.trim()
        return emptyList()
    }

    private fun endOfTurn(at: Long): List<CallAction> {
        if (gateOpen || windowOpenedAt == null) return emptyList()
        val text = heard.joinToString(" ").trim()
        heard.clear()
        windowOpenedAt = null
        windowClosedAt = null
        val to = bot ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        // Live mode sends turns to the live voice and starts hand-offs instead (T-225, T-226).
        if (mode != CallMode.Direct) return emptyList()
        val clientTurnId = "$callId-turn-${++turnCount}"
        sentTurns[clientTurnId] = SentTurn(to, started = false, lastHeardAt = at)
        return cue(Cue.HeardYou) + listOf(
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
            is RunEvent.Tool -> toolRan(event.at, run)
            is RunEvent.ApprovalRequested -> approvalRequested(run)
            is RunEvent.TurnCompleted -> turnCompleted(event.at, run)
            is RunEvent.BackendRestarted -> sentTurns.keys.toList().flatMap { noAnswer(it) }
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
        if (run.finished || !settings.cues || turn.working) return emptyList()
        turn.working = true
        return cue(Cue.Working)
    }

    private fun approvalRequested(run: RunEvent.ApprovalRequested): List<CallAction> {
        if (run.botId != bot?.id || !announcedApprovals.add(run.requestId)) return emptyList()
        return cue(Cue.NeedsYesOrNo)
    }

    private fun turnCompleted(at: Long, run: RunEvent.TurnCompleted): List<CallAction> {
        run.turnId?.let { earlyMessages.remove(it) }
        val client = run.clientTurnId?.takeIf { it in sentTurns } ?: run.turnId?.let { backendTurns[it] }
            ?: return emptyList()
        val reply = replies[client]
        if (run.outcome != "success" || reply.isNullOrBlank()) return noAnswer(client)
        val worked = sentTurns[client]?.working == true
        val to = forget(client) ?: return emptyList()
        val utteranceId = "$callId-say-${++utteranceCount}"
        playing = utteranceId
        unanswered = null
        // "Done" closes a "working": a quick answer has neither.
        return (if (worked) cue(Cue.Done) else emptyList()) + listOf(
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
        // Burooj hears no signal, unless he already has: the network going is what he was told.
        return listOf<CallAction>(CallAction.NoAnswer(to, client)) + if (offline) emptyList() else cue(Cue.NoSignal)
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

    private fun end(reason: EndReason): List<CallAction> {
        val actions = mutableListOf<CallAction>()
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
    }
}
