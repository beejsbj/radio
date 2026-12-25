package dev.burooj.cockpitradio.shell

import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.LoggedToolRegistrar
import com.danielealbano.androidremotecontrolmcp.mcp.tools.McpToolUtils
import dev.burooj.cockpitradio.ssh.SshChange
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal object ShellAccessToolNames {
    const val STATUS = "shell_status"
    const val ADB_CONNECT = "shell_adb_connect"
    const val ADB_PAIR = "shell_adb_pair"
    const val SSH = "shell_ssh"
}

/** Registers the tools that turn on what the shell tools need: ADB for elevated commands, and SSH. */
internal fun registerShellAccessTools(
    registrar: LoggedToolRegistrar,
    access: ShellAccess,
    toolNamePrefix: String,
    perms: ToolPermissionsConfig,
) {
    val tools = ShellAccessTools(access)

    fun tool(
        name: String,
        description: String,
        schema: ToolSchema,
        run: suspend (JsonObject?) -> CallToolResult,
    ) {
        if (!perms.isToolEnabled(name)) return
        registrar.addTool(
            toolName = name,
            name = "$toolNamePrefix$name",
            description = description,
            inputSchema = schema,
        ) { request -> run(request.arguments) }
    }

    tool(ShellAccessToolNames.STATUS, STATUS_TEXT, schema {}) { tools.status() }
    val connect = connectText(toolNamePrefix)
    tool(ShellAccessToolNames.ADB_CONNECT, connect, schema { connectProperties() }, tools::connect)
    tool(ShellAccessToolNames.ADB_PAIR, pairText(toolNamePrefix), schema { pairProperties() }, tools::pair)
    tool(ShellAccessToolNames.SSH, SSH_TEXT, schema { sshProperties() }, tools::ssh)
}

internal class ShellAccessTools(
    private val access: ShellAccess,
) {
    suspend fun status(): CallToolResult = result(access.status())

    suspend fun connect(arguments: JsonObject?): CallToolResult {
        val withoutWifi = McpToolUtils.optionalBoolean(arguments, "keep_without_wifi", false)
        return result(access.connectAdb(withoutWifi))
    }

    suspend fun pair(arguments: JsonObject?): CallToolResult {
        val code = McpToolUtils.optionalString(arguments, "code", "")
        val port = McpToolUtils.optionalInt(arguments, "port", 0)
        if (code.isEmpty() && port == 0) return result(access.startAdbPairing())
        if (code.isEmpty() || port == 0) {
            throw McpToolException.InvalidParams("Give both 'code' and 'port', or neither.")
        }
        return result(access.pairAdb(code, port))
    }

    suspend fun ssh(arguments: JsonObject?): CallToolResult {
        val change =
            SshChange(
                enabled = arguments?.get("enabled")?.let { McpToolUtils.optionalBoolean(arguments, "enabled", false) },
                port = arguments?.get("port")?.let { McpToolUtils.optionalInt(arguments, "port", 0) },
                addKey = McpToolUtils.optionalString(arguments, "add_key", "").ifBlank { null },
                removeKey = McpToolUtils.optionalString(arguments, "remove_key", "").ifBlank { null },
            )
        return result(access.changeSsh(change))
    }

    /** Untrusted, as the other shell tools: a key's comment and an error can hold anyone's words. */
    private fun result(status: ShellAccessStatus): CallToolResult =
        McpToolUtils.untrustedTextResult(ShellAccessJson.status(status).toString())
}

private const val STATUS_TEXT =
    "Shows which shell access works on this phone and what to do for the rest: ADB (needed for 'elevated' commands) " +
        "and SSH. 'next_step' says what to do when something is missing."

private fun connectText(prefix: String): String =
    "Connects Radio to this phone's ADB, so 'elevated' commands work. Turns Wireless debugging on when it is off and " +
        "finds the port again when it moved. Elevated commands do this by themselves too; use it to check or repair. " +
        "Needs pairing once first (${prefix}${ShellAccessToolNames.ADB_PAIR}) and a Wi-Fi connection."

private fun pairText(prefix: String): String =
    "Pairs Radio with this phone's own ADB, once; no computer or other app is needed. Call it with no parameters: it " +
        "watches for the pairing code and opens Developer options. Then use the screen tools to open Wireless " +
        "debugging, turn it on and tap 'Pair device with pairing code'. Radio reads the code off the screen and " +
        "pairs. Check with $prefix${ShellAccessToolNames.STATUS}. If that does not work, leave the code on screen and " +
        "call this again with 'code' and 'port' from that window. Needs a Wi-Fi connection."

private const val SSH_TEXT =
    "Turns on SSH into this phone, or changes its settings, and returns the status. Off until it has a key. Logins " +
        "run as the adb shell user when ADB is connected, otherwise as the Radio app. scp and sftp reach the " +
        "phone's shared storage. Login is by key only, any user name works, and it runs only while Radio's server " +
        "runs, on the same network address. Changing the port or the keys ends open sessions. With no parameters " +
        "it only returns the status."

private fun schema(properties: JsonObjectBuilder.() -> Unit): ToolSchema =
    ToolSchema(properties = buildJsonObject(properties), required = emptyList())

private fun JsonObjectBuilder.connectProperties() =
    property(
        "keep_without_wifi",
        "boolean",
        "Also open ADB port 5555 until the next restart, so elevated commands work without Wi-Fi (default false). " +
            "Other devices on the network can reach that port too, but need a key the phone has approved.",
    )

private fun JsonObjectBuilder.pairProperties() {
    property("code", "string", "The 6-digit pairing code on the screen. Give 'port' too.")
    property("port", "integer", "The port in the same window, the number after the colon.")
}

private fun JsonObjectBuilder.sshProperties() {
    property("enabled", "boolean", "Turn SSH on or off.")
    property("port", "integer", "The port to listen on, 1024 to 65535 (2222 unless changed).")
    property("add_key", "string", "A public key that may log in: the one line of a .pub file.")
    property("remove_key", "string", "The fingerprint (SHA256:...) of a key that may no longer log in.")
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
