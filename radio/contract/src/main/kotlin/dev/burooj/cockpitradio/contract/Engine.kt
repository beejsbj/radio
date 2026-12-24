package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One way of talking: Command, Live or Direct. An engine registers from its own module (see [RadioParts]).
 *
 * Whoever opens the session is its host. The host owns the screen and, unless the engine does, the microphone and
 * speaker.
 */
interface Engine {
    /** Stable and unique, such as "command". Kept in settings. */
    val id: String

    /** The name on screen. */
    val label: String
    val audio: AudioUse

    /** It spends money while open, so it starts only when he picks it. */
    val costsMoney: Boolean
    val availability: StateFlow<Availability>

    /** Whom he can talk to here, for an engine that has several. */
    val bots: StateFlow<List<Bot>> get() = NO_BOTS

    /**
     * Returns at once and connects in the background. A failure to connect comes as [EngineEvent.Closed], like any
     * other ending. For [AudioUse.OWNS_DEVICE], let go of the microphone and speaker before calling this, and take them
     * back only after [EngineEvent.Closed].
     */
    fun open(start: SessionStart): EngineSession
}

private val NO_BOTS = MutableStateFlow(emptyList<Bot>()).asStateFlow()

/** Who handles the sound. */
enum class AudioUse {
    /** The engine deals in words. The host sends [Input.Words], and says each [EngineEvent.ReplyText] marked aloud. */
    WORDS,

    /** The host sends every microphone frame as [Input.Audio] and plays each [EngineEvent.ReplyAudio]. */
    STREAMS,

    /** The engine opens the microphone and speaker itself, as WebRTC does. The host sends and plays no sound. */
    OWNS_DEVICE,
}

/** @property voice for [VoiceOut.say]. */
data class Bot(
    val id: String,
    val name: String,
    val voice: String? = null,
)

/**
 * @property before what was said before this session, in any engine, oldest first.
 * @property botId one of [Engine.bots], or null when the engine has none.
 */
data class SessionStart(
    val tools: PhoneTools,
    val questions: Questions,
    val before: List<Said> = emptyList(),
    val botId: String? = null,
)

/** One finished turn of a conversation. For an interrupted reply, [text] is only what he heard. */
data class Said(
    val who: Who,
    val text: String,
) {
    enum class Who { HIM, RADIO }
}

/** One conversation. No method throws or waits; what goes wrong comes in [events]. */
interface EngineSession {
    /** For one collector. Buffered from the start, so nothing is missed. Ends after [EngineEvent.Closed]. */
    val events: Flow<EngineEvent>

    /** Ignored after the session closed. */
    fun send(input: Input)

    /**
     * Stops the reply, not the work: jobs and tool calls go on. For [AudioUse.WORDS] and [AudioUse.STREAMS], call
     * [VoiceOut.stop] first and pass what it returned, so the engine knows what he heard.
     */
    fun interrupt(heard: Playback? = null)

    /** Stops that job and the tool calls it made. It then finishes as [JobResult.Cancelled]. Once finished, no effect. */
    fun cancelJob(jobId: String)

    /** While muted, none of his sound leaves the phone. The session stays open. */
    fun setMuted(muted: Boolean)

    /**
     * Ends the conversation. Jobs still running go on, but nothing more about them arrives here. To end those too, call
     * [cancelJob] first.
     */
    fun close()
}

/** What the host sends an engine. */
sealed interface Input {
    /** He started speaking. For [AudioUse.WORDS] only. An engine that takes spoken answers notes [Questions.current] now. */
    data class SpeechStarted(
        val turnId: String,
    ) : Input

    /**
     * His words. Partial ones may be ignored, and each replaces the one before. Act on [final], which comes once.
     * Final and blank means the turn was not for the engine: do nothing.
     *
     * @property spoken false when he typed it, which gets a silent answer. Every kind of engine takes typed words.
     */
    data class Words(
        val turnId: String,
        val text: String,
        val final: Boolean,
        val spoken: Boolean,
    ) : Input

    /** For [AudioUse.STREAMS] only. */
    data class Audio(
        val frame: AudioFrame,
    ) : Input
}

/** What an engine tells its host. */
sealed interface EngineEvent {
    /** Connected and listening. Comes first, unless the session closes before it. */
    data object Opened : EngineEvent

    /**
     * What the engine heard him say, when it does its own recognition. Same rules as [VoiceInEvent.Heard]: each replaces
     * the one before, and [final] comes once.
     */
    data class Heard(
        val turnId: String,
        val text: String,
        val final: Boolean,
    ) : EngineEvent

    /**
     * The next piece of a reply, to be added to the pieces before it.
     *
     * @property aloud say it with [VoiceOut.say]. Always false when the engine makes the sound itself.
     * @property turnId the turn this answers, if the engine can say. Without it, the host can only guess when he says
     * "you cut me off": it drops at most one reply, the next one, if he was still waiting for an answer.
     */
    data class ReplyText(
        val replyId: String,
        val piece: String,
        val aloud: Boolean,
        val turnId: String? = null,
    ) : EngineEvent

    /** The next piece of sound, for [VoiceOut.play]. From [AudioUse.STREAMS] only. */
    data class ReplyAudio(
        val replyId: String,
        val frame: AudioFrame,
    ) : EngineEvent

    /** The engine has finished making this reply. It may still be playing. Doesn't come after [Interrupted]. */
    data class ReplyEnded(
        val replyId: String,
    ) : EngineEvent

    /** Whether the voice is sounding right now. From [AudioUse.OWNS_DEVICE] only; otherwise ask [VoiceOut]. */
    data class Speaking(
        val on: Boolean,
    ) : EngineEvent

    /**
     * This reply was cut off, by [EngineSession.interrupt] or because the engine heard him speak. The host stops
     * playing it. No more pieces of it follow.
     *
     * @property heard null when the engine can't tell. The host then uses what [VoiceOut.stop] returned.
     */
    data class Interrupted(
        val replyId: String,
        val heard: Playback?,
    ) : EngineEvent

    /** A tool call began. For showing only: the engine makes the call. */
    data class ToolStarted(
        val call: ToolCall,
        val jobId: String?,
    ) : EngineEvent

    /** The tool's own result. Trust this over anything the voice says. */
    data class ToolFinished(
        val callId: String,
        val result: ToolResult,
    ) : EngineEvent

    /** Work began that outlives the reply. Its [JobEvent]s follow as [JobUpdate]. */
    data class JobStarted(
        val job: WorkRequest,
    ) : EngineEvent

    data class JobUpdate(
        val jobId: String,
        val event: JobEvent,
    ) : EngineEvent

    /** What this session has cost so far, in US dollars. Replaces the one before. */
    data class Spent(
        val usd: Double,
    ) : EngineEvent

    /** Something failed and the session goes on. @property turnId the turn that gets no answer because of it. */
    data class Failed(
        val failure: Failure,
        val turnId: String? = null,
    ) : EngineEvent

    /**
     * Always the last event, exactly once. The microphone and speaker are free.
     *
     * @property failure null when it ended on purpose: by [EngineSession.close], by his asking, or after a long quiet.
     * Otherwise he may still be talking, and the host carries on in another engine.
     */
    data class Closed(
        val failure: Failure?,
    ) : EngineEvent
}
