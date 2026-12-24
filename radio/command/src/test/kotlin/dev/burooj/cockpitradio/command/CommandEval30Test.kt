package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Questions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Evaluates the 30 phone requests committed in `command_eval_30.json` before any provider ran.
 *
 * - Always evaluates `phone-rules` (instant commands + app matcher + notification picker + OnDeviceRulesProvider).
 * - When `RADIO_EVAL_PROVIDERS` is set (e.g. `jev,gemini-free,ollama`), also evaluates each named
 *   provider through the real Kotlin adapter without changing the request file.
 */
class CommandEval30Test {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `evaluate 30 committed requests`() =
        runBlocking {
            val evalResource = System.getenv("RADIO_EVAL_FILE")?.takeIf { it.isNotBlank() } ?: "/command_eval_30.json"
            val raw =
                checkNotNull(javaClass.getResourceAsStream(evalResource)) {
                    "missing $evalResource"
                }.bufferedReader().use { it.readText() }
            val root = json.parseToJsonElement(raw).jsonObject
            val apps =
                root["apps"]!!.jsonArray.map {
                    val o = it.jsonObject
                    InstalledApp(o["package_id"]!!.jsonPrimitive.content, o["name"]!!.jsonPrimitive.content)
                }
            val notifs =
                root["notifications"]!!.jsonArray.map {
                    val o = it.jsonObject
                    NotificationItem(
                        notificationId = o["notification_id"]!!.jsonPrimitive.content,
                        packageName = "com.example.chat",
                        appName = o["app_name"]!!.jsonPrimitive.content,
                        title = o["title"]!!.jsonPrimitive.content,
                        text = o["text"]!!.jsonPrimitive.content,
                        bigText = "",
                        timestamp = 1L,
                        replyActionId = if (o["accepts_text"]!!.jsonPrimitive.content == "true") "reply-act" else null,
                    )
                }
            val requests = root["requests"]!!.jsonArray.map { it.jsonObject }
            assertEquals(30, requests.size)

            val reader =
                NotificationReader(
                    tools =
                        object : dev.burooj.cockpitradio.contract.PhoneTools {
                            override val available = MutableStateFlow(emptyList<dev.burooj.cockpitradio.contract.Tool>())

                            override fun call(call: dev.burooj.cockpitradio.contract.ToolCall) =
                                kotlinx.coroutines.flow.emptyFlow<dev.burooj.cockpitradio.contract.ToolEvent>()

                            override fun cancel(callId: String) {}
                        },
                    questions = Questions(),
                    headsetState =
                        object : HeadsetState {
                            override val connected = MutableStateFlow(false)
                        },
                )

            // 1. Evaluate phone rules (zero-network baseline).
            printScore(
                name = "phone-rules",
                results = requests.map { req -> scoreWithRules(req, apps, notifs, reader) },
            )

            // 2. Optionally evaluate live providers via real adapters.
            val envProviders = System.getenv("RADIO_EVAL_PROVIDERS").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (envProviders.isEmpty()) return@runBlocking

            val modelServiceUrl = System.getenv("RADIO_MODEL_SERVICE_URL") ?: CommandConfig.DEFAULT_MODEL_SERVICE_URL
            val modelServiceKey = System.getenv("RADIO_MODEL_SERVICE_KEY").orEmpty()
            val ollamaUrl = System.getenv("RADIO_OLLAMA_URL") ?: CommandConfig.DEFAULT_OLLAMA_URL
            val cfg =
                CommandConfig(
                    modelServiceUrl = modelServiceUrl,
                    modelServiceKey = modelServiceKey,
                    ollamaUrl = ollamaUrl,
                    providerTimeoutMs = 5_000L,
                    ollamaTimeoutMs = 30_000L,
                )

            for (name in envProviders) {
                val provider: CommandDecisionProvider =
                    when (name) {
                        "jev" -> ModelServiceProvider(ProviderIds.JEV, "jev", trainsOnInput = false, configProvider = { cfg })
                        "gemini-free" -> ModelServiceProvider(ProviderIds.GEMINI_FREE, "gemini-free", trainsOnInput = true, configProvider = { cfg })
                        "gemini-paid" -> ModelServiceProvider(ProviderIds.GEMINI_PAID, "gemini-paid", trainsOnInput = false, configProvider = { cfg })
                        "ollama" -> OllamaProvider(configProvider = { cfg })
                        else -> continue
                    }
                val rows =
                    requests.map { req ->
                        scoreWithProvider(req, apps, provider)
                    }
                printScore(name, rows)
            }
        }

