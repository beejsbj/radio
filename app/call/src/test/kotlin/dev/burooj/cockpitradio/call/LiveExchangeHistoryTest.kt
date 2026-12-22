package dev.burooj.cockpitradio.call

import org.junit.Assert.*
import org.junit.Test

/** Only the engine runs. Nothing here can open a provider or execute a bot action. */
class LiveExchangeHistoryTest {
    private class Call(
        handsFree: Boolean = false, enrolled: Boolean = handsFree, strict: Boolean = false,
        mode: CallMode = CallMode.Live,
    ) {
        private val engine = CallEngine("fixture")
        val actions = mutableListOf<CallAction>()
        val sent get() = actions.filterIsInstance<CallAction.SendToLiveVoice>()
        val kept get() = actions.filterIsInstance<CallAction.KeepLiveExchange>()
        fun event(e: CallEvent) = engine.handle(e).also { actions += it }
        fun live(at: Long, e: LiveVoiceEvent) = event(CallEvent.LiveVoice(at, e))

        init {
            val bot = CallBot("otto", "Otto")
            val settings = CallSettings(handsFree = handsFree, cues = false,
                admission = if (mode == CallMode.Live) Admission.Isolated else Admission.Fast,
                withoutJudge = if (strict) WithoutJudge.NameOnly else WithoutJudge.Open)
            event(CallEvent.CallStarted(0, bot, mode, settings, listOf(bot), ownVoice = enrolled,
                protectDirect = mode == CallMode.Live))
        }

        fun press(text: String, at: Long = 1_000, voice: OwnVoice = OwnVoice.Unchecked) {
            event(CallEvent.TalkPressed(at))
            event(CallEvent.SpeechSegment(at + 800, at + 100, at + 700, text, voice))
            event(CallEvent.TalkReleased(at + 900))
            event(CallEvent.EndOfTurn(at + 1_000))
        }

        fun speak(text: String, at: Long = 1_000, voice: OwnVoice = OwnVoice.Burooj) {
            event(CallEvent.SpeechStarted(at))
            event(CallEvent.SpeechSegment(at + 900, at, at + 800, text, voice))
            event(CallEvent.TurnModelVerdict(at + 1_000, at + 800, complete = true))
        }

        fun verdict(answer: JudgeAnswer.Addressed, at: Long = 2_100) {
            event(CallEvent.JudgeAnswered(at, actions.filterIsInstance<CallAction.AskJudge>().last().questionId, answer))
        }

        fun end(at: Long = 8_000): List<CallAction.KeepLiveExchange> {
            val result = event(CallEvent.EndRequested(at))
            assertTrue(result.last() is CallAction.EndCall)
            assertTrue("End must not dispatch, speak or append to the visible transcript", result.all {
                it is CallAction.EndCall || it is CallAction.RecordTiming || it == CallAction.CloseGate ||
                    it is CallAction.KeepLiveExchange
            })
            assertTrue(event(CallEvent.EndRequested(at + 1)).isEmpty())
            return result.filterIsInstance<CallAction.KeepLiveExchange>()
        }

        fun noWork() = assertTrue(actions.none {
            it is CallAction.StartHandOff || it is CallAction.SendVoiceTurn || it is CallAction.StopBotTurn ||
                it is CallAction.AnswerApproval || it is CallAction.AnswerQuestion || it is CallAction.IncludeFeedbackWords
        })
    }

    @Test fun endKeepsUnansweredTalkInOrderWithoutInventingAReply() {
        val call = Call()
        call.press("Hello.")
        call.press("How are you?", 3_000)
        call.event(CallEvent.SettingsChanged(5_000, CallSettings(handsFree = true)))
        assertEquals(2, call.sent.size)
        assertTrue(call.actions.filterIsInstance<CallAction.AppendTranscript>().all { it.line.turnId == null })
        val saved = call.end()
        assertEquals(call.sent.map { it.clientTurnId }, saved.map { it.exchangeId })
        assertTrue(saved.all { it.retryEligible })
        assertEquals(listOf(TranscriptLine(2_000, Speaker.Burooj, "Hello."),
            TranscriptLine(4_000, Speaker.Burooj, "How are you?")), saved.map { it.lines.single() })
        call.noWork()
    }

    private val otto = CallBot("otto", "Otto")
    private val rose = CallBot("rose", "Rose")

