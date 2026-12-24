package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.mcp.IDEMPOTENCY_KEY_ARGUMENT
import com.danielealbano.androidremotecontrolmcp.mcp.KEY_REUSED_MESSAGE
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.fingerprintOf
import com.danielealbano.androidremotecontrolmcp.mcp.tools.McpToolUtils
import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Image
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

private const val CONFIRM = "confirm"
private const val UNKNOWN_OUTCOME = "The outcome is unknown"
private const val MOST_IN_MEMORY = 50
private const val SETTLE_MS = 2_500L
private const val LOOK_AGAIN_MS = 150L
private const val MOST_FAILURE_TEXT = 500
private const val NO_ANSWER = "Not done: nobody answered the question on the phone in time"

/** Whether a call may go ahead. */
internal sealed interface Verdict {
    data object Free : Verdict

    /**
     * @property target what the yes is about. The yes holds only while this stays equal.
     * @property bound the arguments that act on exactly that target, when the call's own could find another.
     * @property aloud what to say instead of [question] where others can hear it.
     * @property tapped what the question calls the thing to tap, for [ToolResult.Done.tapped].
     */
    data class Ask(
        val question: String,
        val target: Any,
        val bound: JsonObject? = null,
        val aloud: String? = null,
        val tapped: String? = null,
    ) : Verdict

    data class Refuse(
        val why: String,
    ) : Verdict
}

internal fun interface Judge {
    /** Reads the screen when the call is a tap. Judged again after the yes. */
    suspend fun judge(
        tool: String,
        arguments: JsonObject,
        knows: CallerKnows,
    ): Verdict
}

/**
 * @property raw what the tool itself answered, for an MCP client.
 * @property error what it threw.
 * @property unanswered the question timed out.
 */
internal class Outcome(
    val result: ToolResult,
    val raw: CallToolResult? = null,
    val error: Throwable? = null,
    val unanswered: Boolean = false,
)

