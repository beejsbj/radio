package dev.burooj.cockpitradio.tools

import android.content.Context
import com.danielealbano.androidremotecontrolmcp.data.model.ServerConfig
import com.danielealbano.androidremotecontrolmcp.data.model.ServerStatus
import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.data.repository.ServerLogRepository
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.di.IoDispatcher
import com.danielealbano.androidremotecontrolmcp.mcp.IDEMPOTENCY_KEY_ARGUMENT
import com.danielealbano.androidremotecontrolmcp.mcp.tools.loggedToolHandler
import com.danielealbano.androidremotecontrolmcp.services.mcp.McpServerService
import com.danielealbano.androidremotecontrolmcp.services.mcp.McpToolRegistration
import com.danielealbano.androidremotecontrolmcp.services.mcp.fallbackBaseUrl
import com.danielealbano.androidremotecontrolmcp.services.shell.ShellLifecycle
import com.danielealbano.androidremotecontrolmcp.utils.NetworkUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import io.modelcontextprotocol.kotlin.sdk.server.RegisteredTool
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val PREFIX_IN_APP = "app:"
private const val PREFIX_OUTSIDE = "mcp:"

/** MCP clients give up after a minute by default, so an unanswered question ends before that. */
private const val OUTSIDE_ANSWER_MS = 45_000L

/** Hands out a link that only the MCP server serves. */
private const val NEEDS_SERVER = "share_file_via_web"

/** Filled in by Radio, so a model inside the app never sees them. */
private val FILLED_IN = setOf("confirm", IDEMPOTENCY_KEY_ARGUMENT)

/**
 * The one catalogue. Every tool is registered through [McpToolRegistration], once for the app and once for the MCP
 * server while that runs, and both end in the same [ToolRunner].
 */
