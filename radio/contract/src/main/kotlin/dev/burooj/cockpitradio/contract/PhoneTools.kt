package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject

/** The one set of tools every engine uses. It works with the MCP server stopped. */
interface PhoneTools {
    /** The tools that can be called now. Changes when a permission does. */
    val available: StateFlow<List<Tool>>

    /**
     * Makes [call] when collected, and reports it: any number of [ToolEvent.Output], then exactly one
     * [ToolEvent.Finished], then the flow ends. It never throws a failure.
     *
     * One [ToolCall.callId] acts once. Collecting again, at the same time or later, joins the same action and gets the
     * same result. The same ID with another name or other arguments is a [Failure.Kind.BAD_REQUEST].
     *
     * To stop the action use [cancel]. Ceasing to collect doesn't stop it.
     *
     * The tools ask before sending, buying or deleting, through [Questions]. The caller never asks for them; it only
     * says what it [knows][ToolCall.knows], and waits longer for the result.
     */
    fun call(call: ToolCall): Flow<ToolEvent>

    /** Stops that call, or its open question. It then finishes as [ToolResult.Cancelled]. Once finished, no effect. */
    fun cancel(callId: String)
}

/** [PhoneTools.call] for a caller who only wants the result. */
suspend fun PhoneTools.result(call: ToolCall): ToolResult = call(call).filterIsInstance<ToolEvent.Finished>().first().result

/**
 * @property inputSchema a JSON Schema object, as in MCP.
 * @property group a named set, so a model can be handed a few tools instead of all of them.
 */
data class Tool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val group: String,
)

/** @property callId chosen by the caller, new for each action it means to happen. */
data class ToolCall(
    val callId: String,
    val name: String,
    val args: JsonObject,
    val knows: CallerKnows = CallerKnows(),
)

/**
 * What an engine knows about its call that the arguments don't say. Filled in by code, never from what a model writes.
 *
 * @property harmless for a tap: whether whoever chose it says that it does no harm. False makes the tools ask him first,
 * whatever the button says and whatever his setting is. For a reply, false when he may have meant it for somebody else,
 * and he is asked just the same. Null when the engine has no opinion.
 * @property whom for a reply: whom he named, in his own words. The question says it out loud, and also when that isn't
 * all of the name on the notification.
 */
data class CallerKnows(
    val harmless: Boolean? = null,
    val whom: String? = null,
)

sealed interface ToolEvent {
    /** The next piece of output while the tool runs, to be added to the pieces before it. Never a result. */
    data class Output(
        val text: String,
    ) : ToolEvent

    data class Finished(
        val result: ToolResult,
    ) : ToolEvent
}

/** How a call ended. Only [Done] means the action happened. */
sealed interface ToolResult {
    /**
     * @property text the whole output, including what came as [ToolEvent.Output].
     * @property tapped what he said yes to, for a tap he was asked about. The screen may have changed since the caller
     * looked, so this is what to tell him.
     */
    data class Done(
        val text: String,
        val images: List<Image> = emptyList(),
        val tapped: String? = null,
    ) : ToolResult

    data class Failed(
        val failure: Failure,
    ) : ToolResult

    /** Asked first, and the answer was no. Nothing was done. */
    data object Declined : ToolResult

    /** Stopped by [PhoneTools.cancel]. @property mayHaveActed false only when it is certain nothing was done. */
    data class Cancelled(
        val mayHaveActed: Boolean,
    ) : ToolResult
}

/** An encoded picture, such as a screenshot. */
class Image(
    val bytes: ByteArray,
    val mimeType: String,
)
