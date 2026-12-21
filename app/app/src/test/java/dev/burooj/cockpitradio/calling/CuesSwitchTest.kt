package dev.burooj.cockpitradio.calling

import android.content.Context
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.settings.RadioSettings
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the runtime tells the engine when the cues switch is read (Opus 6 on a0b8a54). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CuesSwitchTest {
    @Test
    fun `a flip is told with the rest of the settings as they were`() {
        val now = CallSettings(handsFree = true, cues = true, pauseMs = 900)
        assertEquals(now.copy(cues = false), CallRuntime.settingsWithCues(now, on = false))
    }

    // The switch is read again as soon as the runtime starts listening to it, so a flip between
    // building the call and starting it is told; the value it already has is not told twice.
    @Test
    fun `the value the engine already has is nothing to tell it`() {
        assertNull(CallRuntime.settingsWithCues(CallSettings(cues = true), on = true))
        assertNull(CallRuntime.settingsWithCues(CallSettings(cues = false), on = false))
    }

    /** A store on empty preferences, as on a fresh install (not the process's shared one). */
    private fun freshSettings(): RadioSettings {
        val context: Context = RuntimeEnvironment.getApplication()
        return RadioSettings.create(context.getSharedPreferences("cues_switch_fresh", Context.MODE_PRIVATE).also { it.edit().clear().commit() })
    }

    @Test
    fun aMuteBetweenObservationsStillReplacesTheCallsPermit() = runBlocking {
        val radio = freshSettings()
        radio.setCuesEnabled(true)
        val first = checkNotNull(radio.cuePermit())
        val seen = withTimeout(2_000) {
            radio.cueChanges.onEach { permit ->
                if (permit === first) {
                    // The collector cannot run between the two writes.
                    radio.setCuesEnabled(false)
                    radio.setCuesEnabled(true)
                }
            }.take(2).toList()
        }
        assertEquals(listOf(first, checkNotNull(radio.cuePermit())), seen)
        assertEquals(true, first.revoked)
    }

    // Cues are opt-in (the orchestrator's decision on T-219): a call on a fresh install plays none, and
    // the switch, once turned on, brings them back from the next call.
    private fun cuesPlayedWith(radio: RadioSettings): List<CallAction.PlayCue> {
        val otto = CallBot("otto", "Otto")
        val engine = CallEngine("c1")
        val events = listOf(
            CallEvent.CallStarted(0, otto, CallMode.Direct, CallRuntime.startingSettings(CallSettings(handsFree = false), radio)),
            CallEvent.TalkPressed(1_000),
            CallEvent.SpeechSegment(1_500, 1_100, 1_900, "what time is it"),
            CallEvent.TalkReleased(2_000),
            CallEvent.EndOfTurn(2_300),
            CallEvent.Run(2_800, RunEvent.TurnStarted("otto", "t_1", "c1-turn-1")),
            CallEvent.Run(3_000, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)),
            CallEvent.Run(3_500, RunEvent.ApprovalRequested("otto", "req-1", "add 'buy cat food' to tududi")),
            CallEvent.Connectivity(4_000, online = false),
        )
        return events.flatMap { engine.handle(it) }.filterIsInstance<CallAction.PlayCue>()
    }

    @Test
    fun `a fresh install has cues off and no cue plays in a call`() {
        val radio = freshSettings()

        assertEquals(false, radio.cuesEnabled.value)
        assertEquals(emptyList<CallAction.PlayCue>(), cuesPlayedWith(radio))
    }

    @Test
    fun `turning the switch on brings the cues back`() {
        val radio = freshSettings()

        radio.setCuesEnabled(true)

        val played = cuesPlayedWith(radio).map { it.cue }
        assertEquals(listOf(Cue.HeardYou, Cue.Working, Cue.NeedsYesOrNo, Cue.NoSignal), played)
    }
}
