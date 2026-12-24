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
import dev.burooj.cockpitradio.contract.Question
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.WorkRequest
import dev.burooj.cockpitradio.contract.Worker
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
 * 1. Instant commands on the phone (no model, no network), and "type …", whose words are taken as he said them.
 * 2. Everything else is read by a decision model: which kind of request, and which of his apps it needs
 *    (paid hosted -> local Mac Ollama -> free words-only -> phone rules).
 * 3. The app is opened if there is one, then [CommandLoop] works on the screen.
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
    /** The packages that have an icon to open them by, or null when that can't be told. Most of what's installed has none. */
    private val launchable: () -> Set<String>? = { null },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : Engine, Worker {
    override val id: String = ENGINE_ID
    override val label: String = "Command"
    override val audio: AudioUse = AudioUse.WORDS
    override val costsMoney: Boolean = false

    private val _availability = MutableStateFlow<Availability>(Availability.Ready(using = ProviderChain.PHONE_RULES_LABEL))
    override val availability: StateFlow<Availability> = _availability.asStateFlow()

    private val workerScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val executionsLock = Any()
    private val workerExecutions = LinkedHashMap<String, WorkerExecution>()
    private val finishedExecutionIds = ArrayDeque<String>()
    internal val jobsKept: Int get() = synchronized(executionsLock) { workerExecutions.size }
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
            launchable = launchable,
            dispatcher = dispatcher,
        )
    }

    private class WorkerExecution(
        val jobId: String,
        val onFinished: (String, WorkerExecution) -> Unit,
        val events: MutableSharedFlow<JobEvent> = MutableSharedFlow(replay = 1, extraBufferCapacity = 64),
        val terminal: AtomicReference<JobResult?> = AtomicReference(null),
        val started: AtomicBoolean = AtomicBoolean(false),
        @Volatile var session: EngineSession? = null,
        @Volatile var collectorJob: Job? = null,
    ) {
        fun finish(result: JobResult): Boolean {
            if (!terminal.compareAndSet(null, result)) return false
            events.tryEmit(JobEvent.Finished(result))
            onFinished(jobId, this)
            return true
        }
    }

    private fun getOrCreateExecution(jobId: String): WorkerExecution =
        synchronized(executionsLock) {
            workerExecutions.getOrPut(jobId) {
                WorkerExecution(jobId = jobId, onFinished = ::recordFinishedExecution)
            }
        }

    private fun recordFinishedExecution(
        jobId: String,
        exec: WorkerExecution,
    ) {
        synchronized(executionsLock) {
            finishedExecutionIds.addLast(jobId)
            while (finishedExecutionIds.size > MAX_FINISHED_EXECUTIONS) {
                val oldestId = finishedExecutionIds.removeFirst()
                val oldest = workerExecutions[oldestId]
                if (oldest != null && oldest.terminal.get() != null) {
                    workerExecutions.remove(oldestId, oldest)
                }
            }
        }
    }

    override fun run(request: WorkRequest): Flow<JobEvent> =
        flow {
            ensureStarted()
            val exec = getOrCreateExecution(request.jobId)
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
                val cancelledBeforeStart =
                    synchronized(exec) {
                        if (exec.terminal.get() != null) {
                            true
                        } else {
                            exec.session = session
                            false
                        }
                    }
                if (cancelledBeforeStart) {
                    session.close()
                    emit(JobEvent.Finished(exec.terminal.get() ?: JobResult.Cancelled))
                    return@flow
                }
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
                val cancelledDuringLaunch =
                    synchronized(exec) {
                        if (exec.terminal.get() != null) {
                            true
                        } else {
                            exec.collectorJob = collector
                            false
                        }
                    }
                if (cancelledDuringLaunch) {
                    collector.cancel()
                    session.cancelJob(request.jobId)
                    session.close()
                    emit(JobEvent.Finished(exec.terminal.get() ?: JobResult.Cancelled))
                    return@flow
                }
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
        val exec = getOrCreateExecution(jobId)
        val session: EngineSession?
        val collector: Job?
        synchronized(exec) {
            exec.finish(JobResult.Cancelled)
            session = exec.session
            collector = exec.collectorJob
        }
        session?.cancelJob(jobId)
        session?.close()
        collector?.cancel()
    }

    private object StopCollectingSignal : CancellationException("job finished") {
        override fun fillInStackTrace(): Throwable = this
    }

    companion object {
        const val ENGINE_ID = "command"
        const val MAX_FINISHED_EXECUTIONS = 64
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
    private val launchable: () -> Set<String>?,
    dispatcher: CoroutineDispatcher,
) : EngineSession {
    // A6: Confine all job state to a single thread + token check on TouchArbiter.endJob.
    private val sessionDispatcher = dispatcher.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + sessionDispatcher)
    private val stateLock = Any()
    private val channel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = channel.receiveAsFlow()

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var closed = false
    private var muted = false

    @Volatile
    private var questionIdAtSpeechStart: String? = null

    private var activeJob: Job? = null
    private var activeJobId: String? = null
    private var activeTurnId: String? = null
    private var activeJobToken: Long = 0L
    private val cancelledIds = LinkedHashSet<String>()

    @Volatile
    private var activeToolCallId: String? = null

    /** What the running job was asked to do, to tell an answer to its question from a new request. */
    @Volatile
    private var activeSaid: String? = null

    /** Radio has just asked what to type, so whatever he says next is that, even "go back". */
    @Volatile
    private var wantsWords = false
    private var utterances = 0
    private var appsUnread = false
    private var appNames: Map<String, String> = emptyMap()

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
        val matches =
            synchronized(stateLock) {
                cancelledIds.add(jobId)
                while (cancelledIds.size > MAX_CANCELLED_IDS) {
                    val it = cancelledIds.iterator()
                    it.next()
                    it.remove()
                }
                activeJobId == jobId || activeTurnId == jobId
            }
        if (matches) stopActiveJobLocked(report = true)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun close() {
        val shouldClose =
            synchronized(stateLock) {
                if (closed) {
                    false
                } else {
                    closed = true
                    true
                }
            }
        if (!shouldClose) return
        touchArbiter.removeListener(touchListener)
        stopActiveJobLocked(report = false)
        emit(EngineEvent.Closed(null))
        channel.close()
    }

    private suspend fun handleUtterance(
        turnId: String,
        text: String,
        spoken: Boolean,
        questionIdWhenStarted: String?,
    ) {
        if (synchronized(stateLock) { closed || turnId in cancelledIds }) return

        val thisOne = ++utterances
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

        val question = start.questions.current.value?.takeIf { it.id == questionIdWhenStarted }
        if (question != null && answers(question, text, instant)) return
        // Working out whether it was an answer took a moment, and he may have said "stop" or something else meanwhile
        if (utterances != thisOne) return

        // Cancel any previous running job before starting a new command.
        stopActiveJobLocked(report = false)

        val jobId = "cmd-${UUID.randomUUID().toString().take(8)}"
        val token = touchArbiter.beginJob()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result =
                        if (instant != null) {
                            executeInstant(jobId, text, instant, spoken)
                        } else {
                            act(jobId, text, spoken)
                        }
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(result)))
                } catch (_: CancellationException) {
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
                } catch (_: Exception) {
                    val failure = Failure(Failure.Kind.OTHER, "Something went wrong, so I stopped. I heard “$text”.")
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
        val canStart =
            synchronized(stateLock) {
                if (closed || turnId in cancelledIds || jobId in cancelledIds) {
                    false
                } else {
                    activeJobId = jobId
                    activeTurnId = turnId
                    activeJob = job
                    activeJobToken = token
                    activeSaid = text
                    // In here, so that a job is never announced after it was cancelled
                    emit(EngineEvent.JobStarted(WorkRequest(jobId, text)))
                    true
                }
            }
        if (!canStart) {
            job.cancel()
            touchArbiter.endJob(token)
            return
        }
        job.start()
    }

    /**
     * True when [text] was taken as the answer to [question]. False makes it a new request, which drops the question.
     *
     * A yes or a no is only ever his own: exact words, never a model's reading of them.
     */
    private suspend fun answers(
        question: Question,
        text: String,
        instant: InstantCommand?,
    ): Boolean {
        fun pick(option: Option) = start.questions.answer(question.id, Answer.Picked(option.id))

        if (question.options.isEmpty()) {
            if (wantsWords) return start.questions.answer(question.id, Answer.Text(text))
            if (instant != null) return false
        }
        val norm = normalizeLabel(text)
        val yesOrNo = question.options.any { it.id == Option.YES.id } && question.options.any { it.id == Option.NO.id }
        if (yesOrNo) {
            if (saysYes(text)) return pick(Option.YES)
            if (saysNo(text)) return pick(Option.NO)
        } else {
            // "Did you mean Pine Note?" is a yes or no question too
            if (question.options.count { it.id != NEITHER.id } == 1) {
                if (saysYes(text)) return pick(question.options.first { it.id != NEITHER.id })
                if (saysNo(text) && NEITHER in question.options) return pick(NEITHER)
            }
            namedOption(question, norm)?.let { return pick(it) }
        }
        if (question.freeText && question.options.isNotEmpty()) return start.questions.answer(question.id, Answer.Text(text))
        if (instant != null) return false
        // Words to type are not for a model to read. "Type it in the second one" is about the words he already gave
        val place = Dictation.placeForIt(text)
        if (place != null) namedOption(question, normalizeLabel(place))?.let { return pick(it) }
        if (place == null && Dictation.isCertain(text)) return false

        val options = if (yesOrNo) emptyList() else question.options
        val reading = providers.readAnswer(AnswerRequest(text, question.text, options.map { it.label }, activeSaid?.takeUnless(Dictation::isCertain)))
        // He may have tapped an answer in the meantime. Then these words belong to a question that is gone
        val stillOpen = start.questions.current.value?.id == question.id
        return when {
            reading == AnswerReading.NewRequest -> false
            !stillOpen -> true
            question.freeText -> start.questions.answer(question.id, Answer.Text(text))
            reading is AnswerReading.Option -> options.getOrNull(reading.index)?.let(::pick) ?: false
            else -> {
                sayReply(if (yesOrNo) "Sorry, was that a yes or a no?" else "Sorry, which one? ${options.joinToString(" or ") { it.label }}?", aloud = true)
                true
            }
        }
    }

    private fun saysYes(text: String) = normalizeLabel(text) in YES_WORDS || InstantCommands.plain(text) in YES_WORDS

    private fun saysNo(text: String) = normalizeLabel(text) in NO_WORDS || InstantCommands.plain(text) in NO_WORDS

    /** The one option he named, or pointed at with "the second one". Null when it could be two of them. */
    private fun namedOption(
        question: Question,
        norm: String,
    ): Option? {
        val named =
            question.options.filter { option ->
                val label = normalizeLabel(option.label)
                (label.isNotEmpty() && containsWholePhrase(norm, label)) || norm == normalizeLabel(option.id)
            }
        // "Work Notes" also names an app called "Notes", but "work or home" names neither in particular
        val longest = named.maxByOrNull { it.label.length }
        if (longest != null) return longest.takeIf { named.all { containsWholePhrase(normalizeLabel(longest.label), normalizeLabel(it.label)) } }
        return (ORDINAL_PHRASES[norm] ?: ORDINAL_PHRASES[InstantCommands.plain(norm)])?.let(question.options::getOrNull)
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
                when (val match = AppMatcher.match(cmd.appName, fetchApps())) {
                    is AppMatch.Single -> openApp(jobId, match.app, spoken)
                    is AppMatch.Ambiguous -> askWhichApp(match.candidates)?.let { openApp(jobId, it, spoken) } ?: JobResult.Cancelled
                    // It may still be a page, as in "open the wifi settings"
                    AppMatch.None -> if (cmd.explicitApp) noSuchApp(cmd.appName, spoken) else act(jobId, rawText, spoken, asApp = cmd.appName)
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
                val reader = notificationReader()
                readNotifications(cmd.query, spoken) { reader.pickNotification(cmd.query, it, cmd.newest) }
            }

            is InstantCommand.ReplyNotification ->
                sent(notificationReader().replyWithConfirmation(cmd.target, cmd.text, show = { sayReply(it, aloud = false) }), spoken)
        }

    private fun notificationReader() =
        NotificationReader(
            start.tools,
            start.questions,
            headsetState,
            speechStopHook,
            onActiveCall = { activeToolCallId = it },
        )

    private suspend fun readNotifications(
        who: String?,
        spoken: Boolean,
        pick: (List<NotificationItem>) -> NotificationReader.NotificationPick,
    ): JobResult {
        val replyId = newReplyId()
        var streamed = false
        var speechWaiter: CompletableDeferred<Unit>? = null
        val result =
            notificationReader().readMatching(
                query = who,
                pick = pick,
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
                        waiter.await()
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
        return when (result) {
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

    private fun sent(
        result: NotificationReplyResult,
        spoken: Boolean,
    ): JobResult =
        when (result) {
            is NotificationReplyResult.Replied -> {
                showCue(result.message, CueKind.DONE)
                JobResult.Done(result.message)
            }
            is NotificationReplyResult.Declined -> {
                showCue(result.message, CueKind.DONE)
                JobResult.Cancelled
            }
            is NotificationReplyResult.Failed -> failed(result.message, spoken)
        }

    /**
     * Anything that isn't an instant command.
     *
     * @param asApp the app he asked for, when he said "open …" and there is no such app.
     * @param earlier what he said before, when [said] is his answer to "What would you like me to do?".
     */
    private suspend fun act(
        jobId: String,
        said: String,
        spoken: Boolean,
        asApp: String? = null,
        earlier: String? = null,
    ): JobResult {
        progress(jobId, "Thinking")
        // "The second one" answers a question that isn't open, or was never heard. There is nothing to look for
        val plain = normalizeLabel(said)
        if (plain in YES_WORDS || plain in NO_WORDS || plain in ORDINAL_PHRASES) return askAgain(jobId, said, spoken, earlier)
        val dictation = Dictation.read(said)
        if (dictation != null && (dictation.certain || namesFieldHere(jobId, dictation))) return onScreen(jobId, ScreenJob(said, dictation), spoken)
        if (Dictation.lostItsVerb(said)) typeWhatHeSaysNext(jobId, said, spoken)?.let { return it }

        val apps = fetchApps()
        twoApps(said, apps)?.let { (first, second) ->
            val opened = openApp(jobId, first, spoken)
            return if (opened is JobResult.Done) openApp(jobId, second, spoken) else opened
        }
        val intent = providers.decideIntent(IntentRequest(said, apps, earlier))
        // The model can miss an app at the end of the sentence, where "in Settings" is often heard as "and settings"
        val missed = intent.targetPackage == null && intent.kind in setOf(IntentDecision.Kind.SCREEN_TASK, IntentDecision.Kind.APP_MISSING)
        val named = if (missed) OnDeviceRulesProvider.appAtEnd(said, apps) else null
        val app = named ?: apps.firstOrNull { it.packageId == intent.targetPackage }
        return when (if (named != null) IntentDecision.Kind.SCREEN_TASK else intent.kind) {
            IntentDecision.Kind.TOO_BIG -> tooBig(jobId, said, spoken)
            IntentDecision.Kind.READ_MESSAGES -> {
                val reader = notificationReader()
                val who = normalizeLabel(said).substringAfterLast(" from ", "").ifEmpty { null }
                readNotifications(who, spoken) { reader.pickToRead(said, it) }
            }
            IntentDecision.Kind.REPLY -> replyTo(said, spoken)
            IntentDecision.Kind.TYPE_WORDS ->
                if (dictation != null) {
                    onScreen(jobId, ScreenJob(said, dictation), spoken)
                } else {
                    typeWhatHeSaysNext(jobId, said, spoken) ?: askAgain(jobId, said, spoken, earlier)
                }
            IntentDecision.Kind.APP_MISSING -> noSuchApp(asApp, spoken, said)
            IntentDecision.Kind.WHICH_APP -> {
                val picked = askWhichApp(apps.filter { it.packageId in intent.similar })
                if (picked == null) JobResult.Cancelled else openApp(jobId, picked, spoken)
            }
            IntentDecision.Kind.OPEN_APP -> if (app == null) noSuchApp(asApp, spoken, said) else openApp(jobId, app, spoken)
            IntentDecision.Kind.SCREEN_TASK -> {
                if (app != null) {
                    val opened = bringUp(jobId, app)
                    if (opened !is JobResult.Done) return couldNotOpen(app, opened, spoken)
                }
                onScreen(jobId, ScreenJob(said, app = app), spoken)
            }
            IntentDecision.Kind.ASK -> if (asApp != null) noSuchApp(asApp, spoken) else askAgain(jobId, said, spoken, earlier)
        }
    }

    /** Says what was heard, because a request that makes no sense was often misheard. */
    private suspend fun askAgain(
        jobId: String,
        said: String,
        spoken: Boolean,
        earlier: String?,
    ): JobResult {
        if (earlier != null) return failed("I still don't know what to do. I heard “$said”.", spoken)
        val answer = start.questions.ask("I heard “$said”. What would you like me to do?")
        val more = (answer as? Answer.Text)?.text?.takeIf { it.isNotBlank() } ?: return JobResult.Cancelled
        return act(jobId, more, spoken, earlier = said)
    }

    /** "Put two tickets in the message box" is dictation when there is such a box. */
    private suspend fun namesFieldHere(
        jobId: String,
        dictation: Dictation,
    ) = screenLoop(jobId).look()?.let { dictation.on(Fields.on(it)).field } != null

    /** Null when there is no field to type into, so typing can't be what he wants. */
    private suspend fun typeWhatHeSaysNext(
        jobId: String,
        said: String,
        spoken: Boolean,
    ): JobResult? {
        val loop = screenLoop(jobId)
        val asked = loop.look()?.takeIf { Fields.on(it).isNotEmpty() } ?: return null
        wantsWords = true
        val answer =
            try {
                start.questions.ask("What should I type?")
            } finally {
                wantsWords = false
            }
        val words = (answer as? Answer.Text)?.text?.takeIf { it.isNotBlank() } ?: return JobResult.Cancelled
        if (loop.returnsTo(asked) == null) return failed(CommandLoop.CHANGED_WHILE_TYPING, spoken)
        return onScreen(jobId, ScreenJob(said, Dictation.of(words, Dictation.fieldAtEnd(said))), spoken)
    }

    private suspend fun replyTo(
        said: String,
        spoken: Boolean,
    ): JobResult {
        val reader = notificationReader()
        val result =
            reader.replyWithConfirmation(pick = { reader.pickToAnswer(said, it) }, show = { sayReply(it, aloud = false) }) { item ->
                reader.wordsFor(said, item) ?: run {
                    wantsWords = true
                    try {
                        // Not the name: without a headset it would be spoken out loud
                        (start.questions.ask("What should I say?") as? Answer.Text)?.text
                    } finally {
                        wantsWords = false
                    }
                }
            }
        return sent(result, spoken)
    }

    private suspend fun tooBig(
        jobId: String,
        said: String,
        spoken: Boolean,
    ): JobResult {
        val handed = handover?.handOver(WorkRequest(jobId, said, start.before))
        val message = handed?.message ?: CommandEngine.TOO_BIG_MESSAGE
        sayReply(message, aloud = spoken)
        return if (handed?.accepted == true) JobResult.Done(message) else JobResult.Failed(Failure(Failure.Kind.OTHER, message))
    }

    private fun screenLoop(jobId: String) =
        CommandLoop(
            tools = start.tools,
            questions = start.questions,
            providers = providers,
            touchArbiter = touchArbiter,
            configProvider = configProvider,
            nameOf = { appNames[it] },
            onProgress = { progress(jobId, it) },
            onToolCall = { call, res ->
                emit(EngineEvent.ToolStarted(call, jobId))
                emit(EngineEvent.ToolFinished(call.callId, res))
            },
            onActiveCall = { activeToolCallId = it },
            phoneAsks = phoneAsks,
            bringUp = { bringUp(jobId, it) is JobResult.Done },
        )

    private suspend fun onScreen(
        jobId: String,
        job: ScreenJob,
        spoken: Boolean,
    ): JobResult =
        when (val outcome = screenLoop(jobId).run(job)) {
            is LoopOutcome.Done -> {
                feedbackCue?.play(CueKind.DONE)
                sayReply(outcome.message, aloud = spoken && outcome.worthSaying)
                JobResult.Done(outcome.message)
            }
            // Say "typed", never "sent"
            is LoopOutcome.Typed -> {
                val message = "Typed “${outcome.text}”."
                sayReply(message, aloud = spoken)
                JobResult.Done(message)
            }
            is LoopOutcome.Stuck -> failed(outcome.message, spoken)
            LoopOutcome.Cancelled -> {
                sayReply("The phone stopped that, so it isn't finished.", aloud = spoken)
                JobResult.Cancelled
            }
        }

    private fun failed(
        message: String,
        spoken: Boolean,
    ): JobResult {
        failReply(message, spoken)
        return JobResult.Failed(Failure(Failure.Kind.OTHER, message))
    }

    /** Never goes looking for it on the home screen: what looks like it there is something else. */
    private fun noSuchApp(
        name: String?,
        spoken: Boolean,
        said: String = "",
    ): JobResult {
        if (appsUnread) return failed("I couldn't get the list of your apps, so I haven't opened anything.", spoken)
        val called = name?.removeSuffix(" app")?.trim()?.replaceFirstChar { it.uppercase() }
        return failed(if (called == null) "I can't find that app on this phone. I heard “$said”." else "I can't find an app called $called.", spoken)
    }

    /** "Open the clock and settings", when both are apps. He gets both, the last one in front. */
    private fun twoApps(
        said: String,
        apps: List<InstalledApp>,
    ): Pair<InstalledApp, InstalledApp>? {
        val names = TWO_APPS_RE.matchEntire(InstantCommands.plain(said))?.groupValues?.drop(1) ?: return null
        val (first, second) = names.map { (AppMatcher.match(it.trim(), apps) as? AppMatch.Single)?.app ?: return null }
        return (first to second).takeIf { first.packageId != second.packageId }
    }

    private suspend fun openApp(
        jobId: String,
        app: InstalledApp,
        spoken: Boolean,
    ): JobResult {
        val opened = bringUp(jobId, app)
        if (opened !is JobResult.Done) return couldNotOpen(app, opened, spoken)
        showCue("Opened ${app.name}.", CueKind.DONE)
        return JobResult.Done("Opened ${app.name}.")
    }

    private fun couldNotOpen(
        app: InstalledApp,
        result: JobResult,
        spoken: Boolean,
    ): JobResult = if (result is JobResult.Failed) failed("I couldn't open ${app.name}.", spoken) else result

    /** Done only once the app is in front, as far as the screen can be read. The tool alone may say so too early. */
    private suspend fun bringUp(
        jobId: String,
        app: InstalledApp,
    ): JobResult {
        progress(jobId, "Opening ${app.name}")
        touchArbiter.actionStarted(gesture = false)
        val res =
            try {
                callTool(jobId, "open_app", buildJsonObject { put("package_id", app.packageId) })
            } finally {
                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
            }
        when (res) {
            is ToolResult.Done -> Unit
            is ToolResult.Cancelled, is ToolResult.Declined -> return JobResult.Cancelled
            is ToolResult.Failed -> return JobResult.Failed(res.failure)
        }
        val loop = screenLoop(jobId)
        repeat(OPEN_LOOKS) {
            val front = loop.look()?.packageName.orEmpty()
            if (front.isEmpty() || front == app.packageId) return JobResult.Done("Opened ${app.name}.")
            delay(OPEN_LOOK_EVERY_MS)
        }
        return JobResult.Failed(Failure(Failure.Kind.OTHER, "${app.name} didn't come to the front."))
    }

    /** The one he picks. The screen speaks the question, so it isn't said here as well. */
    private suspend fun askWhichApp(candidates: List<InstalledApp>): InstalledApp? {
        val shown = candidates.take(MOST_CHOICES)
        val answer =
            start.questions.ask(
                text = "Did you mean ${shown.joinToString(" or ") { it.name }}?",
                options = shown.map { Option(it.packageId, it.name) } + if (shown.size == 1) listOf(NEITHER) else emptyList(),
                freeText = false,
            )
        return shown.firstOrNull { answer == Answer.Picked(it.packageId) }
    }

    /** A2: Do NOT call sayReply before questions.ask — RadioHomeController speaks the question once. */
    private suspend fun askNotification(
        prompt: String,
        candidates: List<NotificationItem>,
        spoken: Boolean,
    ): JobResult {
        if (!headsetState.connected.value) {
            val summary =
                candidates.joinToString("\n") { item ->
                    val sender = item.title.ifBlank { item.appName }
                    val body = item.bigText.ifBlank { item.text }.ifBlank { "No text." }
                    "From $sender: $body"
                }
            val notice = "No headset connected, so I'm showing them on screen."
            sayReply(summary, aloud = false)
            sayReply(notice, aloud = spoken)
            return JobResult.Done(notice)
        }
        val disambig = NotificationReader.disambiguate(candidates, headsetConnected = true)
        if (disambig.numbered) sayReply(NotificationReader.numberedList(candidates), aloud = false)
        val answer =
            start.questions.ask(
                text = prompt.ifBlank { disambig.prompt },
                options = disambig.options,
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
                    waiter.await()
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
        appsUnread = res !is ToolResult.Done
        if (res !is ToolResult.Done) return emptyList()
        val jsonText = res.text.indexOf('[').takeIf { it >= 0 }?.let { res.text.substring(it) } ?: return emptyList()
        val openable = launchable()
        return runCatching {
            json.parseToJsonElement(jsonText).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                val pkg = obj["package_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                InstalledApp(pkg, name).takeIf { openable == null || pkg in openable }
            }
        }.getOrDefault(emptyList()).also { apps -> appNames = apps.associate { it.packageId to it.name } }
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
        const val MAX_CANCELLED_IDS = 128
        const val MOST_CHOICES = 3
        const val OPEN_LOOKS = 10
        const val OPEN_LOOK_EVERY_MS = 300L
        val NEITHER = Option("neither", "Something else")
        val TWO_APPS_RE =
            Regex("""^(?:open|launch|start|go to|take me to|bring up|pull up|switch to)(?: up)? (?:the |my )?(.+?) and (?:the |my )?(.+)$""")
        val YES_WORDS = setOf("yes", "yeah", "yep", "yup", "sure", "ok", "okay", "do it", "go ahead", "confirm", "send it", "yes please")
        val NO_WORDS = setOf("no", "nope", "nah", "cancel", "dont", "don t", "stop", "never mind", "nevermind", "no thanks")
        val ORDINAL_PHRASES =
            mapOf(
                "first" to 0, "the first" to 0, "first one" to 0, "the first one" to 0, "1" to 0, "one" to 0, "number 1" to 0, "number one" to 0,
                "second" to 1, "the second" to 1, "second one" to 1, "the second one" to 1, "2" to 1, "two" to 1, "number 2" to 1, "number two" to 1,
                "third" to 2, "the third" to 2, "third one" to 2, "the third one" to 2, "3" to 2, "three" to 2, "number 3" to 2, "number three" to 2,
                "fourth" to 3, "the fourth" to 3, "fourth one" to 3, "the fourth one" to 3, "4" to 3, "four" to 3, "number 4" to 3, "number four" to 3,
                "fifth" to 4, "the fifth" to 4, "fifth one" to 4, "the fifth one" to 4, "5" to 4, "five" to 4, "number 5" to 4, "number five" to 4,
            )
    }
}
