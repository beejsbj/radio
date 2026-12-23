package dev.burooj.cockpitradio.termux

import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.LoggedToolRegistrar
import com.danielealbano.androidremotecontrolmcp.mcp.tools.McpToolUtils
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private const val MILLIS_PER_SECOND = 1_000L
private const val LIST_COMMAND_CHARS = 200
private const val MAX_SCRIPT_BYTES = 100_000

object TermuxToolNames {
    const val EXEC = "termux_exec"
    const val START = "termux_start"
    const val OUTPUT = "termux_output"
    const val KILL = "termux_kill"
    const val LIST = "termux_list"
    const val READ_FILE = "termux_read_file"
    const val WRITE_FILE = "termux_write_file"
}

class TermuxToolContext(
    val processManager: TermuxProcessManager,
    val sshBackend: TermuxSshBackend,
    val config: TermuxConfig = TermuxConfig(),
)

private object TermuxToolJson {
    fun process(page: TermuxProcessPage): JsonObject =
        buildJsonObject {
            putState(page.snapshot)
            put("output", page.chunk.text)
            put("output_offset", page.chunk.startOffset)
            put("next_offset", page.chunk.nextOffset)
            put("output_total_bytes", page.chunk.totalBytes)
            put("output_dropped_bytes", page.chunk.droppedBytes)
            put("has_more_output", page.chunk.nextOffset < page.chunk.totalBytes)
        }

    fun summary(snapshot: TermuxProcessSnapshot): JsonObject =
        buildJsonObject {
            putState(snapshot)
            put("command", snapshot.command.take(LIST_COMMAND_CHARS))
            put("started_at_ms", snapshot.startedAtMs)
            put("ended_at_ms", snapshot.endedAtMs)
            put("output_total_bytes", snapshot.totalBytes)
        }

    fun list(snapshots: List<TermuxProcessSnapshot>): JsonObject =
        buildJsonObject {
            putJsonArray("processes") { snapshots.forEach { add(summary(it)) } }
        }

    fun fileRead(result: TermuxFileReadResult): JsonObject =
        buildJsonObject {
            put("path", result.path)
            put("content", result.content)
            put("offset_bytes", result.offsetBytes)
            put("next_offset_bytes", result.nextOffsetBytes)
            put("total_bytes", result.totalBytes)
            put("has_more", result.hasMore)
        }

    fun fileWrite(result: TermuxFileWriteResult): JsonObject =
        buildJsonObject {
            put("path", result.path)
            put("bytes_written", result.bytesWritten)
            put("appended", result.appended)
        }

    private fun JsonObjectBuilder.putState(snapshot: TermuxProcessSnapshot) {
        put("process_id", snapshot.id)
        put("state", snapshot.state.wireName)
        put("exit_code", snapshot.exitCode)
        put("backend", snapshot.backend)
        put("failure", snapshot.failure)
    }
}

private object TermuxToolParams {
    fun execRequest(
        arguments: JsonObject?,
        background: Boolean,
    ): TermuxExecRequest {
        val command = requireNonBlankNoNul(arguments, "command")
        val workdir =
            McpToolUtils.optionalString(arguments, "workdir", "").takeIf { it.isNotEmpty() }?.also {
                if (TermuxRemoteScript.hasNul(it)) {
                    throw McpToolException.InvalidParams("Parameter 'workdir' must not contain NUL characters")
                }
            }
        val envs = parseEnvs(arguments)
        val timeout =
            if (background) {
                McpToolUtils.optionalInt(arguments, "timeout_minutes", DEFAULT_BACKGROUND_TIMEOUT_MINUTES)
            } else {
                DEFAULT_BACKGROUND_TIMEOUT_MINUTES
            }
        if (timeout !in 1..MAX_BACKGROUND_TIMEOUT_MINUTES) {
            throw McpToolException.InvalidParams(
                "Parameter 'timeout_minutes' must be between 1 and $MAX_BACKGROUND_TIMEOUT_MINUTES, got: $timeout",
            )
        }
        val request = TermuxExecRequest(command = command, workdir = workdir, envs = envs, timeoutMinutes = timeout)
        val scriptSize = TermuxRemoteScript.buildExecCommand(request, "0".repeat(16)).toByteArray(Charsets.UTF_8).size
        if (scriptSize > MAX_SCRIPT_BYTES) {
            throw McpToolException.InvalidParams(
                "Parameters 'command', 'workdir' and 'envs' exceed $MAX_SCRIPT_BYTES bytes once quoted",
            )
        }
        return request
    }

