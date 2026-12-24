package dev.burooj.cockpitradio.faketext

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import dev.burooj.cockpitradio.contract.fakes.FakeSession
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Singleton

private val KNOWN_CLOCK_PACKAGES =
    listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock", "com.android.deskclock")

/** Registers a fake words engine that runs real phone tools for demo prompts. */
@Module
@InstallIn(SingletonComponent::class)
object FakeTextEngineModule {
    @Provides
    @Singleton
    @IntoSet
    fun engine(): Engine =
        FakeEngine(id = "fake-text", label = "Fake text") { input ->
            if (input is Input.Words && input.final) {
                runDemoText(input.text, aloud = input.spoken)
            }
        }
}

private const val SLOW_MS = 7_000L

/** About a minute aloud, for hearing gaps and talking over it. */
private const val LONG_REPLY =
    "The forecast for the harbour is mostly calm tomorrow, with light wind from the west and a small chance of rain after lunch. " +
        "An umbrella might be useful if you plan to walk home in the evening. " +
        "The ferry runs every twenty minutes until nine, and after that it runs once an hour. " +
        "There is a craft market near the old pier, open from ten until four, with about forty stalls and a small stage for music. " +
        "Parking is free on the upper level, but the lower level fills up early. " +
        "If you would rather stay indoors, the library has a new exhibition of old maps, and the café beside it bakes bread every morning. " +
        "The museum is closed on Mondays, though its garden stays open until sunset. " +
        "Buses leave from the north gate, and the last one back is a little after eleven. " +
        "In the evening there is a concert in the park, and people usually bring blankets and something warm to drink. " +
        "The week after looks colder, so this is a good moment to go."

private suspend fun FakeSession.runDemoText(
    raw: String,
    aloud: Boolean,
) {
    val text = raw.trim()
    if (raw.isBlank()) return
    val lower = text.lowercase()
    when {
        "open the clock" in lower || lower == "open clock" -> openClock(aloud)
        "battery" in lower -> {
            val result = callUniqueTool("get_battery")
            val msg =
                when (result) {
                    is ToolResult.Done -> "Battery: ${result.text}"
                    is ToolResult.Failed -> "Could not read battery: ${result.failure.message}"
                    ToolResult.Declined -> "Declined."
                    is ToolResult.Cancelled -> "Cancelled."
                }
            reply(msg, aloud = aloud)
        }
        "ask me" in lower || "test question" in lower -> {
            val answer = start.questions.ask("Send test note to Alex?", listOf(Option.YES, Option.NO))
            val msg =
                when (answer) {
                    is Answer.Picked -> if (answer.optionId == Option.YES.id) "You picked Yes." else "You picked No."
                    is Answer.Text -> "You answered."
                }
            reply(msg, aloud = aloud)
        }
        "long reply" in lower -> reply(LONG_REPLY, aloud = aloud)
        "slow reply" in lower -> {
            delay(SLOW_MS)
            reply("That took a while.", aloud = aloud)
        }
        else -> reply("You said: $text", aloud = aloud)
    }
}

private suspend fun FakeSession.openClock(aloud: Boolean) {
    val packageId = findClockPackage()
    val result = callUniqueTool("open_app", buildJsonObject { put("package_id", packageId) })
    val msg =
        when (result) {
            is ToolResult.Done -> "Opened the clock ($packageId)."
            is ToolResult.Failed -> "Couldn't open the clock: ${result.failure.message}"
            ToolResult.Declined -> "Opening the clock was declined."
            is ToolResult.Cancelled -> "Opening the clock was cancelled."
        }
    reply(msg, aloud = aloud)
}

private suspend fun FakeSession.findClockPackage(): String {
    val found = callUniqueTool("list_apps", buildJsonObject { put("name_query", "clock") })
    if (found is ToolResult.Done) {
        val packages =
            runCatching {
                Json
                    .parseToJsonElement(found.text.substring(found.text.indexOf('['))) // a warning line comes first
                    .jsonArray
                    .mapNotNull { it.jsonObject["package_id"]?.jsonPrimitive?.contentOrNull }
            }.getOrDefault(emptyList())
        KNOWN_CLOCK_PACKAGES.firstOrNull { it in packages }?.let { return it }
        packages.firstOrNull()?.let { return it }
    }
    return KNOWN_CLOCK_PACKAGES.first()
}

private suspend fun FakeSession.callUniqueTool(
    name: String,
    args: JsonObject = JsonObject(emptyMap()),
): ToolResult {
    // Unique IDs avoid colliding with ToolCatalogue's persistent ActionJournal across sessions/restarts.
    val call = ToolCall("fake-text-${UUID.randomUUID()}", name, args)
    emit(EngineEvent.ToolStarted(call, jobId = null))
    return start.tools.result(call).also { emit(EngineEvent.ToolFinished(call.callId, it)) }
}
