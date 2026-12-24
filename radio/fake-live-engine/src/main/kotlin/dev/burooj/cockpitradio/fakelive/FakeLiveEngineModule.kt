package dev.burooj.cockpitradio.fakelive

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.DataCollector
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.Worker
import dev.burooj.cockpitradio.contract.fakes.FakeCollector
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import dev.burooj.cockpitradio.contract.fakes.FakeSession
import dev.burooj.cockpitradio.contract.fakes.FakeWorker
import dev.burooj.cockpitradio.contract.result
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

/** Registers an engine that streams sound both ways, a worker and a data collector. */
@Module
@InstallIn(SingletonComponent::class)
object FakeLiveEngineModule {
    @Provides
    @Singleton
    @IntoSet
    fun engine(): Engine =
        FakeEngine(id = "fake-live", label = "Fake live", audio = AudioUse.STREAMS, costsMoney = true) { input ->
            when (input) {
                // Silence of the same length: the microphone's own sound would howl on a real speaker.
                is Input.Audio ->
                    emit(
                        EngineEvent.ReplyAudio(
                            "silence",
                            AudioFrame(ShortArray(input.frame.samples.size), input.frame.sampleRate),
                        ),
                    )

                is Input.Words ->
                    if (input.final && input.text.isNotBlank()) {
                        val lower = input.text.trim().lowercase()
                        when {
                            "open the clock" in lower || lower == "open clock" -> openClock()
                            "battery" in lower -> {
                                val result = callUniqueTool("get_battery")
                                val msg =
                                    when (result) {
                                        is ToolResult.Done -> "Live battery: ${result.text}"
                                        is ToolResult.Failed -> "Could not read battery: ${result.failure.message}"
                                        ToolResult.Declined -> "Declined."
                                        is ToolResult.Cancelled -> "Cancelled."
                                    }
                                reply(msg, aloud = false)
                            }
                            else -> reply("You said: ${input.text}", aloud = false)
                        }
                    }

                is Input.SpeechStarted -> Unit
            }
        }

    @Provides
    @Singleton
    @IntoSet
    fun worker(): Worker = FakeWorker()

    @Provides
    @Singleton
    @IntoSet
    fun collector(): DataCollector = FakeCollector()
}

private suspend fun FakeSession.openClock() {
    val packageId = findClockPackage()
    val result = callUniqueTool("open_app", buildJsonObject { put("package_id", packageId) })
    val msg =
        when (result) {
            is ToolResult.Done -> "Live opened the clock ($packageId)."
            is ToolResult.Failed -> "Couldn't open the clock: ${result.failure.message}"
            ToolResult.Declined -> "Opening the clock was declined."
            is ToolResult.Cancelled -> "Opening the clock was cancelled."
        }
    reply(msg, aloud = false)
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
    val call = ToolCall("fake-live-${UUID.randomUUID()}", name, args)
    emit(EngineEvent.ToolStarted(call, jobId = null))
    return start.tools.result(call).also { emit(EngineEvent.ToolFinished(call.callId, it)) }
}
