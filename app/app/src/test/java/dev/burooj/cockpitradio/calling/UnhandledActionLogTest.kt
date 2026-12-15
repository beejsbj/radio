package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.HandOffTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * T-241 (Sonnet's delta check of PR #12, finding 4): the call logs what it can't act on yet, in
 * release builds too, and what Burooj said must not end up in the log.
 */
class UnhandledActionLogTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val said = "move the dentist to thursday"

    @Test fun `an action's text is never logged`() {
        val actions = listOf(
            CallAction.StartHandOff(HandOffTarget.Bot(otto), said, "c1"),
            CallAction.SendToLiveVoice(said),
            CallAction.PassContextToLiveVoice(said, spoken = true),
            CallAction.AnswerQuestion("otto", "q1", said),
        )
        for (action in actions) {
            assertFalse("$action", CallRuntime.unhandled(action).contains(said))
        }
    }

    @Test fun `the log line names the kind of action`() {
        assertEquals("no adapter for StartHandOff yet", CallRuntime.unhandled(CallAction.StartHandOff(HandOffTarget.Bot(otto), said, "c1")))
        assertEquals("no adapter for DuckPlayback yet", CallRuntime.unhandled(CallAction.DuckPlayback))
    }
}