@Singleton
class ToolCatalogue
    @Inject
    internal constructor(
        @param:ApplicationContext private val context: Context,
        @IoDispatcher io: CoroutineDispatcher,
        private val registration: McpToolRegistration,
        private val settings: SettingsRepository,
        private val serverLog: ServerLogRepository,
        shell: ShellLifecycle,
        questions: Questions,
        judge: PhoneJudge,
    ) : PhoneTools {
        private val scope = CoroutineScope(SupervisorJob() + io)
        private val dispatcher = io
        private val runner =
            ToolRunner(scope, ActionJournal(File(context.noBackupFilesDir, "radio-actions.jsonl")), questions, judge)
        private val config = MutableStateFlow<ServerConfig?>(null)
        private val allowed = MutableStateFlow<ToolPermissionsConfig?>(null)
        private val inApp = MutableStateFlow<Map<String, RegisteredPhoneTool>?>(null)

        /** Also the ones taken away since, so that an ID already used still gets its answer. */
        private val everInApp = ConcurrentHashMap<String, RegisteredPhoneTool>()
        private val onServer = ConcurrentHashMap<String, RegisteredPhoneTool>()
        private val listed = MutableStateFlow<List<Tool>>(emptyList())

        override val available: StateFlow<List<Tool>> = listed.asStateFlow()

        init {
            shell.onServerStart()
            scope.launch { settings.serverConfig.collect { config.value = it } }
            scope.launch {
                combine(config.filterNotNull(), permissionChanges(context)) { now, _ -> now.toolPermissionsConfig }
                    .collect { allowed.value = allowedTools(context, it) }
            }
            scope.launch {
                combine(
                    allowed.filterNotNull(),
                    config.filterNotNull().distinctUntilChanged { old, new -> old.fileSizeLimitMb == new.fileSizeLimitMb },
                    McpServerService.serverStatus.map { it is ServerStatus.Running }.distinctUntilChanged(),
                    ::registerInApp,
                ).collect { tools ->
                    everInApp += tools
                    listed.value = tools.values.map { it.forModel() }
                    inApp.value = tools
                }
            }
        }

        override fun call(call: ToolCall): Flow<ToolEvent> =
            flow {
                inApp.filterNotNull().first()
                val tool = everInApp[call.name]
                val result =
                    if (tool == null) {
                        ToolResult.Failed(Failure(Failure.Kind.NOT_FOUND, "There is no ${call.name} tool right now"))
                    } else {
                        val allowed = { stillAllowed(call.name) && inApp.value?.containsKey(call.name) == true }
                        runner
                            .run(ToolRunner.Request(PREFIX_IN_APP + call.callId, tool, call.args, fromOutside = false, allowed))
                            .result
                    }
                emit(ToolEvent.Finished(result))
            }.flowOn(dispatcher)

        override fun cancel(callId: String) = runner.cancel(PREFIX_IN_APP + callId)

        /** For the MCP server's registration. A call runs the tool as registered last, with the options of that moment. */
        internal fun serverGate(startsServer: Boolean) =
            object : ToolGate {
                override val startsServer = startsServer

                override fun guard(tool: RegisteredPhoneTool): suspend (CallToolRequest) -> CallToolResult {
                    onServer[tool.name] = tool
                    return { request -> callFromOutside(onServer[tool.name] ?: tool, request.arguments ?: JsonObject(emptyMap())) }
                }
            }

        private suspend fun callFromOutside(
            tool: RegisteredPhoneTool,
            arguments: JsonObject,
        ): CallToolResult {
            val key = (arguments[IDEMPOTENCY_KEY_ARGUMENT] as? JsonPrimitive)?.contentOrNull
            return runner
                .run(
                    ToolRunner.Request(
                        id = key?.let { "$PREFIX_OUTSIDE${tool.name}:$it" },
                        tool = tool,
                        arguments = arguments,
                        fromOutside = true,
                        allowed = { stillAllowed(tool.name) },
                        answerWithinMs = OUTSIDE_ANSWER_MS,
                        context = currentCoroutineContext(),
                    ),
                ).forClient()
        }

        /**
         * Keeps [server]'s tools in step with the permissions until cancelled. [registered] are the ones it was
         * started with, and [register] puts all allowed ones on a server. Clients see the change when they list again.
         */
        internal suspend fun follow(
            server: Server,
            registered: ToolPermissionsConfig,
            register: (Server, ToolPermissionsConfig) -> Unit,
        ) {
            var last = registered
            allowed.filterNotNull().collect { now ->
                if (now != last) {
                    server.replaceTools(emptyServer().also { register(it, now) }.tools)
                    last = now
                }
            }
        }

        /** Looks at the permissions again, so a call never relies on a list that is a moment old. */
        private fun stillAllowed(tool: String): Boolean {
            val stored = config.value?.toolPermissionsConfig ?: return true
            val now = allowedTools(context, stored)
            allowed.value = now
            return now.isToolEnabled(tool)
        }

        private fun registerInApp(
            allowed: ToolPermissionsConfig,
            config: ServerConfig,
            serverRuns: Boolean,
        ): Map<String, RegisteredPhoneTool> {
            val tools = LinkedHashMap<String, RegisteredPhoneTool>()
            registration.gate =
                object : ToolGate {
                    override val startsServer = false

                    override fun guard(tool: RegisteredPhoneTool): suspend (CallToolRequest) -> CallToolResult {
                        val logged = loggedToolHandler(serverLog, tool.name, handler = tool.handler)
                        tools[tool.name] = RegisteredPhoneTool(tool.name, tool.description, tool.schema, logged)
                        return logged
                    }
                }
            registration.registerAll(emptyServer(), toolNamePrefix = "", allowed, config) {
                McpServerService.instance?.currentBaseUrl?.invoke()
                    ?: fallbackBaseUrl(config, NetworkUtils.getDeviceIpAddress(context))
            }
            if (!serverRuns) tools -= NEEDS_SERVER
            return tools
        }

        /** [McpToolRegistration] writes into a server. This one is never connected to anything. */
        private fun emptyServer() =
            Server(
                Implementation(name = "radio", version = "1"),
                ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
            )

        private fun RegisteredPhoneTool.forModel() = Tool(name, description, schema.withoutFilledIn(), groupOf(name))

        private fun ToolSchema.withoutFilledIn(): JsonObject {
            val whole = McpJson.encodeToJsonElement(this).jsonObject
            val rest = JsonObject(properties.orEmpty() - FILLED_IN)
            val needed = JsonArray((required.orEmpty() - FILLED_IN).map(::JsonPrimitive))
            return JsonObject(whole + mapOf("properties" to rest, "required" to needed))
        }
    }

/** Touches only the tools that differ, so the others stay callable throughout. The SDK throws on a name it already has. */
internal fun Server.replaceTools(fresh: Map<String, RegisteredTool>) {
    val stale = tools.filter { (name, old) -> old.tool != fresh[name]?.tool }.keys
    removeTools(stale.toList())
    addTools((fresh - tools.keys).values.toList())
}
