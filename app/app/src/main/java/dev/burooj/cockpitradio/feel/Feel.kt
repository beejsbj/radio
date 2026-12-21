package dev.burooj.cockpitradio.feel

import android.content.Context
import android.content.SharedPreferences
import dev.burooj.cockpitradio.call.BargeInStyle
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Feel settings (spec user story 64; T-214): the arrangements Burooj tries calls with. Each
 * call starts with the ones stored when it starts; changing one applies from the next call.
 *
 * Today: whether a call is [handsFree] or push-to-talk, how a hands-free turn ends ([endOfTurn],
 * with [pauseMs] for the pause slider), the [voiceEngine] replies are spoken with, and when Radio
 * listens for wake phrases ([wakeListening], T-220; it applies at once, not from the next call). Later
 * tickets add theirs (the gate, the mode, cues; barge-in is [bargeIn], T-217): a field here, its key in [FeelStore], its
 * contract name in [feelSettingsForFeedback], and a switch in [FeelPage].
 */
data class FeelSettings(
    val handsFree: Boolean = true,
    val endOfTurn: EndOfTurnMethod = EndOfTurnMethod.TurnModel,
    val pauseMs: Long = CallSettings().pauseMs,
    val voiceEngine: VoiceEngine = VoiceEngine.Default,
    val wakeListening: WakeListening = WakeListening.WithHeadset,
    /** What speaking over a reply does, hands-free (T-217). */
    val bargeIn: BargeInStyle = BargeInStyle.DuckThenJudge,
    /** Live or direct (T-225). Direct until a live credential works and live mode has been tried on the phone. */
    val mode: ModeChoice = ModeChoice.Direct,
) {
    /** What the call engine runs with. */
    fun callSettings(): CallSettings = CallSettings(handsFree = handsFree, endOfTurn = endOfTurn, pauseMs = pauseMs, bargeIn = bargeIn)
}

/**
 * The mode switch (T-225; spec story 33). [Auto]: live while the backend can mint a live credential, direct
 * otherwise. [Live]: live when available, with an optional fallback cue. [Direct]: never live, so never paid.
 */
enum class ModeChoice { Auto, Live, Direct }

/** A call's Feel settings by their contract names, as feedback records carry them (docs/contract/v0.md). */
fun feelSettingsForFeedback(call: CallSettings, engine: VoiceEngine): Map<String, Any?> = linkedMapOf(
    "hands_free" to call.handsFree,
    "end_of_turn" to when (call.endOfTurn) {
        EndOfTurnMethod.TurnModel -> "turn_model"
        EndOfTurnMethod.Pause -> "pause"
    },
    "pause_ms" to call.pauseMs,
    "turn_model_max_pause_ms" to call.turnModelMaxPauseMs,
    "hold_on_max_ms" to call.holdOnMaxMs,
    "voice_engine" to engine.id,
    "barge_in" to when (call.bargeIn) {
        BargeInStyle.DuckThenJudge -> "duck_then_judge"
        BargeInStyle.StopAtOnce -> "stop_at_once"
        BargeInStyle.Off -> "off"
    },
)

/**
 * Where the Feel settings are kept: the app's private preferences, `feel`. One per process
 * ([get]), so the Feel page and a call starting in the service read the same values.
 */
class FeelStore(private val prefs: SharedPreferences) {
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<FeelSettings> = _settings.asStateFlow()

    val current: FeelSettings get() = _settings.value

    fun update(change: (FeelSettings) -> FeelSettings) = synchronized(this) {
        val next = change(_settings.value)
        prefs.edit()
            .putBoolean(HANDS_FREE, next.handsFree)
            .putString(END_OF_TURN, next.endOfTurn.name)
            .putLong(PAUSE_MS, next.pauseMs)
            .putString(VOICE_ENGINE, next.voiceEngine.id)
            .putString(WAKE_LISTENING, next.wakeListening.name)
            .putString(BARGE_IN, next.bargeIn.name)
            .putString(MODE, next.mode.name)
            .apply()
        _settings.value = next
    }