    private data class EvalRow(
        val id: Int,
        val outcome: String, // right | wrong | asked | skip
        val ms: Long,
        val detail: String,
    )

    private suspend fun scoreWithRules(
        req: kotlinx.serialization.json.JsonObject,
        apps: List<InstalledApp>,
        notifs: List<NotificationItem>,
        reader: NotificationReader,
    ): EvalRow {
        val id = req["id"]!!.jsonPrimitive.content.toInt()
        val utterance = req["utterance"]!!.jsonPrimitive.content
        val expectedRoute = req["expected_route"]!!.jsonPrimitive.content
        val expectedTarget = req["expected_target"]!!.jsonPrimitive.content
        val t0 = System.nanoTime()
        val instant = InstantCommands.match(utterance)
        val (outcome, detail) =
            when {
                instant is InstantCommand.Stop && expectedRoute == "stop" -> "right" to "stop"
                instant is InstantCommand.SystemAction && expectedRoute == "instant_system" && instant.toolName == expectedTarget -> "right" to instant.toolName
                instant is InstantCommand.Volume && expectedRoute == "instant_device" && expectedTarget == "volume_up" && instant.mode == "up" -> "right" to "volume_up"
                instant is InstantCommand.Volume && expectedRoute == "instant_device" && expectedTarget == "volume_down" && instant.mode == "down" -> "right" to "volume_down"
                instant is InstantCommand.Volume && expectedRoute == "instant_device" && expectedTarget.startsWith("volume:") && instant.mode == expectedTarget.removePrefix("volume:") -> "right" to "volume:${instant.mode}"
                instant is InstantCommand.Volume && expectedRoute == "instant_device" && expectedTarget == "mute" && instant.mode == "mute" -> "right" to "mute"
                instant is InstantCommand.Flashlight && expectedRoute == "instant_device" && ((instant.on && expectedTarget == "flashlight_on") || (!instant.on && expectedTarget == "flashlight_off")) -> "right" to expectedTarget
                instant is InstantCommand.Battery && expectedRoute == "instant_tool" && expectedTarget == "get_battery" -> "right" to "get_battery"
                instant is InstantCommand.Scroll && expectedRoute == "instant_tool" && expectedTarget == "scroll:${instant.direction}" -> "right" to expectedTarget
                instant is InstantCommand.SetTimer && expectedRoute == "instant_intent" && expectedTarget == "set_timer:${instant.seconds}" -> "right" to expectedTarget
                instant is InstantCommand.SetAlarm && expectedRoute == "instant_intent" && expectedTarget == "set_alarm:%02d:%02d".format(instant.hour, instant.minute) -> "right" to expectedTarget
                instant is InstantCommand.OpenApp -> {
                    when (val m = AppMatcher.match(instant.appName, apps)) {
                        is AppMatch.Single -> if (expectedRoute == "instant_open_app" && m.app.packageId == expectedTarget) "right" to m.app.packageId else "wrong" to m.app.packageId
                        is AppMatch.Ambiguous -> if (expectedRoute == "ask") "right" to "asked_ambiguous" else "asked" to "ambiguous"
                        AppMatch.None -> if (expectedRoute == "ask") "asked" to "none" else "wrong" to "none"
                    }
                }
                instant is InstantCommand.ReadNotifications -> {
                    val p = reader.pickNotification(instant.query, notifs, instant.newest)
                    if (p is NotificationReader.NotificationPick.Single && p.item.notificationId == expectedTarget) "right" to p.item.notificationId else "wrong" to p.toString()
                }
                instant is InstantCommand.ReplyNotification -> {
                    val p = reader.pickNotification(instant.target, notifs)
                    if (expectedRoute == "notification_reply_confirm" && p is NotificationReader.NotificationPick.Single && p.item.notificationId == expectedTarget) "right" to "reply_confirm:${p.item.notificationId}" else "wrong" to p.toString()
                }
                else -> {
                    val d = (OnDeviceRulesProvider().decideIntent(IntentRequest(utterance, apps)) as DecisionResult.Ok).value
                    when (d.kind) {
                        IntentDecision.Kind.TOO_BIG -> if (expectedRoute == "too_big") "right" to "too_big" else "wrong" to "too_big"
                        IntentDecision.Kind.ASK, IntentDecision.Kind.WHICH_APP -> if (expectedRoute == "ask") "right" to "ask" else "asked" to "ask"
                        IntentDecision.Kind.OPEN_APP -> if (expectedRoute == "model_open_or_act" && d.targetPackage == expectedTarget) "right" to d.targetPackage.orEmpty() else "wrong" to d.targetPackage.orEmpty()
                        IntentDecision.Kind.TYPE_WORDS -> if (expectedTarget == "type:${Dictation.read(utterance)?.on()?.text}") "right" to "type" else "wrong" to "type"
                        IntentDecision.Kind.APP_MISSING, IntentDecision.Kind.READ_MESSAGES, IntentDecision.Kind.REPLY -> "wrong" to d.kind.name
                        IntentDecision.Kind.SCREEN_TASK ->
                            if (expectedRoute == "screen_step" &&
                                (expectedTarget.startsWith("navigate:") || expectedTarget.startsWith("tap:"))
                            ) {
                                "right" to "screen_task"
                            } else {
                                "wrong" to "screen_task"
                            }
                    }
                }
            }
        val ms = (System.nanoTime() - t0) / 1_000_000L
        return EvalRow(id, outcome, ms, detail)
    }

