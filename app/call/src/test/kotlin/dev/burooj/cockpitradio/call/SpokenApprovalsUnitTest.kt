package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-218: [SpokenApprovals] on its own, for what a timeline can't reach directly. */
class SpokenApprovalsUnitTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")
    private var said = 0

    private val cards = SpokenApprovals("call-1", object : SpokenApprovals.Mouth {
        override fun say(at: Long, bot: CallBot, text: String, reading: Boolean) = listOf<CallAction>(CallAction.Speak("say-${++said}", text, bot.voice))
        override fun cue(cue: Cue) = emptyList<CallAction>()
    }).apply { startedLocked = false }

    /** Read the card out and let its reading play out whole; returns the end time. */
    private fun readOut(at: Long): Long {
        val id = cards.quiet(at).filterIsInstance<CallAction.Speak>().single().utteranceId
        cards.playback(at + 300, id, PlaybackState.Started)
        cards.playback(at + 3_000, id, PlaybackState.Finished)
        return at + 3_000
    }

    private fun approval(id: String) = RunEvent.ApprovalRequested("otto", id, "run touch /tmp/$id")

    @Test fun disputedOwnershipRetiresBothTheReadingAndAnyPendingAnswer() {
        for (judging in listOf(false, true)) for (silent in listOf(false, true)) {
            var owner = "old"
            val prompts = SpokenApprovals("reset", object : SpokenApprovals.Mouth {
                override fun say(at: Long, bot: CallBot, text: String, reading: Boolean) =
                    listOf<CallAction>(CallAction.Speak("prompt-" + ++said, text, bot.voice))
                override fun cue(cue: Cue) = emptyList<CallAction>()
            }) { _, id, _, _ -> id == owner }.apply { startedLocked = false }
            prompts.replaced(100, "otto", "email", null)
            prompts.requested(200, otto, approval("a").copy(turnId = "old"))
            prompts.requested(300, otto, approval("b").copy(turnId = "timer"))
            fun read(at: Long) {
                val id = prompts.quiet(at).filterIsInstance<CallAction.Speak>().single().utteranceId
                prompts.playback(at + 100, id, PlaybackState.Started)
                prompts.playback(at + 900, id, PlaybackState.Finished)
            }
            fun yes(at: Long) = prompts.heard(at, "yes", at - 100)!!.filterIsInstance<CallAction.AskJudge>().single()
            read(1_000)
            val stale = if (judging) yes(2_500) else null
            owner = "timer"
            prompts.recheckOwner(3_000, "otto")
            if (stale != null) assertTrue(prompts.judged(3_100, stale.questionId, JudgeAnswer.YesOrNo.Yes)!!.isEmpty())
            else if (!silent) assertTrue(prompts.reaskAfterRoomSpeech(3_100, 2_900)!!.isEmpty())
            read(4_000)
            assertEquals(null, prompts.reaskAfterRoomSpeech(5_500, 5_400))
            val fresh = yes(5_500)
            assertEquals(listOf(CallAction.AnswerApproval("otto", "b", true)),
                prompts.judged(5_600, fresh.questionId, JudgeAnswer.YesOrNo.Yes)!!.filterIsInstance<CallAction.AnswerApproval>())
        }
    }

    @Test fun aRoomInterruptionStillConsumesTheNextTurnAcrossCards() {
        cards.requested(100, otto, approval("previous"))
        cards.requested(200, otto, approval("next"))
        readOut(500)
        cards.otherVoice(3_600, 3_800)
        cards.closed(4_000, "otto", "previous", null)
        val heard = readOut(5_000)
        assertTrue(cards.reaskAfterRoomSpeech(heard + 500, heard + 200, farewell = true)!!.isEmpty())
        assertEquals(null, cards.reaskAfterRoomSpeech(heard + 1_000, heard + 800))
    }

    @Test fun aLateVoiceCheckOnlyProtectsSpeechOverlappingTheClosedCard() {
        for (restart in listOf(false, true)) for (overlap in listOf(false, true)) {
            val id = "old-" + ++said
            cards.requested(100, otto, approval(id))
            readOut(500)
            if (restart) cards.restarted(4_000, "otto") else cards.closed(4_000, "otto", id, null)
            // A second card can come and go during recognition. Speech
            // in the gap must not be counted as an interruption of either.
            val next = "next-" + ++said
            cards.requested(4_300, otto, approval(next))
            cards.quiet(4_400)
            cards.closed(4_500, "otto", next, null)
            cards.otherVoice(if (overlap) 3_900 else 4_001, 4_200)
            val held = cards.reaskAfterRoomSpeech(6_000, 5_500) { true }
            assertEquals(overlap, held != null)
            assertEquals(null, cards.reaskAfterRoomSpeech(7_000, 6_500))
        }
    }

    @Test fun aCutReadingEndsAtTheCutEvenWhenTheCardClosesLater() {
        for (closed in listOf(false, true)) for (overlap in listOf(false, true)) {
            val id = "cut-" + ++said
            cards.requested(100, otto, approval(id))
            val reading = cards.quiet(500).filterIsInstance<CallAction.Speak>().single().utteranceId
            cards.playback(600, reading, PlaybackState.Started)
            cards.playback(1_000, reading, PlaybackState.Stopped)
            if (closed) cards.closed(1_100, "otto", id, null)
            cards.otherVoice(if (overlap) 900 else 1_001, 1_200)
            if (!closed) cards.closed(1_300, "otto", id, null)
            val held = cards.reaskAfterRoomSpeech(2_000, 1_500) { true }
            assertEquals(overlap, held != null)
        }
    }

    @Test fun audioThatOutlastsAClosedCardProtectsPrivacyButCannotArmAnAnswer() {
        for (end in listOf(PlaybackState.Finished, PlaybackState.Stopped)) for (overlap in listOf(false, true)) {
            val id = "closed-" + ++said
            cards.requested(100, otto, approval(id))
            val speech = cards.quiet(500).filterIsInstance<CallAction.Speak>().single()
            assertTrue(speech.beginPlayback())
            cards.closed(700, "otto", id, null)
            assertTrue(!cards.withdrawStaleReading()) // first write won before its callback
            cards.startedReading(speech.utteranceId)
            cards.playback(600, speech.utteranceId, PlaybackState.Started)
            cards.playback(1_000, speech.utteranceId, end)
            assertEquals(null, cards.heard(1_200, "yes", 1_100))
            cards.otherVoice(if (overlap) 900 else 1_001, 1_200)
            assertEquals(overlap, cards.reaskAfterRoomSpeech(2_000, 1_500) { true } != null)
        }
    }

    @Test fun aLegacyCardCanLoseItsRunWhileYesIsBeingJudged() {
        cards.replaced(100, "otto", "email", "old")
        cards.requested(200, otto, approval("late").copy(turnId = "rival"))
        val heard = readOut(500)
        val judge = cards.heard(heard + 500, "yes", heard + 200)!!.filterIsInstance<CallAction.AskJudge>().single()
        assertTrue(cards.rivalRun("otto", "email", "rival"))
        cards.recheckOwner(heard + 600, "otto")
        assertTrue(cards.judged(heard + 700, judge.questionId, JudgeAnswer.YesOrNo.Yes)!!.isEmpty())
        cards.requested(heard + 800, otto, RunEvent.QuestionAsked("otto", "which", "Which one?", turnId = "rival"))
        cards.requested(heard + 900, otto, approval("timer").copy(turnId = "other"))
        assertTrue(cards.quiet(heard + 1_000).filterIsInstance<CallAction.Speak>().single().text.contains("timer"))
    }

    @Test fun onlyAWithdrawnFirstReadingCanLetALaterCorrectionThrough() {
        for (audioWon in listOf(false, true)) for (room in listOf(false, true)) {
            for (from in listOf(null, 990L, 1_000L, 1_100L)) {
                val id = "run-" + ++said
                cards.requested(100, otto, approval(id).copy(turnId = id))
                val speech = cards.quiet(500).filterIsInstance<CallAction.Speak>().single()
                if (room) cards.otherVoice(600, 800)
                if (audioWon) assertTrue(speech.beginPlayback()) // Started still in flight
                cards.excludeRun("otto", id)
                cards.recheckOwner(1_000, "otto")
                assertEquals(!audioWon, cards.withdrawStaleReading())
                val passed = cards.reaskAfterRoomSpeech(2_000, from) { true } == null
                assertEquals(!audioWon && !room && from == 1_100L, passed)
            }
        }
    }

    @Test fun aFreshFarewellCanEndTheCallAfterARetiredReading() {
        cards.replaced(100, "otto", "email", "old")
        cards.requested(200, otto, approval("late").copy(turnId = "rival"))
        readOut(500)
        cards.rivalRun("otto", "email", "rival")
        cards.recheckOwner(4_000, "otto")
        assertEquals(null, cards.reaskAfterRoomSpeech(6_000, 5_500, farewell = true))
    }

    @Test fun aSecondRunForTheReplacedRequestCannotAskForAnAnswer() {
        cards.replaced(100, "otto", "email", "original")
        cards.requested(200, otto, approval("late").copy(turnId = "other", clientTurnId = "email"))
        cards.requested(300, otto, RunEvent.QuestionAsked("otto", "recipient", "Who?", turnId = "other",
            clientTurnId = "email"))
        assertTrue(cards.quiet(400).isEmpty())
        cards.requested(500, otto, approval("fresh").copy(turnId = "timer", clientTurnId = "next"))
        assertTrue(cards.quiet(600).filterIsInstance<CallAction.Speak>().single().text.contains("fresh"))
    }

    @Test fun anOverlappedReadingCannotRearmOnItsOldFinish() {
        cards.requested(1_000, otto, approval("a_1"))
        val id = cards.quiet(1_000).filterIsInstance<CallAction.Speak>().single().utteranceId
        cards.playback(1_300, id, PlaybackState.Started)
        cards.interveningReply()
        cards.playback(4_000, id, PlaybackState.Finished)
        assertTrue(cards.heard(6_000, "yes", spokenFrom = 5_000)!!.none { it is CallAction.AskJudge })
        val again = readOut(7_000)
        assertTrue(cards.heard(again + 500, "yes", spokenFrom = again + 100)!!.any { it is CallAction.AskJudge })
    }

    @Test fun aQuestionCannotBeTurnedIntoAnApprovalByTheJudge() {
        cards.requested(1_000, otto, approval("a_1"))
        val heard = readOut(1_000)
        val actions = cards.heard(heard + 500, "Yes?", spokenFrom = heard + 100)!!
        assertTrue(actions.none { it is CallAction.AskJudge || it is CallAction.AnswerApproval })
        val again = readOut(7_000)
        assertTrue(cards.heard(again + 500, "Yes.", spokenFrom = again + 100)!!.any { it is CallAction.AskJudge })
    }

    @Test
    fun `a judge's answer counts only for the question it was asked`() {
        cards.requested(1_000, otto, approval("a_1"))
        val heard = readOut(1_000)
        val ask = cards.heard(heard + 500, "yes", spokenFrom = heard + 100)!!.filterIsInstance<CallAction.AskJudge>().single()

        // An answer to another question of the cards' (one asked about a card since replaced) answers nothing.
        assertEquals(emptyList<CallAction>(), cards.judged(heard + 600, "call-1-card-99", JudgeAnswer.YesOrNo.Yes))
        // One that isn't the cards' at all is the engine's.
        assertEquals(null, cards.judged(heard + 600, "call-1-judge-1", JudgeAnswer.YesOrNo.Yes))
        assertTrue(cards.judged(heard + 700, ask.questionId, JudgeAnswer.YesOrNo.Yes)!!
            .contains(CallAction.AnswerApproval("otto", "a_1", approved = true)))
    }

    @Test
    fun `a held bot's cards are neither read nor answered until released (the hook for T-298)`() {
        cards.hold(500, "otto")
        cards.requested(1_000, otto, approval("a_1"))
        assertEquals(emptyList<CallAction>(), cards.quiet(1_100))

        cards.release(2_000, "otto")
        val heard = readOut(2_000)
        assertTrue(cards.heard(heard + 500, "yes", spokenFrom = heard + 100)!!.any { it is CallAction.AskJudge })

        // Held again while it is asked: the next turn is the bot's, not the card's.
        cards.hold(heard + 700, "otto")
        assertEquals(null, cards.heard(heard + 5_000, "yes", spokenFrom = heard + 4_000))
    }

    @Test
    fun `a card the call could only announce still holds its bot's run until it closes`() {
        cards.requested(1_000, otto, RunEvent.ApprovalRequested("otto", "a_1", ""))
        cards.quiet(1_000)
        assertTrue(cards.holds("otto", 8_000))
        cards.closed(9_000, "otto", "a_1", answer = "once")
        assertTrue(!cards.holds("otto", 9_000))
    }

    @Test
    fun `speech begun while the reading played answers nothing, even if the reading then finished`() {
        // Unreachable in a timeline today: Talk stops the reading, and hands-free drops speech over one. Lane A's
        // barge-in (T-217) can let a reading finish under his speech; this guard is then the only one (Sonnet, #35).
        cards.requested(1_000, otto, approval("a_1"))
        val heard = readOut(1_000)
        val answer = cards.heard(heard + 1_000, "yes", spokenFrom = heard - 500)!!
        assertTrue(answer.none { it is CallAction.AskJudge })
        // Read again; a yes after that reading played out whole is the answer.
        val again = readOut(heard + 2_000)
        assertTrue(cards.heard(again + 1_000, "yes", spokenFrom = again + 200)!!.any { it is CallAction.AskJudge })
    }

    // T-345 item 9: the last guard, unreachable in a timeline today (a call's lock state is set once, as it starts, and a
    // card from a call started locked is never asked). It is the one that holds if a later change lets the state be
    // told again mid-call, or asks a card before it is told.
    @Test
    fun `no answer is sent from a call started locked, even for a card asked before the call said so`() {
        cards.requested(1_000, otto, approval("a_1"))
        val heard = readOut(1_000)
        val ask = cards.heard(heard + 500, "yes", spokenFrom = heard + 100)!!.filterIsInstance<CallAction.AskJudge>().single()

        cards.startedLocked = true
        val answered = cards.judged(heard + 700, ask.questionId, JudgeAnswer.YesOrNo.Yes)!!
        assertTrue("$answered", answered.none { it is CallAction.AnswerApproval || it is CallAction.AnswerQuestion })
    }
}
