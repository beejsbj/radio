package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Availability
import dev.burooj.cockpitradio.contract.Bot
import dev.burooj.cockpitradio.contract.Engine

const val MODE_COMMAND_ID = "command"
const val MODE_LIVE_ID = "live"
const val MODE_DIRECT_ID = "direct"

/** One selectable way of talking in the mode picker. */
data class ModeItem(
    val id: String,
    val label: String,
    val description: String,
    val costsMoney: Boolean,
    val audio: AudioUse?,
    val ready: Boolean,
    val statusText: String?,
    val bots: List<Bot> = emptyList(),
)

private data class BuiltinModeSpec(
    val id: String,
    val label: String,
    val description: String,
    val costsMoney: Boolean,
    val unavailableReason: String,
)

private val BUILTIN_MODES =
    listOf(
        BuiltinModeSpec(
            id = MODE_COMMAND_ID,
            label = "Command",
            description = "Does things quietly",
            costsMoney = false,
            unavailableReason = "Not connected yet",
        ),
        BuiltinModeSpec(
            id = MODE_LIVE_ID,
            label = "Live",
            description = "Natural conversation",
            costsMoney = true,
            unavailableReason = "Not set up yet (needs credit)",
        ),
        BuiltinModeSpec(
            id = MODE_DIRECT_ID,
            label = "Direct",
            description = "One Hermes bot",
            costsMoney = false,
            unavailableReason = "No Hermes bot connected",
        ),
    )

/**
 * Builds the ordered list of modes shown on screen: always Command, Live and Direct first,
 * followed by any other registered engines (such as fake engines in debug builds).
 */
fun buildModeItems(engines: Set<Engine>): List<ModeItem> {
    val byId = engines.associateBy { it.id }
    val builtins =
        BUILTIN_MODES.map { spec ->
            val engine = byId[spec.id]
            if (engine == null) {
                ModeItem(
                    id = spec.id,
                    label = spec.label,
                    description = spec.description,
                    costsMoney = spec.costsMoney,
                    audio = null,
                    ready = false,
                    statusText = spec.unavailableReason,
                )
            } else {
                engine.toModeItem(spec.description)
            }
        }
    val builtinIds = BUILTIN_MODES.mapTo(mutableSetOf()) { it.id }
    val extras =
        engines
            .filter { it.id !in builtinIds }
            .sortedWith(compareBy({ it.costsMoney }, { it.label.lowercase() }, { it.id }))
            .map { engine ->
                val desc =
                    when {
                        engine.costsMoney -> "Streaming voice · costs money"
                        engine.audio == AudioUse.WORDS -> "Words and phone tools"
                        engine.audio == AudioUse.STREAMS -> "Streaming audio"
                        else -> "Direct audio"
                    }
                engine.toModeItem(desc)
            }
    return builtins + extras
}

private fun Engine.toModeItem(description: String): ModeItem =
    when (val state = availability.value) {
        is Availability.Ready ->
            ModeItem(
                id = id,
                label = label,
                description = description,
                costsMoney = costsMoney,
                audio = audio,
                ready = true,
                statusText = state.using,
                bots = bots.value,
            )

        is Availability.Unavailable ->
            ModeItem(
                id = id,
                label = label,
                description = description,
                costsMoney = costsMoney,
                audio = audio,
                ready = false,
                statusText = state.why,
                bots = bots.value,
            )
    }
