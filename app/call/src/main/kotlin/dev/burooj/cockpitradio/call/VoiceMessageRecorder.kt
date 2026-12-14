package dev.burooj.cockpitradio.call

/** What the voice-message control is doing. */
enum class RecorderPhase {
    /** The microphone is off. */
    Idle,

    /** The microphone is on, listening only for "Hey <bot>, message:" (the conversation is open and the spoken trigger is on). */
    Armed,

    /** Recording a message. */
    Recording,

    /** Asked to stop, and waiting for the last stretch of speech to be recognised. */
    Finishing,
}

/** What the screen shows: where the recorder is, and the words so far. */
data class RecorderStatus(val phase: RecorderPhase = RecorderPhase.Idle, val text: String = "")

/** Everything the recorder takes in. [at] is milliseconds on the runtime's own clock; the recorder never reads one. */
sealed interface VoiceMessageEvent {
    val at: Long

    /** A conversation with [bot] came on screen. [spokenTrigger] says whether to listen for "Hey <bot>, message:". */
    data class Opened(override val at: Long, val bot: CallBot, val spokenTrigger: Boolean) : VoiceMessageEvent

    /** The conversation left the screen (or the app went to the background). */
    data class Closed(override val at: Long) : VoiceMessageEvent

    data class SpokenTriggerChanged(override val at: Long, val enabled: Boolean) : VoiceMessageEvent

    /** The control went down: it starts a recording, or (during a tap-started one) stops it. */
    data class ControlPressed(override val at: Long) : VoiceMessageEvent

    /** The control came up: after a hold it ends the recording; after a tap it changes nothing. */
    data class ControlReleased(override val at: Long) : VoiceMessageEvent

    data class CancelRequested(override val at: Long) : VoiceMessageEvent

    /** The recogniser heard speech begin. The stretch ends with a [SpeechSegment], blank or not. */
    data class SpeechStarted(override val at: Long) : VoiceMessageEvent

    data class SpeechSegment(override val at: Long, val startedAt: Long, val endedAt: Long, val transcript: String) : VoiceMessageEvent

    /** The keyword spotter heard a command phrase. Only [Keyword.SendNow] means anything here. */
    data class KeywordHit(override val at: Long, val keyword: Keyword) : VoiceMessageEvent

    /** The microphone went away under the recording (a phone call, another app, a dead input). */
    data class MicStopped(override val at: Long) : VoiceMessageEvent

    data class Tick(override val at: Long) : VoiceMessageEvent
}

sealed interface VoiceMessageAction {
    data object OpenMic : VoiceMessageAction
    data object CloseMic : VoiceMessageAction

    /** Send [text], the transcript, to [bot] as a voice message. */
    data class Send(val bot: CallBot, val text: String) : VoiceMessageAction

    /** The recording ended some way other than Burooj sending it: put his [text] in [bot]'s composer, so it is not lost and not sent unasked. */
    data class KeepAsDraft(val bot: CallBot, val text: String) : VoiceMessageAction

    data class ScheduleTick(val at: Long) : VoiceMessageAction
}

/**
 * Recording a voice message (T-224): the rules, with no audio and no clock, so a timeline test can
 * play them. The runtime feeds it what the screen and the speech front report and does what it asks.
 *
 * Three ways to start: tap (taps again to stop), hold (lets go to stop), and the spoken phrase
 * "Hey <bot>, message:" while the conversation is open. A recording ends in a send on "send now"
 * (spoken, or from the spotter), on the control's stop, or on letting go. A stop waits for the
 * stretch of speech still being recognised, so the last words are not lost, but never longer than
 * [FINISH_WAIT_MS].
 *
 * A recording that ends any other way (the conversation left the screen, the microphone was taken, nobody spoke for
 * [IDLE_MS]) is never sent: its words go back to Burooj as a draft. Speech that is not a recording is
 * dropped as it arrives; only the words of a message he started are held, and only until it is sent.
 */
class VoiceMessageRecorder {
    private var bot: CallBot? = null
    private var spokenTrigger = false
    private var phase = RecorderPhase.Idle
    private val parts = mutableListOf<String>()
    private var openStretch = false
    private var pressedAt: Long? = null
    private var lastActivityAt = 0L
    private var finishDeadline = 0L

    val status: RecorderStatus get() = RecorderStatus(phase, text())

