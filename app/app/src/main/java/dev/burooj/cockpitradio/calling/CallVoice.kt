package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** How long a call waits for the bot list before it speaks in the engine's default voice. */
internal const val VOICE_LOOKUP_TIMEOUT_MS = 3_000L

/**
 * The voice [engine] speaks [botId] in, from the backend's bot list (spec story 35): the engine's own
 * voice id, or "" for the engine's default voice. "" is also the answer when the backend can't be
 * read in time, doesn't list the bot, names no voice for this engine (an older bot list has no voice field
 * at all), or names one for an engine Radio doesn't have. A bot is then spoken in the default voice
 * rather than not at all.
 */
internal suspend fun lookupVoice(backend: Backend, botId: String, engine: VoiceEngine): String =
    try {
        withTimeoutOrNull(VOICE_LOOKUP_TIMEOUT_MS) {
            backend.listBots().firstOrNull { it.id == botId }?.let(engine::voiceFor)
        }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ""
    }
