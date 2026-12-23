package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Availability
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.EngineSession
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.WorkRequest
import dev.burooj.cockpitradio.contract.Worker
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Command mode engine (`id = "command"`) and matching [Worker].
 *
 * Order:
 * 1. Instant commands on the phone (no model, no network).
 * 2. Decision provider chain (paid hosted -> local Mac Ollama -> free words-only -> phone rules).
 * 3. Step loop over [PhoneTools] with step, time, and no-progress limits.
 * 4. Larger jobs go to the [LargerModelHandover] seam (or report plainly that they are too big until #135).
 */
class CommandEngine(
    private val toolsProvider: () -> PhoneTools,
    private val questionsProvider: () -> Questions,
    private val providers: ProviderChain,
    private val touchArbiter: TouchArbiter,
    private val headsetState: HeadsetState,
    private val deviceActions: DeviceActions,
    private val configProvider: () -> CommandConfig,
    private val speechStopHook: SpeechStopHook? = null,
    private val handover: LargerModelHandover? = null,
    private val feedbackCue: FeedbackCue? = null,
    private val phoneAsks: (String) -> Boolean = { false },
) : Engine, Worker {
    override val id: String = ENGINE_ID
    override val label: String = "Command"
    override val audio: AudioUse = AudioUse.WORDS
    override val costsMoney: Boolean = false

    private val _availability = MutableStateFlow<Availability>(Availability.Ready(using = ProviderChain.PHONE_RULES_LABEL))
    override val availability: StateFlow<Availability> = _availability.asStateFlow()

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workerExecutions = ConcurrentHashMap<String, WorkerExecution>()
    private val speechWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val startedOnce = AtomicBoolean(false)

    /** Called by the host when [replyId] finishes playing (or is stopped/failed) on VoiceOut. */
    fun notifyReplySpeechFinished(replyId: String) {
        speechWaiters.remove(replyId)?.complete(Unit)
    }

    /** Defers model-service probing and active-model observation until Command is actually opened or run. */
    private fun ensureStarted() {
        if (!startedOnce.compareAndSet(false, true)) return
        workerScope.launch {
            providers.activeModel.collect { modelName ->
                _availability.value = Availability.Ready(using = modelName)
            }
        }
        workerScope.launch {
            providers.probeModelService()
        }
    }

    override fun open(start: SessionStart): EngineSession {
        ensureStarted()
        return CommandSession(
            start = start,
            providers = providers,
            touchArbiter = touchArbiter,
            headsetState = headsetState,
            deviceActions = deviceActions,
            configProvider = configProvider,
            speechStopHook = speechStopHook,
            handover = handover,
            feedbackCue = feedbackCue,
            phoneAsks = phoneAsks,
            speechWaiters = speechWaiters,
        )
    }

    private class WorkerExecution(
        val events: MutableSharedFlow<JobEvent> = MutableSharedFlow(replay = 1, extraBufferCapacity = 64),
        val terminal: AtomicReference<JobResult?> = AtomicReference(null),
        val started: AtomicBoolean = AtomicBoolean(false),
        @Volatile var session: EngineSession? = null,
        @Volatile var collectorJob: Job? = null,
    ) {
        fun finish(result: JobResult): Boolean {
            if (!terminal.compareAndSet(null, result)) return false
            events.tryEmit(JobEvent.Finished(result))
            return true
        }
    }

    override fun run(request: WorkRequest): Flow<JobEvent> =
        flow {
            ensureStarted()
            val exec = workerExecutions.computeIfAbsent(request.jobId) { WorkerExecution() }
            val alreadyTerminal = exec.terminal.get()
            if (alreadyTerminal != null) {
                emit(JobEvent.Finished(alreadyTerminal))
                return@flow
            }
            if (exec.started.compareAndSet(false, true)) {
                val session =
                    open(
                        SessionStart(
                            tools = toolsProvider(),
                            questions = questionsProvider(),
                            before = request.context,
                        ),
                    )
                exec.session = session
                val collector =
                    workerScope.launch {
                        try {
                            session.events.collect { event ->
                                when (event) {
                                    is EngineEvent.JobUpdate -> {
                                        when (val update = event.event) {
                                            is JobEvent.Progress -> exec.events.tryEmit(update)
                                            is JobEvent.Finished -> {
                                                if (exec.finish(update.result)) {
                                                    session.close()
                                                }
                                            }
                                        }
                                    }

                                    is EngineEvent.Failed -> {
                                        if (exec.finish(JobResult.Failed(event.failure))) {
                                            session.close()
                                        }
                                    }

                                    is EngineEvent.Closed -> {
                                        if (exec.terminal.get() == null) {
                                            exec.finish(
                                                event.failure?.let { JobResult.Failed(it) } ?: JobResult.Cancelled,
                                            )
                                        }
                                    }

                                    else -> Unit
                                }
                            }
                        } catch (_: CancellationException) {
                            exec.finish(JobResult.Cancelled)
                        }
                    }
                exec.collectorJob = collector
                session.send(Input.Words(turnId = request.jobId, text = request.request, final = true, spoken = false))
            }
            // Subscribe after starting (or joining an existing run) and stop on the single terminal Finished event.
            exec.terminal.get()?.let {
                emit(JobEvent.Finished(it))
                return@flow
            }
            exec.events.collect { event ->
                emit(event)
                if (event is JobEvent.Finished) {
                    throw StopCollectingSignal
                }
            }
        }.let { source ->
            flow {
                try {
                    source.collect { emit(it) }
                } catch (_: StopCollectingSignal) {
                    // Normal completion after single terminal JobEvent.Finished.
                }
            }
        }

    override fun cancel(jobId: String) {
        val exec = workerExecutions[jobId] ?: return
        exec.session?.cancelJob(jobId)
        exec.session?.close()
        exec.collectorJob?.cancel()
        exec.finish(JobResult.Cancelled)
    }

    private object StopCollectingSignal : CancellationException("job finished") {
        override fun fillInStackTrace(): Throwable = this
    }

    companion object {
        const val ENGINE_ID = "command"
        const val TOO_BIG_MESSAGE =
            "That's too big for Command mode. A larger model or Hermes bot will take jobs like that once connected."
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class CommandSession(
    private val start: SessionStart,
    private val providers: ProviderChain,
    private val touchArbiter: TouchArbiter,
    private val headsetState: HeadsetState,
    private val deviceActions: DeviceActions,
    private val configProvider: () -> CommandConfig,
    private val speechStopHook: SpeechStopHook?,
    private val handover: LargerModelHandover?,
    private val feedbackCue: FeedbackCue?,
    private val phoneAsks: (String) -> Boolean,
    private val speechWaiters: ConcurrentHashMap<String, CompletableDeferred<Unit>>,
) : EngineSession {
    // A6: Confine all job state to a single thread + token check on TouchArbiter.endJob.
    private val sessionDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + sessionDispatcher)
    private val stateLock = Any()
    private val channel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = channel.receiveAsFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private var closed = false
    private var muted = false

    @Volatile
    private var questionIdAtSpeechStart: String? = null

    private var activeJob: Job? = null
    private var activeJobId: String? = null
    private var activeTurnId: String? = null
    private var activeJobToken: Long = 0L

    @Volatile
    private var activeToolCallId: String? = null

    private val touchListener =
        TouchArbiter.Listener { _ ->
            scope.launch {
                val cancelled = stopActiveJobLocked(report = false)
                if (cancelled != null) {
                    emit(EngineEvent.JobUpdate(cancelled, JobEvent.Finished(JobResult.Cancelled)))
                    sayReply("Stopped because you touched the screen.", aloud = true)
                }
            }
        }

    init {
        touchArbiter.addListener(touchListener)
        emit(EngineEvent.Opened)
    }

    override fun send(input: Input) {
        if (closed) return
        when (input) {
            is Input.SpeechStarted -> {
                // Capture the question ID that was current WHEN HE STARTED SPEAKING.
                questionIdAtSpeechStart = start.questions.current.value?.id
            }

            is Input.Words -> {
                if (!input.final) return
                val text = input.text.trim()
                if (text.isEmpty()) return
                val qId = if (input.spoken) questionIdAtSpeechStart else start.questions.current.value?.id
                questionIdAtSpeechStart = null
                scope.launch {
                    handleUtterance(input.turnId, text, input.spoken, qId)
                }
            }

            is Input.Audio -> Unit
        }
    }

    override fun interrupt(heard: dev.burooj.cockpitradio.contract.Playback?) {
        // Interrupt cuts off speech, not jobs (per Engine.kt contract).
    }

    override fun cancelJob(jobId: String) {
        scope.launch {
            val matches = synchronized(stateLock) { activeJobId == jobId || activeTurnId == jobId }
            if (matches) stopActiveJobLocked(report = true)
        }
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun close() {
        if (closed) return
        closed = true
        touchArbiter.removeListener(touchListener)
        stopActiveJobLocked(report = false)
        emit(EngineEvent.Closed(null))
        channel.close()
    }

    private fun handleUtterance(
        turnId: String,
        text: String,
        spoken: Boolean,
        questionIdWhenStarted: String?,
    ) {
        val instant = InstantCommands.match(text)
        if (instant is InstantCommand.Stop) {
            val stoppedId = stopActiveJobLocked(report = true)
            showCue(if (stoppedId != null) "Stopped." else "Okay.", CueKind.DONE)
            // When invoked via Worker.run (no active job), still publish a terminal Cancelled result.
            if (stoppedId == null) {
                emit(EngineEvent.JobUpdate(turnId, JobEvent.Finished(JobResult.Cancelled)))
            }
            return
        }

        // A1: Exact yes/no and whole-word option matching; ambiguous match answers nothing.
        // Don't swallow a clear instant command (e.g. "read the message from Sarah") as a free-text
        // clarification to an unrelated earlier question with no options.
        val currentQ = start.questions.current.value
        val allowAnswer =
            questionIdWhenStarted != null &&
                currentQ != null &&
                (currentQ.options.isNotEmpty() || instant == null)
        if (allowAnswer && tryAnswerOpenQuestion(questionIdWhenStarted, text)) {
            return
        }

        // Cancel any previous running job before starting a new command.
        stopActiveJobLocked(report = false)

        val jobId = "cmd-${UUID.randomUUID().toString().take(8)}"
        val token = touchArbiter.beginJob()
        val job =
            scope.launch {
                try {
                    val result =
                        if (instant != null) {
                            executeInstant(jobId, text, instant, spoken)
                        } else {
                            executeWithProviders(jobId, text, spoken, askDepth = 0)
                        }
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(result)))
                } catch (_: CancellationException) {
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
                } catch (e: Exception) {
                    val failure = Failure(Failure.Kind.OTHER, e.message ?: "Command failed.")
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Failed(failure))))
                    feedbackCue?.play(CueKind.FAILED)
                    sayReply(failure.message, aloud = spoken)
                } finally {
                    // A6: Only clear touch protection if WE are still the current job.
                    touchArbiter.endJob(token)
                    synchronized(stateLock) {
                        if (activeJobToken == token) {
                            activeJobId = null
                            activeTurnId = null
                            activeJob = null
                            activeJobToken = 0L
                        }
                    }
                }
            }
        synchronized(stateLock) {
            activeJobId = jobId
            activeTurnId = turnId
            activeJob = job
            activeJobToken = token
        }
        emit(EngineEvent.JobStarted(WorkRequest(jobId, text)))
    }

    /**
     * A1:
     * - Yes/No options require an exact match from the word lists (never substring, so "yesterday"
     *   never answers Yes and "I don't know" never answers No).
     * - Other options require whole-word matching, and if 2+ options match, picks neither.
     */
    private fun tryAnswerOpenQuestion(
        questionId: String,
        rawText: String,
    ): Boolean {
        val current = start.questions.current.value ?: return false
        if (current.id != questionId) return false
        val norm = normalizeLabel(rawText)
        val hasYesNo =
            current.options.any { it.id == Option.YES.id } &&
                current.options.any { it.id == Option.NO.id }
        if (hasYesNo) {
            return when (norm) {
                in YES_WORDS -> start.questions.answer(questionId, Answer.Picked(Option.YES.id))
                in NO_WORDS -> start.questions.answer(questionId, Answer.Picked(Option.NO.id))
                else -> if (current.freeText) start.questions.answer(questionId, Answer.Text(rawText)) else false
            }
        }
        val matches =
            current.options.filter { opt ->
                val optNorm = normalizeLabel(opt.label)
                val idNorm = normalizeLabel(opt.id)
                (optNorm.isNotEmpty() && containsWholePhrase(norm, optNorm)) ||
                    (idNorm.isNotEmpty() && norm == idNorm)
            }
        if (matches.size == 1) {
            return start.questions.answer(questionId, Answer.Picked(matches.first().id))
        }
        if (matches.size > 1) {
            return false
        }
        return if (current.freeText) {
            start.questions.answer(questionId, Answer.Text(rawText))
        } else {
            false
        }
    }

    private fun containsWholePhrase(
        haystack: String,
        needle: String,
    ): Boolean = " $haystack ".contains(" $needle ")

    private suspend fun executeInstant(
        jobId: String,
        rawText: String,
        cmd: InstantCommand,
        spoken: Boolean,
    ): JobResult =
        when (cmd) {
            InstantCommand.Stop -> {
                showCue("Stopped.", CueKind.DONE)
                JobResult.Cancelled
            }

            is InstantCommand.OpenApp -> {
                progress(jobId, "Looking for ${cmd.appName}")
                val apps = fetchApps()
                when (val match = AppMatcher.match(cmd.appName, apps)) {
                    is AppMatch.Single -> openApp(jobId, match.app)
                    is AppMatch.Ambiguous -> askWhichApp(jobId, match.candidates)
                    // A8: "Open wifi settings" / "go to the about page" falls through to the decision model.
                    AppMatch.None -> executeWithProviders(jobId, rawText, spoken, askDepth = 0)
                }
            }

            is InstantCommand.SystemAction -> {
                progress(jobId, cmd.spokenDone)
                val res = callTool(jobId, cmd.toolName, buildJsonObject {})
                when (res) {
                    is ToolResult.Done -> {
                        showCue(cmd.spokenDone, CueKind.DONE)
                        JobResult.Done(cmd.spokenDone)
                    }
                    is ToolResult.Cancelled -> JobResult.Cancelled
                    is ToolResult.Declined -> JobResult.Cancelled
                    is ToolResult.Failed -> {
                        failReply("Couldn't do that.", spoken)
                        JobResult.Failed(res.failure)
                    }
                }
            }

            is InstantCommand.Scroll -> {
                progress(jobId, "Scrolling ${cmd.direction}")
                touchArbiter.actionStarted(gesture = true)
                val res =
                    try {
                        callTool(jobId, "scroll", buildJsonObject { put("direction", cmd.direction) })
                    } finally {
                        touchArbiter.actionEnded(gesture = true)
                    }
                when (res) {
                    is ToolResult.Done -> {
                        showCue("Scrolled ${cmd.direction}.", CueKind.DONE)
                        JobResult.Done("Scrolled ${cmd.direction}.")
                    }
                    is ToolResult.Cancelled -> JobResult.Cancelled
                    is ToolResult.Declined -> JobResult.Cancelled
                    is ToolResult.Failed -> {
                        failReply("Couldn't scroll.", spoken)
                        JobResult.Failed(res.failure)
                    }
                }
            }

            is InstantCommand.Volume -> {
                val ok = deviceActions.adjustVolume(cmd.mode)
                if (ok) {
                    showCue("Volume updated.", CueKind.DONE)
                    JobResult.Done("Volume updated.")
                } else {
                    failReply("Couldn't change volume.", spoken)
                    JobResult.Failed(Failure(Failure.Kind.OTHER, "Couldn't change volume."))
                }
            }

            is InstantCommand.Flashlight -> {
                val ok = deviceActions.setFlashlight(cmd.on)
                when {
                    !ok -> {
                        failReply("Couldn't change the flashlight.", spoken)
                        JobResult.Failed(Failure(Failure.Kind.OTHER, "Couldn't change the flashlight."))
                    }
                    cmd.on -> {
                        showCue("Flashlight on.", CueKind.DONE)
                        JobResult.Done("Flashlight on.")
                    }
                    else -> {
                        showCue("Flashlight off.", CueKind.DONE)
                        JobResult.Done("Flashlight off.")
                    }
                }
            }

            InstantCommand.Battery -> {
                val res = callTool(jobId, "get_battery", buildJsonObject {})
                when (res) {
                    is ToolResult.Done -> {
                        val jsonText = res.text.indexOf('{').takeIf { it >= 0 }?.let { res.text.substring(it) } ?: res.text
                        val obj = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
                        val pct = obj?.get("percent")?.jsonPrimitive?.intOrNull
                        val msg = if (pct != null) "Battery is at $pct percent." else res.text
                        sayReply(msg, aloud = spoken)
                        JobResult.Done(msg)
                    }
                    is ToolResult.Cancelled -> JobResult.Cancelled
                    is ToolResult.Declined -> JobResult.Cancelled
                    is ToolResult.Failed -> {
                        failReply("Couldn't read the battery level.", spoken)
                        JobResult.Failed(res.failure)
                    }
                }
            }

            is InstantCommand.SetTimer -> {
                val args =
                    buildJsonObject {
                        put("action", "android.intent.action.SET_TIMER")
                        put(
                            "extras",
                            buildJsonObject {
                                put("android.intent.extra.alarm.LENGTH", cmd.seconds)
                                put("android.intent.extra.alarm.SKIP_UI", true)
                            },
                        )
                    }
                val res = callTool(jobId, "send_intent", args)
                when (res) {
                    is ToolResult.Done -> {
                        showCue("Timer set.", CueKind.DONE)
                        JobResult.Done("Timer set.")
                    }
                    is ToolResult.Cancelled -> JobResult.Cancelled
                    is ToolResult.Declined -> JobResult.Cancelled
                    is ToolResult.Failed -> {
                        failReply("Couldn't set that timer.", spoken)
                        JobResult.Failed(res.failure)
                    }
                }
            }

            is InstantCommand.SetAlarm -> {
                val args =
                    buildJsonObject {
                        put("action", "android.intent.action.SET_ALARM")
                        put(
                            "extras",
                            buildJsonObject {
                                put("android.intent.extra.alarm.HOUR", cmd.hour)
                                put("android.intent.extra.alarm.MINUTES", cmd.minute)
                                put("android.intent.extra.alarm.SKIP_UI", true)
                            },
                        )
                    }
                val res = callTool(jobId, "send_intent", args)
                val formatted = "%d:%02d".format(cmd.hour, cmd.minute)
                when (res) {
                    is ToolResult.Done -> {
                        showCue("Alarm set for $formatted.", CueKind.DONE)
                        JobResult.Done("Alarm set for $formatted.")
                    }
                    is ToolResult.Cancelled -> JobResult.Cancelled
                    is ToolResult.Declined -> JobResult.Cancelled
                    is ToolResult.Failed -> {
                        failReply("Couldn't set that alarm.", spoken)
                        JobResult.Failed(res.failure)
                    }
                }
            }

            is InstantCommand.ReadNotifications -> {
                val reader =
                    NotificationReader(
                        start.tools,
                        start.questions,
                        headsetState,
                        speechStopHook,
                        onActiveCall = { activeToolCallId = it },
                    )
                val replyId = newReplyId()
                var streamed = false
                var speechWaiter: CompletableDeferred<Unit>? = null
                val result =
                    reader.readMatching(
                        query = cmd.query,
                        onAllPiecesQueued = {
                            if (streamed) {
                                if (spoken && headsetState.connected.value) {
                                    speechWaiter = CompletableDeferred<Unit>().also { speechWaiters[replyId] = it }
                                }
                                emit(EngineEvent.ReplyEnded(replyId))
                            }
                        },
                        awaitPlaybackEnd = {
                            val waiter = speechWaiter ?: return@readMatching
                            try {
                                withTimeoutOrNull(MAX_SPEECH_WATCH_MS) { waiter.await() }
                            } finally {
                                speechWaiters.remove(replyId, waiter)
                            }
                        },
                    ) { piece ->
                        streamed = true
                        emit(EngineEvent.ReplyText(replyId, piece, aloud = spoken && headsetState.connected.value))
                    }
                if (streamed && speechWaiter == null) {
                    emit(EngineEvent.ReplyEnded(replyId))
                }
                when (result) {
                    is NotificationReadResult.ReadAloud -> JobResult.Done(result.spokenText)
                    is NotificationReadResult.NoHeadset -> {
                        // B15: show text silently on screen, speak only one short sentence.
                        sayReply(result.displayText, aloud = false)
                        sayReply(result.spokenNotice, aloud = spoken)
                        JobResult.Done(result.spokenNotice)
                    }
                    is NotificationReadResult.StoppedHeadsetRemoved -> {
                        sayReply(result.message, aloud = false)
                        JobResult.Cancelled
                    }
                    is NotificationReadResult.Ambiguous -> askNotification(result.question, result.candidates, spoken)
                    is NotificationReadResult.NotFound -> {
                        sayReply(result.message, aloud = spoken)
                        JobResult.Failed(Failure(Failure.Kind.OTHER, result.message))
                    }
                    is NotificationReadResult.Failed -> {
                        failReply(result.message, spoken)
                        JobResult.Failed(Failure(Failure.Kind.OTHER, result.message))
                    }
                }
            }

            is InstantCommand.ReplyNotification -> {
                val reader =
                    NotificationReader(
                        start.tools,
                        start.questions,
                        headsetState,
                        speechStopHook,
                        onActiveCall = { activeToolCallId = it },
                    )
                when (val res = reader.replyWithConfirmation(cmd.target, cmd.text)) {
                    is NotificationReplyResult.Replied -> {
                        showCue(res.message, CueKind.DONE)
                        JobResult.Done(res.message)
                    }
                    is NotificationReplyResult.Declined -> {
                        showCue(res.message, CueKind.DONE)
                        JobResult.Cancelled
                    }
                    is NotificationReplyResult.Failed -> {
                        failReply(res.message, spoken)
                        JobResult.Failed(Failure(Failure.Kind.OTHER, res.message))
                    }
                }
            }
        }

    private suspend fun executeWithProviders(
        jobId: String,
        text: String,
        spoken: Boolean,
        askDepth: Int,
    ): JobResult {
        progress(jobId, "Thinking")
        // Explicit "type <words> into <field>" goes straight to the screen loop so models can't misclassify it as too_big.
        val explicitTyped = OnDeviceRulesProvider.extractQuotedOrTypedText(text)
        val apps = if (explicitTyped != null) emptyList() else fetchApps()
        val intent =
            if (explicitTyped != null) {
                IntentDecision(IntentDecision.Kind.SCREEN_TASK, textToType = explicitTyped)
            } else {
                providers.decideIntent(IntentRequest(utterance = text, apps = apps))
            }
        return when (intent.kind) {
            IntentDecision.Kind.TOO_BIG -> {
                val handed = handover?.handOver(WorkRequest(jobId, text, start.before))
                val msg = handed?.message ?: CommandEngine.TOO_BIG_MESSAGE
                sayReply(msg, aloud = spoken)
                if (handed?.accepted == true) JobResult.Done(msg) else JobResult.Failed(Failure(Failure.Kind.OTHER, msg))
            }

            IntentDecision.Kind.ASK -> {
                // A11: Open a real free-text question (spoken once by controller) and continue with original + answer.
                val q = intent.question ?: "What would you like me to do?"
                if (askDepth >= MAX_ASK_DEPTH) {
                    sayReply(q, aloud = spoken)
                    return JobResult.Failed(Failure(Failure.Kind.OTHER, q))
                }
                val answer = start.questions.ask(text = q, freeText = true)
                if (answer is Answer.Text && answer.text.isNotBlank()) {
                    executeWithProviders(jobId, "$text. Clarification: ${answer.text}", spoken, askDepth + 1)
                } else {
                    JobResult.Cancelled
                }
            }

            IntentDecision.Kind.OPEN_APP -> {
                val app = apps.firstOrNull { it.packageId == intent.targetPackage }
                if (app != null) {
                    openApp(jobId, app)
                } else {
                    failReply("I couldn't find that app.", spoken)
                    JobResult.Failed(Failure(Failure.Kind.OTHER, "I couldn't find that app."))
                }
            }

            IntentDecision.Kind.SCREEN_TASK -> {
                // For requests like "find about phone in settings" from Home/another app, open the explicitly named app first.
                if (intent.textToType == null && apps.isNotEmpty()) {
                    val namedApp = findTrailingInApp(text, apps)
                    if (namedApp != null) {
                        progress(jobId, "Opening ${namedApp.name}")
                        touchArbiter.actionStarted(gesture = false)
                        val openRes =
                            try {
                                callTool(jobId, "open_app", buildJsonObject { put("package_id", namedApp.packageId) })
                            } finally {
                                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
                            }
                        when (openRes) {
                            is ToolResult.Cancelled, is ToolResult.Declined -> return JobResult.Cancelled
                            is ToolResult.Failed -> {
                                failReply("Couldn't open ${namedApp.name}.", spoken)
                                return JobResult.Failed(openRes.failure)
                            }
                            is ToolResult.Done -> delay(800L)
                        }
                    }
                }
                val loop =
                    CommandLoop(
                        tools = start.tools,
                        questions = start.questions,
                        providers = providers,
                        touchArbiter = touchArbiter,
                        configProvider = configProvider,
                        onProgress = { progress(jobId, it) },
                        onToolCall = { call, res ->
                            emit(EngineEvent.ToolStarted(call, jobId))
                            emit(EngineEvent.ToolFinished(call.callId, res))
                        },
                        onActiveCall = { activeToolCallId = it },
                        phoneAsks = phoneAsks,
                    )
                when (val outcome = loop.run(goal = text, textToType = intent.textToType)) {
                    is LoopOutcome.Done -> {
                        showCue(outcome.message, CueKind.DONE)
                        JobResult.Done(outcome.message)
                    }
                    // IMPORTANT: say "typed", NEVER "sent".
                    is LoopOutcome.Typed -> {
                        val msg = "Typed \"${outcome.text}\"."
                        sayReply(msg, aloud = spoken)
                        JobResult.Done(msg)
                    }
                    is LoopOutcome.Asked -> {
                        if (askDepth >= MAX_ASK_DEPTH) {
                            sayReply(outcome.question, aloud = spoken)
                            JobResult.Failed(Failure(Failure.Kind.OTHER, outcome.question))
                        } else {
                            val answer = start.questions.ask(text = outcome.question, freeText = true)
                            if (answer is Answer.Text && answer.text.isNotBlank()) {
                                executeWithProviders(jobId, "$text. Clarification: ${answer.text}", spoken, askDepth + 1)
                            } else {
                                JobResult.Cancelled
                            }
                        }
                    }
                    is LoopOutcome.TooBig -> {
                        val handed = handover?.handOver(WorkRequest(jobId, text, start.before))
                        val msg = handed?.message ?: CommandEngine.TOO_BIG_MESSAGE
                        sayReply(msg, aloud = spoken)
                        if (handed?.accepted == true) JobResult.Done(msg) else JobResult.Failed(Failure(Failure.Kind.OTHER, msg))
                    }
                    is LoopOutcome.Stuck -> {
                        feedbackCue?.play(CueKind.FAILED)
                        sayReply(outcome.message, aloud = spoken)
                        JobResult.Failed(Failure(Failure.Kind.OTHER, outcome.message))
                    }
                    LoopOutcome.Cancelled -> JobResult.Cancelled
                }
            }
        }
    }

    /** Matches an explicit trailing "in <app>" (e.g. "find about phone in settings") to a single installed app. */
    private fun findTrailingInApp(
        rawText: String,
        apps: List<InstalledApp>,
    ): InstalledApp? {
        val m = TRAILING_IN_APP_RE.find(InstantCommands.plain(rawText)) ?: return null
        val appPhrase = m.groupValues[1].trim()
        if (appPhrase.isEmpty() || appPhrase.split(' ').size > 3) return null
        return (AppMatcher.match(appPhrase, apps) as? AppMatch.Single)?.app
    }

    private suspend fun openApp(
        jobId: String,
        app: InstalledApp,
    ): JobResult {
        touchArbiter.actionStarted(gesture = false)
        val res =
            try {
                callTool(jobId, "open_app", buildJsonObject { put("package_id", app.packageId) })
            } finally {
                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
            }
        return when (res) {
            is ToolResult.Done -> {
                showCue("Opened ${app.name}.", CueKind.DONE)
                JobResult.Done("Opened ${app.name}.")
            }
            is ToolResult.Cancelled -> JobResult.Cancelled
            is ToolResult.Declined -> JobResult.Cancelled
            is ToolResult.Failed -> {
                feedbackCue?.play(CueKind.FAILED)
                sayReply("Couldn't open ${app.name}.", aloud = true)
                JobResult.Failed(res.failure)
            }
        }
    }

    /** A2: Do NOT call sayReply before questions.ask — RadioHomeController speaks the question once. */
    private suspend fun askWhichApp(
        jobId: String,
        candidates: List<InstalledApp>,
    ): JobResult {
        val shown = candidates.take(3)
        val names = shown.joinToString(" or ") { it.name }
        val answer =
            start.questions.ask(
                text = "Did you mean $names?",
                options = shown.map { Option(it.packageId, it.name) },
                freeText = false,
            )
        if (answer is Answer.Picked) {
            val picked = shown.firstOrNull { it.packageId == answer.optionId } ?: return JobResult.Cancelled
            return openApp(jobId, picked)
        }
        return JobResult.Cancelled
    }

    /** A2: Do NOT call sayReply before questions.ask — RadioHomeController speaks the question once. */
    private suspend fun askNotification(
        prompt: String,
        candidates: List<NotificationItem>,
        spoken: Boolean,
    ): JobResult {
        val answer =
            start.questions.ask(
                text = prompt,
                options = candidates.map { Option(it.notificationId, it.title.ifBlank { it.appName }) },
                freeText = false,
            )
        if (answer is Answer.Picked) {
            val picked = candidates.firstOrNull { it.notificationId == answer.optionId } ?: return JobResult.Cancelled
            val text = "From ${picked.title.ifBlank { picked.appName }}: ${picked.bigText.ifBlank { picked.text }}"
            if (!headsetState.connected.value) {
                sayReply(text, aloud = false)
                val notice = "No headset connected, so I'm showing it on screen."
                sayReply(notice, aloud = spoken)
                return JobResult.Done(notice)
            }
            if (!spoken) {
                sayReply(text, aloud = false)
                return JobResult.Done(text)
            }
            val replyId = newReplyId()
            val waiter = CompletableDeferred<Unit>().also { speechWaiters[replyId] = it }
            var removed = false
            coroutineScope {
                val watcher =
                    launch {
                        headsetState.connected.first { !it }
                        removed = true
                        speechStopHook?.stopNow()
                        waiter.complete(Unit)
                    }
                emit(EngineEvent.ReplyText(replyId, text, aloud = true))
                emit(EngineEvent.ReplyEnded(replyId))
                try {
                    withTimeoutOrNull(MAX_SPEECH_WATCH_MS) { waiter.await() }
                } finally {
                    speechWaiters.remove(replyId, waiter)
                    watcher.cancel()
                }
            }
            return if (removed || !headsetState.connected.value) {
                speechStopHook?.stopNow()
                sayReply("Headset disconnected, so I stopped reading.", aloud = false)
                JobResult.Cancelled
            } else {
                JobResult.Done(text)
            }
        }
        return JobResult.Cancelled
    }

    private suspend fun fetchApps(): List<InstalledApp> {
        val callId = "cmd-apps-${UUID.randomUUID().toString().take(8)}"
        activeToolCallId = callId
        val res =
            try {
                start.tools.result(
                    ToolCall(callId, "list_apps", buildJsonObject { put("filter", "all") }),
                )
            } catch (e: CancellationException) {
                start.tools.cancel(callId)
                throw e
            } finally {
                if (activeToolCallId == callId) activeToolCallId = null
            }
        if (res !is ToolResult.Done) return emptyList()
        val jsonText = res.text.indexOf('[').takeIf { it >= 0 }?.let { res.text.substring(it) } ?: return emptyList()
        return runCatching {
            json.parseToJsonElement(jsonText).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                val pkg = obj["package_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                InstalledApp(pkg, name)
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun callTool(
        jobId: String?,
        name: String,
        args: kotlinx.serialization.json.JsonObject,
    ): ToolResult {
        val call = ToolCall("cmd-${UUID.randomUUID().toString().take(8)}", name, args)
        activeToolCallId = call.callId
        emit(EngineEvent.ToolStarted(call, jobId))
        val res =
            try {
                start.tools.result(call)
            } catch (e: CancellationException) {
                start.tools.cancel(call.callId)
                throw e
            } finally {
                if (activeToolCallId == call.callId) activeToolCallId = null
            }
        emit(EngineEvent.ToolFinished(call.callId, res))
        return res
    }

    /** A7: Cancels both the in-flight PhoneTools call AND the coroutine job. */
    private fun stopActiveJobLocked(report: Boolean): String? {
        val jobId: String?
        val job: Job?
        val token: Long
        synchronized(stateLock) {
            jobId = activeJobId
            job = activeJob
            token = activeJobToken
            activeJobId = null
            activeTurnId = null
            activeJob = null
            activeJobToken = 0L
        }
        val toolId = activeToolCallId
        activeToolCallId = null
        if (toolId != null) {
            start.tools.cancel(toolId)
        }
        job?.cancel()
        if (token != 0L) touchArbiter.endJob(token)
        speechStopHook?.stopNow()
        if (report && jobId != null) {
            emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
        }
        return jobId
    }

    private fun progress(
        jobId: String,
        text: String,
    ) {
        emit(EngineEvent.JobUpdate(jobId, JobEvent.Progress(text)))
    }

    /** B14: Quiet screen update + short soft cue for visible actions (no narration). */
    private fun showCue(
        text: String,
        cue: CueKind,
    ) {
        feedbackCue?.play(cue)
        sayReply(text, aloud = false)
    }

    private fun failReply(
        text: String,
        spoken: Boolean,
    ) {
        feedbackCue?.play(CueKind.FAILED)
        sayReply(text, aloud = spoken)
    }

    private fun sayReply(
        text: String,
        aloud: Boolean,
    ) {
        val replyId = newReplyId()
        emit(EngineEvent.ReplyText(replyId, text, aloud = aloud))
        emit(EngineEvent.ReplyEnded(replyId))
    }

    private fun emit(event: EngineEvent) {
        if (!channel.isClosedForSend) channel.trySend(event)
    }

    private fun newReplyId() = "cmd-r-${UUID.randomUUID().toString().take(8)}"

    private companion object {
        const val MAX_ASK_DEPTH = 2
        const val MAX_SPEECH_WATCH_MS = 60_000L
        val TRAILING_IN_APP_RE = Regex("""\bin\s+(?:the\s+|my\s+)?([a-z0-9 ]+)$""")
        val YES_WORDS = setOf("yes", "yeah", "yep", "yup", "sure", "ok", "okay", "do it", "go ahead", "confirm", "send it", "yes please")
        val NO_WORDS = setOf("no", "nope", "nah", "cancel", "dont", "don t", "stop", "never mind", "nevermind", "no thanks")
    }
}
