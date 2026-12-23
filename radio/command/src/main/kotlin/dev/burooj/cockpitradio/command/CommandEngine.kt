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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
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
) : Engine, Worker {
    override val id: String = ENGINE_ID
    override val label: String = "Command"
    override val audio: AudioUse = AudioUse.WORDS
    override val costsMoney: Boolean = false

    private val _availability = MutableStateFlow<Availability>(Availability.Ready(using = providers.activeModel.value))
    override val availability: StateFlow<Availability> = _availability.asStateFlow()

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workerJobs = ConcurrentHashMap<String, Job>()

    init {
        workerScope.launch {
            providers.activeModel.collect { modelName ->
                _availability.value = Availability.Ready(using = modelName)
            }
        }
    }

    override fun open(start: SessionStart): EngineSession =
        CommandSession(
            start = start,
            providers = providers,
            touchArbiter = touchArbiter,
            headsetState = headsetState,
            deviceActions = deviceActions,
            configProvider = configProvider,
            speechStopHook = speechStopHook,
            handover = handover,
        )

    override fun run(request: WorkRequest): Flow<JobEvent> =
        channelFlow {
            val session =
                open(
                    SessionStart(
                        tools = toolsProvider(),
                        questions = questionsProvider(),
                        before = request.context,
                    ),
                )
            val job =
                launch {
                    val replyBuf = StringBuilder()
                    session.events.collect { event ->
                        when (event) {
                            is EngineEvent.JobUpdate -> trySend(event.event)
                            is EngineEvent.ReplyText -> replyBuf.append(event.piece)
                            is EngineEvent.ReplyEnded -> {
                                trySend(JobEvent.Finished(JobResult.Done(replyBuf.toString().trim())))
                                session.close()
                            }
                            is EngineEvent.Failed -> {
                                trySend(JobEvent.Finished(JobResult.Failed(event.failure)))
                                session.close()
                            }
                            is EngineEvent.Closed -> close()
                            else -> Unit
                        }
                    }
                }
            workerJobs[request.jobId] = job
            session.send(Input.Words(turnId = request.jobId, text = request.request, final = true, spoken = false))
            job.invokeOnCompletion { workerJobs.remove(request.jobId) }
        }

    override fun cancel(jobId: String) {
        workerJobs.remove(jobId)?.cancel()
    }

    companion object {
        const val ENGINE_ID = "command"
        const val TOO_BIG_MESSAGE =
            "That's too big for Command mode. A larger model or Hermes bot will take jobs like that once connected."
    }
}