    fun waitSeconds(
        arguments: JsonObject?,
        config: TermuxConfig,
        defaultSeconds: Int,
    ): Int {
        val max = config.foregroundWaitSeconds
        val value = McpToolUtils.optionalInt(arguments, "wait_seconds", defaultSeconds)
        if (value !in 0..max) {
            throw McpToolException.InvalidParams("Parameter 'wait_seconds' must be between 0 and $max, got: $value")
        }
        return value
    }

    fun requireNonBlankNoNul(
        arguments: JsonObject?,
        name: String,
    ): String {
        val value = McpToolUtils.requireString(arguments, name)
        if (value.isBlank() || TermuxRemoteScript.hasNul(value)) {
            throw McpToolException.InvalidParams("Parameter '$name' must be a non-empty string without NUL characters")
        }
        return value
    }

    private fun parseEnvs(arguments: JsonObject?): Map<String, String> {
        val element = arguments?.get("envs") ?: return emptyMap()
        val obj =
            element as? JsonObject
                ?: throw McpToolException.InvalidParams("Parameter 'envs' must be an object whose values are strings")
        return obj.mapValues { (name, value) -> envValue(name, value) }
    }

    private fun envValue(
        name: String,
        value: JsonElement,
    ): String {
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text == null || !TermuxRemoteScript.isValidEnvName(name) || TermuxRemoteScript.hasNul(text)) {
            throw McpToolException.InvalidParams(
                "Parameter 'envs' entry '$name' needs a valid env var name and string value without NUL characters",
            )
        }
        return text
    }
}

private fun JsonObjectBuilder.property(
    name: String,
    type: String,
    description: String,
) {
    putJsonObject(name) {
        put("type", type)
        put("description", description)
    }
}

private fun runSchema(background: Boolean): ToolSchema =
    ToolSchema(
        properties =
            buildJsonObject {
                property("command", "string", "The command to run inside Termux.")
                property("workdir", "string", "Working directory in Termux (defaults to Termux home).")
                putJsonObject("envs") {
                    put("type", "object")
                    putJsonObject("additionalProperties") { put("type", "string") }
                    put("description", "Environment variables for this command only.")
                }
                if (background) {
                    property(
                        "timeout_minutes",
                        "integer",
                        "Minutes after which the command is stopped (default $DEFAULT_BACKGROUND_TIMEOUT_MINUTES, " +
                            "max $MAX_BACKGROUND_TIMEOUT_MINUTES).",
                    )
                } else {
                    property(
                        "wait_seconds",
                        "integer",
                        "Max seconds to wait before returning running process_id (default 90).",
                    )
                }
            },
        required = listOf("command"),
    )

private fun registerRunTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
    background: Boolean,
) {
    val toolName = if (background) TermuxToolNames.START else TermuxToolNames.EXEC
    val outputTool = "$toolNamePrefix${TermuxToolNames.OUTPUT}"
    val killTool = "$toolNamePrefix${TermuxToolNames.KILL}"
    val description =
        if (background) {
            "Starts a command in Termux over SSH (same phone) in the background and returns its process_id. " +
                "Read streaming output and exit code with $outputTool, stop it with $killTool. " +
                "If sshd is stopped or the app's public key is missing, Radio tries Termux RUN_COMMAND automatically."
        } else {
            "Runs a command in Termux over SSH (same phone) and waits up to wait_seconds (default 90). " +
                "If still running, continues in the background: read more output with $outputTool and stop it with " +
                "$killTool. Output is stdout and stderr combined, bounded with head+tail retention and paged via " +
                "next_offset. Cancelling the MCP call stops the remote process group. " +
                "If sshd is stopped or the app's public key is missing, Radio tries Termux RUN_COMMAND automatically."
        }
    registrar.addTool(
        toolName = toolName,
        name = "$toolNamePrefix$toolName",
        description = description,
        inputSchema = runSchema(background),
    ) { request ->
        val req = TermuxToolParams.execRequest(request.arguments, background)
        val page =
            if (background) {
                context.processManager.startAndAwait(req, waitMs = 0L)
            } else {
                val waitMs =
                    TermuxToolParams.waitSeconds(
                        request.arguments,
                        context.config,
                        context.config.foregroundWaitSeconds,
                    ) * MILLIS_PER_SECOND
                context.processManager.runForeground(req, waitMs = waitMs)
            }
        McpToolUtils.untrustedTextResult(TermuxToolJson.process(page).toString())
    }
}

