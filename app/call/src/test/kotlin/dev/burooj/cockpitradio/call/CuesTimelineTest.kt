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

    /** Burooj calls Rose by name; the judge hears it as meant for her (T-215), and the call moves to her. */
    private fun switching(answer: String? = "rose") = call().apply {
        judge = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(answer)) }
        backend.answers("otto", "It's twenty past three.", afterMs = 1_200)
        backend.answers("rose", "It's twenty past three.", afterMs = 1_200)
        askOtto("Rose, what time is it")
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

    private fun noReceipt(cueDelay: Long = 0) = handsFreeCall().apply {
        cuePlaybackDelayMs = cueDelay
        backend.ignores("otto")
        burooj.says("set a timer", fromMs = 1_000, toMs = 2_000)
        ticks(untilMs = 60_000)
        run(untilMs = 23_000)
    }

    /** T-312: a voice enrolled and the judge's chain off, so a line that calls no bot by name has no authority. It is
     *  held on the phone, and Radio asks who it was for. */
    private fun whoFor(several: Boolean = false) = CallTimeline(CallEngine("call-1")).apply {
        // The judge off and WithoutJudge.NameOnly: a line that calls no bot by name is held, and Radio asks.
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) {
            CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly),
                roster = listOf(otto, rose), ownVoice = true)
        }
        burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        if (several) {
            burooj.says("check tomorrow", fromMs = 4_000, toMs = 5_000)
            burooj.says("Rose", fromMs = 7_000, toMs = 7_400)
            // The new cue begins at 7.99 s. Its own words must not become a turn or another cue.
            burooj.says(Cue.RepeatRequest.phrase(), fromMs = 8_150, toMs = 8_800)
        }
        ticks(untilMs = 20_000)
        run(untilMs = 20_000)
    }

    private val scenarios: Map<Cue, () -> CallTimeline> = mapOf(
        Cue.HeardYou to ::heardYou,
        Cue.Working to ::working,
        Cue.Done to ::done,
        Cue.Switching to { switching() },
        Cue.NeedsYesOrNo to ::needsYesOrNo,
        Cue.SwitchedToDirect to ::switchedToDirect,
        Cue.NoSignal to ::noSignal,
        Cue.DeliveryUncertain to { noReceipt() },
        Cue.WhoFor to { whoFor() },
        Cue.RepeatRequest to { whoFor(several = true) },
    )

    @Test
    fun `every cue has a scenario that plays it`() {
        assertEquals("a scenario for every cue", Cue.entries.toSet(), scenarios.keys)
        for ((cue, scenario) in scenarios) {
            assertTrue("$cue plays in its scenario", cue in scenario().cueNames())
        }
    }

    @Test
    fun `asking for a named restatement cannot echo or switch the call`() {
        val call = whoFor(several = true)
        assertEquals(listOf(Cue.WhoFor, Cue.RepeatRequest), call.cueNames())
        assertTrue(call.backend.received.isEmpty())
        assertTrue(call.actions.none { it.value is CallAction.SwitchBot || it.value is CallAction.AppendTranscript })
        val questions = call.actions.mapNotNull { (it.value as? CallAction.AskJudge)?.question }
        assertTrue(questions.none { it.toString().contains(Cue.RepeatRequest.phrase()) })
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

        assertEquals(listOf(CallAction.PlayCue(Cue.Switching, rose)), call.cues().map { it.value }.filter { it.cue == Cue.Switching })
        assertTrue(CallAction.SwitchBot(rose) in call.actions.map { it.value })
    }

    @Test
    fun `an answer that names the current bot or nobody plays no switching cue`() {
        listOf("otto", null).forEach { answer ->
            val call = switching(answer)

            assertEquals("answer $answer", emptyList<Cue>(), call.cueNames().filter { it == Cue.Switching })
            assertTrue(call.actions.none { it.value is CallAction.SwitchBot })
        }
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
    fun `a refused send plays no signal, but not twice after the network already went`() {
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

    @Test
    fun `a missing Direct answer sounds different from a lost connection and is never counted as an answer`() {
        val call = noReceipt()
        val warning = call.cues().single { it.at == 23_000L }.value.cue
        assertTrue("An unanswered send can still have reached the bot: ${warning.phrase()}", warning != Cue.NoSignal)
        assertEquals(listOf(Cue.HeardYou, Cue.DeliveryUncertain), call.cueNames())
        val timing = call.actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }.single()
        assertEquals(TimingOutcome.NoAnswer, timing.outcome)
        assertEquals(null, timing.firstAudioAt)
        assertTrue(call.speaker.spoken.isEmpty())
        assertEquals(listOf("set a timer"), call.transcript.map { it.text })
    }

    @Test
    fun `a withheld send is withdrawn at the deadline without a delivery warning`() {
        val waiting = mutableSetOf<String>()
        val engine = CallEngine("call-1", withdrawUnsentDirect = waiting::remove)
        val events = listOf(
            CallEvent.CallStarted(0, otto, CallMode.Direct),
            CallEvent.TalkPressed(1_000),
            CallEvent.SpeechSegment(1_900, 1_100, 1_800, "set a timer"),
            CallEvent.TalkReleased(2_000),
            CallEvent.EndOfTurn(2_250),
        )
        waiting += events.flatMap(engine::handle).filterIsInstance<CallAction.SendVoiceTurn>().single().clientTurnId
        val end = engine.handle(CallEvent.Tick(22_250))
        assertEquals(1, end.filterIsInstance<CallAction.NoAnswer>().size)
        assertEquals(listOf(Cue.NoSignal), end.filterIsInstance<CallAction.PlayCue>().map { it.cue })
        assertTrue(waiting.isEmpty())
    }

    @Test
    fun `a late or duplicate reply cannot repeat the warning or speak after no answer`() {
        val call = noReceipt()
        call.at(23_100) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "late", "call-1-turn-1")) }
        call.at(23_200) { CallEvent.Run(it, RunEvent.BotMessage("otto", "late", "m", "Done.", true)) }
        for (at in listOf(23_300L, 23_400L)) {
            call.at(at) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "late", "call-1-turn-1", "success")) }
        }
        call.run()

        assertEquals(listOf(Cue.HeardYou, Cue.DeliveryUncertain), call.cueNames())
        assertEquals(1, call.backend.received.size)
        assertTrue(call.speaker.spoken.isEmpty())
    }

    @Test
    fun `an answer before the deadline, a lost connection and muted cues never warn of uncertain delivery`() {
        for (case in listOf("reply", "offline", "muted")) {
            val call = call(settings = CallSettings(cues = case != "muted")).apply {
                backend.ignores("otto")
                askOtto()
                if (case == "offline") at(500) { CallEvent.Connectivity(it, online = false) }
                if (case == "reply") {
                    at(22_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "r", "call-1-turn-1")) }
                    at(22_300) { CallEvent.Run(it, RunEvent.BotMessage("otto", "r", "m", "Here.", true)) }
                    at(22_400) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", "r", null, "success")) }
                }
                ticks(untilMs = 60_000)
                run()
            }
            assertEquals(case, if (case == "reply") listOf("Here.") else emptyList(), call.speaker.spoken.map { it.text })
            assertEquals(case, when (case) {
                "reply" -> listOf(Cue.HeardYou)
                "offline" -> listOf(Cue.NoSignal, Cue.HeardYou)
                else -> emptyList()
            }, call.cueNames())
        }
    }

    /** Start on an unanswered request. Both microphones must agree about whose words these are. */
    private fun duringWarning(heard: String) {
        for (handsFree in listOf(true, false)) {
            val call = if (handsFree) noReceipt() else call().apply {
                backend.ignores("otto")
                askOtto("set a timer")
                ticks(untilMs = 40_000)
                run(untilMs = 23_000)
            }
            val due = call.cues().single { it.value.cue == Cue.DeliveryUncertain }.at
            call.backend.answers("otto", "Three.")
            if (handsFree) {
                call.burooj.stretch(heard, due + 160, due + 800).forEach { (at, make) -> call.at(at, make) }
            } else call.askOtto(heard, due + 100, due + 900)
            call.run()

            val expected = listOf("set a timer", heard)
            val case = "handsFree=$handsFree, heard=$heard"
            assertEquals(case, expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
            assertEquals(case, expected, call.backend.received.map { it.text })
            assertEquals(case, expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
            assertEquals(case, 1, call.actions.count { it.value == CallAction.CheckBeforeRepeating("call-1-turn-1") })
            assertEquals(case, 1, call.cueNames().count { it == Cue.DeliveryUncertain })
        }
    }

    @Test
    fun `the warning owns no words in either microphone`() {
        assertEquals("", Cue.DeliveryUncertain.phrase())
        duringWarning("Unconfirmed.")
        duringWarning("unconfirmed")
        duringWarning("Unconfirmed. What time is it")
        duringWarning("If unconfirmed don't reboot")
        duringWarning("Unconfirmed orders must wait")
    }

    @Test
    fun `a real condition must reach the bot and transcript intact during a warning`() {
        duringWarning("Before repeating, save a copy of the current plan")
        duringWarning("before repeating check before rebooting")
        duringWarning("Before repeating, don't reboot")
        duringWarning("check before noon")
        duringWarning("check before rebooting")
    }

    @Test
    fun `a short answer during a warning is still the caller's answer`() {
        duringWarning("before repainting")
        duringWarning("before repainting the hallway")
        duringWarning("before rebooting")
        duringWarning("before repeating")
    }

    private fun splitWarning(handsFree: Boolean, verdict: TurnModelSays, second: String) {
        val call = if (handsFree) noReceipt() else call().apply {
            backend.ignores("otto")
            askOtto("set a timer")
            ticks(untilMs = 40_000)
            run(untilMs = 23_000)
        }
        val due = call.cues().single { it.value.cue == Cue.DeliveryUncertain }.at
        call.backend.answers("otto", "OK")
        val first = "Unconfirmed"
        val next = due + 1_600
        if (handsFree) {
            // Under the normal turn rules a complete verdict closes a pause immediately.
            // Deliver it after the continuation starts, so both parts belong to this turn.
            if (verdict == TurnModelSays.Complete) call.burooj.turnModelMs = 800
            call.burooj.stretch(first, due + 160, due + 650, verdict).forEach { (at, make) -> call.at(at, make) }
            call.burooj.stretch(second, next, next + 750).forEach { (at, make) -> call.at(at, make) }
        } else {
            call.at(due + 100) { CallEvent.TalkPressed(it) }
            call.burooj.says(first, due + 160, due + 650)
            call.burooj.says(second, next, next + 750)
            call.at(next + 900) { CallEvent.TalkReleased(it) }
        }
        call.run()
        val expected = listOf("set a timer", "$first $second")
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, call.backend.received.map { it.text })
        assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        assertEquals(1, call.cueNames().count { it == Cue.DeliveryUncertain })
    }

    @Test fun `a Talk press preserves a qualifier split from the next segment`() =
        splitWarning(false, TurnModelSays.Incomplete, "orders, cancel them")

    @Test fun `hands-free keeps a qualifier across a hesitation`() =
        splitWarning(true, TurnModelSays.Incomplete, "orders, cancel them")

    @Test fun `a complete verdict arriving after the continuation cannot split the request`() =
        splitWarning(true, TurnModelSays.Complete, "orders, cancel them")

    @Test fun `the caller can repeat the same qualifier`() {
        for (handsFree in listOf(false, true)) splitWarning(handsFree, TurnModelSays.Incomplete, "Unconfirmed")
    }

    @Test fun `two queued tones in one noise detection cannot become another request`() {
        val call = handsFreeCall().apply {
            repeat(2) { backend.ignores("otto") }
            burooj.says("check Tuesday", 1_000, 2_000)
            burooj.says("check Wednesday", 4_000, 5_000)
            // One late tick releases both warnings. Model a serial player and one recognition.
            at(30_000) { CallEvent.Tick(it) }
            skipCuesBeforeMs = 32_000
            val phrase = Cue.DeliveryUncertain.phrase()
            for (start in listOf(30_040L, 30_720L)) {
                at(start) { CallEvent.CueSounding(it, true, phrase, tone = true) }
                at(start + 650) { CallEvent.CueSounding(it, false, phrase, tone = true) }
            }
            burooj.says("", 30_100, 31_400)
            run()
        }
        assertEquals(listOf(30_000L, 30_000L), call.cues().filter { it.value.cue == Cue.DeliveryUncertain }.map { it.at })
        assertEquals(2, call.actions.count { it.value is CallAction.CheckBeforeRepeating })
        val expected = listOf("check Tuesday", "check Wednesday")
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, call.backend.received.map { it.text })
        assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
    }

    @Test fun `no repeated spoken words are reserved by the warning`() {
        duringWarning("Unconfirmed, unconfirmed.")
        duringWarning("Unconfirmed. Unconfirmed. Unconfirmed!")
        duringWarning("Unconfirmed, unconfirmed orders must wait")
        duringWarning("Unconfirmed, don't act")
        duringWarning("Unconfirmed, done")
    }

    @Test fun `an adjacent clip cannot strip a real qualification`() {
        for (words in listOf("Unconfirmed. Done.", "Done. Unconfirmed.", "Unconfirmed. Done by Tuesday.")) {
            val call = noReceipt()
            val due = call.cues().single { it.value.cue == Cue.DeliveryUncertain }.at
            call.at(due + 1_000) { CallEvent.CueSounding(it, true, Cue.Done.phrase()) }
            call.at(due + 1_400) { CallEvent.CueSounding(it, false, Cue.Done.phrase()) }
            call.burooj.stretch(words, due + 150, due + 1_500).forEach { (at, make) -> call.at(at, make) }
            call.run()
            val expected = listOf("set a timer", words)
            assertEquals(expected, call.backend.received.map { it.text })
            assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        }
    }

    private fun afterAdjacentClips(words: String, start: Long = 2_100) =
        handsFreeCall().apply {
            for ((clipAt, cue) in listOf(2_000L to Cue.NoSignal, 2_850L to Cue.DeliveryUncertain)) {
                at(clipAt) { CallEvent.CueSounding(it, true, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
                at(clipAt + 800) { CallEvent.CueSounding(it, false, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
            }
            burooj.says(words, start, 3_650)
            run()
        }

    @Test fun `only the spoken cue can echo beside the tones`() {
        val call = afterAdjacentClips("No signal.")
        assertTrue(call.backend.received.isEmpty())
        assertTrue(call.transcript.isEmpty())
        assertEquals(listOf("Unconfirmed."), afterAdjacentClips("Unconfirmed.").backend.received.map { it.text })
        val mixed = "Unconfirmed orders must wait"
        assertEquals(listOf(mixed), afterAdjacentClips(mixed).backend.received.map { it.text })
        // Speech begun before either clip cannot have been caused by the player.
        assertEquals(listOf("Unconfirmed."), afterAdjacentClips("Unconfirmed.", 1_700).backend.received.map { it.text })
    }

    private fun splitOverReply(style: BargeInStyle, first: String = "Unconfirmed") {
        val call = call(settings = CallSettings(handsFree = true, bargeIn = style)).apply {
            judge = ScriptedJudge(latencyMs = 100).apply {
                answers(JudgeQuestion.Interruption::class.java, JudgeAnswer.Interruption.Stop)
                answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("otto"))
            }
            burooj.handsFree = true
            backend.answers("otto", "Wednesday will start bright and clear with rain coming over the hills later in the afternoon.")
            burooj.says("check Wednesday", 1_000, 2_500)
            // An earlier request's warning starts over the reply. The first stretch is a qualifier.
            at(5_800) { CallEvent.CueSounding(it, true, Cue.DeliveryUncertain.phrase(), tone = true) }
            at(6_150) { CallEvent.CueSounding(it, false, Cue.DeliveryUncertain.phrase(), tone = true) }
            if (first == "No signal") {
                // A later cue begins while the caller is already saying that condition.
                at(6_500) { CallEvent.CueSounding(it, true, Cue.NoSignal.phrase()) }
                at(7_200) { CallEvent.CueSounding(it, false, Cue.NoSignal.phrase()) }
            }
            burooj.says(first, 6_000, 6_600, TurnModelSays.Incomplete)
            burooj.says("orders must wait", 7_600, 8_800)
            run(untilMs = 17_000)
        }
        assertTrue(call.speaker.spoken.first().at < 5_800)
        assertEquals(6_000L to true, call.speaker.volume.first())
        val expected = listOf("check Wednesday", "$first orders must wait")
        assertEquals(expected, call.backend.received.map { it.text })
        assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        val interruptions = call.actions.mapNotNull {
            (it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Interruption
        }
        if (style == BargeInStyle.DuckThenJudge) assertEquals(first, interruptions.first().transcript)
        else assertTrue(interruptions.isEmpty())
    }

    @Test fun `a split qualifier survives the warning over an immediate interruption`() =
        splitOverReply(BargeInStyle.StopAtOnce)

    @Test fun `a split qualifier survives the warning over a judged interruption`() =
        splitOverReply(BargeInStyle.DuckThenJudge)

    @Test fun `later speech cannot erase an earlier condition when a reply stops at once`() =
        splitOverReply(BargeInStyle.StopAtOnce, "No signal")

    @Test fun `later speech cannot erase an earlier condition during a judged interruption`() =
        splitOverReply(BargeInStyle.DuckThenJudge, "No signal")

    private fun warningOverReply(
        style: BargeInStyle, words: String, clips: List<Cue>, speechAt: Long = 6_000,
    ) =
        call(settings = CallSettings(handsFree = true, bargeIn = style)).apply {
            judge = FallbackJudge(null)
            burooj.handsFree = true
            val answer = "Wednesday will start bright and clear with rain coming over the hills later in the afternoon."
            backend.answers("otto", answer)
            burooj.says("check Wednesday", 1_000, 2_500)
            // Report two queued clips over the reply. For leakage, detection starts during speech playback.
            clips.forEachIndexed { index, cue ->
                val start = 5_800L + index * 850L
                at(start) { CallEvent.CueSounding(it, true, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
                at(start + 800) { CallEvent.CueSounding(it, false, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
            }
            burooj.says(words, speechAt, 7_450)
            run(untilMs = 17_000)
            assertEquals(listOf(answer), speaker.spoken.map { it.text })
            assertTrue(speaker.spoken.single().at < 5_800)
            assertEquals(speechAt to true, speaker.volume.first())
        }

    @Test fun `a spoken cue heard beside the tones cannot cut a newer reply or go to the judge`() {
        fun checkPlayback(clips: List<Cue>, heard: String) {
            for (style in listOf(BargeInStyle.StopAtOnce, BargeInStyle.DuckThenJudge)) {
                val onset = if (clips.first() == Cue.DeliveryUncertain && heard.isNotEmpty()) 6_750L else 6_000L
                val call = warningOverReply(style, heard, clips, speechAt = onset)
                val case = "$style heard $heard during $clips"
                assertTrue(case, call.speaker.stoppedAt.isEmpty())
                assertEquals(case, listOf("check Wednesday"), call.backend.received.map { it.text })
                assertEquals(case, listOf(true, false), call.speaker.volume.map { it.second })
                assertTrue(case, call.actions.none { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.Interruption })
            }
        }
        for (fragment in listOf("on it", "Working", "it")) {
            val pair = listOf(Cue.DeliveryUncertain, Cue.Working)
            checkPlayback(pair, fragment)
            checkPlayback(pair.reversed(), fragment)
        }
        for (other in Cue.entries) {
            val pair = listOf(Cue.DeliveryUncertain, other)
            for (clips in listOf(pair, pair.reversed())) checkPlayback(clips, other.phrase())
        }
    }

    // A tone has no words. Adding it to either end of a spoken cue must not change
    // whether the same recognition is a request, an interruption or an echo.
    private fun ordinaryBesideTone(words: String, order: List<Cue>) = handsFreeCall().apply {
        order.forEachIndexed { i, cue ->
            val start = 2_000L + i * 850
            at(start) { CallEvent.CueSounding(it, true, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
            at(start + 800) { CallEvent.CueSounding(it, false, cue.phrase(), tone = cue == Cue.DeliveryUncertain) }
        }
        val speechAt = if (order.first() == Cue.HeardYou) 2_100L else 2_950L
        burooj.says(words, speechAt, 3_650)
        run()
    }

    @Test fun `neighbouring tones cannot let a near miss of heard you become a request`() {
        for (pair in listOf(listOf(Cue.HeardYou), listOf(Cue.HeardYou, Cue.DeliveryUncertain),
            listOf(Cue.DeliveryUncertain, Cue.HeardYou))) {
            val call = ordinaryBesideTone("hurt you", pair)
            assertTrue("$pair", call.backend.received.isEmpty())
            assertTrue(call.transcript.isEmpty())
            assertEquals(listOf("wait"), ordinaryBesideTone("heard you wait", pair).backend.received.map { it.text })
            val mine = "are you also checking the depot"
            assertEquals(listOf(mine), ordinaryBesideTone(mine, pair).backend.received.map { it.text })
        }
    }

    @Test fun `neighbouring tones cannot turn misheard words into an interruption`() {
        for (style in listOf(BargeInStyle.StopAtOnce, BargeInStyle.DuckThenJudge)) {
            val pair = listOf(Cue.HeardYou, Cue.DeliveryUncertain)
            for (clips in listOf(pair, pair.reversed())) {
                val onset = if (clips.first() == Cue.HeardYou) 6_000L else 6_750L
                val call = warningOverReply(style, "hurt you", clips, speechAt = onset)
                assertTrue(call.speaker.stoppedAt.isEmpty())
                assertEquals(listOf("check Wednesday"), call.backend.received.map { it.text })
                assertTrue(call.actions.none { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.Interruption })
            }
        }
    }

    @Test fun `a real interruption is still heard across the same two cues`() {
        for (words in listOf("what about the weekend", "on it, wait for my call", "Unconfirmed unconfirmed orders must wait")) {
            val call = warningOverReply(BargeInStyle.StopAtOnce, words, listOf(Cue.DeliveryUncertain, Cue.Working))
            assertEquals(1, call.speaker.stoppedAt.size)
            assertEquals(listOf("check Wednesday", words), call.backend.received.map { it.text })
        }
    }

    @Test fun `a cue requested mid sentence cannot erase words already under way`() {
        for (delay in listOf(0L, 400L)) {
            val call = handsFreeCall().apply {
                cuePlaybackDelayMs = delay
                at(2_000) { CallEvent.CueSounding(it, true, Cue.DeliveryUncertain.phrase(), tone = true) }
                at(2_300) { CallEvent.CueSounding(it, false, Cue.DeliveryUncertain.phrase(), tone = true) }
                burooj.says("No signal.", 2_100, 2_750)
                at(2_400) { CallEvent.Connectivity(it, online = false) }
                at(3_000) { CallEvent.Connectivity(it, online = true) }
                run(untilMs = 9_000)
            }
            assertEquals(2_400L, call.cues().single { it.value.cue == Cue.NoSignal }.at)
            val start = call.events.filterIsInstance<CallEvent.CueSounding>()
                .single { it.sounding && it.phrase == Cue.NoSignal.phrase() }.at
            assertEquals(2_440L + delay, start)
            val expected = listOf("No signal.")
            assertEquals(expected, call.backend.received.map { it.text })
            assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        }
    }

    // Let the player report No signal at 3.04–3.94 s. The network comes back before
    // speech starts. There is no keyword hit to rescue a missed standalone control.
    private fun duringNoSignal(words: String, unfinished: Boolean = false) = handsFreeCall().apply {
        if (unfinished) {
            burooj.says("Archive the draft", 1_000, 2_000, TurnModelSays.Incomplete)
            burooj.says("only after review", 9_000, 10_000)
        }
        at(3_000) { CallEvent.Connectivity(it, online = false) }
        at(3_070) { CallEvent.Connectivity(it, online = true) }
        burooj.says(words, 3_100, 4_100)
        run(untilMs = 8_500)
        assertEquals(listOf(3_040L, 3_940L), events.filterIsInstance<CallEvent.CueSounding>()
            .filter { it.phrase == Cue.NoSignal.phrase() }.map { it.at })
    }

    @Test fun `no signal beside hold on keeps the request until the caller finishes`() {
        for (words in listOf("No signal. Hold on.", "Hold on. No signal.")) {
            val call = duringNoSignal(words, unfinished = true)
            assertTrue(words, call.backend.received.isEmpty() && call.actions.none { it.value is CallAction.SendVoiceTurn })
            call.run(untilMs = 15_000)
            val expected = listOf("Archive the draft only after review")
            assertEquals(words, expected, call.backend.received.map { it.text })
            assertEquals(words, expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        }
    }

    @Test fun `no signal beside bye ends the call without sending a request`() {
        for (words in listOf("No signal. Bye.", "Bye. No signal.")) {
            val call = duringNoSignal(words)
            assertTrue(words, call.backend.received.isEmpty() && call.actions.none { it.value is CallAction.SendVoiceTurn })
            assertEquals(words, listOf(EndReason.Bye), call.actions.mapNotNull { (it.value as? CallAction.EndCall)?.reason })
        }
    }

    @Test fun `no signal beside send now never becomes a new request`() {
        for (words in listOf("No signal. Send now.", "Send now. No signal.")) {
            val call = duringNoSignal(words)
            assertTrue(words, call.backend.received.isEmpty() && call.actions.none { it.value is CallAction.SendVoiceTurn })
        }
    }

    @Test fun `no signal still qualifies a request that only resembles a control`() {
        for (words in listOf("No signal? Hold on to the draft.", "Keep the draft if there is no signal.")) {
            val call = duringNoSignal(words)
            assertEquals(listOf(words), call.backend.received.map { it.text })
            assertEquals(listOf(words), call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
        }
    }

    @Test fun `an adjacent cue cannot take the condition off a caller's request`() {
        val clips = listOf(Cue.NoSignal, Cue.DeliveryUncertain)
        for (request in listOf("No signal? Restart the router.", "Restart only if there is no signal.")) {
            val ordinary = afterAdjacentClips(request)
            val interrupted = warningOverReply(BargeInStyle.StopAtOnce, request, clips)
            assertEquals(1, interrupted.speaker.stoppedAt.size)
            for (call in listOf(ordinary, interrupted)) {
                assertEquals(request, call.backend.received.last().text)
                assertEquals(request, call.transcript.last { it.speaker == Speaker.Burooj }.text)
            }
            val judged = warningOverReply(BargeInStyle.DuckThenJudge, request, clips)
            val question = judged.actions.mapNotNull {
                (it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Interruption
            }.single()
            assertEquals(request, question.transcript)
        }
    }

    private fun unfinishedAroundWarning(hold: Boolean, delayedVerdict: Boolean) {
        // A queued warning can surface after the caller has begun the next request.
        val call = noReceipt(cueDelay = if (hold) 2_000 else 900)
        val due = call.cues().single { it.value.cue == Cue.DeliveryUncertain }.at
        call.backend.answers("otto", "OK")
        if (delayedVerdict) call.burooj.turnModelMs = 450
        fun stretch(words: String, from: Long, until: Long, verdict: TurnModelSays = TurnModelSays.Complete) {
            call.burooj.stretch(words, due + from, due + until, verdict).forEach { (at, make) -> call.at(at, make) }
        }
        stretch("Archive all copies", 100, 480, TurnModelSays.Incomplete)
        if (hold) stretch("hold on", 1_130, 1_460)
        val echoAt = if (hold) 2_200L else 1_200L
        stretch("", echoAt, echoAt + 360)
        val next = if (hold) 7_000L else 2_570L
        stretch("except the signed one", next, next + 750)
        call.run(untilMs = due + next)
        assertEquals("the warning released unfinished speech", listOf("set a timer"), call.backend.received.map { it.text })
        call.run()
        val expected = listOf("set a timer", "Archive all copies except the signed one")
        assertEquals(expected, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, call.backend.received.map { it.text })
        assertEquals(expected, call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
    }

    @Test fun `a warning verdict cannot release unfinished caller speech`() {
        for (late in listOf(false, true)) unfinishedAroundWarning(hold = false, delayedVerdict = late)
    }

    @Test fun `a warning verdict cannot cancel an explicit hold`() {
        for (late in listOf(false, true)) unfinishedAroundWarning(hold = true, delayedVerdict = late)
    }

    @Test
    fun `an unanswered request cannot play a warning into the open Talk microphone`() {
        for (next in listOf("", "check before noon")) {
            val call = call().apply {
                backend.ignores("otto")
                backend.answers("otto", "OK")
                askOtto("set a timer")
                at(22_750) { CallEvent.TalkPressed(it) }
                if (next.isNotEmpty()) burooj.says(next, 24_250, 24_900)
                at(25_000) { CallEvent.TalkReleased(it) }
                ticks(untilMs = 40_000)
                run(untilMs = 20_000)
                leak = Cue.DeliveryUncertain.phrase()
                run()
            }
            assertEquals(1, call.actions.count { it.value == CallAction.CheckBeforeRepeating("call-1-turn-1") })
            assertEquals(listOf("set a timer", next).filter { it.isNotEmpty() }, call.backend.received.map { it.text })
            assertTrue(Cue.DeliveryUncertain !in call.cueNames())
        }
    }

    @Test
    fun `a started job can have an effect before failing or finishing without words`() {
        for (failed in listOf(false, true)) for (duringSpeech in listOf(false, true)) for (cues in listOf(false, true)) {
            val call = call(settings = CallSettings(handsFree = true, cues = cues)).apply {
                burooj.handsFree = true
                backend.tools["timer"] = "timer"
                if (failed) backend.fails("otto", afterMs = 2_000)
                else backend.answers("otto", "", afterMs = 2_000)
                burooj.says("set a timer", 1_000, 2_000)
                if (duringSpeech) {
                    burooj.says("", 4_000, 6_000)
                    // Even a restart while the outcome waits cannot turn it into a refusal.
                    at(5_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
                }
                ticks(untilMs = 40_000)
                run()
            }
            assertEquals(1, call.backend.received.size)
            val finish = call.events.filterIsInstance<CallEvent.Run>().single { it.event is RunEvent.TurnCompleted }
            assertTrue(call.backend.toolCalls.single().first < finish.at)
            val warnings = call.actions.filter { it.value == CallAction.CheckBeforeRepeating("call-1-turn-1") }
            assertEquals("failed=$failed duringSpeech=$duringSpeech cues=$cues", 1, warnings.size)
            val warning = warnings.single()
            assertTrue(!duringSpeech || warning.at >= 6_000)
            assertEquals(1, call.actions.count { it.value is CallAction.NoAnswer })
            assertEquals(if (cues) listOf(Cue.HeardYou, Cue.DeliveryUncertain) else emptyList(), call.cueNames())
            assertTrue(call.speaker.spoken.isEmpty())
        }
    }

    @Test
    fun `a refusal during speech stays definite on either side of the start deadline`() {
        for (refusedAt in listOf(21_400L, 23_300L)) {
            val call = handsFreeCall().apply {
                backend.ignores("otto")
                burooj.says("set a timer", 1_000, 2_000)
                burooj.says("", 21_100, 23_900) // The next stretch yields no request.
                at(refusedAt) { CallEvent.Run(it, RunEvent.TurnCompleted("otto", null, "call-1-turn-1", "failure")) }
                ticks(untilMs = 40_000)
                run()
            }
            assertEquals(1, call.actions.count { it.value is CallAction.NoAnswer })
            assertEquals(1, call.backend.received.size)
            assertTrue(call.actions.none { it.value is CallAction.CheckBeforeRepeating })
            assertEquals(listOf(Cue.HeardYou, Cue.NoSignal), call.cueNames())
        }
    }

    @Test
    fun `a timeout cannot talk over a locked approval from a different bot`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, roster = listOf(otto, rose), startedLocked = true) }
            judge = FallbackJudge(null)
            backend.ignores("otto")
            backend.ignores("rose")
            askOtto("Otto, what time is it")
            askOtto("Rose, how are you", 8_000, 9_000)
            at(22_750) { CallEvent.Run(it, RunEvent.ApprovalRequested("rose", "card", "add an item")) }
            ticks(untilMs = 26_000)
            run(untilMs = 26_000)
        }
        assertEquals(listOf("otto", "rose"), call.backend.received.map { it.botId })
        assertTrue(call.speaker.spoken.single().text.endsWith("Approve it on the phone."))
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(1, call.actions.count { it.value is CallAction.CheckBeforeRepeating })
        assertTrue(Cue.DeliveryUncertain !in call.cueNames())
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
        // The approval is still read out (T-218): that is Otto asking, not a cue.
        assertEquals(listOf("Otto wants to add an item. Approve it on the phone.", "Added it."), call.speaker.spoken.map { it.text })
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

    // -- hands-free: the microphone is open while a cue sounds (T-213 x T-219) --------------------

    private fun handsFreeCall() = call(settings = CallSettings(handsFree = true)).apply { burooj.handsFree = true }

    // Hands-free the gate never shuts, so a cue is heard by the microphone like any sound in the room
    // (the echo canceller may or may not take it out). Taken as speech it would become a turn, whose
    // own "heard you" would then be heard too, and so on.
    @Test
    fun `speech that starts while a cue sounds is not taken as a turn`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 8_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            // The turn is sent at 2.55 s and "heard you" sounds from 2.59 s to 3.49 s; the recogniser
            // hears it as a stretch of speech.
            burooj.says("heard you", fromMs = 2_700, toMs = 3_300)
            run()
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
        assertEquals("one cue, not a chain of them", listOf(Cue.HeardYou), call.cueNames())
    }

    @Test
    fun `speech after the cue has ended is Burooj's`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 8_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("and the date", fromMs = 3_800, toMs = 4_600)
            run()
        }

        assertEquals(listOf("what time is it", "and the date"), call.backend.received.map { it.text })
    }

    @Test
    fun `a command phrase heard while a cue sounds is ignored`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 8_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            // A second thought the turn model calls unfinished: it stays open until its limit (3 s).
            burooj.says("and also", fromMs = 3_600, toMs = 4_000, turnModel = TurnModelSays.Incomplete)
            // Otto starts a tool at 4.2 s; "working" sounds from 4.24 s to 5.14 s, and the spotter
            // takes a piece of it for "send now".
            at(4_200) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            at(4_800) { CallEvent.KeywordHit(it, Keyword.SendNow) }
            run()
        }

        val second = call.backend.received[1]
        assertEquals("and also", second.text)
        assertTrue("the turn waited for its limit, not for the phrase in the cue (sent at ${second.at})", second.at > 6_500)
    }

    // The runtime always reports when a cue stops, but if a report were lost, a command phrase
    // must not stay muted for the rest of the call.
    @Test
    fun `a cue that never reports its end stops muting command phrases after a few seconds`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 20_000)
            at(500) { CallEvent.CueSounding(it, true, "Working on it.") }
            burooj.says("tell the depot the meeting moved", fromMs = 7_000, toMs = 8_000, turnModel = TurnModelSays.Incomplete)
            at(9_000) { CallEvent.KeywordHit(it, Keyword.SendNow) }
            run()
        }

        assertEquals("send now was taken", listOf("tell the depot the meeting moved"), call.backend.received.map { it.text })
        assertTrue("sent at the keyword, not at the turn model's limit (${call.backend.received.single().at})", call.backend.received.single().at <= 9_100)
    }

    // The phone's cue must not play over a phone call or another app's audio: the front holds the
    // cues from an interruption until the gate opens again (CuePlayerTest), and an interruption
    // shuts the gate (the engine sends what was heard, which says "heard you" to the player that is holding).
    @Test
    fun `an interruption sends what was heard and asks for its cue like any turn`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 2_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 1_800, turnModel = TurnModelSays.Incomplete)
            at(2_700) { CallEvent.TalkReleased(it) }
            run()
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
        assertEquals(listOf(Cue.HeardYou), call.cueNames())
    }

    // -- what Burooj says while a cue sounds is his, except the cue's own words (T-213 review of T-219) --

    @Test
    fun `a follow-up that starts while a cue sounds is kept, however long it runs`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            // "heard you" sounds from 2.59 s to 3.49 s; he carries on at 3.0 s for four seconds.
            burooj.says("and eggs and bread and remind me to call the depot at five", fromMs = 3_000, toMs = 7_000)
            run()
        }

        assertEquals(
            listOf("what time is it", "and eggs and bread and remind me to call the depot at five"),
            call.backend.received.map { it.text },
        )
    }

    @Test
    fun `the cue's own words heard back with his are taken out and his are kept`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("heard you remind me to call the depot", fromMs = 2_700, toMs = 3_900)
            run()
        }

        assertEquals(listOf("what time is it", "remind me to call the depot"), call.backend.received.map { it.text })
    }

    @Test
    fun `the cue's words at the end of his are taken out too`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("remind me to call the depot, heard you", fromMs = 2_700, toMs = 3_900)
            run()
        }

        assertEquals(listOf("what time is it", "remind me to call the depot,"), call.backend.received.map { it.text })
    }

    @Test
    fun `a cue the recogniser mishears is still not taken as a turn`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("hurt you", fromMs = 2_700, toMs = 3_300)
            run()
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
        assertEquals("no second turn, no second cue", listOf(Cue.HeardYou), call.cueNames())
    }

    // Speech that began before the cue is his, even if its words are the cue's: only speech that
    // started after the cue did can be its echo.
    @Test
    fun `speech that began before the cue is his even when it is the cue's words`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            // Otto starts a tool at 4.2 s: "working on it" sounds from 4.24 s. He began saying it at 4.1 s.
            at(4_200) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            burooj.says("working on it", fromMs = 4_100, toMs = 4_900)
            run()
        }

        assertEquals(listOf("what time is it", "working on it"), call.backend.received.map { it.text })
    }

    @Test
    fun `the same words that began after the cue did are its echo`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            at(4_200) { CallEvent.Run(it, RunEvent.Tool("otto", "t_1", "tududi_add", finished = false)) }
            burooj.says("working on it", fromMs = 4_300, toMs = 4_900)
            run()
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
    }

    // The spotter lags the speech by up to about 650 ms, so the hit for a phrase Burooj said before a
    // cue can arrive while the cue sounds. It is his command, not the cue's.
    @Test
    fun `a trailing hold on the spotter confirms while a cue sounds still holds the turn`() {
        val call = handsFreeCall().apply {
            burooj.says("tell the depot the meeting moved, hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
            // Another turn's "working" starts to sound at 2.6 s, before the spotter's hit at 2.7 s.
            at(2_600) { CallEvent.CueSounding(it, true, "Working on it.") }
            at(2_700) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
            at(3_500) { CallEvent.CueSounding(it, false, "Working on it.") }
            burooj.says("to Thursday at ten", fromMs = 6_000, toMs = 7_000, turnModel = TurnModelSays.Complete)
            run()
        }

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
        assertTrue("held until he carried on", call.backend.received.single().at > 7_000)
    }

    // -- an echo leaves no trace (Opus on efd7d1f) ----------------------------------------------------

    // The echo of a cue is a finished sentence, so the turn model calls it complete: it must not end
    // a turn Burooj has only paused.
    @Test
    fun `an echo that is all the cue's words does not end a turn Burooj has only paused`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 20_000)
            burooj.says("remind me to call", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
            // "done" from an earlier job sounds from 2.8 s to 3.7 s, and the microphone hears it.
            at(2_800) { CallEvent.CueSounding(it, true, "Done.") }
            at(3_700) { CallEvent.CueSounding(it, false, "Done.") }
            burooj.says("done", fromMs = 2_900, toMs = 3_300, turnModel = TurnModelSays.Complete)
            burooj.says("the depot at five", fromMs = 4_200, toMs = 5_200, turnModel = TurnModelSays.Complete)
            run()
        }

        assertEquals(listOf("remind me to call the depot at five"), call.backend.received.map { it.text })
    }

    @Test
    fun `an echo that is all the cue's words does not undo a hold on`() {
        val call = handsFreeCall().apply {
            burooj.says("tell the depot the meeting moved, hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
            at(2_700) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
            // Otto's "working on it" sounds at 5.9 s and the microphone hears it, 6.0 s to 6.6 s.
            at(5_900) { CallEvent.CueSounding(it, true, "Working on it.") }
            at(6_800) { CallEvent.CueSounding(it, false, "Working on it.") }
            burooj.says("working on it", fromMs = 6_000, toMs = 6_600, turnModel = TurnModelSays.Complete)
            burooj.says("to Thursday at ten", fromMs = 12_000, toMs = 13_000, turnModel = TurnModelSays.Complete)
            run()
        }

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
    }

    // A leak the recogniser only half catches ("you") is still a stretch of speech to the bot, once.
    // It must not make the phone say "heard you" again, which would be heard again, and so on.
    @Test
    fun `a leak that comes back with every cue does not make the cues chain`() {
        val call = handsFreeCall().apply {
            leak = "you"
            backend.answers("otto", "It's twenty past three.", afterMs = 1_500)
            backend.answers("otto", "I'm not sure what you mean.", afterMs = 1_500)
            backend.answers("otto", "Again?", afterMs = 1_500)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            run(untilMs = 60_000)
        }

        assertEquals("one cue, for the one turn Burooj said", listOf(Cue.HeardYou), call.cueNames())
        assertEquals("the stray word went to the bot once", listOf("what time is it", "you"), call.backend.received.map { it.text })
    }

    // A late report still has the timestamp taken just before the track played.
    @Test
    fun `an echo is still taken out when the cue's report arrives late`() {
        val call = handsFreeCall().apply {
            cueReportDelayMs = 700
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("heard you", fromMs = 2_700, toMs = 3_300)
            run()
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
        assertEquals(listOf(Cue.HeardYou), call.cueNames())
    }

    @Test
    fun `his short sentence that starts with the cue's words keeps the rest`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("heard you wait", fromMs = 2_700, toMs = 3_500)
            run()
        }

        assertEquals(listOf("what time is it", "wait"), call.backend.received.map { it.text })
    }

    // Hydrogen H2 on efd7d1f: a stop report names its cue. If an older cue's stop was lost, the stop of a
    // later one must close the later one, or it stays "sounding" and takes his words for its echo.
    @Test
    fun `a stop report closes its own cue, not the first one left open`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 30_000)
            at(1_000) { CallEvent.CueSounding(it, true, "Done.") } // its stop report is lost
            at(2_000) { CallEvent.CueSounding(it, true, "Working on it.") }
            at(2_900) { CallEvent.CueSounding(it, false, "Working on it.") }
            // Long after "working on it" stopped: his own words, which happen to be its words.
            burooj.says("working on it", fromMs = 4_500, toMs = 5_200)
            run()
        }

        assertEquals(listOf("working on it"), call.backend.received.map { it.text })
    }

    // -- an echo changes no state at all (Haiku on 6d67de7) --------------------------------------------

    // His transcript is still on its way when the cue's echo starts: the echo must not undo what his
    // transcript sets, and the turn goes out on time.
    @Test
    fun `an echo that starts before his transcript arrives does not stall his turn`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Added it.", afterMs = 20_000)
            burooj.says("remind me to call the depot", fromMs = 1_000, toMs = 3_000, turnModel = TurnModelSays.Incomplete)
            // "no signal" sounds from 3.2 s; its echo starts at 3.36 s, before his transcript (3.55 s).
            at(3_200) { CallEvent.CueSounding(it, true, "No signal.") }
            at(4_100) { CallEvent.CueSounding(it, false, "No signal.") }
            burooj.says("no signal", fromMs = 3_360, toMs = 3_800, turnModel = TurnModelSays.Complete)
            run(untilMs = 20_000)
        }

        val sent = call.backend.received
        assertEquals(listOf("remind me to call the depot"), sent.map { it.text })
        // The turn model said unfinished, so the turn goes at its limit: 3 s after the pause at 3.0 s.
        assertEquals(6_000L, sent.single().at)
    }

    // A cue the player skipped (held, or not rendered) never reports, so its ask must not pair with the
    // next report of the same words and start that cue's window early.
    @Test
    fun `a cue the player skipped does not move the window of the next one`() {
        val call = handsFreeCall().apply {
            skipCuesBeforeMs = 1_500
            at(1_000) { CallEvent.Connectivity(it, online = false) } // "no signal", skipped
            at(2_000) { CallEvent.Connectivity(it, online = true) }
            // Said before the next "no signal" (3.0 s, sounding 3.04 s to 3.94 s), and the spotter's hit
            // lands while it sounds: his command.
            burooj.says("tell the depot the meeting moved, send now", fromMs = 2_500, toMs = 3_300, turnModel = TurnModelSays.Incomplete)
            at(3_000) { CallEvent.Connectivity(it, online = false) }
            at(3_400) { CallEvent.KeywordHit(it, Keyword.SendNow) }
            run(untilMs = 20_000)
        }

        val sent = call.backend.received.single()
        assertEquals("tell the depot the meeting moved", sent.text)
        assertTrue("sent by send now, not at the turn model's limit (${sent.at})", sent.at < 4_500)
    }

    // -- Opus on 6d67de7 (its cases R1 to R7) -------------------------------------------------------------

    /** A cue that sounds for 0.9 s from [from], and the recogniser hearing [heard] from it. */
    private fun CallTimeline.cueEcho(phrase: String, from: Long, heard: String, heardFrom: Long, heardTo: Long) {
        at(from) { CallEvent.CueSounding(it, true, phrase) }
        at(from + 900) { CallEvent.CueSounding(it, false, phrase) }
        burooj.stretch(heard, heardFrom, heardTo).forEach { (t, make) -> at(t, make) }
    }

    @Test
    fun `R1 an echo that starts while his last stretch is still being transcribed does not stall his turn`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Sure.", afterMs = 30_000)
            ticks(everyMs = 500, untilMs = 20_000)
            burooj.says("remind me to call the depot", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
            cueEcho("Done.", from = 2_320, heard = "done", heardFrom = 2_400, heardTo = 2_900)
            run(untilMs = 20_000)
        }

        assertEquals(listOf("remind me to call the depot"), call.backend.received.map { it.text })
    }

    @Test
    fun `R2 a hold on is kept when an echo starts while his hold on stretch is being transcribed`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Sure.", afterMs = 30_000)
            backend.answers("otto", "Sure.", afterMs = 30_000)
            ticks(everyMs = 500, untilMs = 20_000)
            burooj.says("tell the depot the meeting", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
            burooj.says("moved, hold on", fromMs = 3_000, toMs = 4_000)
            at(3_900) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
            cueEcho("Working on it.", from = 4_320, heard = "working on it", heardFrom = 4_400, heardTo = 4_900)
            burooj.says("to Thursday at ten", fromMs = 9_000, toMs = 10_000)
            run(untilMs = 20_000)
        }

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
    }

    // A leak that comes back with every cue, and a bot that uses a tool in every turn: the quiet turn
    // must not play "working" either, or the leak of that comes back as the next turn, at a backend
    // turn each.
    @Test
    fun `R3 a leak does not chain through the bot's working cue`() {
        val call = handsFreeCall().apply {
            leak = "you"
            // T-217: a leak heard over a reply ducks it and is put to the judge; the phone's rules answer, as in a call
            // with the chain off ("you" isn't "stop": the reply plays on).
            judge = FallbackJudge(null)
            repeat(10) { backend.answers("otto", "Done that.", afterMs = 2_000) }
            burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)
        }
        var seen = 0
        var t = 0L
        while (t < 60_000) { // Otto starts one tool in every turn it gets
            t += 50
            call.run(untilMs = t)
            if (call.backend.received.size > seen) {
                seen = call.backend.received.size
                val turn = "t_$seen"
                call.at(t + 300) { CallEvent.Run(it, RunEvent.Tool("otto", turn, "tududi_add", finished = false)) }
            }
        }

        // His one real turn has its own cues ("heard you", "working"), each leaking once: two stray
        // words, and then it stops (without the fix: ten, one more for every turn).
        assertEquals(listOf("add milk to the list", "you", "you"), call.backend.received.map { it.text })
        assertEquals("only his real turn is acknowledged and worked on", 1, call.cueNames().count { it == Cue.HeardYou })
        assertEquals(1, call.cueNames().count { it == Cue.Working })
    }

    @Test
    fun `R4 his yes during the approval cue is kept and sent`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Done.", afterMs = 20_000)
            cueEcho("Needs a yes or no.", from = 2_000, heard = "yes", heardFrom = 2_600, heardTo = 3_000)
            run(untilMs = 20_000)
        }

        assertEquals(listOf("yes"), call.backend.received.map { it.text })
    }

    // A skipped cue's ask must not stand for a later cue of the same words.
    private fun skippedThenAgain(skipped: Boolean) = handsFreeCall().apply {
        skipCuesBeforeMs = if (skipped) 30_000 else 0
        backend.answers("otto", "Sure.", afterMs = 100_000)
        at(1_000) { CallEvent.Connectivity(it, online = false) } // "no signal", skipped (or played)
        at(2_000) { CallEvent.Connectivity(it, online = true) }
        at(60_000) { CallEvent.Connectivity(it, online = false) } // "no signal" again: plays, sounding 60.04 s to 60.94 s
        burooj.says("tell the depot the meeting moved, hold on", fromMs = 59_000, toMs = 60_000, turnModel = TurnModelSays.Complete)
        // The spotter's hit comes after the cue's stop report (60.94 s): the stale window of the skipped
        // cue is the only thing that could make it an echo's.
        at(61_200) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        burooj.says("to Thursday at ten", fromMs = 65_000, toMs = 66_000, turnModel = TurnModelSays.Complete)
        run(untilMs = 100_000)
    }

    @Test
    fun `R6 a skipped cue long ago does not take his hold on for the next one's voice`() {
        val call = skippedThenAgain(skipped = true)

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
    }

    @Test
    fun `R6 control the same without a skipped cue holds`() {
        val call = skippedThenAgain(skipped = false)

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
    }

    // A follow-up of his that begins while "heard you" sounds is a real turn: it gets its "heard you".
    @Test
    fun `R7 a real follow-up that starts during a cue is acknowledged`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            backend.answers("otto", "Added.", afterMs = 20_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            burooj.says("and remind me to buy milk tomorrow", fromMs = 3_000, toMs = 4_500)
            run(untilMs = 30_000)
        }

        assertEquals(listOf("what time is it", "and remind me to buy milk tomorrow"), call.backend.received.map { it.text })
        assertEquals("both turns were acknowledged", listOf(Cue.HeardYou, Cue.HeardYou), call.cueNames())
    }

    // -- the last round (Haiku and Opus on 43c2231) ----------------------------------------------------

    // A quiet turn (likely a cue's echo) emits no cue at all: a refused or unanswered one plays no "no
    // signal", whose leak would be the next quiet turn, for as long as the backend keeps failing.
    @Test
    fun `S3 a leak does not chain through no signal when the backend refuses every turn`() {
        val call = handsFreeCall().apply {
            leak = "you"
            repeat(80) { backend.refuses("otto") }
            burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)
            run(untilMs = 60_000)
        }

        val noSignals = call.cueNames().count { it == Cue.NoSignal }
        assertTrue("no signal cues: $noSignals, turns sent: ${call.backend.received.size}", noSignals <= 2 && call.backend.received.size <= 3)
    }

    @Test
    fun `S3b a leak does not chain through an uncertain delivery cue when the backend never answers`() {
        val call = handsFreeCall().apply {
            leak = "you"
            repeat(40) { backend.ignores("otto") }
            ticks(everyMs = 1_000, untilMs = 300_000)
            burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)
            run(untilMs = 300_000)
        }

        assertEquals(1, call.cueNames().count { it == Cue.DeliveryUncertain })
        assertTrue("turns sent: ${call.backend.received.size}", call.backend.received.size <= 3)
    }

    @Test
    fun `S5 a leak does not chain through no signal when every turn fails`() {
        val call = handsFreeCall().apply {
            leak = "you"
            repeat(12) { backend.fails("otto", afterMs = 900) }
            burooj.says("add milk to the list", fromMs = 1_000, toMs = 2_000)
            run(untilMs = 60_000)
        }

        assertTrue("turns sent: ${call.backend.received.size}", call.backend.received.size <= 3)
    }

    // A cue the recogniser hears but writes nothing for is still a cue's echo: it must not clear a
    // waiting "hold on" or move the pause.
    @Test
    fun `S4 a blank echo during a hold on keeps the hold`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "Sure.", afterMs = 30_000)
            ticks(everyMs = 500, untilMs = 40_000)
            burooj.says("tell the depot the meeting moved", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
            burooj.says("hold on", fromMs = 2_500, toMs = 3_000)
            at(3_500) { CallEvent.CueSounding(it, true, "Working on it.") }
            at(4_400) { CallEvent.CueSounding(it, false, "Working on it.") }
            burooj.stretch("", 3_600, 4_100).forEach { (t, make) -> at(t, make) }
            burooj.says("to Thursday at ten", fromMs = 9_000, toMs = 10_000)
            run(untilMs = 40_000)
        }

        assertEquals(listOf("tell the depot the meeting moved to Thursday at ten"), call.backend.received.map { it.text })
    }

    // The player reported late, but the slower recognition still arrived after the report.
    @Test
    fun `S8c a report arriving 4 and a half seconds late with slow recognition still takes the echo out`() {
        val call = handsFreeCall().apply {
            leak = "heard you"
            cueReportDelayMs = 4_500
            burooj.sttMs = 5_000
            backend.answers("otto", "It's twenty past three.", afterMs = 30_000)
            burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
            run(untilMs = 40_000)
        }

        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
    }
}
