package dev.burooj.cockpitradio.settings

import android.content.Context
import android.content.SharedPreferences
import dev.burooj.cockpitradio.cues.CueCatalog
import dev.burooj.cockpitradio.cues.CuePermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The app's settings store (T-219 starts it; T-214's Feel page grows it). Plain preferences on the
 * phone, held as flows so the Feel page and a running call see the same value at once. One
 * instance per process: use [of].
 *
 * @property cuesEnabled the cues switch: whether Hermes's short spoken cues play in a call. Off until Burooj
 *   turns it on (they are experimental and may talk over him on speaker).
 * @property cueVoice the speech-engine voice id the cues are rendered in; empty is the engine's
 *   default voice. This is the one place the cue voice is chosen, so T-212's pick for Hermes
 *   becomes this value (see [DEFAULT_CUE_VOICE]).
 */
class RadioSettings internal constructor(private val prefs: SharedPreferences) {
    init {
        // One-time reset: until now a cue voice could only have been set by a debug proof (there is
        // no voice picker yet), and one such voice was left on Burooj's phone. Clear it once; a
        // voice chosen from here on is kept.
        if (!prefs.getBoolean(KEY_VOICE_RESET, false)) {
            prefs.edit().remove(KEY_CUE_VOICE).putBoolean(KEY_VOICE_RESET, true).apply()
        }
        // One-time reset: cues became opt-in (off by default). A phone that stored the switch as on before
        // that (the cue-latency proof leaves it on) gets it off once; a switch-on after this is kept.
        if (!prefs.getBoolean(KEY_CUES_RESET, false)) {
            prefs.edit().remove(KEY_CUES).putBoolean(KEY_CUES_RESET, true).apply()
        }
    }

    private val _cuesEnabled = MutableStateFlow(prefs.getBoolean(KEY_CUES, false))
    val cuesEnabled: StateFlow<Boolean> = _cuesEnabled.asStateFlow()

    private val _cueVoice = MutableStateFlow(prefs.getString(KEY_CUE_VOICE, DEFAULT_CUE_VOICE) ?: DEFAULT_CUE_VOICE)
    val cueVoice: StateFlow<String> = _cueVoice.asStateFlow()

    private val _bots = MutableStateFlow(readBots())

    /** The bots last seen on the backend's list, so their switching cues can be rendered without the network. */
    val bots: StateFlow<List<CueCatalog.Named>> = _bots.asStateFlow()

    // The call queue can observe a mute late or miss a quick off/on altogether. A queued
    // cue keeps the permit from its own enabled interval, never the next one.
    private val playback = MutableStateFlow(CuePermit())
    @Synchronized internal fun cuePermit() = playback.value.takeIf { cuesEnabled.value }
    // Read the pair under the setter's lock. A fast off/on can skip false in the
    // Boolean flow, but a new permit still tells the call about the intervening mute.
    internal val cueChanges = combine(cuesEnabled, playback) { _, _ -> cuePermit() }.distinctUntilChanged()

    @Synchronized fun setCuesEnabled(on: Boolean) {
        if (!on && cuesEnabled.value) {
            playback.value.revoke()
            playback.value = CuePermit()
        }
        prefs.edit().putBoolean(KEY_CUES, on).apply()
        _cuesEnabled.value = on
    }

    fun setCueVoice(voice: String) {
        prefs.edit().putString(KEY_CUE_VOICE, voice).apply()
        _cueVoice.value = voice
    }

    fun knownBots(): List<CueCatalog.Named> = _bots.value

    fun rememberBots(bots: List<CueCatalog.Named>) {
        prefs.edit().putStringSet(KEY_BOTS, bots.map { "${it.id}\u0000${it.name}" }.toSet()).apply()
        _bots.value = readBots()
    }

    private fun readBots(): List<CueCatalog.Named> =
        prefs.getStringSet(KEY_BOTS, emptySet()).orEmpty()
            .mapNotNull { entry -> entry.split('\u0000', limit = 2).takeIf { it.size == 2 }?.let { CueCatalog.Named(it[0], it[1]) } }
            .sortedBy { it.id }

    companion object {
        /** The engine's own default voice, until T-212 picks Hermes's. */
        const val DEFAULT_CUE_VOICE = ""
        private const val PREFS = "radio_settings"
        private const val KEY_CUES = "cues_enabled"
        private const val KEY_CUE_VOICE = "cue_voice"
        private const val KEY_VOICE_RESET = "cue_voice_reset_1"
        private const val KEY_CUES_RESET = "cues_default_off_1"
        private const val KEY_BOTS = "known_bots"

        @Volatile private var instance: RadioSettings? = null

        /** A store over [prefs]; [of] is the one the app uses. */
        internal fun create(prefs: SharedPreferences) = RadioSettings(prefs)

        /** A test that made the process's store (a call's runtime does) lets it go, so the next test's context makes its own. */
        internal fun forgetForTest() { instance = null }

        fun of(context: Context): RadioSettings = instance ?: synchronized(this) {
            instance ?: RadioSettings(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).also { instance = it }
        }
    }
}