private fun registerOutputTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
) {
    val startTools = "$toolNamePrefix${TermuxToolNames.EXEC} or $toolNamePrefix${TermuxToolNames.START}"
    registrar.addTool(
        toolName = TermuxToolNames.OUTPUT,
        name = "$toolNamePrefix${TermuxToolNames.OUTPUT}",
        description =
            "Returns output of a Termux process started by $startTools from 'offset' (default 0), " +
                "optionally waiting up to 'wait_seconds' for new output or completion. " +
                "When has_more_output is true, continue with offset = next_offset.",
        inputSchema =
            ToolSchema(
                properties =
                    buildJsonObject {
                        property("process_id", "integer", "The process_id returned by $startTools.")
                        property("offset", "integer", "Byte offset to read from (default 0).")
                        property(
                            "wait_seconds",
                            "integer",
                            "Seconds to wait for new output or exit first (default 0).",
                        )
                    },
                required = listOf("process_id"),
            ),
    ) { request ->
        val id = McpToolUtils.requireInt(request.arguments, "process_id")
        val offset = McpToolUtils.optionalLong(request.arguments, "offset", 0L)
        val waitMs = TermuxToolParams.waitSeconds(request.arguments, context.config, 0) * MILLIS_PER_SECOND
        try {
            val page = context.processManager.page(id, offset, waitMs)
            McpToolUtils.untrustedTextResult(TermuxToolJson.process(page).toString())
        } catch (e: TermuxException) {
            throw McpToolException.ActionFailed(e.message ?: "Failed to read Termux process output")
        }
    }
}

private fun registerKillTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
) {
    val startTools = "$toolNamePrefix${TermuxToolNames.EXEC} or $toolNamePrefix${TermuxToolNames.START}"
    registrar.addTool(
        toolName = TermuxToolNames.KILL,
        name = "$toolNamePrefix${TermuxToolNames.KILL}",
        description =
            "Stops a Termux process started by $startTools along with its remote process group, " +
                "waits up to 2 seconds and returns its state.",
        inputSchema =
            ToolSchema(
                properties = buildJsonObject { property("process_id", "integer", "The process_id to stop.") },
                required = listOf("process_id"),
            ),
    ) { request ->
        val id = McpToolUtils.requireInt(request.arguments, "process_id")
        try {
            val snapshot = context.processManager.killAndAwait(id, DEFAULT_KILL_SETTLE_MS)
            McpToolUtils.untrustedTextResult(TermuxToolJson.summary(snapshot).toString())
        } catch (e: TermuxException) {
            throw McpToolException.ActionFailed(e.message ?: "Failed to stop Termux process")
        }
    }
}

private fun registerListTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
) {
    registrar.addTool(
        toolName = TermuxToolNames.LIST,
        name = "$toolNamePrefix${TermuxToolNames.LIST}",
        description = "Lists running and recently finished Termux SSH processes with state, exit code and output size.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
    ) { _ ->
        val list = context.processManager.list()
        McpToolUtils.untrustedTextResult(TermuxToolJson.list(list).toString())
    }
}

private fun registerReadFileTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
) {
    registrar.addTool(
        toolName = TermuxToolNames.READ_FILE,
        name = "$toolNamePrefix${TermuxToolNames.READ_FILE}",
        description =
            "Reads a UTF-8 file inside Termux over SFTP (supports ~/ and absolute paths). " +
                "Paged via offset_bytes/max_bytes; safe for non-ASCII UTF-8 boundaries.",
        inputSchema =
            ToolSchema(
                properties =
                    buildJsonObject {
                        property("path", "string", "Absolute path or ~/... path in Termux.")
                        property("offset_bytes", "integer", "Byte offset to start reading from (default 0).")
                        property(
                            "max_bytes",
                            "integer",
                            "Maximum bytes to return (default $DEFAULT_FILE_READ_MAX_BYTES).",
                        )
                    },
                required = listOf("path"),
            ),
    ) { request ->
        val path = TermuxToolParams.requireNonBlankNoNul(request.arguments, "path")
        val offset = McpToolUtils.optionalLong(request.arguments, "offset_bytes", 0L)
        val maxBytes = McpToolUtils.optionalInt(request.arguments, "max_bytes", DEFAULT_FILE_READ_MAX_BYTES)
        if (offset < 0L) {
            throw McpToolException.InvalidParams("Parameter 'offset_bytes' must be >= 0")
        }
        if (maxBytes !in 1..DEFAULT_FILE_WRITE_MAX_BYTES) {
            throw McpToolException.InvalidParams(
                "Parameter 'max_bytes' must be between 1 and $DEFAULT_FILE_WRITE_MAX_BYTES, got: $maxBytes",
            )
        }
        try {
            val result = context.sshBackend.readFile(path, offset, maxBytes)
            McpToolUtils.untrustedTextResult(TermuxToolJson.fileRead(result).toString())
        } catch (e: TermuxException) {
            throw McpToolException.ActionFailed(e.message ?: "Failed to read Termux file")
        } catch (e: IllegalArgumentException) {
            throw McpToolException.InvalidParams(e.message ?: "Invalid path")
        }
    }
}