private class CommandSession(
    private val start: SessionStart,
    private val providers: ProviderChain,
    private val touchArbiter: TouchArbiter,
    private val headsetState: HeadsetState,
    private val deviceActions: DeviceActions,
    private val configProvider: () -> CommandConfig,
    private val speechStopHook: SpeechStopHook?,
    private val handover: LargerModelHandover?,
) : EngineSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val channel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = channel.receiveAsFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private var closed = false
    private var muted = false

    @Volatile
    private var questionIdAtSpeechStart: String? = null

    private var activeJob: Job? = null
    private var activeJobId: String? = null

    private val touchListener =
        TouchArbiter.Listener { cause ->
            val jobId = activeJobId
            if (activeJob?.isActive == true && jobId != null) {
                activeJob?.cancel()
                activeJob = null
                activeJobId = null
                speechStopHook?.stopNow()
                emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
                sayReply("Stopped because you touched the screen.", aloud = true)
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
                handleUtterance(input.turnId, text, input.spoken, qId)
            }

            is Input.Audio -> Unit
        }
    }

    override fun interrupt(heard: dev.burooj.cockpitradio.contract.Playback?) {
        // Interrupt cuts off speech, not jobs (per Engine.kt contract).
    }

    override fun cancelJob(jobId: String) {
        if (activeJobId == jobId) {
            stopActiveJob(report = false)
        }
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun close() {
        if (closed) return
        closed = true
        touchArbiter.removeListener(touchListener)
        stopActiveJob(report = false)
        emit(EngineEvent.Closed(null))
        channel.close()
    }

    private fun handleUtterance(
        turnId: String,
        text: String,
        spoken: Boolean,
        questionIdWhenStarted: String?,
    ) {
        // "Stop" always wins immediately — even while answering a question or running a job.
        val instant = InstantCommands.match(text)
        if (instant is InstantCommand.Stop) {
            val hadJob = activeJob?.isActive == true
            stopActiveJob(report = true)
            sayReply(if (hadJob) "Stopped." else "Okay.", aloud = spoken)
            return
        }

        // Check if this utterance answers an open Question using the ID captured when speech started.
        if (questionIdWhenStarted != null && tryAnswerOpenQuestion(questionIdWhenStarted, text)) {
            sayReply("Okay.", aloud = spoken)
            return
        }

        // Cancel any previous running job before starting a new command.
        if (activeJob?.isActive == true) {
            stopActiveJob(report = false)
        }

        val jobId = "cmd-${UUID.randomUUID().toString().take(8)}"
        activeJobId = jobId
        touchArbiter.beginJob()
        emit(EngineEvent.JobStarted(WorkRequest(jobId, text)))

        activeJob =
            scope.launch {
                try {
                    if (instant != null) {
                        executeInstant(jobId, instant, spoken)
                    } else {
                        executeWithProviders(jobId, text, spoken)
                    }
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Done("Done"))))
                } catch (_: CancellationException) {
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
                } catch (e: Exception) {
                    val failure = Failure(Failure.Kind.OTHER, e.message ?: "Command failed.")
                    emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Failed(failure))))
                    sayReply(failure.message, aloud = spoken)
                } finally {
                    touchArbiter.endJob()
                    if (activeJobId == jobId) {
                        activeJobId = null
                        activeJob = null
                    }
                }
            }
    }

    private fun tryAnswerOpenQuestion(
        questionId: String,
        rawText: String,
    ): Boolean {
        val current = start.questions.current.value ?: return false
        if (current.id != questionId) return false
        val norm = normalizeLabel(rawText)
        val yesWords = setOf("yes", "yeah", "yep", "sure", "ok", "okay", "do it", "go ahead", "confirm", "send it")
        val noWords = setOf("no", "nope", "nah", "cancel", "dont", "don t", "stop", "never mind")
        val picked =
            when {
                norm in yesWords && current.options.any { it.id == Option.YES.id } -> Option.YES.id
                norm in noWords && current.options.any { it.id == Option.NO.id } -> Option.NO.id
                else ->
                    current.options.firstOrNull {
                        normalizeLabel(it.label) == norm || normalizeLabel(it.id) == norm || norm.contains(normalizeLabel(it.label))
                    }?.id
            }
        if (picked != null) {
            return start.questions.answer(questionId, Answer.Picked(picked))
        }
        return if (current.freeText) {
            start.questions.answer(questionId, Answer.Text(rawText))
        } else {
            false
        }
    }

    private suspend fun executeInstant(
        jobId: String,
        cmd: InstantCommand,
        spoken: Boolean,
    ) {
        when (cmd) {
            InstantCommand.Stop -> {
                sayReply("Stopped.", aloud = spoken)
            }

            is InstantCommand.OpenApp -> {
                progress(jobId, "Looking for ${cmd.appName}")
                val apps = fetchApps()
                when (val match = AppMatcher.match(cmd.appName, apps)) {
                    is AppMatch.Single -> openApp(match.app, spoken)
                    is AppMatch.Ambiguous -> askWhichApp(match.candidates, spoken)
                    AppMatch.None -> sayReply("I couldn't find an app called ${cmd.appName}.", aloud = spoken)
                }
            }

            is InstantCommand.SystemAction -> {
                progress(jobId, cmd.spokenDone)
                val res = callTool(jobId, cmd.toolName, buildJsonObject {})
                sayReply(if (res is ToolResult.Done) cmd.spokenDone else "Couldn't do that.", aloud = spoken)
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
                sayReply(if (res is ToolResult.Done) "Scrolled ${cmd.direction}." else "Couldn't scroll.", aloud = spoken)
            }

            is InstantCommand.Volume -> {
                val ok = deviceActions.adjustVolume(cmd.mode)
                sayReply(if (ok) "Volume updated." else "Couldn't change volume.", aloud = spoken)
            }

            is InstantCommand.Flashlight -> {
                val ok = deviceActions.setFlashlight(cmd.on)
                sayReply(
                    when {
                        !ok -> "Couldn't change the flashlight."
                        cmd.on -> "Flashlight on."
                        else -> "Flashlight off."
                    },
                    aloud = spoken,
                )
            }

            InstantCommand.Battery -> {
                val res = callTool(jobId, "get_battery", buildJsonObject {})
                if (res is ToolResult.Done) {
                    val obj = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull()
                    val pct = obj?.get("percent")?.jsonPrimitive?.intOrNull
                    val msg = if (pct != null) "Battery is at $pct percent." else res.text
                    sayReply(msg, aloud = spoken)
                } else {
                    sayReply("Couldn't read the battery level.", aloud = spoken)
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
                sayReply(if (res is ToolResult.Done) "Timer set." else "Couldn't set that timer.", aloud = spoken)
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
                sayReply(if (res is ToolResult.Done) "Alarm set for $formatted." else "Couldn't set that alarm.", aloud = spoken)
            }

            is InstantCommand.ReadNotifications -> {
                val reader = NotificationReader(start.tools, start.questions, headsetState, speechStopHook)
                val replyId = newReplyId()
                var streamed = false
                val result =
                    reader.readMatching(cmd.query) { piece ->
                        streamed = true
                        emit(EngineEvent.ReplyText(replyId, piece, aloud = spoken && headsetState.connected.value))
                    }
                if (streamed) emit(EngineEvent.ReplyEnded(replyId))
                when (result) {
                    is NotificationReadResult.ReadAloud -> Unit
                    is NotificationReadResult.NoHeadset -> sayReply(result.message, aloud = spoken)
                    is NotificationReadResult.StoppedHeadsetRemoved -> sayReply(result.message, aloud = false)
                    is NotificationReadResult.Ambiguous -> askNotification(result.question, result.candidates, spoken)
                    is NotificationReadResult.NotFound -> sayReply(result.message, aloud = spoken)
                    is NotificationReadResult.Failed -> sayReply(result.message, aloud = spoken)
                }
            }

            is InstantCommand.ReplyNotification -> {
                val reader = NotificationReader(start.tools, start.questions, headsetState, speechStopHook)
                when (val res = reader.replyWithConfirmation(cmd.target, cmd.text)) {
                    is NotificationReplyResult.Replied -> sayReply(res.message, aloud = spoken)
                    is NotificationReplyResult.Declined -> sayReply(res.message, aloud = spoken)
                    is NotificationReplyResult.Failed -> sayReply(res.message, aloud = spoken)
                }
            }
        }
    }

    private suspend fun executeWithProviders(
        jobId: String,
        text: String,
        spoken: Boolean,
    ) {
        progress(jobId, "Thinking")
        val apps = fetchApps()
        val intent = providers.decideIntent(IntentRequest(utterance = text, apps = apps))
        when (intent.kind) {
            IntentDecision.Kind.TOO_BIG -> {
                val handed = handover?.handOver(WorkRequest(jobId, text, start.before))
                val msg = handed?.message ?: CommandEngine.TOO_BIG_MESSAGE
                sayReply(msg, aloud = spoken)
            }

            IntentDecision.Kind.ASK -> {
                sayReply(intent.question ?: "What would you like me to do?", aloud = spoken)
            }

            IntentDecision.Kind.OPEN_APP -> {
                val app = apps.firstOrNull { it.packageId == intent.targetPackage }
                if (app != null) {
                    openApp(app, spoken)
                } else {
                    sayReply("I couldn't find that app.", aloud = spoken)
                }
            }

            IntentDecision.Kind.SCREEN_TASK -> {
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
                    )
                when (val outcome = loop.run(goal = text, textToType = intent.textToType)) {
                    is LoopOutcome.Done -> sayReply(outcome.message, aloud = spoken)
                    // IMPORTANT: say "typed", NEVER "sent".
                    is LoopOutcome.Typed -> sayReply("Typed \"${outcome.text}\".", aloud = spoken)
                    is LoopOutcome.Asked -> sayReply(outcome.question, aloud = spoken)
                    is LoopOutcome.TooBig -> {
                        val handed = handover?.handOver(WorkRequest(jobId, text, start.before))
                        sayReply(handed?.message ?: CommandEngine.TOO_BIG_MESSAGE, aloud = spoken)
                    }
                    is LoopOutcome.Stuck -> sayReply(outcome.message, aloud = spoken)
                    LoopOutcome.Cancelled -> Unit
                }
            }
        }
    }

    private suspend fun openApp(
        app: InstalledApp,
        spoken: Boolean,
    ) {
        touchArbiter.actionStarted(gesture = false)
        val res =
            try {
                callTool(activeJobId, "open_app", buildJsonObject { put("package_id", app.packageId) })
            } finally {
                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
            }
        sayReply(if (res is ToolResult.Done) "Opened ${app.name}." else "Couldn't open ${app.name}.", aloud = spoken)
    }

    private suspend fun askWhichApp(
        candidates: List<InstalledApp>,
        spoken: Boolean,
    ) {
        val shown = candidates.take(3)
        val names = shown.joinToString(" or ") { it.name }
        sayReply("Did you mean $names?", aloud = spoken)
        val answer =
            start.questions.ask(
                text = "Which app?",
                options = shown.map { Option(it.packageId, it.name) },
                freeText = false,
            )
        if (answer is Answer.Picked) {
            val picked = shown.firstOrNull { it.packageId == answer.optionId } ?: return
            openApp(picked, spoken)
        }
    }

    private suspend fun askNotification(
        prompt: String,
        candidates: List<NotificationItem>,
        spoken: Boolean,
    ) {
        sayReply(prompt, aloud = spoken)
        val answer =
            start.questions.ask(
                text = prompt,
                options = candidates.map { Option(it.notificationId, it.title.ifBlank { it.appName }) },
                freeText = false,
            )
        if (answer is Answer.Picked) {
            val picked = candidates.firstOrNull { it.notificationId == answer.optionId } ?: return
            if (!headsetState.connected.value) {
                sayReply("I only read notifications aloud on a headset. Connect a headset first.", aloud = spoken)
                return
            }
            sayReply("From ${picked.title.ifBlank { picked.appName }}: ${picked.bigText.ifBlank { picked.text }}", aloud = spoken)
        }
    }

    private suspend fun fetchApps(): List<InstalledApp> {
        val res =
            start.tools.result(
                ToolCall("cmd-apps-${UUID.randomUUID().toString().take(8)}", "list_apps", buildJsonObject { put("filter", "all") }),
            )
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
        emit(EngineEvent.ToolStarted(call, jobId))
        val res = start.tools.result(call)
        emit(EngineEvent.ToolFinished(call.callId, res))
        return res
    }

    private fun stopActiveJob(report: Boolean) {
        val jobId = activeJobId
        activeJob?.cancel()
        activeJob = null
        activeJobId = null
        touchArbiter.endJob()
        speechStopHook?.stopNow()
        if (report && jobId != null) {
            emit(EngineEvent.JobUpdate(jobId, JobEvent.Finished(JobResult.Cancelled)))
        }
    }

    private fun progress(
        jobId: String,
        text: String,
    ) {
        emit(EngineEvent.JobUpdate(jobId, JobEvent.Progress(text)))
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
}
