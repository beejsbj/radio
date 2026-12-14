package dev.burooj.cockpitradio.voice

import java.util.concurrent.ConcurrentHashMap

/**
 * The voices an engine can speak right now ([available], from [VoiceAssets.availableVoices]), and the
 * one to use for what a bot asked for.
 *
 * The speech SDK throws for a voice it doesn't have, which would fail the reply and leave it silent.
 * A voice that isn't there (the backend named one the app doesn't know, or its file never
 * downloaded) is spoken in the engine's own default voice instead, the empty id, and [warn] says so
 * once for each such voice.
 */
class VoiceChoice(private val available: Set<String>, private val warn: (String) -> Unit = {}) {
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun resolve(voice: String): String {
        if (voice.isEmpty() || voice in available) return voice
        if (warned.add(voice)) warn("voice '$voice' isn't available here; speaking in the engine's default voice")
        return ""
    }
}

/**
 * The voice id to synthesise [voice] with, before and after the engine's voices are known
 * ([this] is null until the models are loaded): never one the engine might not have.
 */
internal fun VoiceChoice?.speakIn(voice: String): String = this?.resolve(voice) ?: ""
