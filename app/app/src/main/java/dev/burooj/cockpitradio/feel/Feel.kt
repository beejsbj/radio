package dev.burooj.cockpitradio.feel

import android.content.Context
import android.content.SharedPreferences
import dev.burooj.cockpitradio.call.Admission
import dev.burooj.cockpitradio.call.BargeInStyle
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.call.WithoutJudge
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
    val admission: Admission = Admission.Isolated,
    val withoutJudge: WithoutJudge = WithoutJudge.Open,
) {
    /** What the call engine runs with. */
    fun callSettings(): CallSettings = CallSettings(
        handsFree = handsFree, endOfTurn = endOfTurn, pauseMs = pauseMs, bargeIn = bargeIn,
        // Preserve the saved pair. The engine knows whether Auto actually started in Direct.
        admission = admission, withoutJudge = withoutJudge,
    )

    // Fast can dispatch the very first line before Radio learns that the judge is off.
    // A conflicting stored pair must keep the name requirement, even across an upgrade.
    internal fun compatibleAdmission(): FeelSettings =
        if (admission == Admission.Fast && withoutJudge != WithoutJudge.Open) copy(admission = Admission.Isolated) else this
}

/**
 * The mode switch (T-225; spec story 33). [Auto]: live while the backend can mint a live credential, direct
 * otherwise. [Live]: live, and a cue says so when it can't be. [Direct]: never live, so never paid.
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
    "admission" to when (call.admission) {
        Admission.Isolated -> "isolated"
        Admission.Fast -> "fast"
    },
    "without_judge" to when (call.withoutJudge) {
        WithoutJudge.Open -> "open"
        WithoutJudge.NameOnly -> "name_only"
        WithoutJudge.NameWhileBusy -> "name_while_busy"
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
        val next = change(_settings.value).compatibleAdmission()
        prefs.edit()
            .putBoolean(HANDS_FREE, next.handsFree)
            .putString(END_OF_TURN, next.endOfTurn.name)
            .putLong(PAUSE_MS, next.pauseMs)
            .putString(VOICE_ENGINE, next.voiceEngine.id)
            .putString(WAKE_LISTENING, next.wakeListening.name)
            .putString(BARGE_IN, next.bargeIn.name)
            .putString(MODE, next.mode.name)
            .putString(ADMISSION, next.admission.name)
            .putString(WITHOUT_JUDGE, next.withoutJudge.name)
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
            admission = Admission.entries.firstOrNull { it.name == prefs.getString(ADMISSION, null) } ?: defaults.admission,
            withoutJudge = WithoutJudge.entries.firstOrNull { it.name == prefs.getString(WITHOUT_JUDGE, null) } ?: defaults.withoutJudge,
        ).compatibleAdmission()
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
        private const val ADMISSION = "admission"
        private const val WITHOUT_JUDGE = "without_judge"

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
    val cost: (FeelSettings, T) -> String? = { _, _ -> null },
    val enabled: (FeelSettings, T) -> Boolean = { _, _ -> true },
    /** Essential risk to read before the buttons, including on a narrow screen at large text. */
    val warning: (FeelSettings) -> String? = { null },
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

    private const val FIRST_WAIT = "With Send without asking or Ask while busy when idle, the first unnamed line can go through " +
        "before Radio knows if the judge is on. This can happen on connection failure, timeout or End while waiting, " +
        "even after fallback. Work can outlive the call."

    val sections: List<FeelSection> = listOf(
        FeelSection(
            "Turns",
            listOf(
                FeelChoice(
                    key = "hands_free",
                    title = "Talking",
                    help = "Hands-free listens for the whole call and sends each turn when you finish. Push-to-talk listens only while Talk is on.",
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
                    help = "Duck and decide turns the reply down as you speak, then cuts it for \"stop\", \"wait\" or \"hold on\" " +
                        "and plays on for anything else. Stop at once turns it down as you speak and cuts it once your words are in, " +
                        "whatever they are, a TV's too. Let it finish plays the reply to the end, as before: saying \"stop\" does nothing.",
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
            "Lines that name no bot",
            listOf(
                FeelChoice(
                    key = "admission",
                    title = "Before sending in Direct",
                    help = "Auto can start in Direct and use Send at once. " +
                        "These choices don’t turn the judge on or off. Enrol your voice first. Without a voice print, anyone’s words can go through.",
                    options = listOf(Admission.Isolated to "Wait for the judge", Admission.Fast to "Send at once"),
                    read = { it.admission },
                    write = { s, v -> s.copy(admission = v) },
                    shown = { it.handsFree && it.mode != ModeChoice.Live },
                    enabled = { s, v -> v == Admission.Isolated || s.withoutJudge == WithoutJudge.Open },
                    warning = {
                        "Send at once can start work. After a 4 s timeout or End, a late rejection won’t stop it. " +
                            "Take-back can’t undo completed actions. " +
                            "Accepted lines can stay in Radio history after take-back."
                    },
                    cost = { _, choice ->
                        when (choice) {
                            Admission.Isolated -> "Adds a pause to check who you meant. $FIRST_WAIT"
                            Admission.Fast -> "The first unnamed line can start work before the judge replies, even if the judge is off. " +
                                "A rejection in time asks the bot to stop. Requires “Send without asking”."
                        }
                    },
                ),
                FeelChoice(
                    key = "without_judge",
                    title = "In Direct with the judge off",
                    help = "For the strictest check, choose “Wait for the judge” and “Always ask”. " +
                        "In Direct, say “Otto” within 10 seconds to send one held request. If several are waiting, repeat the whole request with the name. " +
                        "Turn on Spoken cues to hear “Who was that for?”",
                    options = listOf(
                        WithoutJudge.Open to "Send without asking",
                        WithoutJudge.NameWhileBusy to "Ask while busy",
                        WithoutJudge.NameOnly to "Always ask",
                    ),
                    read = { it.withoutJudge },
                    write = { s, v -> s.copy(withoutJudge = v) },
                    shown = { it.handsFree && it.mode != ModeChoice.Live },
                    enabled = { s, v -> v == WithoutJudge.Open || s.admission == Admission.Isolated },
                    cost = { _, choice ->
                        when (choice) {
                            WithoutJudge.Open -> "No pause for a name. Asides can reach the bot."
                            WithoutJudge.NameWhileBusy -> "Needs a name while the bot works or speaks. Asides can get through when idle."
                            WithoutJudge.NameOnly -> "Name the bot every time or the held words expire."
                        }
                    },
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
                        "With a headset or the car connected, Radio listens while the phone is locked, and anyone near the microphone can start a call by saying \"Hey Otto\". A call started on a locked phone never answers an approval or a question: those still need the phone. Nor does any call while the phone is locked or its screen has gone dark, except that a spoken no still turns an approval down: unlock it to approve or answer by voice. " +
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
                    help = "Direct uses the bot’s own voice for free. Live uses prepaid credit to talk with Hermes, who can’t hand work to a bot yet. " +
                        "Auto tries Live first. With a voice print, Live waits up to 4 s for the judge. " +
                        "With the judge off, Live can send unnamed lines without asking. " +
                        "Even with Always ask saved for Direct, the first unnamed line can reach Live on timeout or connection failure. " +
                        "Unanswered Live turns can go to the bot on fallback. Direct then waits for the judge and keeps your judge-off choice, " +
                        "even if Live is refused.",
                    options = listOf(ModeChoice.Auto to "Auto", ModeChoice.Live to "Live", ModeChoice.Direct to "Direct"),
                    // In Live the Direct controls are hidden, but a refusal can still switch modes.
                    warning = { s ->
                        FIRST_WAIT.takeIf { s.handsFree && s.mode == ModeChoice.Live && s.withoutJudge != WithoutJudge.NameOnly }
                    },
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
