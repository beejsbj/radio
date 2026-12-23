package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * @property asksFirst the question to put to him before acting, for a tool that sends, buys or deletes.
 * @property act does the work. Pass it pieces of output as they come.
 */
class FakeTool(
    val name: String,
    val group: String = "fake",
    val asksFirst: String? = null,
    val act: suspend (call: ToolCall, output: (String) -> Unit) -> ToolResult = { _, _ -> ToolResult.Done("ok") },
)

/** Keeps every promise [PhoneTools] makes, over [FakeTool]s. In a test pass `backgroundScope`. */
class FakePhoneTools(
    private val questions: Questions,
    private val tools: List<FakeTool>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : PhoneTools {
    private val runs = Runs<ToolCall, ToolEvent>(scope) { it is ToolEvent.Finished }

    /** Every call that got as far as acting. */
    val acted = CopyOnWriteArrayList<ToolCall>()

    /** Set it to take a tool away, as a removed permission does. */
    override val available =
        MutableStateFlow(tools.map { Tool(it.name, "A fake ${it.name}", JsonObject(emptyMap()), it.group) })

    override fun call(call: ToolCall): Flow<ToolEvent> =
        runs.start(call.callId, call, failed(Failure.Kind.BAD_REQUEST, "That call ID was used for something else")) { emit ->
            val tool = tools.find { it.name == call.name && available.value.any { tool -> tool.name == it.name } }
            when {
                tool == null -> failed(Failure.Kind.NOT_FOUND, "There is no ${call.name} tool right now")

                tool.asksFirst != null && !questions.confirm(tool.asksFirst) -> ToolEvent.Finished(ToolResult.Declined)

                else -> {
                    acted += call
                    ToolEvent.Finished(tool.act(call) { emit(ToolEvent.Output(it)) })
                }
            }
        }

    override fun cancel(callId: String) =
        runs.cancel(callId, ToolEvent.Finished(ToolResult.Cancelled(mayHaveActed = acted.any { it.callId == callId })))

    private fun failed(
        kind: Failure.Kind,
        message: String,
    ) = ToolEvent.Finished(ToolResult.Failed(Failure(kind, message)))
}
