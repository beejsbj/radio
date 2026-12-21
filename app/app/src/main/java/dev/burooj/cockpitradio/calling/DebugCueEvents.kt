package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.Fallback
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.WithoutJudge

/**
 * For the phone's cue-latency proof (T-219), debug builds only: the events that make the call
 * engine emit each cue, scripted so they can be fired by an `am` intent without a microphone, a
 * network or a real bot turn.
 *
 * [Script.before] puts a fresh engine in the state the event needs (no actions are taken from
 * it); [Script.event] is the one that is measured. The engine's real rules decide the cue, and
 * the real [CallRuntime] plays it.
 */
object DebugCueEvents {
    /** [measured] is the cue the event is for: the event may bring others (the judge's answer also sends the turn, so "heard you"). */
    class Script(val before: List<CallEvent>, val event: CallEvent, val measured: Cue)

    val names = listOf("heard_you", "working", "done", "switching", "needs_yes_or_no", "switched_to_direct", "no_signal", "who_for", "repeat_request", "delivery_uncertain")

    fun script(name: String, current: CallBot, to: CallBot, settings: CallSettings): Script? {
        val start = CallEvent.CallStarted(0, current, CallMode.Direct, settings, roster = listOf(current, to))
        // One push-to-talk turn heard and ready to send: talk on, a stretch of speech, talk off.
        val turn = listOf(
            CallEvent.TalkPressed(100),
            CallEvent.SpeechSegment(1_000, 150, 900, "debug cue turn"),
            CallEvent.TalkReleased(1_000),
        )
        val sent = turn + CallEvent.EndOfTurn(1_300)
        // The turn the engine sends is "<callId>-turn-1"; the backend started it as t_1.
        val started = CallEvent.Run(1_400, RunEvent.TurnStarted(current.id, "t_1", "dbg-turn-1"))
        val tool = CallEvent.Run(1_500, RunEvent.Tool(current.id, "t_1", "debug_tool", finished = false))
        val reply = listOf(
            CallEvent.Run(2_000, RunEvent.BotMessage(current.id, "t_1", "m_1", "Debug reply.", complete = true)),
        )
        return when (name) {
            "heard_you" -> Script(listOf(start) + turn, CallEvent.EndOfTurn(1_300), Cue.HeardYou)
            "working" -> Script(listOf(start) + sent + started, tool, Cue.Working)
            "done" -> Script(listOf(start) + sent + started + tool + reply, CallEvent.Run(2_100, RunEvent.TurnCompleted(current.id, "t_1", null, "success")), Cue.Done)
            // A turn that calls the other bot by name waits for the judge (T-215); its answer is the event.
            "switching" -> Script(
                listOf(
                    start,
                    CallEvent.TalkPressed(100),
                    CallEvent.SpeechSegment(1_000, 150, 900, "${to.name}, debug cue turn"),
                    CallEvent.TalkReleased(1_000),
                    CallEvent.EndOfTurn(1_300),
                ),
                CallEvent.JudgeAnswered(1_600, "dbg-judge-1", JudgeAnswer.Addressed(to.id)),
                Cue.Switching,
            )
            "needs_yes_or_no" -> Script(listOf(start), CallEvent.Run(500, RunEvent.ApprovalRequested(current.id, "dbg-req", "add a debug item")), Cue.NeedsYesOrNo)
            "switched_to_direct" -> Script(listOf(start.copy(mode = CallMode.Live)), CallEvent.Credit(500, liveAvailable = false), Cue.SwitchedToDirect)
            "no_signal" -> Script(listOf(start), CallEvent.Connectivity(500, online = false), Cue.NoSignal)
            "delivery_uncertain" -> Script(listOf(start) + sent, CallEvent.Tick(1_300 + CallEngine.TURN_START_TIMEOUT_MS), Cue.DeliveryUncertain)
            // T-312: hands-free with a voice enrolled and `WithoutJudge.NameOnly`, a line that calls no bot by name, and
            // the plugin saying its judge is off: it has no authority, so it stays on the phone and Radio asks who it was
            // for. Not a failed judge: before the call knows the judge is on, a failure lets the line go (#48 round 1).
            "who_for" -> Script(
                listOf(
                    start.copy(settings = settings.copy(handsFree = true, withoutJudge = WithoutJudge.NameOnly), ownVoice = true),
                    CallEvent.SpeechStarted(150),
                    CallEvent.TurnModelVerdict(1_250, pausedAt = 900, complete = true),
                    CallEvent.SpeechSegment(1_400, 150, 900, "debug cue turn", OwnVoice.Burooj),
                ),
                CallEvent.JudgeAnswered(1_600, "dbg-judge-1", JudgeAnswer.Addressed(null, fallback = Fallback.NoJudge)),
                Cue.WhoFor,
            )
            "repeat_request" -> {
                val held = script("who_for", current, to, settings)!!
                Script(
                    held.before + held.event + listOf(
                        CallEvent.SpeechStarted(2_000),
                        CallEvent.TurnModelVerdict(3_100, pausedAt = 2_700, complete = true),
                        CallEvent.SpeechSegment(3_250, 2_000, 2_700, "another line", OwnVoice.Burooj),
                        CallEvent.JudgeAnswered(3_400, "dbg-judge-2", JudgeAnswer.Addressed(null, fallback = Fallback.NoJudge)),
                        CallEvent.SpeechStarted(4_000),
                        CallEvent.TurnModelVerdict(5_000, pausedAt = 4_600, complete = true),
                    ),
                    CallEvent.SpeechSegment(5_150, 4_000, 4_600, current.name, OwnVoice.Burooj),
                    Cue.RepeatRequest,
                )
            }
            else -> null
        }
    }
}