    fun handle(event: VoiceMessageEvent): List<VoiceMessageAction> {
        val out = mutableListOf<VoiceMessageAction>()
        when (event) {
            is VoiceMessageEvent.Opened -> {
                if (phase != RecorderPhase.Idle) discard(out, closeMic = true)
                bot = event.bot
                spokenTrigger = event.spokenTrigger
                if (spokenTrigger) arm(out)
            }
            is VoiceMessageEvent.Closed -> {
                abandon(out)
                bot = null
            }
            is VoiceMessageEvent.SpokenTriggerChanged -> {
                spokenTrigger = event.enabled
                if (bot != null) when {
                    event.enabled && phase == RecorderPhase.Idle -> arm(out)
                    !event.enabled && phase == RecorderPhase.Armed -> { phase = RecorderPhase.Idle; out += VoiceMessageAction.CloseMic }
                }
            }
            is VoiceMessageEvent.ControlPressed -> pressed(event, out)
            is VoiceMessageEvent.ControlReleased -> released(event, out)
            is VoiceMessageEvent.CancelRequested ->
                if (phase == RecorderPhase.Recording || phase == RecorderPhase.Finishing) discard(out, closeMic = !spokenTrigger)
            is VoiceMessageEvent.SpeechStarted -> if (recording()) {
                openStretch = true
                lastActivityAt = event.at
            }
            is VoiceMessageEvent.SpeechSegment -> segment(event, out)
            is VoiceMessageEvent.KeywordHit ->
                if (event.keyword == Keyword.SendNow && phase == RecorderPhase.Recording) finish(event.at, out)
            is VoiceMessageEvent.MicStopped -> abandon(out)
            is VoiceMessageEvent.Tick -> tick(event, out)
        }
        return out
    }

    private fun recording() = phase == RecorderPhase.Recording || phase == RecorderPhase.Finishing

    private fun text(): String = parts.joinToString(" ").trim()

    private fun arm(out: MutableList<VoiceMessageAction>) {
        phase = RecorderPhase.Armed
        out += VoiceMessageAction.OpenMic
    }

    private fun startRecording(at: Long, pressed: Boolean, out: MutableList<VoiceMessageAction>) {
        if (phase == RecorderPhase.Idle) out += VoiceMessageAction.OpenMic
        phase = RecorderPhase.Recording
        parts.clear()
        openStretch = false
        pressedAt = if (pressed) at else null
        lastActivityAt = at
        out += VoiceMessageAction.ScheduleTick(at + IDLE_MS)
    }

    private fun pressed(event: VoiceMessageEvent.ControlPressed, out: MutableList<VoiceMessageAction>) {
        when (phase) {
            RecorderPhase.Idle, RecorderPhase.Armed -> if (bot != null) startRecording(event.at, pressed = true, out)
            // A tap after a tap: stop. (The press that began the recording is still down: not a stop.)
            RecorderPhase.Recording -> if (pressedAt == null) finish(event.at, out)
            RecorderPhase.Finishing -> Unit
        }
    }

    private fun released(event: VoiceMessageEvent.ControlReleased, out: MutableList<VoiceMessageAction>) {
        val down = pressedAt ?: return
        if (phase != RecorderPhase.Recording) return
        pressedAt = null
        // Held long enough to be "hold to talk": letting go sends. A shorter press was a tap, which keeps recording.
        if (event.at - down >= HOLD_MS) finish(event.at, out)
    }

    private fun segment(event: VoiceMessageEvent.SpeechSegment, out: MutableList<VoiceMessageAction>) {
        when (phase) {
            RecorderPhase.Armed -> {
                // Everything that is not the phrase is dropped here and now: it is not kept, logged or sent.
                val rest = bot?.let { MessageTrigger.remainder(event.transcript, it) } ?: return
                startRecording(event.at, pressed = false, out)
                take(rest, event.at, out)
            }
            RecorderPhase.Recording, RecorderPhase.Finishing -> {
                openStretch = false
                lastActivityAt = event.at
                take(event.transcript, event.at, out)
            }
            RecorderPhase.Idle -> Unit
        }
    }

    /** Adds a recognised stretch, or ends the recording if it is (or ends in) "send now". */
    private fun take(transcript: String, at: Long, out: MutableList<VoiceMessageAction>) {
        val said = transcript.trim()
        when {
            SEND_NOW_ALONE.matches(said) -> finish(at, out)
            TRAILING_SEND_NOW.containsMatchIn(said) -> {
                said.replace(TRAILING_SEND_NOW, "").trim().takeIf { it.isNotEmpty() }?.let { parts += it }
                finish(at, out)
            }
            said.isNotEmpty() -> parts += said
            else -> Unit
        }
        if (phase == RecorderPhase.Finishing && !openStretch) complete(out)
    }