/** Runs every call, from the app and from outside: once per ID, asking first where that is due. */
internal class ToolRunner(
    private val scope: CoroutineScope,
    private val journal: ActionJournal,
    private val questions: Questions,
    private val judge: Judge,
) {
    /**
     * @property id also the key it is remembered under. Null for an outside call without a key, which nobody can repeat.
     * @property allowed whether the tool may be used, asked when the call starts and again after the yes.
     * @property answerWithinMs how long the question may stay open. No answer counts as a no.
     * @property context what the tool may read from its caller's coroutine.
     * @property knows what an engine in the app says about the call. Nothing for an outside call.
     */
    class Request(
        val id: String?,
        val tool: RegisteredPhoneTool,
        val arguments: JsonObject,
        val fromOutside: Boolean,
        val allowed: () -> Boolean = { true },
        val answerWithinMs: Long? = null,
        val context: CoroutineContext = EmptyCoroutineContext,
        val knows: CallerKnows = CallerKnows(),
    ) {
        val fingerprint = "${tool.name} ${fingerprintOf(arguments)}"
        val onlyReads = tool.name.onlyReads()
    }

    private class Run(
        val request: Request,
    ) {
        val outcome = CompletableDeferred<Outcome>()
        lateinit var job: Job
        var began = false
        var waiting = 0
    }

    private val runs = LinkedHashMap<String, Run>()

    /** Runs [request], or joins the call that already has its ID. */
    suspend fun run(request: Request): Outcome {
        val run =
            synchronized(runs) {
                val known = request.id?.let(runs::get)
                if (known == null) {
                    val before =
                        try {
                            request.id?.let(journal::find)
                        } catch (_: IOException) {
                            return failure(Failure.Kind.OTHER, "The record of earlier calls can't be read")
                        }
                    if (before != null) return before.answerTo(request)
                }
                if (known != null && known.request.fingerprint != request.fingerprint) return reused()
                (known ?: start(request)).also { it.waiting++ }
            }
        try {
            return run.outcome.await()
        } catch (e: CancellationException) {
            leave(run)
            throw e
        }
    }

    /** Stops it and its question at once. Once it has ended, no effect. */
    fun cancel(id: String) {
        synchronized(runs) { runs[id] }?.let(::stop)
    }

    private fun start(request: Request): Run {
        val run = Run(request)
        request.id?.let { runs[it] = run }
        val context = request.context.minusKey(Job).minusKey(ContinuationInterceptor)
        run.job =
            scope.launch(context, CoroutineStart.LAZY) {
                end(run, runCatching { perform(run) }.getOrElse(::failed))
            }
        run.job.start()
        return run
    }

    /**
     * An outside caller that went away stops its call. A tool with upstream's own key is left to finish once it began,
     * so that a retry with that key gets its answer.
     */
    private fun leave(run: Run) {
        val stop =
            synchronized(runs) {
                run.waiting--
                val finishes = run.began && run.request.tool.takes(IDEMPOTENCY_KEY_ARGUMENT)
                run.request.fromOutside && run.waiting == 0 && !finishes
            }
        if (stop) stop(run)
    }

    private fun stop(run: Run) {
        end(run) { Outcome(ToolResult.Cancelled(mayHaveActed = run.began && !run.request.onlyReads)) }
        run.job.cancel()
    }

    private fun end(
        run: Run,
        outcome: Outcome,
    ) = end(run) { outcome }

    /** The first ending counts. */
    private fun end(
        run: Run,
        outcome: () -> Outcome,
    ) {
        synchronized(runs) {
            if (run.outcome.isCompleted) return
            val ending = outcome()
            val request = run.request
            val id = request.id
            if (id != null) {
                val again = request.fromOutside && ending.didNothing(run)
                if (again) runs.remove(id)
                try {
                    if (again) {
                        journal.forget(id)
                    } else if (!request.onlyReads) {
                        journal.ended(id, request.fingerprint, ending.result)
                    }
                } catch (_: IOException) {
                    // The caller still gets its answer. After a restart the call counts as one that may have happened
                }
            }
            run.outcome.complete(ending)
            val done = runs.filterValues { it.outcome.isCompleted }.keys
            done.take((done.size - MOST_IN_MEMORY).coerceAtLeast(0)).forEach(runs::remove)
        }
    }

    private suspend fun perform(run: Run): Outcome {
        val request = run.request
        if (!request.allowed()) return gone(request)
        var saidYes = false
        var tapped: String? = null
        var arguments = request.arguments
        when (val verdict = judge.judge(request.tool.name, request.arguments, request.knows)) {
            Verdict.Free -> {}

            is Verdict.Refuse -> {
                return failure(Failure.Kind.NOT_ALLOWED, verdict.why)
            }

            is Verdict.Ask -> {
                request.missing()?.let { return failure(Failure.Kind.BAD_REQUEST, "Missing required parameter '$it'") }
                val answer = ask(verdict, request.answerWithinMs)
                if (answer == null) return Outcome(ToolResult.Declined, errorResult(NO_ANSWER), unanswered = true)
                if (!answer) return Outcome(ToolResult.Declined)
                if (!holds(verdict, request)) {
                    return failure(Failure.Kind.CHANGED, "It changed while I was asking, so I did nothing")
                }
                if (!request.allowed()) return gone(request)
                saidYes = true
                tapped = verdict.tapped
                arguments = verdict.bound ?: arguments
            }
        }
        val id = request.id
        synchronized(runs) {
            if (run.outcome.isCompleted) throw CancellationException()
            if (id != null && !request.onlyReads) journal.began(id, request.fingerprint)
            run.began = true
        }
        val outcome = act(request, arguments, saidYes)
        val done = outcome.result as? ToolResult.Done
        return if (done == null || tapped == null) outcome else Outcome(done.copy(tapped = tapped), outcome.raw)
    }

    /** Null when nobody answered in time. */
    private suspend fun ask(
        asked: Verdict.Ask,
        withinMs: Long?,
    ): Boolean? {
        if (withinMs == null) return questions.confirm(asked.question, asked.aloud)
        return withTimeoutOrNull(withinMs) { questions.confirm(asked.question, asked.aloud) }
    }

    /** The shade or a dialog the question was answered in may still be closing, so it gets a moment to be the same again. */
    private suspend fun holds(
        asked: Verdict.Ask,
        request: Request,
    ): Boolean =
        withTimeoutOrNull(SETTLE_MS) {
            while ((judge.judge(request.tool.name, request.arguments, request.knows) as? Verdict.Ask)?.target != asked.target) delay(LOOK_AGAIN_MS)
            true
        } == true

    private suspend fun act(
        request: Request,
        arguments: JsonObject,
        saidYes: Boolean,
    ): Outcome =
        try {
            val params = CallToolRequestParams(request.tool.name, request.filledIn(arguments, saidYes))
            val raw = request.tool.handler(CallToolRequest(params))
            Outcome(raw.toResult(request.tool.name), raw)
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            // A time limit of the tool's own
            failure(if (request.onlyReads) Failure.Kind.OTHER else Failure.Kind.UNCLEAR, "It took too long")
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Outcome(ToolResult.Failed(e.toFailure(request)), error = e)
        }

    /** His yes is upstream's `confirm`. Inside the app nobody else fills it, or the key. */
    private fun Request.filledIn(
        arguments: JsonObject,
        saidYes: Boolean,
    ): JsonObject =
        JsonObject(
            buildMap {
                putAll(arguments)
                if (tool.takes(CONFIRM) && (saidYes || !fromOutside)) put(CONFIRM, JsonPrimitive(true))
                if (!tool.takes(IDEMPOTENCY_KEY_ARGUMENT)) {
                    remove(IDEMPOTENCY_KEY_ARGUMENT)
                } else if (!fromOutside && id != null) {
                    put(IDEMPOTENCY_KEY_ARGUMENT, JsonPrimitive(fingerprintOf(JsonObject(mapOf("id" to JsonPrimitive(id))))))
                }
            },
        )

    private fun Request.missing(): String? =
        tool.schema.required
            .orEmpty()
            .firstOrNull { it !in arguments && it != CONFIRM && (fromOutside || it != IDEMPOTENCY_KEY_ARGUMENT) }

    private fun Exception.toFailure(request: Request): Failure {
        val message = message.orEmpty().ifEmpty { "Something went wrong" }
        // Typing goes letter by letter, so it may have stopped halfway
        val halfway =
            this is McpToolException.ActionFailed && (request.tool.name == SEND_SMS || request.tool.name.startsWith("type_"))
        val kind =
            when {
                message.startsWith(UNKNOWN_OUTCOME) || halfway -> Failure.Kind.UNCLEAR
                this is McpToolException.InvalidParams -> Failure.Kind.BAD_REQUEST
                this is McpToolException.PermissionDenied -> Failure.Kind.NOT_ALLOWED
                this is McpToolException.NodeNotFound -> Failure.Kind.CHANGED
                this is McpToolException && this !is McpToolException.Timeout -> Failure.Kind.OTHER
                request.onlyReads -> Failure.Kind.OTHER
                else -> Failure.Kind.UNCLEAR
            }
        return Failure(kind, message)
    }

    private fun CallToolResult.toResult(tool: String): ToolResult {
        val text = content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        return when {
            isError == true -> {
                val plain = text.removePrefix(McpToolUtils.UNTRUSTED_CONTENT_WARNING).trim()
                ToolResult.Failed(Failure(Failure.Kind.OTHER, plain.take(MOST_FAILURE_TEXT)))
            }

            tool == SEND_SMS -> {
                smsResult(text)
            }

            else -> {
                val images =
                    content.filterIsInstance<ImageContent>().map { Image(Base64.getMimeDecoder().decode(it.data), it.mimeType) }
                ToolResult.Done(text, images)
            }
        }
    }

    /** Upstream answers normally for an SMS that failed or is still on its way, and only [ToolResult.Done] means sent. */
    private fun smsResult(text: String): ToolResult =
        when (
            runCatching {
                Json
                    .parseToJsonElement(text)
                    .jsonObject["status"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            }.getOrNull()
        ) {
            "sent" -> ToolResult.Done(text)
            "failed" -> ToolResult.Failed(Failure(Failure.Kind.OTHER, "The SMS was not sent"))
            else -> ToolResult.Failed(Failure(Failure.Kind.UNCLEAR, "The SMS may still be on its way"))
        }

    private fun ActionJournal.Entry.answerTo(request: Request) = if (fingerprint == request.fingerprint) Outcome(result) else reused()

    private fun gone(request: Request) = failure(Failure.Kind.NOT_FOUND, "There is no ${request.tool.name} tool right now")

    private fun reused() = failure(Failure.Kind.BAD_REQUEST, KEY_REUSED_MESSAGE)

    private fun failure(
        kind: Failure.Kind,
        message: String,
    ) = Outcome(ToolResult.Failed(Failure(kind, message)))

    private fun failed(error: Throwable): Outcome =
        if (error is CancellationException) {
            Outcome(ToolResult.Cancelled(mayHaveActed = true))
        } else {
            failure(Failure.Kind.OTHER, error.message ?: "Something went wrong")
        }

    /**
     * Certain that nothing was done, and nobody said no: an outside caller may use the key again. A tool that began and
     * then failed is only trusted with that where upstream does so itself, for tools with a key of their own.
     */
    private fun Outcome.didNothing(run: Run): Boolean =
        when (val result = result) {
            is ToolResult.Done -> {
                false
            }

            ToolResult.Declined -> {
                unanswered
            }

            is ToolResult.Failed -> {
                when (result.failure.kind) {
                    Failure.Kind.UNCLEAR -> false
                    Failure.Kind.OTHER -> !run.began || run.request.tool.takes(IDEMPOTENCY_KEY_ARGUMENT)
                    else -> true
                }
            }

            is ToolResult.Cancelled -> {
                !result.mayHaveActed
            }
        }

    companion object {
        private const val SEND_SMS = "send_sms"
        private val READING = setOf("get", "list", "search", "find", "peek", "read", "wait")
        private val READS = setOf("notification_list", "shell_output", "shell_list", "termux_output", "termux_list", "termux_read_file")

        /** Reading twice does no harm, so it isn't written down. Taking what was shared empties the inbox. */
        private fun String.onlyReads() = (substringBefore('_') in READING && this != "get_shared_content") || this in READS

        internal fun errorResult(text: String) = CallToolResult(content = listOf(TextContent(text)), isError = true)
    }
}

/** The answer for an MCP client: the tool's own where it gave one. */
internal fun Outcome.forClient(): CallToolResult {
    error?.let { throw it }
    raw?.let { return it }
    return when (val result = result) {
        is ToolResult.Done -> {
            McpToolUtils.textResult(result.text)
        }

        is ToolResult.Failed -> {
            ToolRunner.errorResult(result.failure.message)
        }

        ToolResult.Declined -> {
            ToolRunner.errorResult("Not done: the answer on the phone was no")
        }

        is ToolResult.Cancelled -> {
            ToolRunner.errorResult("This call was cancelled" + if (result.mayHaveActed) ", and it may have happened" else "")
        }
    }
}