    @Test fun theAddressingDeadlinePlacesOnlyTheNamedPressForEndAndRetry() {
        for (answered in listOf(false, true)) {
            val call = Call()
            call.event(CallEvent.Roster(500, listOf(otto, rose)))
            call.press("Rose, hello.")
            call.press("Hello.", 3_000) // Still with Otto when this press began.
            call.event(CallEvent.Tick(5_999))
            assertTrue(call.sent.isEmpty())
            call.event(CallEvent.Tick(6_000))
            assertEquals(rose, call.actions.filterIsInstance<CallAction.SwitchBot>().single().bot)
            assertEquals(2, call.sent.size)
            val id = call.sent.first().clientTurnId
            call.verdict(JudgeAnswer.Addressed("otto"), 6_100) // Late, after the local verdict.
            if (answered) {
                call.live(6_200, LiveVoiceEvent.Speaking(true))
                call.live(6_500, LiveVoiceEvent.Said("Hi.", 6_300, id))
                call.live(6_600, LiveVoiceEvent.Speaking(false))
            }
            call.end()
            assertEquals(listOf(id), call.kept.map { it.exchangeId })
            assertTrue(call.kept.single().retryEligible)
            assertEquals(listOfNotNull("Rose, hello.", "Hi.".takeIf { answered }), call.kept.single().lines.map { it.text })
            call.noWork()
        }
    }

