package dev.burooj.cockpitradio.tools

import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema

internal typealias ToolHandler = suspend (CallToolRequest) -> CallToolResult

/** A tool as its registration hands it over. [name] has no device prefix. */
class RegisteredPhoneTool internal constructor(
    val name: String,
    val description: String,
    val schema: ToolSchema,
    internal val handler: ToolHandler,
) {
    internal fun takes(argument: String) = schema.properties?.containsKey(argument) == true
}

/** Every tool passes through here on its way into `LoggedToolRegistrar`, upstream's and ours alike. */
interface ToolGate {
    /** What runs in place of the tool's own handler. */
    fun guard(tool: RegisteredPhoneTool): suspend (CallToolRequest) -> CallToolResult

    /** The banner over the screen follows the MCP server, so a registration for the app itself leaves it alone. */
    val forServer: Boolean get() = true

    /** Upstream's own behaviour. */
    object None : ToolGate {
        override fun guard(tool: RegisteredPhoneTool) = tool.handler
    }
}