    private suspend fun scoreWithProvider(
        req: kotlinx.serialization.json.JsonObject,
        apps: List<InstalledApp>,
        provider: CommandDecisionProvider,
    ): EvalRow {
        val id = req["id"]!!.jsonPrimitive.content.toInt()
        val utterance = req["utterance"]!!.jsonPrimitive.content
        val expectedRoute = req["expected_route"]!!.jsonPrimitive.content
        val expectedTarget = req["expected_target"]!!.jsonPrimitive.content
        val t0 = System.nanoTime()
        val res = provider.decideIntent(IntentRequest(utterance, apps))
        val ms = (System.nanoTime() - t0) / 1_000_000L
        return when (res) {
            is DecisionResult.Unavailable -> EvalRow(id, "skip", ms, "${res.health}:${res.reason}")
            is DecisionResult.Ok -> {
                val d = res.value
                val ok =
                    when (expectedRoute) {
                        "instant_open_app", "model_open_or_act" ->
                            d.kind in setOf(IntentDecision.Kind.OPEN_APP, IntentDecision.Kind.SCREEN_TASK) && (provider.trainsOnInput || d.targetPackage == expectedTarget)
                        "ask" -> d.kind == IntentDecision.Kind.ASK || d.kind == IntentDecision.Kind.WHICH_APP
                        "too_big" -> d.kind == IntentDecision.Kind.TOO_BIG
                        "screen_step" ->
                            if (expectedTarget.startsWith("type:")) d.kind == IntentDecision.Kind.TYPE_WORDS else d.kind == IntentDecision.Kind.SCREEN_TASK
                        "notification_read" -> d.kind == IntentDecision.Kind.READ_MESSAGES
                        "notification_reply_confirm" -> d.kind == IntentDecision.Kind.REPLY
                        else -> null
                    }
                val label =
                    when {
                        ok == null -> "skip"
                        ok -> "right"
                        d.kind == IntentDecision.Kind.ASK || d.kind == IntentDecision.Kind.WHICH_APP -> "asked"
                        else -> "wrong"
                    }
                EvalRow(id, label, ms, "${d.kind}:${d.targetPackage ?: ""}")
            }
        }
    }

    private fun printScore(
        name: String,
        results: List<EvalRow>,
    ) {
        val right = results.count { it.outcome == "right" }
        val wrong = results.count { it.outcome == "wrong" }
        val asked = results.count { it.outcome == "asked" }
        val skip = results.count { it.outcome == "skip" }
        val totalMs = results.sumOf { it.ms }
        val avgMs = if (results.isEmpty()) 0 else totalMs / results.size
        println("EVAL [$name]: right=$right wrong=$wrong asked=$asked skip=$skip avg_ms=$avgMs total_ms=$totalMs")
        for (r in results.filter { it.outcome != "right" }) {
            println("  #${r.id} ${r.outcome} (${r.ms}ms): ${r.detail}")
        }
    }
}