    @Test fun theDeadlineCannotResolveAnAmbiguousNameOrBorrowARejectedPress() {
        for (ambiguous in listOf(true, false)) {
            val call = Call()
            call.event(CallEvent.Roster(500, listOf(otto, rose)))
            call.press("Rose, hello.", voice = if (ambiguous) OwnVoice.Unchecked else OwnVoice.SomeoneElse)
            if (ambiguous) call.event(CallEvent.Roster(3_000, listOf(otto, rose, CallBot("other", "Rose"))))
            call.event(CallEvent.Tick(6_000))
            if (ambiguous) assertTrue(call.sent.isEmpty())
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
    }

    @Test fun aConfirmedSwitchPreservesTheOriginalTalkPressForEndAndRetry() {
        for (answered in listOf(false, true)) {
            val call = Call()
            call.event(CallEvent.Roster(500, listOf(otto, rose)))
            call.press("Rose, how are you?")
            assertTrue(call.sent.isEmpty())
            call.verdict(JudgeAnswer.Addressed("rose", fallback = Fallback.NoJudge))
            assertEquals(rose, call.actions.filterIsInstance<CallAction.SwitchBot>().single().bot)
            val id = call.sent.single().clientTurnId
            if (answered) {
                call.live(2_500, LiveVoiceEvent.Speaking(true))
                call.live(3_000, LiveVoiceEvent.Said("Fine.", 2_600, id))
                call.live(3_100, LiveVoiceEvent.Speaking(false))
            }
            call.end()
            assertEquals("lost the completed Talk press", listOf(id), call.kept.map { it.exchangeId })
            val kept = call.kept.single()
            assertTrue(kept.retryEligible)
            assertEquals(listOfNotNull("Rose, how are you?", "Fine.".takeIf { answered }), kept.lines.map { it.text })
            assertTrue(call.actions.filterIsInstance<CallAction.AppendTranscript>()
                .filter { it.line.speaker == Speaker.Burooj }.all { it.line.turnId == null })
            call.noWork()
        }
    }

    @Test fun queuedPressCannotAuthorizeTheEarlierRejectedPressOrChangeItsOwnRecipient() {
        for ((second, expected) in listOf("Rose, hello." to listOf("Rose, hello."), "Hello." to emptyList<String>())) {
            val call = Call()
            call.event(CallEvent.Roster(500, listOf(otto, rose)))
            call.press("Rose, how are you?", voice = OwnVoice.SomeoneElse)
            call.press(second, 3_000)
            assertTrue(call.sent.isEmpty())
            call.verdict(JudgeAnswer.Addressed("rose"), 4_100)
            assertEquals(expected, call.end().map { it.lines.single().text })
            call.noWork()
        }
    }

    @Test fun aSwitchDuringCaptureCannotClaimAnUnnamedPressForHistory() {
        val call = Call()
        call.event(CallEvent.Roster(500, listOf(otto, rose)))
        call.press("Rose, how are you?")
        call.event(CallEvent.TalkPressed(2_500))
        call.verdict(JudgeAnswer.Addressed("rose"), 2_750)
        call.event(CallEvent.SpeechSegment(3_400, 2_600, 3_300, "Hello."))
        call.event(CallEvent.TalkReleased(3_500))
        call.event(CallEvent.EndOfTurn(3_600))
        assertEquals(2, call.sent.size)
        assertEquals(listOf("Rose, how are you?"), call.end().map { it.lines.single().text })
        call.noWork()
    }

    @Test fun aConflictingVerdictOrChangedRosterCannotAuthorizeTalkHistory() {
        for (change in listOf(false, true)) {
            val call = Call()
            call.event(CallEvent.Roster(500, listOf(otto, rose)))
            call.press("Rose, hello.")
            if (change) call.event(CallEvent.Roster(2_050, listOf(otto)))
            call.verdict(JudgeAnswer.Addressed("rose", toABot = change))
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
    }

    @Test fun verifiedAddressAndJudgePlacementSurviveASettingsChange() {
        val call = Call(handsFree = true)
        call.speak("Otto, hello.")
        call.verdict(JudgeAnswer.Addressed("otto", fallback = Fallback.NoJudge))
        call.speak("How are you?", 3_000)
        call.verdict(JudgeAnswer.Addressed(null), 4_100)
        call.event(CallEvent.SettingsChanged(5_000, CallSettings()))
        assertEquals(2, call.sent.size)
        assertEquals(call.sent.map { it.clientTurnId }, call.end().map { it.exchangeId })
        call.noWork()
    }

    @Test fun firstAudioAndLateCallbacksCannotInventAnAnswerOrRepeatTheAppend() {
        val call = Call()
        call.press("Good afternoon.")
        val id = call.sent.single().clientTurnId
        call.live(3_000, LiveVoiceEvent.Speaking(true))
        assertEquals(listOf(id), call.end().map { it.exchangeId })
        assertTrue(call.live(8_002, LiveVoiceEvent.Said("Late.", 3_500, id)).isEmpty())
        assertTrue(call.live(8_003, LiveVoiceEvent.Speaking(false)).isEmpty())
        assertEquals("Good afternoon.", call.kept.single().lines.single().text)
        call.noWork()
    }

    @Test fun aCutAndALateTaggedReplyCannotTakeTheFollowingSlot() {
        for (started in listOf(true, false)) {
            val call = Call()
            call.press("Hello.")
            call.press("How are you?", 3_000)
            val first = call.sent.first().clientTurnId
            if (started) call.live(5_000, LiveVoiceEvent.Speaking(true))
            call.live(5_100, if (started) LiveVoiceEvent.Speaking(false) else LiveVoiceEvent.InterruptedBeforeStart)
            assertEquals(first, call.kept.single().exchangeId)
            assertTrue(call.live(5_200, LiveVoiceEvent.Said("Too late.", 5_000, first)).isEmpty())
            assertEquals(call.sent.last().clientTurnId, call.end().single().exchangeId)
            assertEquals(listOf("Hello.", "How are you?"), call.kept.map { it.lines.single().text })
            assertTrue(call.kept.all { it.retryEligible })
            call.noWork()
        }
    }

    @Test fun anAnsweredTurnIsNotSavedAgainAtEnd() {
        val call = Call()
        call.press("Hello.")
        val id = call.sent.single().clientTurnId
        call.live(2_500, LiveVoiceEvent.Speaking(true))
        call.live(3_000, LiveVoiceEvent.Said("Hi.", 2_600, id))
        call.live(3_100, LiveVoiceEvent.Speaking(false))
        assertTrue(call.end().isEmpty())
        assertEquals(id, call.kept.single().exchangeId)
        assertTrue(call.kept.single().retryEligible)
        assertEquals(listOf("Hello.", "Hi."), call.kept.single().lines.map { it.text })
        call.noWork()
    }

    @Test fun aLaterTalkSettingCannotAdmitAnUncheckedOrUnplacedLine() {
        for (enrolled in listOf(false, true)) {
            val call = Call(handsFree = true, enrolled = enrolled)
            call.speak("Hello.", voice = if (enrolled) OwnVoice.Burooj else OwnVoice.Unchecked)
            if (enrolled) call.verdict(JudgeAnswer.Addressed(null, fallback = Fallback.NoJudge))
            assertEquals(1, call.sent.size)
            call.event(CallEvent.SettingsChanged(3_000, CallSettings()))
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
    }

    @Test fun noAdmissionAtEndForPendingRejectedOrUnverifiedSpeech() {
        for (voice in listOf(OwnVoice.Unjudged, OwnVoice.SomeoneElse, OwnVoice.Unchecked, OwnVoice.Burooj)) {
            val call = Call(handsFree = true)
            call.speak("Hello.", voice = voice)
            assertEquals(voice == OwnVoice.Burooj, call.actions.any { it is CallAction.AskJudge })
            assertTrue(call.sent.isEmpty())
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
        val rejected = Call(handsFree = true)
        rejected.speak("Hello.")
        rejected.verdict(JudgeAnswer.Addressed(null, toABot = false))
        assertTrue(rejected.sent.isEmpty())
        assertTrue(rejected.end().isEmpty())
        rejected.noWork()
    }

    @Test fun aLaterNameCanClaimAHeldLineWithoutMakingItHistoryEligible() {
        val call = Call(handsFree = true, strict = true)
        call.speak("Hello.")
        call.verdict(JudgeAnswer.Addressed(null, fallback = Fallback.NoJudge))
        assertTrue(call.sent.isEmpty())
        call.speak("Otto", 3_000)
        assertEquals("Hello.", call.sent.single().text)
        assertTrue(call.end().isEmpty())
        call.noWork()
    }

    @Test fun aPressCannotOverrideRejectedAudioOrAPhoneHold() {
        for (voice in listOf(OwnVoice.Unjudged, OwnVoice.SomeoneElse)) {
            val call = Call()
            call.press("Hello.", voice = voice)
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
        val held = Call()
        held.event(CallEvent.PhoneHold(500, held = true))
        held.press("Hello.")
        assertTrue(held.sent.isEmpty())
        assertTrue(held.end().isEmpty())
        held.noWork()
    }

    @Test fun aWithdrawalAndALocalOfferAreNotUnansweredConversation() {
        val call = Call()
        call.press("Otto, add a pear. Never mind.")
        call.press("Add a pear.", 3_000)
        assertEquals(2, call.sent.size)
        assertNotNull(call.sent.last().route.question)
        assertTrue(call.end().isEmpty())
        call.noWork()
    }

    private fun Call.offer(finished: Boolean) {
        press("Add a pear.")
        val route = sent.single().route
        live(2_100, LiveVoiceEvent.Speaking(true))
        live(2_200, LiveVoiceEvent.Said(checkNotNull(route.question), localQuestion = route))
        if (finished) live(2_300, LiveVoiceEvent.Speaking(false))
        assertFalse(kept.single().retryEligible)
    }

    @Test fun independentTalkAfterAnOfferKeepsItsOwnAdmission() {
        for (at in listOf(3_000L, 3_000L + CallEngine.CONFIRM_MS)) {
            val call = Call()
            call.offer(finished = true)
            call.press("How are you?", at)
            val id = call.sent.last().clientTurnId
            val saved = call.end(at + 2_000).single()
            assertEquals(id, saved.exchangeId)
            assertTrue(saved.retryEligible)
            assertEquals("How are you?", saved.lines.single().text)
            call.noWork()
        }
    }

    @Test fun aPendingOrStillPlayingOfferCannotTakeTheNextPress() {
        for (playing in listOf(false, true)) {
            val call = Call()
            if (playing) call.offer(finished = false) else call.press("Add a pear.")
            call.press("How are you?", 3_000)
            assertEquals(2, call.sent.size)
            val saved = call.end().single()
            assertEquals(call.sent.last().clientTurnId, saved.exchangeId)
            assertEquals("How are you?", saved.lines.single().text)
            assertTrue(saved.retryEligible)
            call.noWork()
        }
    }

    @Test fun anAnswerToAnOfferNeverBecomesIndependentConversation() {
        for (answer in listOf("Yes.", "No.", "Yes, never mind.")) {
            for (finished in listOf(true, false)) {
                val call = Call()
                call.offer(finished)
                call.press(answer, 3_000)
                assertTrue(call.end().isEmpty())
                val jobs = call.actions.filterIsInstance<CallAction.StartHandOff>()
                assertEquals(if (finished && answer == "Yes.") 1 else 0, jobs.size)
            }
            val expired = Call()
            expired.offer(finished = true)
            expired.press(answer, 3_000 + CallEngine.CONFIRM_MS)
            assertTrue(expired.end(5_000 + CallEngine.CONFIRM_MS).isEmpty())
            expired.noWork()
        }
    }

    @Test fun endKeepsTheCallerOnlyUntilDirectTakesTheLine() {
        for (playing in listOf(false, true)) {
            val call = Call()
            call.press("Hello.")
            if (playing) call.live(2_100, LiveVoiceEvent.Speaking(true))
            call.live(2_500, LiveVoiceEvent.Refused(LiveRefusal.Network))
            assertEquals(if (playing) 0 else 1, call.actions.filterIsInstance<CallAction.SendVoiceTurn>().size)
            val saved = call.end()
            if (playing) {
                // Refusal deferred transfer until quiet. End wins, so no Direct request owns the line.
                assertEquals(call.sent.single().clientTurnId, saved.single().exchangeId)
                assertEquals("Hello.", saved.single().lines.single().text)
                assertTrue(saved.single().retryEligible)
                assertTrue(call.live(8_002, LiveVoiceEvent.Speaking(false)).isEmpty())
                assertEquals(saved, call.kept)
                call.noWork()
            } else {
                assertTrue(saved.isEmpty())
                assertTrue(call.kept.isEmpty())
            }
        }
    }

    @Test fun quietBeforeEndTransfersTheLineOnceEvenAfterDeferredFallback() {
        val call = Call()
        call.press("Hello.")
        call.live(2_100, LiveVoiceEvent.Speaking(true))
        call.live(2_500, LiveVoiceEvent.Refused(LiveRefusal.Network))
        call.live(2_600, LiveVoiceEvent.Speaking(false))
        assertTrue(call.end().isEmpty())
        assertEquals("Hello.", call.actions.filterIsInstance<CallAction.SendVoiceTurn>().single().text)
        assertTrue(call.kept.isEmpty())
    }

    @Test fun lossKeepsOnlyThePendingLinesDirectDidNotTakeInOrder() {
        val words = listOf("Hello there.", "Hello.", "How are you?", "Hello there.", "Good afternoon.")
        for (deferred in listOf(false, true)) {
            val call = Call()
            words.forEachIndexed { index, text -> call.press(text, 1_000L + index * 2_000) }
            assertEquals(words, call.sent.map { it.text })
            // The socket already took the third line for a read. Direct can take only the second and fifth.
            assertTrue(call.sent[2].route.beginRead())
            if (deferred) call.live(10_100, LiveVoiceEvent.Speaking(true))
            call.live(10_200, LiveVoiceEvent.Refused(LiveRefusal.Network))
            if (deferred) {
                assertTrue(call.kept.isEmpty())
                call.noWork()
                call.live(10_300, LiveVoiceEvent.Speaking(false))
            }
            for (turn in call.sent) {
                assertTrue(call.live(10_400, LiveVoiceEvent.Said("Late.", 10_100, turn.clientTurnId)).isEmpty())
            }
            call.live(10_500, LiveVoiceEvent.InterruptedBeforeStart)
            call.live(10_600, LiveVoiceEvent.Refused(LiveRefusal.Network))
            assertTrue(call.end(11_000).isEmpty())
            val direct = call.actions.filterIsInstance<CallAction.SendVoiceTurn>()
            assertEquals(listOf(words[1], words[4]), direct.map { it.text })
            assertEquals(listOf(0, 2, 3).map { index ->
                CallAction.KeepLiveExchange(call.sent[index].clientTurnId,
                    listOf(TranscriptLine(2_000L + index * 2_000, Speaker.Burooj, words[index])), retryEligible = true)
            }, call.kept)
            assertTrue(call.actions.none { it is CallAction.StartHandOff })
        }
    }

    @Test fun selectingATransferDoesNotMeanDirectSentItPastABusyHandOff() {
        val call = Call()
        call.press("Hello.")
        call.press("Otto, add a pear.", 3_000)
        call.press("Hello there.", 5_000)
        call.live(6_100, LiveVoiceEvent.Refused(LiveRefusal.Network))
        call.event(CallEvent.EndRequested(7_000))
        assertEquals("Otto, add a pear.", call.actions.filterIsInstance<CallAction.StartHandOff>().single().text)
        assertTrue(call.actions.none { it is CallAction.SendVoiceTurn })
        assertEquals(listOf("Hello.", "Hello there."), call.kept.map { it.lines.single().text })
        assertTrue(call.kept.all { it.retryEligible })
    }

    @Test fun aReplyDuringDeferredLossConsumesOnlyItsOwnLine() {
        for (endFirst in listOf(false, true)) {
            val call = Call()
            call.press("Hello there.")
            call.press("Hello there.", 3_000)
            val first = call.sent.first().clientTurnId
            call.live(4_100, LiveVoiceEvent.Speaking(true))
            call.live(4_200, LiveVoiceEvent.Refused(LiveRefusal.Network))
            call.live(4_300, LiveVoiceEvent.Said("Hi.", 4_100, first))
            assertTrue(call.live(4_400, LiveVoiceEvent.Said("Late.", 4_100, first)).isEmpty())
            if (endFirst) call.end(4_500)
            call.live(4_600, LiveVoiceEvent.Speaking(false))
            if (!endFirst) assertTrue(call.end().isEmpty())
            assertEquals(call.sent.map { it.clientTurnId }, call.kept.map { it.exchangeId })
            assertEquals(listOf(listOf("Hello there.", "Hi."), listOf("Hello there.")),
                call.kept.map { row -> row.lines.map { it.text } })
            call.noWork()
        }
    }

    @Test fun fallbackDoesNotSaveAnUnconfirmedOfferItsAnswerOrRejectedSpeech() {
        val call = Call()
        call.press("Add a pear.")
        call.press("Yes.", 3_000)
        call.press("Hello there.", 5_000, OwnVoice.SomeoneElse)
        call.live(6_100, LiveVoiceEvent.Refused(LiveRefusal.Network))
        call.end()
        assertTrue(call.kept.isEmpty())
        call.noWork()
    }

    @Test fun neitherAHandOffNorItsQueuedLocalReadingGetsAnEndAppend() {
        val call = Call()
        call.press("Otto, add a pear.")
        val job = call.actions.filterIsInstance<CallAction.StartHandOff>().single()
        call.event(CallEvent.Run(2_100, RunEvent.TurnStarted("otto", "turn", job.clientTurnId)))
        call.event(CallEvent.Run(2_200, RunEvent.BotMessage("otto", "turn", "message", "Added.", true, seq = 2)))
        call.event(CallEvent.Run(2_300, RunEvent.TurnCompleted("otto", "turn", null, "success", verifiedResultSeq = 2)))
        assertTrue(call.actions.filterIsInstance<CallAction.PassContextToLiveVoice>().any { it.spoken })
        assertTrue(call.end().isEmpty())
        assertEquals(1, call.actions.filterIsInstance<CallAction.StartHandOff>().size)
    }

    @Test fun aDirectTakeBackDoesNotEnterLiveHistory() {
        val call = Call(handsFree = true, mode = CallMode.Direct)
        call.speak("Hello.")
        call.verdict(JudgeAnswer.Addressed(null, toABot = false))
        assertEquals(1, call.actions.filterIsInstance<CallAction.TakeBackTurn>().size)
        assertTrue(call.end().isEmpty())
    }

    @Test fun ordinaryOneShotAppendsDoNotGainPermissionFromAReplyOrACut() {
        assertFalse(CallAction.KeepLiveExchange("old", emptyList()).retryEligible)
        for (answered in listOf(true, false)) {
            val call = Call(handsFree = true, enrolled = false)
            call.speak("Hello.", voice = OwnVoice.Unchecked)
            val id = call.sent.single().clientTurnId
            call.live(3_000, LiveVoiceEvent.Speaking(true))
            if (answered) call.live(3_100, LiveVoiceEvent.Said("Hello.", 3_050, id))
            call.live(3_200, LiveVoiceEvent.Speaking(false))
            assertFalse(call.kept.single().retryEligible)
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
    }

    @Test fun localPromptsAndUntaggedRepliesStayOneShot() {
        for (prompt in listOf(true, false)) {
            val call = Call()
            call.press(if (prompt) "Add a pear." else "How are you?")
            val route = call.sent.single().route
            call.live(3_000, LiveVoiceEvent.Speaking(true))
            call.live(3_100, if (prompt) LiveVoiceEvent.Said(checkNotNull(route.question), localQuestion = route)
                else LiveVoiceEvent.Said("Fine."))
            call.live(3_200, LiveVoiceEvent.Speaking(false))
            assertFalse(call.kept.single().retryEligible)
            assertTrue(call.end().isEmpty())
            call.noWork()
        }
    }
}