    private fun read(): FeelSettings {
        val defaults = FeelSettings()
        return FeelSettings(
            handsFree = prefs.getBoolean(HANDS_FREE, defaults.handsFree),
            endOfTurn = EndOfTurnMethod.entries.firstOrNull { it.name == prefs.getString(END_OF_TURN, null) } ?: defaults.endOfTurn,
            pauseMs = prefs.getLong(PAUSE_MS, defaults.pauseMs).coerceIn(FeelPage.PAUSE_RANGE_MS),
            voiceEngine = VoiceEngine.fromId(prefs.getString(VOICE_ENGINE, null)) ?: defaults.voiceEngine,
            wakeListening = WakeListening.entries.firstOrNull { it.name == prefs.getString(WAKE_LISTENING, null) } ?: defaults.wakeListening,
            bargeIn = BargeInStyle.entries.firstOrNull { it.name == prefs.getString(BARGE_IN, null) } ?: defaults.bargeIn,
            mode = ModeChoice.entries.firstOrNull { it.name == prefs.getString(MODE, null) } ?: defaults.mode,
        )
    }

    companion object {
        private const val NAME = "feel"
        private const val HANDS_FREE = "hands_free"
        private const val END_OF_TURN = "end_of_turn"
        private const val PAUSE_MS = "pause_ms"
        private const val VOICE_ENGINE = "voice_engine"
        private const val WAKE_LISTENING = "wake_listening"
        private const val BARGE_IN = "barge_in"
        private const val MODE = "mode"

        @Volatile private var instance: FeelStore? = null

        fun get(context: Context): FeelStore = instance ?: synchronized(this) {
            instance ?: FeelStore(context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE))
                .also { instance = it }
        }
    }
}

/** One switch on the Feel page: its [title], a line of [help], and when it is [shown]. */
sealed interface FeelSwitch {
    val key: String
    val title: String
    val help: String
    val shown: (FeelSettings) -> Boolean
}

/** A choice among [options], read from and written to the settings. */
class FeelChoice<T>(
    override val key: String,
    override val title: String,
    override val help: String,
    val options: List<Pair<T, String>>,
    val read: (FeelSettings) -> T,
    val write: (FeelSettings, T) -> FeelSettings,
    override val shown: (FeelSettings) -> Boolean = { true },
) : FeelSwitch

/** A length of time in [rangeMs], in steps of [stepMs]. */
class FeelSlider(
    override val key: String,
    override val title: String,
    override val help: String,
    val rangeMs: LongRange,
    val stepMs: Long,
    val read: (FeelSettings) -> Long,
    val write: (FeelSettings, Long) -> FeelSettings,
    override val shown: (FeelSettings) -> Boolean = { true },
) : FeelSwitch

data class FeelSection(val title: String, val switches: List<FeelSwitch>)

/**
 * What the Feel page shows, section by section. A later ticket adds its switch to a section here
 * (or a new section), and the page draws it: the screen has no switch of its own.
 */
object FeelPage {
    val PAUSE_RANGE_MS = 600L..3_000L

