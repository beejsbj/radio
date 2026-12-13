package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-219: every event Burooj should hear by ear plays its cue, as timelines (seam 1).
 *
 * Each cue has one scenario below. [every cue has a scenario that plays it] runs them all and
 * compares the cues that played with [Cue.entries], so a cue whose rule is removed fails its own
 * scenario, and a cue added without a scenario fails the coverage test.
 */
class CuesTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val rose = CallBot("rose", "Rose", voice = "af_bella")

    private fun call(
        mode: CallMode = CallMode.Direct,
        settings: CallSettings = CallSettings(),
    ) = CallTimeline(CallEngine("call-1")).apply {
        at(0) { CallEvent.CallStarted(it, otto, mode, settings, roster = listOf(otto, rose)) }
    }

    private fun CallTimeline.cues() = actions.mapNotNull { (at, action) -> (action as? CallAction.PlayCue)?.let { Timed(at, it) } }

    private fun CallTimeline.cueNames() = cues().map { it.value.cue }

    /** One push-to-talk turn at [pressAt]..[releaseAt]; the audio front's transcript is ready 250 ms later. */
    private fun CallTimeline.askOtto(text: String = "what time is it", pressAt: Long = 1_000, releaseAt: Long = 2_000) {
        burooj.says(text, fromMs = pressAt + 100, toMs = releaseAt - 100)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(releaseAt) { CallEvent.TalkReleased(it) }
    }

    // -- one scenario per cue ------------------------------------------------------------------

    private fun heardYou() = call().apply {
        backend.answers("otto", "It's twenty past three.", afterMs = 1_200)
        askOtto()
        run()
    }

    private fun working() = call().apply {
        backend.answers("otto", "Added it.", afterMs = 4_000)
        askOtto()
        // Otto starts a tool while the turn runs (the scripted turn is t_1).
        at(3_500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
        run()
    }

    private fun done() = working()

    private fun switching() = call().apply {
        at(5_000) { CallEvent.JudgeAnswered(it, "q1", JudgeAnswer.Addressed("rose")) }
        run()
    }

    private fun needsYesOrNo() = call().apply {
        at(5_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "req-1", "add 'buy cat food' to tududi")) }
        run()
    }

    private fun switchedToDirect() = call(mode = CallMode.Live).apply {
        at(5_000) { CallEvent.Credit(it, liveAvailable = false) }
        run()
    }

    private fun noSignal() = call().apply {
        at(5_000) { CallEvent.Connectivity(it, online = false) }
        run()
    }

    private val scenarios: Map<Cue, () -> CallTimeline> = mapOf(
        Cue.HeardYou to ::heardYou,
        Cue.Working to ::working,
        Cue.Done to ::done,
        Cue.Switching to ::switching,
        Cue.NeedsYesOrNo to ::needsYesOrNo,
        Cue.SwitchedToDirect to ::switchedToDirect,
        Cue.NoSignal to ::noSignal,
    )

    @Test
    fun `every cue has a scenario that plays it`() {
        assertEquals("a scenario for every cue", Cue.entries.toSet(), scenarios.keys)
        for ((cue, scenario) in scenarios) {
            assertTrue("$cue plays in its scenario", cue in scenario().cueNames())
        }
    }

    // -- what each event plays, and when -------------------------------------------------------

    @Test
    fun `heard you plays when the turn is sent, ahead of the reply`() {
        val call = heardYou()

        assertEquals(listOf(Cue.HeardYou), call.cueNames())
        val heard = call.cues().single()
        assertEquals("the same moment the turn goes to Otto", call.backend.received.single().at, heard.at)
        assertTrue("before Otto's reply is heard", heard.at < call.speaker.spoken.single().at)
        assertEquals("a quick answer needs no working and no done", listOf("It's twenty past three."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `working plays once when Otto starts a tool, and done follows when the reply is ready`() {
        val call = working()

        assertEquals(listOf(Cue.HeardYou, Cue.Working, Cue.Done), call.cueNames())
        val (heard, working, done) = call.cues()
        assertEquals(3_500L, working.at)
        assertTrue(heard.at < working.at && working.at < done.at)
        assertTrue("done comes just before the reply is spoken", done.at <= call.speaker.spoken.single().at)
    }

    @Test
    fun `a second tool in the same turn does not repeat working`() {
        val call = call().apply {
            backend.answers("otto", "Added both.", afterMs = 6_000)
            askOtto()
            at(3_500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            at(4_000) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = true)) }
            at(4_500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            run()
        }

        assertEquals(1, call.cueNames().count { it == Cue.Working })
    }

    @Test
    fun `a tool in a turn this call did not send plays nothing`() {
        val call = call().apply {
            at(3_000) { CallEvent.Run(it, RunEvent.Tool("otto", "t_other", "terminal", finished = false)) }
            run()
        }

        assertEquals(emptyList<Cue>(), call.cueNames())
    }

    @Test
    fun `switching names the bot the call moves to`() {
        val call = switching()

        assertEquals(listOf(Timed(5_000L, CallAction.PlayCue(Cue.Switching, rose))), call.cues())
        assertTrue(CallAction.SwitchBot(rose) in call.actions.map { it.value })
    }

    @Test
    fun `an answer that names the current bot or nobody plays no switching cue`() {
        val call = call().apply {
            at(5_000) { CallEvent.JudgeAnswered(it, "q1", JudgeAnswer.Addressed("otto")) }
            at(6_000) { CallEvent.JudgeAnswered(it, "q2", JudgeAnswer.Addressed(null)) }
            at(7_000) { CallEvent.JudgeAnswered(it, "q3", JudgeAnswer.Addressed("nobody-we-know")) }
            run()
        }

        assertEquals(emptyList<Cue>(), call.cueNames())
        assertEquals(emptyList<CallAction>(), call.actions.map { it.value })
    }

    @Test
    fun `an approval from Otto plays needs a yes or no, once, and a question or another bot's approval does not`() {
        val call = call().apply {
            at(5_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "req-1", "add 'buy cat food' to tududi")) }
            at(5_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "req-1", "add 'buy cat food' to tududi")) } // a replay
            at(6_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "req-2", "which list?")) }
            at(7_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("rose", "req-3", "send an email")) }
            run()
        }

        assertEquals(listOf(Timed(5_000L, CallAction.PlayCue(Cue.NeedsYesOrNo))), call.cues())
    }

    @Test
    fun `losing live mode switches to direct with a cue, and direct mode has nothing to switch from`() {
        val live = switchedToDirect()
        assertEquals(
            listOf(CallAction.SwitchMode(CallMode.Direct), CallAction.PlayCue(Cue.SwitchedToDirect)),
            live.actions.map { it.value },
        )

        val direct = call().apply {
            at(5_000) { CallEvent.Credit(it, liveAvailable = false) }
            run()
        }
        assertEquals(emptyList<CallAction>(), direct.actions.map { it.value })
    }

    @Test
    fun `no signal plays when the network goes, once until it comes back`() {
        val call = call().apply {
            at(5_000) { CallEvent.Connectivity(it, online = false) }
            at(6_000) { CallEvent.Connectivity(it, online = false) }
            at(7_000) { CallEvent.Connectivity(it, online = true) }
            at(8_000) { CallEvent.Connectivity(it, online = false) }
            run()
        }

        assertEquals(listOf(5_000L, 8_000L), call.cues().map { it.at })
        assertEquals(setOf(Cue.NoSignal), call.cueNames().toSet())
    }

    @Test
    fun `a turn the bot does not answer plays no signal, but not twice after the network already went`() {
        val unreachable = call().apply {
            backend.refuses("otto")
            askOtto()
            run()
        }
        assertEquals(listOf(Cue.HeardYou, Cue.NoSignal), unreachable.cueNames())

        val offlineFirst = call().apply {
            at(500) { CallEvent.Connectivity(it, online = false) }
            backend.refuses("otto")
            askOtto()
            run()
        }
        assertEquals(listOf(Cue.NoSignal, Cue.HeardYou), offlineFirst.cueNames())
    }

    // -- the cues switch -----------------------------------------------------------------------

    @Test
    fun `with cues off nothing plays, and the call still works`() {
        val call = call(settings = CallSettings(cues = false)).apply {
            backend.answers("otto", "Added it.", afterMs = 4_000)
            askOtto()
            at(3_500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            at(5_000) { CallEvent.Connectivity(it, online = false) }
            at(5_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "req-1", "add an item")) }
            run()
        }

        assertEquals(emptyList<Cue>(), call.cueNames())
        assertEquals(listOf("Added it."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `the cues switch can change mid-call`() {
        val call = call().apply {
            at(1_000) { CallEvent.SettingsChanged(it, CallSettings(cues = false)) }
            at(2_000) { CallEvent.Connectivity(it, online = false) }
            at(3_000) { CallEvent.Connectivity(it, online = true) }
            at(4_000) { CallEvent.SettingsChanged(it, CallSettings(cues = true)) }
            at(5_000) { CallEvent.Connectivity(it, online = false) }
            run()
        }

        assertEquals("only the offline after the switch came back on", listOf(5_000L), call.cues().map { it.at })
    }

    @Test
    fun `a tool that ran while cues were off gives no done when they come back on`() {
        val call = call().apply {
            backend.answers("otto", "Added it.", afterMs = 6_000)
            askOtto()
            at(2_600) { CallEvent.SettingsChanged(it, CallSettings(cues = false)) }
            at(3_500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            at(4_000) { CallEvent.SettingsChanged(it, CallSettings(cues = true)) }
            run()
        }

        assertEquals("no working was heard, so no done", listOf(Cue.HeardYou), call.cueNames())
        assertEquals(listOf("Added it."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `tool events keep a long turn alive`() {
        val call = call().apply {
            // Otto runs tools for six minutes; the only words he says come 190 s apart.
            backend.answers("otto", "All done.", afterMs = 380_000)
            askOtto()
            for (t in 60_000L..360_000L step 60_000L) {
                at(t) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "terminal", finished = false)) }
                at(t + 500) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "terminal", finished = true)) }
            }
            ticks(everyMs = 1_000, untilMs = 400_000)
            run(untilMs = 400_000)
        }

        assertEquals("no 'no answer' while tools were still running", emptyList<CallAction>(), call.actions.map { it.value }.filterIsInstance<CallAction.NoAnswer>())
        assertEquals(listOf("All done."), call.speaker.spoken.map { it.text })
    }
}
