package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-218: a bot's approval or question is read out in the bot's own voice, Burooj answers it by speaking, and
 * the answer goes back to the card, as timelines (seam 1). The judge is the call's real one: no chain (its
 * default, off), so the phone's own rules ([YesOrNoRules]) decide what a clear yes or no is.
 */
class SpokenApprovalsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val rose = CallBot("rose", "Rose", voice = "af_bella")

    private fun call(locked: Boolean = false, settings: CallSettings = CallSettings()) =
        CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain = null)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto, rose), startedLocked = locked) }
        }

    /** Otto asks to add an item to tududi at [ms]. */
    private fun CallTimeline.ottoAsksApproval(ms: Long = 5_000, id: String = "a_1", text: String = "add 'buy cat food' to tududi") =
        at(ms) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", id, text)) }

    /** One push-to-talk turn, pressed at [pressAt] and released a second later. */
    private fun CallTimeline.buroojSays(text: String, pressAt: Long) {
        burooj.says(text, fromMs = pressAt + 100, toMs = pressAt + 900)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(pressAt + 1_000) { CallEvent.TalkReleased(it) }
    }

    private fun CallTimeline.spoken() = speaker.spoken.map { it.text }

    @Test fun aDisputeDuringSynthesisWithdrawsOnlyTheUnstartedPrompt() {
        withdrawnPrompt(lockedQuestion = false)
        withdrawnPrompt(lockedQuestion = true)
    }

    private fun withdrawnPrompt(lockedQuestion: Boolean) {
        val call = call().apply {
            at(4_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "run", "first")) }
            if (lockedQuestion) at(4_900) { CallEvent.PhoneLocked(it, locked = true) }
            at(5_000) { CallEvent.Run(it, if (lockedQuestion)
                RunEvent.QuestionAsked("otto", "old", "When should I send a draft?", turnId = "run")
                else RunEvent.ApprovalRequested("otto", "old", "send a draft", turnId = "run")) }
            if (lockedQuestion) at(5_150) { CallEvent.PhoneLocked(it, locked = false) }
            // The first audio would start at 5.30 s.
            at(5_100) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "run", "other")) }
            at(5_200) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "new", "set a timer", turnId = "timer")) }
            buroojSays("yes", pressAt = 10_000)
            run(untilMs = 15_000)
        }
        val stale = call.actions.mapNotNull { it.value as? CallAction.Speak }.single { "send a draft" in it.text }
        assertEquals(lockedQuestion, "Answer it on the phone" in stale.text)
        assertTrue(!stale.beginPlayback())
        assertTrue(call.events.filterIsInstance<CallEvent.Playback>().none {
            it.utteranceId == stale.utteranceId && it.state == PlaybackState.Started
        })
        assertTrue(call.transcript.none { it.text == stale.text })
        assertEquals(1, call.transcript.count { "wants to set a timer" in it.text })
        assertEquals(listOf(CallAction.AnswerApproval("otto", "new", true)), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `a clear yes approves once, and the yes never reaches the bot`() {
        val call = call().apply {
            ottoAsksApproval()
            ottoAsksApproval(ms = 5_500) // the stream replays it after a reconnect
            buroojSays("yes", pressAt = 10_000)
            buroojSays("yes, go ahead", pressAt = 20_000) // the card has closed: this one is a turn for Otto
            run()
        }

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertEquals("Otto wants to add 'buy cat food' to tududi. Yes or no?", call.speaker.spoken.first().text)
        assertEquals("af_heart", call.speaker.spoken.first().voice) // as the bot that asked
        assertEquals(1, call.spoken().count { it.endsWith("Yes or no?") })
        assertEquals(listOf("yes, go ahead"), call.backend.received.map { it.text })
        assertTrue(call.transcript.any { it.speaker == Speaker.Burooj && it.text == "yes" })
    }

    @Test
    fun `a mumble asks again, and the yes after it approves`() {
        val call = call().apply {
            ottoAsksApproval()
            buroojSays("um, hmm", pressAt = 10_000)
            buroojSays("yes", pressAt = 20_000)
            run()
        }

        assertEquals(
            listOf(
                "Otto wants to add 'buy cat food' to tududi. Yes or no?",
                "Sorry, was that a yes or a no? Otto wants to add 'buy cat food' to tududi.",
                "Approved.",
            ),
            call.spoken(),
        )
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `answers that stay unclear leave the approval on the phone, and later turns go to the bot`() {
        val call = call().apply {
            ottoAsksApproval()
            buroojSays("maybe", pressAt = 10_000)
            buroojSays("yes no", pressAt = 20_000)
            buroojSays("I guess so", pressAt = 30_000)
            buroojSays("what's on my list", pressAt = 40_000)
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("I'll leave that one on the phone.", call.spoken().last())
        assertEquals(listOf("what's on my list"), call.backend.received.map { it.text })
    }

    @Test
    fun `a no denies`() {
        val call = call().apply {
            ottoAsksApproval()
            buroojSays("no, don't", pressAt = 10_000)
            run()
        }

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = false)), call.backend.cardAnswers)
        assertEquals("Denied.", call.spoken().last())
    }

    @Test
    fun `the judge, not the phone's rules, decides when it answers`() {
        val call = call().apply {
            judge = ScriptedJudge().apply { answers(JudgeQuestion.YesOrNo::class.java, JudgeAnswer.YesOrNo.Yes) }
            ottoAsksApproval()
            buroojSays("mm-hm", pressAt = 10_000)
            run()
        }

        assertEquals(JudgeQuestion.YesOrNo("mm-hm"), (call.judge as ScriptedJudge).asked.single())
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
    }

    @Test
    fun `a question with choices is answered by speech`() {
        val call = call().apply {
            at(5_000) {
                CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "Which shift should I log today?",
                    choices = listOf("Afternoon 12-5", "Evening 5-9", "Full day")))
            }
            buroojSays("the evening one", pressAt = 12_000)
            run()
        }

        assertEquals(
            listOf("Otto asks: Which shift should I log today? Afternoon 12-5, Evening 5-9, or Full day?", "Got it: Evening 5-9."),
            call.spoken(),
        )
        assertEquals(listOf(CallAction.AnswerQuestion("otto", "q_1", "Evening 5-9")), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `an open question takes Burooj's words, and a choice nobody said asks again`() {
        val call = call().apply {
            at(5_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "What should I call the list?")) }
            buroojSays("weekend errands", pressAt = 10_000)
            at(15_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_2", "Which list?", choices = listOf("Home", "Work"))) }
            buroojSays("the blue one", pressAt = 20_000)
            buroojSays("work", pressAt = 30_000)
            run()
        }

        assertEquals(
            listOf(CallAction.AnswerQuestion("otto", "q_1", "weekend errands"), CallAction.AnswerQuestion("otto", "q_2", "Work")),
            call.backend.cardAnswers,
        )
        assertTrue(call.spoken().contains("Sorry, which one? Home or Work?"))
        assertEquals("Got it: Work.", call.spoken().last())
    }

    @Test
    fun `a call started on a locked phone reads approvals and questions out but never answers one`() {
        val call = call(locked = true).apply {
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            at(15_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "Delete the old list?", choices = listOf("Yes", "No"))) }
            buroojSays("yes", pressAt = 20_000)
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.actions.none { it.value is CallAction.AnswerApproval || it.value is CallAction.AnswerQuestion })
        assertEquals(
            listOf(
                "Otto wants to add 'buy cat food' to tududi. Approve it on the phone.",
                "Otto asks: Delete the old list? Answer it on the phone.",
            ),
            call.spoken(),
        )
        // Said as a turn, as any line is: Radio hands a spoken turn to Hermes Agent as literal text, never as an
        // approval (the plugin's voice_turn handling).
        assertEquals(listOf("yes", "yes"), call.backend.received.map { it.text })
    }

    @Test
    fun `a no after a phone-only approval on a locked start can reach the bot as a turn`() {
        val call = call(locked = true).apply {
            ottoAsksApproval()
            buroojSays("no", pressAt = 10_000)
            run()
        }

        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(listOf("no"), call.backend.received.map { it.text })
    }

    @Test
    fun `a yes for an approval that closed while the judge decided is not sent`() {
        val call = call().apply {
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            // The turn is sent at 11 250 and the judge answers 400 ms later; Burooj tapped Deny on the phone first.
            at(11_400) { CallEvent.Run(it, RunEvent.CardClosed("otto", "a_1")) }
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
    }

    @Test
    fun `a yes meant for one approval never answers the one that replaced it`() {
        val call = call().apply {
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            at(11_400) { CallEvent.Run(it, RunEvent.CardClosed("otto", "a_1")) }
            ottoAsksApproval(ms = 11_500, id = "a_2", text = "run rm -r /tmp/old")
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("Otto wants to run rm -r /tmp/old. Yes or no?", call.spoken().last())
    }

    @Test
    fun `an answer Hermes Agent refuses is said, and the approval stays on the phone`() {
        val call = call().apply {
            backend.refusesAnswers = true
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals(1, call.backend.cardAnswers.size)
        assertEquals("That didn't go through. It's on the phone.", call.spoken().last())
        assertTrue("Approved." !in call.spoken())
    }

    @Test
    fun `an approval answered on the phone while it is read out is not answered again`() {
        val call = call().apply {
            ottoAsksApproval()
            at(6_000) { CallEvent.Run(it, RunEvent.CardClosed("otto", "a_1", answer = "once")) }
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(listOf("yes"), call.backend.received.map { it.text })
        assertTrue("Approved." !in call.spoken())
    }

    @Test
    fun `an approval too long to read out whole stays on the phone`() {
        val call = call().apply {
            ottoAsksApproval(text = "")
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("Otto needs your OK for something I can't read out. It's on the phone.", call.spoken().first())
        assertEquals(listOf("yes"), call.backend.received.map { it.text })
    }

    @Test
    fun `a run waiting on Burooj's answer is not given up on`() {
        val call = call().apply {
            backend.ignores("otto")
            buroojSays("add cat food to my list", pressAt = 1_000)
            at(3_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }
            ottoAsksApproval()
            ticks(untilMs = 250_000)
            run(untilMs = 250_000)
        }

        assertTrue(call.actions.none { it.value is CallAction.NoAnswer })
    }

    @Test
    fun `hands-free, a yes after the question approves`() {
        val call = call(settings = CallSettings(handsFree = true)).apply {
            burooj.handsFree = true
            ottoAsksApproval()
            burooj.says("yes", fromMs = 10_000, toMs = 10_400)
            ticks(untilMs = 20_000)
            run(untilMs = 20_000)
        }

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
    }

    // Opus's three probes (#35 review): speech from before the read-out finished is never the answer ---------------

    @Test
    fun `push-to-talk, an approval that arrives mid-sentence is not answered by that sentence`() {
        val call = call().apply {
            burooj.says("okay, and add milk too", fromMs = 4_100, toMs = 4_900)
            at(4_000) { CallEvent.TalkPressed(it) }
            ottoAsksApproval(ms = 4_500)
            at(5_000) { CallEvent.TalkReleased(it) }
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(listOf("okay, and add milk too"), call.backend.received.map { it.text })
        // Read out once his turn is over, never over it.
        val readOut = call.speaker.spoken.single { it.text.endsWith("Yes or no?") }
        assertTrue(readOut.at > 5_000)
    }

    @Test
    fun `hands-free, a sentence that ended just before the approval is not its answer`() {
        val call = call(settings = CallSettings(handsFree = true)).apply {
            burooj.handsFree = true
            burooj.says("yes, sounds good", fromMs = 4_300, toMs = 4_900)
            ottoAsksApproval(ms = 5_000)
            ticks(untilMs = 20_000)
            run(untilMs = 20_000)
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(listOf("yes, sounds good"), call.backend.received.map { it.text })
    }

    @Test
    fun `a yes said over the read-out, cutting it, is not an answer, and the approval is read again`() {
        val call = call().apply {
            ottoAsksApproval(ms = 5_000)
            burooj.says("yes", fromMs = 5_400, toMs = 5_900)
            at(5_300) { CallEvent.TalkPressed(it) }
            at(6_300) { CallEvent.TalkReleased(it) }
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty()) // nor a turn for Otto: it was said to the card
        assertEquals(2, call.spoken().count { it == "Otto wants to add 'buy cat food' to tududi. Yes or no?" })
        assertTrue(call.transcript.any { it.speaker == Speaker.Burooj && it.text == "yes" })
    }

    @Test
    fun `a yes after the read-out finished, once it was read again, approves`() {
        val call = call().apply {
            ottoAsksApproval(ms = 5_000)
            buroojSays("yes", pressAt = 5_300) // over the read-out
            buroojSays("yes", pressAt = 20_000) // after it was read again
            run()
        }

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
    }

    // What the call says never cuts what it is saying (Codex, #35) ------------------------------------------------

    @Test
    fun `a confirmation waits for quiet, and the next approval is read only after it`() {
        val call = call().apply {
            ottoAsksApproval(ms = 5_000, id = "a_1")
            ottoAsksApproval(ms = 5_100, id = "a_2", text = "run touch /tmp/b")
            buroojSays("yes", pressAt = 10_000)
            buroojSays("no", pressAt = 25_000)
            run()
        }

        assertEquals(
            listOf(
                "Otto wants to add 'buy cat food' to tududi. Yes or no?",
                "Approved.",
                "Otto wants to run touch /tmp/b. Yes or no?",
                "Denied.",
            ),
            call.spoken(),
        )
        // Each line starts after the one before it has finished (60 ms a character in the scripted speaker).
        call.speaker.spoken.zipWithNext().forEach { (before, after) ->
            assertTrue("\"${after.text}\" cut \"${before.text}\"", after.at >= before.at + before.text.length * 60)
        }
        assertEquals(
            listOf(CallAction.AnswerApproval("otto", "a_1", approved = true), CallAction.AnswerApproval("otto", "a_2", approved = false)),
            call.backend.cardAnswers,
        )
    }

    @Test
    fun `a run waiting on an approval the call could only announce is not given up on`() {
        val call = call().apply {
            backend.ignores("otto")
            buroojSays("clean up my temp files", pressAt = 1_000)
            at(3_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }
            ottoAsksApproval(text = "") // too long to read: it's on the phone
            ticks(untilMs = 250_000)
            run(untilMs = 250_000)
        }

        assertTrue(call.actions.none { it.value is CallAction.NoAnswer })
    }

    @Test
    fun `another bot's approval waits on the phone`() {
        val call = call().apply {
            at(5_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("rose", "a_9", "send an email")) }
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(listOf("yes"), call.backend.received.map { it.text })
    }

    // #35 round 3 (Opus 1, Sonnet 1 and 6): only a reading that played out whole was heard ----------------------------

    private val reading = "Otto wants to add 'buy cat food' to tududi. Yes or no?"

    @Test
    fun `a reading that never played is not heard, so a yeah after it approves nothing, and the card is read again`() {
        val call = call().apply {
            // Another app has the audio: nothing plays, and the old front reported the end as Finished (Opus's P1).
            speaker.fails(ScriptedSpeaker.Failure.FinishedUnheard) { it == reading }
            ottoAsksApproval(ms = 5_000)
            buroojSays("yeah", pressAt = 8_300) // three seconds after the failed reading
            run(untilMs = 12_000)
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.spoken().count { it == reading } >= 1) // read again, and this time heard

        call.apply {
            buroojSays("yes", pressAt = 25_000)
            run()
        }
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
    }

    @Test
    fun `a reading cut off partway is read again, and a yes after the whole of it approves`() {
        val call = call().apply {
            // The output goes a second into the reading (a Bluetooth drop): the front reports a stop.
            speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading }
            ottoAsksApproval(ms = 5_000)
            // Cut at 6.3 s; read again after the pause (T-345), from 10.3 s to 13.6 s.
            buroojSays("yes", pressAt = 16_000)
            run()
        }

        assertEquals(2, call.spoken().count { it == reading })
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    @Test
    fun `a reading that keeps failing is left on the phone, not read for ever`() {
        val call = call().apply {
            repeat(5) { speaker.fails(ScriptedSpeaker.Failure.FinishedUnheard) { it == reading } }
            ottoAsksApproval(ms = 5_000)
            ticks(untilMs = 30_000)
            run(untilMs = 30_000)
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals("I'll leave that one on the phone.", call.spoken().last())
    }

    // Hands-free (Sonnet 2): never read over his turn; his speech over a reading answers nothing --------------------

    @Test
    fun `hands-free, an approval that arrives mid-turn is read only once his turn is over`() {
        val call = call(settings = CallSettings(handsFree = true)).apply {
            burooj.handsFree = true
            burooj.says("tell me what the weather does tomorrow and then the day after", fromMs = 4_000, toMs = 7_000)
            ottoAsksApproval(ms = 5_000)
            ticks(untilMs = 20_000)
            run(untilMs = 20_000)
        }

        val readOut = call.speaker.spoken.first { it.text == reading }
        assertTrue("read at ${readOut.at}, over his turn", readOut.at > 7_000)
        assertEquals(listOf("tell me what the weather does tomorrow and then the day after"), call.backend.received.map { it.text })
    }

    @Test
    fun `hands-free, a yes begun over the reading approves nothing, and one after it does`() {
        val call = call(settings = CallSettings(handsFree = true)).apply {
            burooj.handsFree = true
            ottoAsksApproval(ms = 5_000)
            burooj.says("yes", fromMs = 6_000, toMs = 6_400) // the reading plays from 5.3 s to 8.6 s
            burooj.says("yes", fromMs = 12_000, toMs = 12_400)
            ticks(untilMs = 30_000)
            run(untilMs = 11_000)
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())

        call.run(untilMs = 30_000)
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    // Sonnet 3: a question whose choices are Yes and No is an approval in all but name ----------------------------

    @Test
    fun `a yes or no question takes only a clear yes or no`() {
        val call = call().apply {
            at(5_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "Delete the old list?", choices = listOf("Yes", "No"))) }
            buroojSays("yes but wait", pressAt = 10_000)
            buroojSays("yes please read it again", pressAt = 20_000)
            buroojSays("yes", pressAt = 30_000)
            run()
        }

        assertEquals(
            listOf(
                "Otto asks: Delete the old list? Yes or No?",
                "Sorry, was that a yes or a no? Delete the old list?",
                "Sorry, was that a yes or a no? Delete the old list?",
                "Got it: Yes.",
            ),
            call.spoken(),
        )
        assertEquals(listOf(CallAction.AnswerQuestion("otto", "q_1", "Yes")), call.backend.cardAnswers)
    }

    // The lock at answer time (orchestrator's call, T-309 story 28) -----------------------------------------------

    @Test
    fun `an answer the phone refuses because it locked since the call began is not taken, and the card stays open`() {
        val call = call().apply {
            backend.phoneLockedAtAnswer = true
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals("The phone is locked, so I didn't answer. It's on the phone.", call.spoken().last())
        assertTrue(call.spoken().none { it == "Approved." })
        assertTrue(call.backend.received.isEmpty())
    }

    // Sonnet 4: a card whose close never arrives holds the call only as long as the card itself can wait -----------

    @Test
    fun `a card whose close is lost stops holding its run once the card's own wait is over`() {
        val call = call().apply {
            backend.ignores("otto")
            buroojSays("clean up my temp files", pressAt = 1_000)
            at(3_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "call-1-turn-1")) }
            ottoAsksApproval(text = "") // announced only; its close never reaches the call
            ticks(untilMs = 590_000)
            run(untilMs = 590_000)
        }

        val given = call.actions.filter { it.value is CallAction.NoAnswer }.map { it.at }
        assertEquals(1, given.size)
        assertTrue("given up at ${given.single()}", given.single() > 5_000 + SpokenApprovals.CARD_WAIT_MS)
    }
}
