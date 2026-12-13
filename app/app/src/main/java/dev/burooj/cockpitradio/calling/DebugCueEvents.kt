package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.RunEvent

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
    class Script(val before: List<CallEvent>, val event: CallEvent)

    val names = listOf("heard_you", "working", "done", "switching", "needs_yes_or_no", "switched_to_direct", "no_signal")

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
            "heard_you" -> Script(listOf(start) + turn, CallEvent.EndOfTurn(1_300))
            "working" -> Script(listOf(start) + sent + started, tool)
            "done" -> Script(listOf(start) + sent + started + tool + reply, CallEvent.Run(2_100, RunEvent.TurnCompleted(current.id, "t_1", null, "success")))
            "switching" -> Script(listOf(start), CallEvent.JudgeAnswered(500, "dbg-q", JudgeAnswer.Addressed(to.id)))
            "needs_yes_or_no" -> Script(listOf(start), CallEvent.Run(500, RunEvent.ApprovalRequested(current.id, "dbg-req", "add a debug item")))
            "switched_to_direct" -> Script(listOf(start.copy(mode = CallMode.Live)), CallEvent.Credit(500, liveAvailable = false))
            "no_signal" -> Script(listOf(start), CallEvent.Connectivity(500, online = false))
            else -> null
        }
    }
}
