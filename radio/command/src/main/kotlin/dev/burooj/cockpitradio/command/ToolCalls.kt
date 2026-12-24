package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** The phone stopped what he asked for, and he didn't. It ends the job, and he hears that it isn't finished. */
internal class PhoneStopped : Exception()

internal fun newCall(
    name: String,
    args: JsonObject = JsonObject(emptyMap()),
    knows: CallerKnows = CallerKnows(),
) = ToolCall("cmd-${UUID.randomUUID().toString().take(8)}", name, args, knows)

/** Makes [call], and stops it with the job. [onActive] gets its ID while it runs, and then null. */
internal suspend fun PhoneTools.resultFor(
    call: ToolCall,
    onActive: (String?) -> Unit,
): ToolResult {
    onActive(call.callId)
    try {
        return result(call)
    } catch (e: CancellationException) {
        cancel(call.callId)
        throw e
    } finally {
        onActive(null)
    }
}

/** This result, or [PhoneStopped] when the call was cancelled and the job was not. */
internal suspend fun ToolResult.unlessStopped(): ToolResult {
    if (this !is ToolResult.Cancelled) return this
    currentCoroutineContext().ensureActive()
    throw PhoneStopped()
}
