package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Bot
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.EngineSession
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.Question
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceInEvent
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

enum class RadioPhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    MUTED,
    ERROR,
}

data class RadioUiState(
    val modes: List<ModeItem> = emptyList(),
    val selectedModeId: String = MODE_COMMAND_ID,
    val selectedBotId: String? = null,
    val phase: RadioPhase = RadioPhase.IDLE,
    val heard: String = "",
    val doing: String? = null,
    val toolOutput: String = "",
    val notice: String? = null,
    val entries: List<ConversationEntry> = emptyList(),
    val question: Question? = null,
    val sessionOpen: Boolean = false,
    val muted: Boolean = false,
    val spentUsd: Double? = null,
    val voiceAvailable: Boolean = false,
    /** He is speaking, though maybe no words have been made out yet. */
    val heIsSpeaking: Boolean = false,
) {
    val selectedMode: ModeItem?
        get() = modes.firstOrNull { it.id == selectedModeId } ?: modes.firstOrNull()

    val bots: List<Bot>
        get() = selectedMode?.bots.orEmpty()
}

/**
 * Pure coroutine host connecting engines, PhoneTools, Questions, VoiceIn/VoiceOut,
 * and local conversation persistence for the Radio home screen.
 */
class RadioHomeController(
    private val engines: Set<Engine>,
    private val tools: PhoneTools,
    private val questions: Questions,
    private val voiceIn: VoiceIn?,
    private val voiceOut: VoiceOut?,
    private val store: ConversationStore,
    private val prefs: EnginePrefs,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /** He said the talking itself went wrong. Gets the time from his last words to the answer, if there was one. */
    private val onFeltOff: (FeltOff.Kind, RadioUiState, Long?) -> Unit = { _, _, _ -> },
) {
    private val enginesById = engines.associateBy { it.id }

    private var activeSession: EngineSession? = null
    private var activeEngine: Engine? = null
    private var activeSessionTag: String = ""
    private var sessionJob: Job? = null
    private var voiceInJob: Job? = null
    private var quietJob: Job? = null
    private var startedByName = false
    private var lastWordsAtMs: Long? = null
    private var answerWaitMs: Long? = null

    /** The engine is working on something he said or typed. The screen can't tell: it shows "Listening" while he talks. */
    private var answerPending = false

    private var midSentence: Boolean
        get() = _uiState.value.heIsSpeaking
        set(speaking) = _uiState.update { it.copy(heIsSpeaking = speaking) }

    /** The last turn the engine was sent, and whether its answer was cut short. */
    private var lastTurnId: String? = null
    private var lastTurnInterrupted = false

    /** Turns that he said were sent too early. An answer to half a sentence isn't shown or spoken, however late it comes. */
    private val cutOffTurns = mutableSetOf<String>()
    private val unwantedReplies = mutableSetOf<String>()

    /** The same, for an engine that doesn't say which turn it answers: the next reply is that answer. */
    private var dropNextReply = false
    private var activeReplyId: String? = null
    private var activeTurnEntryId: String? = null
    private var currentVoiceTurnId: String? = null

    /** Replies given to [voiceOut] that he hasn't heard to the end. The engine is often done long before the voice. */
    private val speaking = mutableSetOf<String>()

    private val _uiState =
        MutableStateFlow(
            initialState(),
        )
    val uiState: StateFlow<RadioUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            questions.current.collect { question ->
                _uiState.update { it.copy(question = question) }
            }
        }
        val availabilityFlows = engines.map { it.availability }
        val botFlows = engines.map { it.bots }
        if (availabilityFlows.isNotEmpty() || botFlows.isNotEmpty()) {
            scope.launch {
                merge(*(availabilityFlows + botFlows).toTypedArray()).collect {
                    refreshModes()
                }
            }
        }
        if (voiceOut != null) {
            scope.launch {
                voiceOut.events.collect(::handleVoiceOut)
            }
        }
    }

    private fun initialState(): RadioUiState {
        val modes = buildModeItems(engines)
        val savedId = prefs.getLastEngineId()
        val selectedId = if (modes.any { it.id == savedId }) savedId else MODE_COMMAND_ID
        val initialEntries = store.load()
        val selectedMode = modes.firstOrNull { it.id == selectedId }
        val initialNotice =
            when {
                selectedMode == null -> null
                !selectedMode.ready -> selectedMode.statusText
                selectedMode.costsMoney -> "Picked by hand · starts when you talk"
                else -> null
            }
        return RadioUiState(
            modes = modes,
            selectedModeId = selectedId,
            selectedBotId = selectedMode?.bots?.firstOrNull()?.id,
            entries = initialEntries,
            question = questions.current.value,
            voiceAvailable = voiceIn != null,
            notice = initialNotice,
        )
    }

    private fun refreshModes() {
        val before = _uiState.value
        val botsNow = enginesById[before.selectedModeId]?.bots?.value.orEmpty()
        if (before.sessionOpen && before.selectedBotId != null && botsNow.none { it.id == before.selectedBotId }) {
            // The open session talks to a bot that is gone; never let the next message go to it unseen.
            endSession()
        }
        _uiState.update { state ->
            val modes = buildModeItems(engines)
            val selected = modes.firstOrNull { it.id == state.selectedModeId }
            val nextBotId =
                when {
                    selected == null || selected.bots.isEmpty() -> null
                    selected.bots.any { it.id == state.selectedBotId } -> state.selectedBotId
                    else -> selected.bots.first().id
                }
            state.copy(modes = modes, selectedBotId = nextBotId)
        }
    }

    /** Switches the active way of talking and persists the choice locally. Never auto-opens Live. */
    fun selectMode(modeId: String) {
        val current = _uiState.value
        val target = current.modes.firstOrNull { it.id == modeId } ?: return
        if (current.sessionOpen && activeEngine?.id != modeId) {
            endSession()
        }
        prefs.setLastEngineId(modeId)
        val notice =
            when {
                !target.ready -> target.statusText
                target.costsMoney -> "Picked by hand · starts when you talk"
                else -> null
            }
        _uiState.update {
            it.copy(
                selectedModeId = modeId,
                selectedBotId = if (it.selectedModeId == modeId) it.selectedBotId else target.bots.firstOrNull()?.id,
                notice = notice,
                doing = null,
                spentUsd = null,
                phase = if (it.sessionOpen) it.phase else RadioPhase.IDLE,
            )
        }
    }

    fun selectBot(botId: String) {
        val current = _uiState.value
        if (current.bots.none { it.id == botId }) return
        if (current.sessionOpen && current.selectedBotId != botId) {
            endSession()
        }
        _uiState.update { it.copy(selectedBotId = botId) }
    }

    /** Primary talk button action. */
    fun onTalkTapped() {
        val state = _uiState.value
        when {
            speaking.isNotEmpty() || state.phase == RadioPhase.SPEAKING || state.phase == RadioPhase.THINKING -> {
                interrupt()
            }

            state.sessionOpen && state.muted -> {
                toggleMute()
            }

            state.sessionOpen && voiceInJob != null -> {
                // Stop listening without ending the session.
                stopListening()
                _uiState.update { it.copy(phase = RadioPhase.IDLE, doing = null) }
            }

            else -> {
                listen()
            }
        }
    }

    private fun listen() {
        val session = ensureSessionOpen() ?: return
        val engine = activeEngine ?: return
        if (engine.audio == AudioUse.OWNS_DEVICE) {
            _uiState.update { it.copy(phase = RadioPhase.LISTENING, doing = "Listening", notice = null) }
            return
        }
        if (voiceIn == null) {
            _uiState.update {
                it.copy(
                    phase = RadioPhase.IDLE,
                    notice = "Voice isn't ready yet. Type below to talk.",
                )
            }
            return
        }
        startListening(session, engine.audio)
    }

    /**
     * He said "Hey [name]". A bot's name picks that bot; any other name means Radio, in the mode he uses now. A name
     * misheard must never cost money, so for a mode that does, this uses Command.
     *
     * @return what stood in the way, to be said aloud: he may not be looking.
     */
    fun startByName(name: String): String? {
        val state = _uiState.value
        val withBot = state.modes.firstOrNull { mode -> mode.ready && !mode.costsMoney && mode.bots.any { it.name.equals(name, true) } }
        when {
            withBot != null -> {
                if (withBot.id != state.selectedModeId) selectMode(withBot.id)
                selectBot(withBot.bots.first { it.name.equals(name, true) }.id)
            }

            // Also when that conversation is still open, since talking in it costs money again.
            state.selectedMode?.costsMoney == true -> {
                selectMode(MODE_COMMAND_ID)
            }
        }
        if (speaking.isNotEmpty()) interrupt()
        if (_uiState.value.muted) toggleMute()
        if (voiceInJob == null) listen()
        startedByName = voiceInJob != null
        stopWhenQuiet()
        return _uiState.value.notice.takeIf { voiceInJob == null && activeEngine?.audio != AudioUse.OWNS_DEVICE }
    }

    /**
     * A conversation started by voice ends by itself, so a misheard name doesn't leave the microphone open. Soon when
     * nothing is going on, also after a failure. Otherwise after a long time in which nothing changed: words that never
     * come, or an answer that never does, mustn't keep it open either.
     */
    private fun stopWhenQuiet() {
        quietJob?.cancel()
        if (!startedByName) return
        quietJob =
            scope.launch {
                uiState.map { it.phase to it.heard }.distinctUntilChanged().collectLatest { (phase, heard) ->
                    val atRest = phase == RadioPhase.LISTENING || phase == RadioPhase.ERROR
                    // While words are on screen he is mid-sentence, or asked it to hold on.
                    delay(if (atRest && heard.isBlank() && !midSentence) QUIET_MS else STUCK_MS)
                    stopListening()
                    _uiState.update {
                        if (atRest) it.copy(phase = RadioPhase.IDLE, doing = null, heard = "") else it.copy(heard = "")
                    }
                }
            }
    }

    /** Sends typed text. Always works even with no voice module installed. */
    fun sendTyped(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val session = ensureSessionOpen() ?: return
        val turnId = newId("turn")
        val entry =
            ConversationEntry(
                id = turnId,
                role = EntryRole.HIM,
                text = text,
                engineId = activeEngine?.id,
                timestampMs = clockMs(),
            )
        appendEntryAndPersist(entry)
        _uiState.update {
            it.copy(
                heard = "",
                doing = "Working",
                notice = null,
                phase = RadioPhase.THINKING,
                toolOutput = "",
            )
        }
        noteSent(turnId)
        session.send(Input.Words(turnId = turnId, text = text, final = true, spoken = false))
    }

    /** Applies a ToolEvent directly (useful for hosts streaming tool output; Output always appends). */
    fun onToolEvent(
        callId: String,
        event: ToolEvent,
    ) {
        when (event) {
            is ToolEvent.Output -> {
                _uiState.update { state ->
                    val appended = state.toolOutput + event.text
                    state.copy(toolOutput = appended)
                }
            }

            is ToolEvent.Finished -> {
                handleToolFinished(callId, event.result)
            }
        }
    }

    /** Answers the question using the exact ID that was shown on screen. */
    fun answerQuestion(
        questionId: String,
        answer: Answer,
    ): Boolean = questions.answer(questionId, answer)

    fun toggleMute() {
        val session = activeSession ?: return
        val next = !_uiState.value.muted
        session.setMuted(next)
        _uiState.update {
            it.copy(
                muted = next,
                phase =
                    when {
                        next -> RadioPhase.MUTED
                        voiceInJob != null -> RadioPhase.LISTENING
                        else -> RadioPhase.IDLE
                    },
            )
        }
    }

    fun interrupt() {
        tellInterrupted(silence())
        _uiState.update {
            it.copy(
                phase = if (voiceInJob != null && !it.muted) RadioPhase.LISTENING else RadioPhase.IDLE,
                doing = null,
            )
        }
    }

    private fun noteSent(turnId: String) {
        answerPending = true
        lastTurnId = turnId
        lastTurnInterrupted = false
        dropNextReply = false
    }

    /** Radio took half a sentence for a whole one, so whatever comes of it is unwanted. */
    private fun cutOff() {
        val answering = answerPending || speaking.isNotEmpty()
        if (answering || lastTurnInterrupted) {
            lastTurnId?.let { cutOffTurns += it }
            val begun = speaking + listOfNotNull(activeReplyId)
            unwantedReplies += begun
            dropNextReply = answerPending && begun.isEmpty()
            activeReplyId = null
        }
        if (answering) interrupt()
    }

    /** True for a piece of an answer that he must not get. The engine is told once that he heard none of it. */
    private fun unwanted(
        entryId: String,
        event: EngineEvent.ReplyText,
    ): Boolean {
        if (entryId in unwantedReplies) return true
        val drop = if (event.turnId == null) dropNextReply else event.turnId in cutOffTurns
        if (!drop) return false
        dropNextReply = false
        unwantedReplies += entryId
        activeSession?.interrupt(Playback(event.replyId, "", 0))
        return true
    }

    /** The app was swiped away. A conversation started by hand ends with it; one started by name ends by itself. */
    fun appClosed() {
        if (voiceInJob != null && !startedByName) endSession()
    }

    private fun tellInterrupted(heard: Playback?) {
        answerPending = false
        lastTurnInterrupted = true
        activeSession?.interrupt(heard?.copy(replyId = heard.replyId.removePrefix("$activeSessionTag:")))
    }

    fun endSession() {
        stopListening()
        silence()
        val session = activeSession
        activeSession = null
        activeEngine = null
        answerPending = false
        sessionJob?.cancel()
        sessionJob = null
        activeReplyId = null
        activeTurnEntryId = null
        currentVoiceTurnId = null
        lastTurnId = null
        cutOffTurns.clear()
        unwantedReplies.clear()
        dropNextReply = false
        session?.close()
        _uiState.update {
            it.copy(
                sessionOpen = false,
                phase = RadioPhase.IDLE,
                doing = null,
                muted = false,
                heard = "",
                toolOutput = "",
            )
        }
        persist()
    }

    fun clear() {
        endSession()
    }

    private fun ensureSessionOpen(): EngineSession? {
        activeSession?.let { return it }
        val state = _uiState.value
        val mode = state.selectedMode
        val engine = mode?.let { enginesById[it.id] }
        if (mode == null || engine == null || !mode.ready) {
            val reason = mode?.statusText ?: "No engine ready"
            _uiState.update { it.copy(notice = reason, phase = RadioPhase.ERROR) }
            return null
        }
        val session =
            engine.open(
                SessionStart(
                    tools = tools,
                    questions = questions,
                    before = state.entries.toSaidHistory(),
                    botId = state.selectedBotId,
                ),
            )
        val sessionTag = newId("s")
        activeEngine = engine
        activeSession = session
        activeSessionTag = sessionTag
        _uiState.update { it.copy(sessionOpen = true, notice = null, muted = false) }
        sessionJob?.cancel()
        sessionJob =
            scope.launch {
                session.events.collect { event -> handleEngineEvent(engine.id, sessionTag, event) }
            }
        return session
    }

    private fun startListening(
        session: EngineSession,
        audio: AudioUse,
    ) {
        val mic = voiceIn ?: return
        stopListening()
        _uiState.update { it.copy(phase = RadioPhase.LISTENING, doing = "Listening", notice = null, heard = "") }
        voiceInJob =
            scope.launch {
                mic
                    .listen(
                        words = audio == AudioUse.WORDS,
                        audio = audio == AudioUse.STREAMS,
                    ).collect { event ->
                        when (event) {
                            is VoiceInEvent.SpeechStarted -> {
                                currentVoiceTurnId = event.turnId
                                activeTurnEntryId = null
                                midSentence = true
                                stopWhenQuiet()
                                _uiState.update { it.copy(heard = "", phase = RadioPhase.LISTENING, doing = "Listening") }
                                session.send(Input.SpeechStarted(event.turnId))
                            }

                            is VoiceInEvent.Heard -> {
                                // Heard always replaces earlier text for the turn.
                                // Once final, the words are in the conversation; don't show them twice.
                                _uiState.update { it.copy(heard = if (event.final) "" else event.text) }
                                if (event.final) {
                                    midSentence = false
                                    stopWhenQuiet()
                                }
                                val feltOff = if (event.final) FeltOff.said(event.text) else null
                                if (feltOff != null) {
                                    // Not for the engine, so this works offline and at once.
                                    if (feltOff == FeltOff.Kind.CUT_OFF) cutOff() else if (speaking.isNotEmpty()) interrupt()
                                    onFeltOff(feltOff, _uiState.value, answerWaitMs)
                                    _uiState.update { it.copy(notice = "Marked that moment.") }
                                    session.send(Input.Words(event.turnId, "", final = true, spoken = true))
                                    stillWorking()
                                    return@collect
                                }
                                if (event.final && event.text.isNotBlank()) {
                                    lastWordsAtMs = clockMs()
                                    answerWaitMs = null
                                    // He talked over a reply. The engine must know that before it gets the new turn.
                                    if (speaking.isNotEmpty()) tellInterrupted(silence())
                                    val entry =
                                        ConversationEntry(
                                            id = "$activeSessionTag:${event.turnId}",
                                            role = EntryRole.HIM,
                                            text = event.text,
                                            engineId = activeEngine?.id,
                                            timestampMs = clockMs(),
                                        )
                                    appendEntryAndPersist(entry)
                                    _uiState.update { it.copy(phase = RadioPhase.THINKING, doing = "Working") }
                                    noteSent(event.turnId)
                                } else if (event.final) {
                                    stillWorking()
                                }
                                session.send(Input.Words(event.turnId, event.text, event.final, spoken = true))
                            }

                            is VoiceInEvent.Audio -> {
                                session.send(Input.Audio(event.frame))
                            }

                            is VoiceInEvent.Failed -> {
                                voiceInJob = null
                                _uiState.update {
                                    it.copy(
                                        notice = event.failure.message,
                                        doing = null,
                                        phase = RadioPhase.ERROR,
                                    )
                                }
                            }
                        }
                    }
            }
    }

    /** What he just said wasn't for the engine, so it goes on with what it had. */
    private fun stillWorking() {
        if (answerPending && speaking.isEmpty()) _uiState.update { it.copy(phase = RadioPhase.THINKING, doing = "Working") }
    }

    private fun stopListening() {
        startedByName = false
        midSentence = false
        quietJob?.cancel()
        quietJob = null
        voiceInJob?.cancel()
        voiceInJob = null
        currentVoiceTurnId = null
    }

    private fun handleEngineEvent(
        engineId: String,
        sessionTag: String,
        event: EngineEvent,
    ) {
        when (event) {
            is EngineEvent.Opened -> {
                _uiState.update { state ->
                    state.copy(
                        doing = if (voiceInJob != null) "Listening" else null,
                    )
                }
            }

            is EngineEvent.Heard -> {
                // Heard always replaces earlier text.
                // Once final, the words are in the conversation; don't show them twice.
                _uiState.update { it.copy(heard = if (event.final) "" else event.text) }
                if (event.final && event.text.isNotBlank()) {
                    upsertOrAppendHeard(engineId, "$sessionTag:${event.turnId}", event.text)
                }
            }

            is EngineEvent.ReplyText -> {
                // ReplyText always appends to previous pieces for the same replyId within this session.
                val entryId = "$sessionTag:${event.replyId}"
                if (unwanted(entryId, event)) return
                activeReplyId = entryId
                appendReplyPiece(engineId, entryId, event.piece)
                if (event.aloud) {
                    val voice =
                        _uiState.value.bots
                            .firstOrNull { it.id == _uiState.value.selectedBotId }
                            ?.voice
                    voiceOut?.say(entryId, event.piece, voice)
                    if (voiceOut != null) speaking += entryId
                }
                _uiState.update { it.copy(phase = if (event.aloud) RadioPhase.SPEAKING else it.phase, doing = null) }
            }

            is EngineEvent.ReplyAudio -> {
                val entryId = "$sessionTag:${event.replyId}"
                voiceOut?.play(entryId, event.frame)
                if (voiceOut != null) speaking += entryId
                _uiState.update { it.copy(phase = RadioPhase.SPEAKING, doing = null) }
            }

            is EngineEvent.ReplyEnded -> {
                val entryId = "$sessionTag:${event.replyId}"
                if (entryId in unwantedReplies) {
                    // A tool of that answer may have started since.
                    if (!answerPending && speaking.isEmpty()) _uiState.update { it.copy(phase = it.atRest(), doing = null) }
                    return
                }
                answerPending = false
                voiceOut?.end(entryId)
                if (activeReplyId == entryId) activeReplyId = null
                persist()
                _uiState.update { state ->
                    state.copy(phase = if (speaking.isEmpty()) state.atRest() else RadioPhase.SPEAKING, doing = null)
                }
            }

            is EngineEvent.Speaking -> {
                _uiState.update { state ->
                    state.copy(
                        phase =
                            when {
                                event.on -> RadioPhase.SPEAKING
                                state.muted -> RadioPhase.MUTED
                                state.sessionOpen -> RadioPhase.LISTENING
                                else -> RadioPhase.IDLE
                            },
                    )
                }
            }

            is EngineEvent.Interrupted -> {
                val entryId = "$sessionTag:${event.replyId}"
                if (entryId in speaking) silence()
                event.heard?.text?.let { noteHeard(entryId, it) }
                if (activeReplyId == entryId) activeReplyId = null
                persist()
                _uiState.update { state ->
                    when {
                        // He cut in with a new turn, and that is being worked on already.
                        state.phase == RadioPhase.THINKING && (answerPending || entryId !in unwantedReplies) -> state

                        else -> state.copy(phase = state.atRest(), doing = null)
                    }
                }
            }

            is EngineEvent.ToolStarted -> {
                val entry =
                    ConversationEntry(
                        id = "tool-${event.call.callId}",
                        role = EntryRole.TOOL,
                        text = event.call.name,
                        engineId = engineId,
                        toolName = event.call.name,
                        status = STATUS_RUNNING,
                        timestampMs = clockMs(),
                    )
                appendEntryAndPersist(entry)
                _uiState.update { it.copy(doing = "Using ${event.call.name}", phase = RadioPhase.THINKING) }
            }

            is EngineEvent.ToolFinished -> {
                handleToolFinished(event.callId, event.result)
            }

            is EngineEvent.JobStarted -> {
                _uiState.update { it.copy(doing = event.job.request) }
            }

            is EngineEvent.JobUpdate -> {
                when (val update = event.event) {
                    is JobEvent.Progress -> _uiState.update { it.copy(doing = update.text) }
                    is JobEvent.Finished -> _uiState.update { it.copy(doing = null) }
                }
            }

            is EngineEvent.Spent -> {
                _uiState.update { it.copy(spentUsd = event.usd) }
            }

            is EngineEvent.Failed -> {
                answerPending = false
                val entry =
                    ConversationEntry(
                        id = newId("err"),
                        role = EntryRole.ERROR,
                        text = event.failure.message,
                        engineId = engineId,
                        timestampMs = clockMs(),
                    )
                appendEntryAndPersist(entry)
                _uiState.update { it.copy(notice = event.failure.message, doing = null, phase = RadioPhase.ERROR) }
            }

            is EngineEvent.Closed -> {
                stopListening()
                silence()
                activeSession = null
                activeEngine = null
                answerPending = false
                sessionJob = null
                activeReplyId = null
                val failure = event.failure
                if (failure != null) {
                    val entry =
                        ConversationEntry(
                            id = newId("err"),
                            role = EntryRole.ERROR,
                            text = failure.message,
                            engineId = engineId,
                            timestampMs = clockMs(),
                        )
                    appendEntryAndPersist(entry)
                } else {
                    persist()
                }
                _uiState.update {
                    it.copy(
                        sessionOpen = false,
                        muted = false,
                        doing = null,
                        notice = failure?.message ?: it.notice,
                        phase = if (failure != null) RadioPhase.ERROR else RadioPhase.IDLE,
                    )
                }
            }
        }
    }

    private fun handleToolFinished(
        callId: String,
        result: ToolResult,
    ) {
        val status =
            when (result) {
                is ToolResult.Done -> "Done"
                is ToolResult.Failed -> "Failed: ${result.failure.message}"
                ToolResult.Declined -> "Declined"
                is ToolResult.Cancelled -> "Cancelled"
            }
        val entryId = "tool-$callId"
        _uiState.update { state ->
            val updated =
                state.entries.map { entry ->
                    if (entry.id == entryId) entry.copy(status = status) else entry
                }
            // After he cut an answer off, nothing more may come to say that Radio is done.
            val over = lastTurnInterrupted && !answerPending && speaking.isEmpty() && state.phase == RadioPhase.THINKING
            state.copy(entries = updated, doing = null, phase = if (over) state.atRest() else state.phase)
        }
        persist()
    }

    private fun handleVoiceOut(event: VoiceOutEvent) {
        when (event) {
            is VoiceOutEvent.Started -> {
                if (answerWaitMs == null) answerWaitMs = lastWordsAtMs?.let { clockMs() - it }
                _uiState.update { it.copy(phase = RadioPhase.SPEAKING) }
            }

            is VoiceOutEvent.Finished -> {
                doneSpeaking(event.replyId)
            }

            is VoiceOutEvent.Stopped -> {
                event.heard.text?.let { noteHeard(event.heard.replyId, it) }
                if (event.heard.replyId in speaking) {
                    // Not stopped from here, so his voice stopped it.
                    speaking.clear()
                    tellInterrupted(event.heard)
                }
                doneSpeaking(event.heard.replyId)
            }

            is VoiceOutEvent.Failed -> {
                speaking.clear()
                _uiState.update { it.copy(notice = event.failure.message, phase = RadioPhase.ERROR) }
            }
        }
    }

    private fun doneSpeaking(replyId: String) {
        speaking -= replyId
        if (speaking.isNotEmpty()) return
        _uiState.update { state -> if (state.phase == RadioPhase.SPEAKING) state.copy(phase = state.atRest()) else state }
    }

    private fun RadioUiState.atRest(): RadioPhase =
        when {
            muted -> RadioPhase.MUTED
            voiceInJob != null -> RadioPhase.LISTENING
            else -> RadioPhase.IDLE
        }

    private fun upsertOrAppendHeard(
        engineId: String,
        turnId: String,
        text: String,
    ) {
        _uiState.update { state ->
            val existing = state.entries.indexOfFirst { it.id == turnId }
            val next =
                if (existing >= 0) {
                    state.entries.toMutableList().apply {
                        this[existing] = this[existing].copy(text = text)
                    }
                } else {
                    state.entries +
                        ConversationEntry(
                            id = turnId,
                            role = EntryRole.HIM,
                            text = text,
                            engineId = engineId,
                            timestampMs = clockMs(),
                        )
                }
            state.copy(entries = next)
        }
        persist()
    }

    private fun appendReplyPiece(
        engineId: String,
        replyId: String,
        piece: String,
    ) {
        _uiState.update { state ->
            val existing = state.entries.indexOfFirst { it.id == replyId }
            val next =
                if (existing >= 0) {
                    state.entries.toMutableList().apply {
                        val old = this[existing]
                        this[existing] = old.copy(text = old.text + piece)
                    }
                } else {
                    state.entries +
                        ConversationEntry(
                            id = replyId,
                            role = EntryRole.RADIO,
                            text = piece,
                            engineId = engineId,
                            timestampMs = clockMs(),
                        )
                }
            state.copy(entries = next)
        }
    }

    /** Stops the voice and remembers how much of the reply he heard. */
    private fun silence(): Playback? {
        val stopped = voiceOut?.stop()
        speaking.clear()
        stopped?.text?.let { noteHeard(stopped.replyId, it) }
        return stopped
    }

    /** The screen keeps the whole reply; the engine is told only what he heard. */
    private fun noteHeard(
        entryId: String,
        text: String,
    ) {
        _uiState.update { state ->
            val updated =
                state.entries.map { entry ->
                    if (entry.id == entryId) entry.copy(heard = text) else entry
                }
            state.copy(entries = updated)
        }
    }

    private fun appendEntryAndPersist(entry: ConversationEntry) {
        _uiState.update { state -> state.copy(entries = state.entries.filterNot { it.id == entry.id } + entry) }
        persist()
    }

    private fun persist() {
        store.save(_uiState.value.entries).onFailure {
            _uiState.update { state -> state.copy(notice = "Couldn't save this conversation on the phone.") }
        }
    }

    private fun newId(prefix: String) = "$prefix-${UUID.randomUUID().toString().take(8)}"

    private companion object {
        /** Long enough to think of the next thing to say. */
        const val QUIET_MS = 20_000L

        /** Longer than "hold on" lasts, and than most answers take. */
        const val STUCK_MS = 300_000L
    }
}