    val sections: List<FeelSection> = listOf(
        FeelSection(
            "Turns",
            listOf(
                FeelChoice(
                    key = "hands_free",
                    title = "Talking",
                    help = "Push-to-talk listens only while Talk is on. Hands-free listens throughout. Without a voice print, " +
                        "asides and other voices can go through. With one in Direct, name the bot or wait up to 4 s per judge check. " +
                        "The judge may receive your words. If asked, say the name within 10 s for one turn. For several, repeat the request with the name.",
                    options = listOf(true to "Hands-free", false to "Push-to-talk"),
                    read = { it.handsFree },
                    write = { s, v -> s.copy(handsFree = v) },
                ),
                FeelChoice(
                    key = "end_of_turn",
                    title = "End of turn",
                    help = "The turn model hears from how you sound whether you've finished. The pause ends a turn after a fixed silence.",
                    options = listOf(EndOfTurnMethod.TurnModel to "Turn model", EndOfTurnMethod.Pause to "Pause"),
                    read = { it.endOfTurn },
                    write = { s, v -> s.copy(endOfTurn = v) },
                    shown = { it.handsFree },
                ),
                FeelSlider(
                    key = "pause_ms",
                    title = "Pause",
                    help = "How long a silence ends the turn.",
                    rangeMs = PAUSE_RANGE_MS,
                    stepMs = 100,
                    read = { it.pauseMs },
                    write = { s, v -> s.copy(pauseMs = v) },
                    shown = { it.handsFree && it.endOfTurn == EndOfTurnMethod.Pause },
                ),
                FeelChoice(
                    key = "barge_in",
                    title = "Talking over a reply",
                    help = "Duck and decide turns the reply down while you speak. Say “stop”, “wait” or “hold on” to cut it. " +
                        "With a voice print, a correction or even an aside can cut it too. A short “mm-hm” usually lets it play on. " +
                        "Stop at once cuts when your words come in. Without a voice print, even a TV can cut in. Let it finish ignores “stop”.",
                    options = listOf(
                        BargeInStyle.DuckThenJudge to "Duck and decide",
                        BargeInStyle.StopAtOnce to "Stop at once",
                        BargeInStyle.Off to "Let it finish",
                    ),
                    read = { it.bargeIn },
                    write = { s, v -> s.copy(bargeIn = v) },
                    shown = { it.handsFree },
                ),
            ),
        ),
        FeelSection(
            "Starting calls",
            listOf(
                FeelChoice(
                    key = "wake_listening",
                    title = "Wake phrases",
                    help = "\"Hey Otto\", \"Hey Radio\" and the other names start a call. Heard on the phone only: no audio leaves it or is kept. " +
                        "With a headset or the car connected, Radio listens while the phone is locked, and anyone near the microphone can start a call by saying \"Hey Otto\". " +
                        "A call started on a locked phone never answers an approval or a question by voice. " +
                        "If the phone locks or the screen goes dark mid-call, you can still say no to an approval. Other card answers need the phone. " +
                        "After the reading, even “stop”, “cancel” or “don’t” can deny it and close the card. " +
                        "If the screen is off or locked as Radio prepares or reads an approval, approve on the phone even after unlocking. " +
                        "If a call starts locked, a spoken “yes” or “no” can still reach the bot as a message. " +
                        "Without a headset, under the default setting, it does not touch the microphone. " +
                        "Always on does the same all day, with Android's microphone indicator on and a cost in battery. Applies at once.",
                    options = listOf(
                        WakeListening.WithHeadset to "With a headset or the car",
                        WakeListening.Always to "Always on",
                        WakeListening.Off to "Off",
                    ),
                    read = { it.wakeListening },
                    write = { s, v -> s.copy(wakeListening = v) },
                ),
            ),
        ),
        FeelSection(
            "Voice",
            listOf(
                FeelChoice(
                    key = "mode",
                    title = "Mode",
                    help = "Live uses prepaid credit. The Live voice never hands off work. The app does. " +
                        "Live can sound certain and be wrong. Listen for two rising notes before Radio reads " +
                        "a verified bot report, even when the bot reports a failure. " +
                        "Direct uses the bot’s voice on your phone for free. Auto uses Live while credit lasts. " +
                        "The automatic switch to Direct can be silent. Then unanswered requests can go " +
                        "to the bot and start work. With a voice print, repeat unplaced requests with the bot’s name. " +
                        "Changes apply next call.",
                    options = listOf(ModeChoice.Auto to "Auto", ModeChoice.Live to "Live", ModeChoice.Direct to "Direct"),
                    read = { it.mode },
                    write = { s, v -> s.copy(mode = v) },
                ),
                FeelChoice(
                    key = "voice_engine",
                    title = "Voice engine",
                    help = "What speaks the bots' replies on the phone. The first call with an engine downloads its models.",
                    options = VoiceEngine.entries.map { it to it.label },
                    read = { it.voiceEngine },
                    write = { s, v -> s.copy(voiceEngine = v) },
                ),
            ),
        ),
    )
}