private fun registerWriteFileTool(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
) {
    registrar.addTool(
        toolName = TermuxToolNames.WRITE_FILE,
        name = "$toolNamePrefix${TermuxToolNames.WRITE_FILE}",
        description =
            "Writes a UTF-8 file inside Termux over SFTP (supports ~/ and absolute paths). " +
                "Overwrites atomically via a temporary file unless append=true.",
        inputSchema =
            ToolSchema(
                properties =
                    buildJsonObject {
                        property("path", "string", "Absolute path or ~/... path in Termux.")
                        property("content", "string", "UTF-8 text content to write.")
                        property("append", "boolean", "Append instead of replacing the file (default false).")
                        property("create_parents", "boolean", "Create missing parent directories (default true).")
                        property("mode", "string", "Optional octal POSIX mode (e.g. '0644' or '0755').")
                    },
                required = listOf("path", "content"),
            ),
    ) { request ->
        val path = TermuxToolParams.requireNonBlankNoNul(request.arguments, "path")
        val content = McpToolUtils.requireString(request.arguments, "content")
        val byteLen = content.toByteArray(Charsets.UTF_8).size
        if (byteLen > DEFAULT_FILE_WRITE_MAX_BYTES) {
            throw McpToolException.InvalidParams(
                "Parameter 'content' is $byteLen bytes; max is $DEFAULT_FILE_WRITE_MAX_BYTES bytes",
            )
        }
        val append = McpToolUtils.optionalBoolean(request.arguments, "append", false)
        val createParents = McpToolUtils.optionalBoolean(request.arguments, "create_parents", true)
        val mode = McpToolUtils.optionalString(request.arguments, "mode", "").takeIf { it.isNotEmpty() }
        try {
            val result = context.sshBackend.writeFile(path, content, append, createParents, mode)
            McpToolUtils.untrustedTextResult(TermuxToolJson.fileWrite(result).toString())
        } catch (e: TermuxException) {
            throw McpToolException.ActionFailed(e.message ?: "Failed to write Termux file")
        } catch (e: IllegalArgumentException) {
            throw McpToolException.InvalidParams(e.message ?: "Invalid argument")
        }
    }
}

fun registerTermuxTools(
    registrar: LoggedToolRegistrar,
    context: TermuxToolContext,
    toolNamePrefix: String,
    perms: ToolPermissionsConfig,
) {
    if (perms.isToolEnabled(TermuxToolNames.EXEC)) {
        registerRunTool(registrar, context, toolNamePrefix, background = false)
    }
    if (perms.isToolEnabled(TermuxToolNames.START)) {
        registerRunTool(registrar, context, toolNamePrefix, background = true)
    }
    if (perms.isToolEnabled(TermuxToolNames.OUTPUT)) {
        registerOutputTool(registrar, context, toolNamePrefix)
    }
    if (perms.isToolEnabled(TermuxToolNames.KILL)) {
        registerKillTool(registrar, context, toolNamePrefix)
    }
    if (perms.isToolEnabled(TermuxToolNames.LIST)) {
        registerListTool(registrar, context, toolNamePrefix)
    }
    if (perms.isToolEnabled(TermuxToolNames.READ_FILE)) {
        registerReadFileTool(registrar, context, toolNamePrefix)
    }
    if (perms.isToolEnabled(TermuxToolNames.WRITE_FILE)) {
        registerWriteFileTool(registrar, context, toolNamePrefix)
    }
}