    /** Asked to stop: send now if no stretch is still being recognised, else wait for it, a little. */
    private fun finish(at: Long, out: MutableList<VoiceMessageAction>) {
        if (phase != RecorderPhase.Recording) return
        phase = RecorderPhase.Finishing
        if (!openStretch) {
            complete(out)
        } else {
            finishDeadline = at + FINISH_WAIT_MS
            out += VoiceMessageAction.ScheduleTick(finishDeadline)
        }
    }

    private fun tick(event: VoiceMessageEvent.Tick, out: MutableList<VoiceMessageAction>) {
        when (phase) {
            RecorderPhase.Finishing -> if (event.at >= finishDeadline) complete(out)
            RecorderPhase.Recording -> {
                // Nobody has spoken for a long while: it is not his message to send any more. This holds even
                // with the control still "down": a press whose release never arrived (its gesture was
                // cancelled) must not keep a recording alive for ever.
                if (event.at - lastActivityAt >= IDLE_MS) abandon(out, stayArmed = true)
                // He spoke since this check was asked for: look again when that speech would be a minute old.
                else out += VoiceMessageAction.ScheduleTick(lastActivityAt + IDLE_MS)
            }
            else -> Unit
        }
    }

    /** Sends what was said (once), and goes back to listening for the phrase or switches the microphone off. */
    private fun complete(out: MutableList<VoiceMessageAction>) {
        val words = text().replace(TRAILING_SEND_NOW, "").trim()
        val to = bot
        if (words.isNotEmpty() && to != null) out += VoiceMessageAction.Send(to, words)
        reset(out, closeMic = !spokenTrigger)
    }

    /** The recording ends without being sent: its words are kept for Burooj, not sent and not lost. */
    private fun abandon(out: MutableList<VoiceMessageAction>, stayArmed: Boolean = false) {
        val words = text().replace(TRAILING_SEND_NOW, "").trim()
        val to = bot
        val wasRecording = recording()
        if (wasRecording && words.isNotEmpty() && to != null) out += VoiceMessageAction.KeepAsDraft(to, words)
        when {
            wasRecording && stayArmed && spokenTrigger -> reset(out, closeMic = false)
            phase != RecorderPhase.Idle -> reset(out, closeMic = true)
        }
    }

    private fun discard(out: MutableList<VoiceMessageAction>, closeMic: Boolean) = reset(out, closeMic)

    private fun reset(out: MutableList<VoiceMessageAction>, closeMic: Boolean) {
        parts.clear()
        openStretch = false
        pressedAt = null
        if (closeMic) {
            phase = RecorderPhase.Idle
            out += VoiceMessageAction.CloseMic
        } else {
            phase = if (spokenTrigger) RecorderPhase.Armed else RecorderPhase.Idle
        }
    }

    companion object {
        /** A press held at least this long is "hold to talk": letting go ends the recording. */
        const val HOLD_MS = 400L

        /** How long a stop waits for the last stretch of speech to be recognised. */
        const val FINISH_WAIT_MS = 2_500L

        /** A recording with no speech for this long ends as a draft. */
        const val IDLE_MS = 60_000L

        private val SEND_NOW_ALONE = Regex("""^[\s,.;:!?-]*send now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val TRAILING_SEND_NOW = Regex("""[\s,.;:!?-]*\bsend now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
    }
}

/**
 * The spoken start of a voice message: "Hey Rose, message: …" (T-224). The recogniser writes no colon, so
 * what counts is the words: "hey", the bot's name, "message". What follows is the start of the message.
 */
object MessageTrigger {
    private val WORD = Regex("""[\p{L}\p{N}']+""")

    /** What follows the phrase in [transcript] (possibly nothing), or null when it doesn't open with "hey <name of [bot]> message". */
    fun remainder(transcript: String, bot: CallBot): String? {
        val words = WORD.findAll(transcript).toList()
        for (name in names(bot)) {
            val phrase = listOf("hey") + name + listOf("message")
            if (words.size >= phrase.size && phrase.indices.all { words[it].value.lowercase() == phrase[it] }) {
                return transcript.substring(words[phrase.size - 1].range.last + 1).trim { it.isWhitespace() || it in ",.:;-!?" }
            }
        }
        return null
    }

    /** The bot's name and its id as lowercase words: "Burooj Inc" and "burooj-inc" are both "burooj inc". */
    private fun names(bot: CallBot): List<List<String>> =
        listOf(bot.name, bot.id.replace('-', ' ').replace('_', ' '))
            .map { n -> WORD.findAll(n).map { it.value.lowercase() }.toList() }
            .filter { it.isNotEmpty() }
            .distinct()
}
