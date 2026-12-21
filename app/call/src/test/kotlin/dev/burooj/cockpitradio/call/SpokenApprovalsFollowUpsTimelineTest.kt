package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-345: the follow-ups to T-218's spoken approvals (#35's round-3 reviews), as timelines through the real call
 * engine (seam 1). A dark screen is said up front; a reading that wasn't heard is read again only after a pause; a
 * turn begun after a reading was cut, and before it is read again, isn't lost.
 */
class SpokenApprovalsFollowUpsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private val reading = "Otto wants to add 'buy cat food' to tududi. Yes or no?"

    private fun call(mode: CallMode = CallMode.Direct) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain = null)
        at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(), roster = listOf(otto), startedLocked = false) }
    }

    private fun CallTimeline.ottoAsksApproval(ms: Long = 5_000) =
        at(ms) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi")) }

    private fun CallTimeline.buroojSays(text: String, pressAt: Long) {
        burooj.says(text, fromMs = pressAt + 100, toMs = pressAt + 900)
        at(pressAt) { CallEvent.TalkPressed(it) }
        at(pressAt + 1_000) { CallEvent.TalkReleased(it) }
    }

    private fun CallTimeline.spoken() = speaker.spoken.map { it.text }

    // Items 2 and 3: on a call started unlocked, an approval read while locked invites only a no.
    private val lockedReading = "Otto wants to add 'buy cat food' to tududi. It needs the phone to approve. Say no to turn it down."
    // Read at 5.3 s, it plays out whole by about 12 s: an answer after it is pressed at 15 s.

    @Test
    fun `with the screen dark as the card is read, it invites only a no, and a no turns it down`() {
        val call = call().apply {
            at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
            ottoAsksApproval()
            buroojSays("no", pressAt = 15_000)
            run()
        }

        assertEquals(lockedReading, call.spoken().first())
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = false)), call.backend.cardAnswers)
        assertTrue("an answer, not a turn for the bot", call.backend.received.isEmpty())
    }

    @Test
    fun `a stray refusal after the whole locked approval can close that card`() {
        for (word in listOf("stop", "cancel", "don't")) {
            val call = call().apply {
                at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
                ottoAsksApproval()
                buroojSays(word, pressAt = 15_000)
                run()
            }
            assertEquals(word, listOf(CallAction.AnswerApproval("otto", "a_1", approved = false)), call.backend.cardAnswers)
            assertEquals(word, listOf(lockedReading, "Denied."), call.spoken())
            assertTrue(word, call.backend.received.isEmpty() && call.backend.stopped.isEmpty())
        }
    }

    @Test
    fun `a yes to a card read while the screen was dark approves nothing, even once the phone is unlocked`() {
        for (unlockAt in listOf<Long?>(null, 8_000, 14_000)) {
            val call = call().apply {
                at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
                ottoAsksApproval()
                unlockAt?.let { u -> at(u) { CallEvent.PhoneLocked(it, locked = false) } }
                buroojSays("yes", pressAt = 15_000)
                run()
            }

            assertEquals("unlocked at $unlockAt", emptyList<CallAction>(), call.backend.cardAnswers)
            assertEquals(
                "unlocked at $unlockAt",
                listOf(lockedReading, "I didn't approve it. The screen was off or locked when I asked. It's on the phone."),
                call.spoken(),
            )
            assertTrue("unlocked at $unlockAt: kept from the bot", call.backend.received.isEmpty())
        }
    }

    @Test
    fun `an unclear answer to a card read while the screen is dark is asked again, still inviting only a no`() {
        val call = call().apply {
            at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
            ottoAsksApproval()
            buroojSays("hmm maybe later", pressAt = 15_000)
            buroojSays("no", pressAt = 30_000)
            run()
        }

        assertEquals(listOf(lockedReading, lockedReading), call.spoken().take(2))
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = false)), call.backend.cardAnswers)
    }

    @Test
    fun `with the screen dark, a question is said to be on the phone, and even its no answers nothing`() {
        val call = call().apply {
            at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
            at(5_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "Delete the old list?", choices = listOf("Yes", "No"))) }
            buroojSays("no", pressAt = 10_000)
            run()
        }

        assertEquals(listOf("Otto asks: Delete the old list? Answer it on the phone."), call.spoken())
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
    }

    @Test
    fun `once the screen is on again, the next card is asked`() {
        val call = call().apply {
            at(3_000) { CallEvent.PhoneLocked(it, locked = true) }
            at(4_000) { CallEvent.PhoneLocked(it, locked = false) }
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            run()
        }

        assertEquals(reading, call.spoken().first())
        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
    }

    @Test
    fun `the screen goes dark before the first frame or during the reading then unlocks before yes`() {
        for (lockAt in listOf(5_500L, 7_000L)) {
            val call = call().apply {
                speaker.firstAudioMs = 1_200
                ottoAsksApproval()
                at(lockAt) { CallEvent.PhoneLocked(it, locked = true) }
                at(14_000) { CallEvent.PhoneLocked(it, locked = false) }
                buroojSays("yes", pressAt = 15_000)
                run()
            }

            assertTrue("locked at $lockAt", call.backend.cardAnswers.isEmpty())
            assertTrue(call.backend.received.isEmpty())
            // The synthetic speaker logs every synthesis request, even if cancelled.
            // Only a Started reading appears in the transcript.
            val prompt = call.transcript.single { it.text.startsWith("Otto wants to") }
            assertEquals(if (lockAt < 6_200) lockedReading else reading, prompt.text)
            assertTrue(call.spoken().last().contains("didn't approve it"))
        }
    }

    @Test
    fun `a question locked during the reading cannot be answered on unlock`() {
        val call = call().apply {
            at(5_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "Delete the old list?", choices = listOf("Yes", "No"))) }
            at(6_000) { CallEvent.PhoneLocked(it, locked = true) }
            at(12_000) { CallEvent.PhoneLocked(it, locked = false) }
            buroojSays("yes", pressAt = 15_000)
            run()
        }

        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.backend.received.isEmpty())
        assertTrue(call.spoken().last().contains("on the phone"))
    }

    @Test
    fun `a no still denies an approval the screen went dark during`() {
        val call = call().apply {
            ottoAsksApproval()
            at(6_000) { CallEvent.PhoneLocked(it, locked = true) }
            at(12_000) { CallEvent.PhoneLocked(it, locked = false) }
            buroojSays("no", pressAt = 15_000)
            run()
        }

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = false)), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
    }

    // Item 4 (Opus): a reading that wasn't heard (ducked under navigation, cut off) is read again after a pause, so it
    // doesn't talk over the prompt that cut it, and at most [SpokenApprovals.MAX_REASKS] times: never for ever.
    @Test
    fun `a reading cut short is read again only after a pause`() {
        val call = call().apply {
            speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading }
            ottoAsksApproval() // read at 5.3 s, cut at 6.3 s
            run(untilMs = 30_000)
        }

        val reads = call.speaker.spoken.filter { it.text == reading }.map { it.at }
        assertEquals(2, reads.size)
        assertTrue("read again at ${reads[1]}", reads[1] >= 6_300 + SpokenApprovals.REREAD_PAUSE_MS)
        assertTrue("a real pause, long enough for a navigation prompt: ${reads[1] - 6_300} ms", reads[1] - 6_300 >= 3_000)
    }

    @Test
    fun `a reading cut every time is left on the phone after its re-asks`() {
        val call = call().apply {
            repeat(5) { speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading } }
            ottoAsksApproval()
            ticks(untilMs = 60_000)
            run(untilMs = 60_000)
        }

        assertEquals(1 + SpokenApprovals.MAX_REASKS, call.spoken().count { it == reading })
        assertEquals("I'll leave that one on the phone.", call.spoken().last())
    }

    // Item 7 (Opus #3): a turn begun after the reading was cut, before it is read again, was lost.
    @Test
    fun `a turn begun after a reading was cut and before it is read again reaches the bot`() {
        val call = call().apply {
            speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading }
            ottoAsksApproval() // cut at 6.3 s
            buroojSays("what's on my list today", pressAt = 7_000)
            run(untilMs = 30_000)
        }

        assertEquals(listOf("what's on my list today"), call.backend.received.map { it.text })
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
    }

    @Test
    fun `a yes begun after a reading was cut answers nothing and stays from the bot, and the card is read again`() {
        val call = call().apply {
            speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading }
            ottoAsksApproval()
            buroojSays("yes", pressAt = 7_000)
            run(untilMs = 30_000)
        }

        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertTrue(call.backend.received.isEmpty())
        assertEquals(2, call.spoken().count { it == reading })
    }

    @Test fun interruptedDirectCardKeepsPossibleAnswersLocal() = gapAfterCut(CallMode.Direct)
    @Test fun interruptedLiveCardKeepsPossibleAnswersLocal() = gapAfterCut(CallMode.Live)

    private fun gapAfterCut(mode: CallMode) {
        val unrelated = "How’s dinner going?"
        for (line in listOf(unrelated, "yes", "\"yes\"", "“no”", "'yes'", "‘no’", "‘don’t’",
            "'go ahead' please", "Yes?", "No?", "Do it?", "yes？")) {
            val call = call(mode).apply {
                speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == reading }
                ottoAsksApproval() // cut at 6.3 s, before the question ends
                if (mode == CallMode.Live) liveVoice.answers("The rice is ready.")
                buroojSays(line, pressAt = 7_000)
                run(untilMs = 20_000)
            }
            val live = call.actions.mapNotNull { (it.value as? CallAction.SendToLiveVoice)?.text }
            assertEquals(line, if (mode == CallMode.Live && line == unrelated) listOf(line) else emptyList<String>(), live)
            assertEquals(line, if (mode == CallMode.Direct && line == unrelated) listOf(line) else emptyList<String>(),
                call.backend.received.map { it.text })
            assertTrue(line, call.backend.cardAnswers.isEmpty())
            assertEquals(line, 2, call.spoken().count { it == reading })
        }
    }

    // T-345 (c), Sonnet on #46: a question without choices takes any words as its answer, so nothing tells an answer
    // from talk in the gap. Words said there go to the bot as an ordinary turn, and the card is still read again.
    @Test
    fun `words begun after a free-text question's reading was cut go to the bot as a turn, and the card is read again`() {
        val asked = "Otto asks: What should I call the new list?"
        val call = call().apply {
            speaker.fails(ScriptedSpeaker.Failure.CutOff) { it == asked }
            at(5_000) { CallEvent.Run(it, RunEvent.QuestionAsked("otto", "q_1", "What should I call the new list?", emptyList(), false)) }
            buroojSays("groceries for the weekend", pressAt = 7_000)
            run(untilMs = 30_000)
        }

        assertEquals("an ordinary turn, not the answer", listOf("groceries for the weekend"), call.backend.received.map { it.text })
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(2, call.spoken().count { it == asked })
    }

    // T-345 item 9: the engine's tick is what lets the phone's own rule answer a card when the judge is slow. Without
    // it, a clear "yes" waits for a judge that may never come.
    @Test
    fun `when the judge is slow, the phone's own rule answers the card on the call's tick`() {
        val call = call().apply {
            judge = ScriptedJudge(latencyMs = 60_000).apply {
                answers(JudgeQuestion.YesOrNo::class.java, JudgeAnswer.YesOrNo.Yes)
                answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(null))
            }
            ottoAsksApproval()
            buroojSays("yes", pressAt = 10_000)
            ticks(untilMs = 30_000)
            run(untilMs = 30_000)
        }

        val answer = call.actions.single { it.value is CallAction.AnswerApproval }
        assertEquals(CallAction.AnswerApproval("otto", "a_1", approved = true), answer.value)
        assertTrue("answered within the judge's time limit, at ${answer.at}", answer.at <= 11_300 + CallEngine.JUDGE_TIMEOUT_MS + 1_000)
    }
}
