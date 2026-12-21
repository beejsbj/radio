package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The debug intents that time each cue on the phone fire the event that really makes its cue. */
class DebugCueEventsTest {
    private val otto = CallBot("otto", "Otto")
    private val rose = CallBot("rose", "Rose")

    private fun cuesFor(name: String, settings: CallSettings = CallSettings()): List<CallAction.PlayCue> {
        val script = DebugCueEvents.script(name, otto, rose, settings)!!
        val engine = CallEngine("dbg")
        script.before.forEach { engine.handle(it) }
        return engine.handle(script.event).filterIsInstance<CallAction.PlayCue>().filter { it.cue == script.measured }
    }

    @Test
    fun `each debug event plays its cue`() {
        assertEquals(
            mapOf(
                "heard_you" to Cue.HeardYou,
                "working" to Cue.Working,
                "done" to Cue.Done,
                "switching" to Cue.Switching,
                "needs_yes_or_no" to Cue.NeedsYesOrNo,
                "switched_to_direct" to Cue.SwitchedToDirect,
                "no_signal" to Cue.NoSignal,
                "delivery_uncertain" to Cue.DeliveryUncertain,
                "who_for" to Cue.WhoFor,
                "repeat_request" to Cue.RepeatRequest,
            ),
            DebugCueEvents.names.associateWith { cuesFor(it).single().cue },
        )
        assertEquals("every cue can be timed", Cue.entries.toSet(), DebugCueEvents.names.map { cuesFor(it).single().cue }.toSet())
    }

    @Test
    fun `the switching event names the bot it was fired for`() {
        assertEquals(rose, cuesFor("switching").single().bot)
    }

    @Test
    fun `with cues off no debug event plays anything, and an unknown event is refused`() {
        for (name in DebugCueEvents.names) assertEquals(name, emptyList<CallAction.PlayCue>(), cuesFor(name, CallSettings(cues = false)))
        assertNull(DebugCueEvents.script("nope", otto, rose, CallSettings()))
    }
}
