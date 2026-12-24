package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Availability
import dev.burooj.cockpitradio.contract.Bot
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.EngineSession
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.WorkRequest
import dev.burooj.cockpitradio.contract.Worker
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * An engine that runs [script] for each thing it's sent. Without one it repeats what he said. In a test pass
 * `backgroundScope`.
 */
class FakeEngine(
    override val id: String = "fake",
    override val label: String = "Fake",
    override val audio: AudioUse = AudioUse.WORDS,
    override val costsMoney: Boolean = false,
    bots: List<Bot> = emptyList(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val script: suspend FakeSession.(Input) -> Unit = { input ->
        if (input is Input.Words && input.final && input.text.isNotBlank()) reply("You said: ${input.text}", aloud = input.spoken)
    },
) : Engine {
    override val availability = MutableStateFlow<Availability>(Availability.Ready())
    override val bots = MutableStateFlow(bots)

    /** Every session opened, for a test to look into. */
    val sessions = CopyOnWriteArrayList<FakeSession>()

    override fun open(start: SessionStart): FakeSession = FakeSession(start, scope, script).also { sessions += it }
}

class FakeSession internal constructor(
    val start: SessionStart,
    parent: CoroutineScope,
    private val script: suspend FakeSession.(Input) -> Unit,
) : EngineSession {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val sent = Channel<EngineEvent>(Channel.UNLIMITED)
    private val ids = AtomicInteger()
    private val workers = ConcurrentHashMap<String, Worker>()

    @Volatile
    private var openReply: String? = null

    /** What the host sent, in order. */
    val inputs = CopyOnWriteArrayList<Input>()

    @Volatile
    var muted = false
        private set

    override val events: Flow<EngineEvent> = sent.receiveAsFlow()

    init {
        emit(EngineEvent.Opened)
    }

    /** Tells the host anything at all. */
    fun emit(event: EngineEvent) {
        sent.trySend(event)
    }

    fun newId(prefix: String) = "$prefix-${ids.incrementAndGet()}"

    /** A reply, whole. With [end] false it's still being made, so it can be interrupted. */
    fun reply(
        text: String,
        aloud: Boolean = true,
        end: Boolean = true,
        turnId: String? = null,
    ): String {
        val id = newId("reply")
        openReply = id
        emit(EngineEvent.ReplyText(id, text, aloud, turnId))
        if (end) {
            openReply = null
            emit(EngineEvent.ReplyEnded(id))
        }
        return id
    }

    /** Calls a tool and tells the host about it, as every engine must. */
    suspend fun useTool(
        name: String,
        args: JsonObject = JsonObject(emptyMap()),
    ): ToolResult {
        val call = ToolCall(newId("call"), name, args)
        emit(EngineEvent.ToolStarted(call, jobId = null))
        return start.tools.result(call).also { emit(EngineEvent.ToolFinished(call.callId, it)) }
    }

    /** Hands work over and passes on its progress and result, as a voice without tools does. Returns at once. */
    fun handOver(
        worker: Worker,
        request: WorkRequest,
    ) {
        workers[request.jobId] = worker
        emit(EngineEvent.JobStarted(request))
        scope.launch { worker.run(request).collect { emit(EngineEvent.JobUpdate(request.jobId, it)) } }
    }

    /** Ends the session as a lost connection or an empty account does. */
    fun fail(failure: Failure) = end(failure)

    override fun send(input: Input) {
        inputs += input
        scope.launch { script(input) }
    }

    override fun interrupt(heard: Playback?) {
        val id = heard?.replyId ?: openReply ?: return
        openReply = null
        emit(EngineEvent.Interrupted(id, heard))
    }

    override fun cancelJob(jobId: String) {
        workers[jobId]?.cancel(jobId)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun close() = end(null)

    private fun end(failure: Failure?) {
        emit(EngineEvent.Closed(failure))
        sent.close()
        scope.coroutineContext.job.cancel()
    }
}
