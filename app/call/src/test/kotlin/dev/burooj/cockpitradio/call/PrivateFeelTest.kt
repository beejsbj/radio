package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateFeelTest {
    private val otto = CallBot("otto", "Otto", "af_heart")
    private fun call(mode: CallMode, bargeIn: BargeInStyle = BargeInStyle.DuckThenJudge) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(Judge { JudgeAnswer.Addressed(toABot = true, botId = "otto") })
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true, bargeIn = bargeIn), ownVoice = true, protectDirect = true) }
        ticks(untilMs = 25_000)
    }

    private val CallTimeline.marks get() = actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }

    private fun checkDefault(mode: CallMode) {
        val call = call(mode)
        if (mode == CallMode.Live) call.liveVoice.answers("Synthetic reply.")
        else call.backend.answers("otto", "Synthetic reply.")
        call.burooj.says("Otto, synthetic question", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Radio, that felt off", fromMs = 9_000, toMs = 10_000)
        call.run(untilMs = 20_000)
        assertTrue(call.transcript.any { "synthetic" in it.text })
        val mark = call.marks.single()
        assertEquals(mode, mark.mode)
        assertTrue(mark.turnId != null)
        assertFalse("the action must hold no words", mark.toString().contains("synthetic", ignoreCase = true))
        assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
    }

    @Test fun directPrivateByDefault() = checkDefault(CallMode.Direct)
    @Test fun livePrivateByDefault() = checkDefault(CallMode.Live)
    @Test fun liveMarkBeforePlaybackDrainsOnlyRequestsThePlayingTurnOnOptIn() {
        for (include in listOf(false, true)) {
            val call = call(CallMode.Live)
            call.liveVoice.ignores()
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            call.at(3_700) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
            call.burooj.says("Radio, that felt off", 5_000, 6_000)
            if (include) call.burooj.says("Include what we just said", 9_000, 10_000)
            call.run(untilMs = 13_000)
            val mark = call.marks.single()
            assertEquals(MarkMoment.Playing, mark.during)
            assertEquals("call-1-live-1", mark.turnId)
            val requests = call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }
            if (include) assertEquals(CallAction.IncludeFeedbackWords(true, mark.turnId, 9_000), requests.single())
            else assertTrue(requests.isEmpty())
        }
    }

    @Test fun transcriptBeforeSpotterUsesHitOnce() {
        val call = call(CallMode.Direct)
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)
        call.at(2_650) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.run(untilMs = 5_000)
        assertEquals(2_650L, call.marks.single().at)
        assertTrue(call.marks.single().spotted)
    }

    @Test fun endFlushesOneMarkBeforeItsDeadline() {
        val call = call(CallMode.Direct)
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)
        call.at(2_600) { CallEvent.EndRequested(it) }
        call.run(untilMs = 5_000)
        assertEquals(2_550L, call.marks.single().at)
        assertTrue(call.actions.indexOfFirst { it.value is CallAction.MarkFeltOff } <
            call.actions.indexOfFirst { it.value is CallAction.EndCall })
    }

    @Test fun offlineComplaintYieldsWithoutSendingOrEndingTheTask() {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "Long reply. ".repeat(60))
        call.burooj.says("Otto, how does it work", fromMs = 1_000, toMs = 2_000)
        call.at(5_000) { CallEvent.Connectivity(it, online = false) }
        call.burooj.says("Otto, you keep cutting me off!", fromMs = 6_000, toMs = 7_000)
        call.run(untilMs = 14_000)
        assertEquals(listOf(7_550L), call.speaker.stoppedAt)
        assertEquals(1, call.backend.received.size)
        assertEquals(1, call.marks.size)
        assertEquals(MarkMoment.Playing, call.marks.single().during)
        assertTrue(call.actions.none { it.value is CallAction.StopBotTurn })
        assertFalse(call.actions.any { it.value.toString().contains("cutting") })
    }

    @Test fun complaintPreservesAnEarlierRequestStillWithTheJudge() = awaitingAddress(true)
    @Test fun complaintCannotTurnAnEarlierAsideIntoARequest() = awaitingAddress(false)

    private fun awaitingAddress(addressed: Boolean) {
        val call = call(CallMode.Direct)
        val earlier = "Read the next item"
        call.judgeLatencyMs = 2_500
        call.judge = FallbackJudge(Judge { JudgeAnswer.Addressed(if (addressed) "otto" else null, addressed) })
        call.backend.answers("otto", "Synthetic reply.")
        call.burooj.says(earlier, 1_000, 2_000)
        call.burooj.says("Otto, you keep cutting me off", 3_000, 3_700)
        if (!addressed) call.burooj.says("Otto", 6_000, 6_500)
        call.run(untilMs = 12_000)
        val mark = call.marks.single()
        assertTrue(mark.interruption && !mark.verified)
        assertTrue(call.events.filterIsInstance<CallEvent.JudgeAnswered>().first().at > mark.at)
        assertEquals(if (addressed) 1 else 0, call.backend.received.count { it.text == earlier })
        assertTrue(call.actions.none { it.value is CallAction.StopBotTurn })
    }

    @Test fun ordinaryMarkerPreservesPlayback() {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "Long reply. ".repeat(60))
        call.burooj.says("Otto, how does it work", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Radio, that felt off", fromMs = 6_000, toMs = 7_000)
        call.run(untilMs = 14_000)
        assertTrue(call.speaker.stoppedAt.isEmpty())
        assertEquals(1, call.marks.size)
        assertTrue(call.actions.none { it.value is CallAction.StopBotTurn })
    }

    @Test fun quotedAndOtherVoiceDoNotMarkEvenWithSpotter() {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "Fine.")
        call.burooj.says("She said, “Radio, that felt off”", fromMs = 1_000, toMs = 2_000)
        call.at(2_200) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.someoneElseSays("Radio, that felt off", fromMs = 7_000, toMs = 8_000)
        call.burooj.someoneElseSays("Otto, you keep cutting me off", fromMs = 10_000, toMs = 11_000)
        call.run(untilMs = 15_000)
        assertTrue(call.marks.isEmpty())
    }

    @Test fun explicitWordsAreASeparateLocalControlInBothModes() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode)
            if (mode == CallMode.Live) call.liveVoice.answers("Synthetic reply.")
            else call.backend.answers("otto", "Synthetic reply.")
            call.burooj.says("Otto, synthetic question", fromMs = 1_000, toMs = 2_000)
            call.burooj.says("Radio, that felt off", fromMs = 8_000, toMs = 9_000)
            call.burooj.says("Include what we just said.", fromMs = 11_000, toMs = 12_000)
            call.run(untilMs = 15_000)
            val request = call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single()
            assertTrue(request.allowed)
            val mark = call.marks.single()
            assertTrue(mark.verified)
            assertEquals(listOf("Otto, synthetic question", "Synthetic reply."),
                call.transcript.filter { it.turnId == mark.turnId }.map { it.text })
            assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
        }
    }

    @Test fun separateNearbyMarksAreNotOneTargetAndDuplicateHitsAreNotNewTargets() {
        val call = call(CallMode.Live)
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)
        call.at(2_650) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.at(2_660) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.says("Radio, that felt off", fromMs = 3_000, toMs = 4_000)
        call.run(untilMs = 7_000)
        assertEquals(listOf(2_650L, 4_550L), call.marks.map { it.at })
    }

    @Test fun aSplitRefusalOverPlaybackCannotAuthorizeWords() = duringReply("Please do not")
    @Test fun aSplitConditionOverPlaybackCannotAuthorizeWords() = duringReply("Only if I confirm later")
    @Test fun aRefusalAtTheEndOfTheMarkStillCounts() = duringReply("Please do not", withMark = true)
    @Test fun aShortUnjudgedRefusalCannotAuthorizeWords() = duringReply("Don't", voice = OwnVoice.Unjudged)
    @Test fun missingWordsBeforeTheRequestCannotAuthorizeWords() = duringReply("", voice = OwnVoice.Unjudged)
    @Test fun aRejectedVoiceCannotMakeTheNextStretchStandalone() = duringReply("Don't", voice = OwnVoice.SomeoneElse)
    @Test fun anImmediateSeparateRequestAfterTheMarkCanAuthorizeWords() = duringReply(null)

    private fun duringReply(prefix: String?, withMark: Boolean = false, voice: OwnVoice = OwnVoice.Burooj) {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode, BargeInStyle.Off)
            val reply = "Synthetic reply. ".repeat(60)
            if (mode == CallMode.Live) call.liveVoice.answers(reply) else call.backend.answers("otto", reply)
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            val marker = if (withMark) "Radio, that felt off. $prefix" else "Radio, that felt off"
            call.burooj.says(marker, 6_000, 7_000)
            val end = if (voice == OwnVoice.Burooj) 9_000L else 8_400L
            if (prefix != null && !withMark) {
                call.burooj.stretch(prefix, 8_000, end, voice = voice).forEach { (t, make) -> call.at(t, make) }
            }
            val start = if (prefix == null || withMark) 7_700L else end + 700
            call.burooj.says("Include what we just said", start, start + 1_000)
            call.run(untilMs = 13_000)
            val mark = call.marks.single()
            assertTrue(mark.verified && mark.turnId != null && mark.during == MarkMoment.Playing)
            val request = call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single()
            assertEquals(mode.name, prefix == null, request.allowed)
            assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
        }
    }

    @Test fun aConditionAlreadyBeingSpokenCannotAuthorizeWords() = unfinished(TurnModelSays.Incomplete) {
        burooj.says("Only if I confirm later", 9_450, 11_500)
    }

    @Test fun speechResumingBeforeTheTranscriptOverridesACompleteVerdict() = unfinished {
        burooj.says("Only if I confirm later", 9_450, 11_500)
    }

    @Test fun aLateIncompleteVerdictCannotAuthorizeWords() = unfinished {
        at(10_000) { CallEvent.TurnModelVerdict(it, pausedAt = 9_000, complete = false) }
    }

    @Test fun silenceCannotSubstituteForAMissingVerdict() = unfinished(TurnModelSays.Incomplete) {
        burooj.turnModelMs = 1_800
    }

    @Test fun aReconnectBeforeTheTranscriptCannotAuthorizeWords() = unfinished {
        at(9_200) { CallEvent.Connectivity(it, false) }
        at(9_500) { CallEvent.Connectivity(it, true) }
    }

    @Test fun aConditionAfterAPauseCannotAuthorizeWords() = unfinished {
        burooj.says("Only after I confirm", 9_700, 11_500)
    }

    @Test fun aDisconnectCannotDeferPermissionUntilReconnect() = unfinished {
        at(10_000) { CallEvent.Connectivity(it, false) }
        at(10_500) { CallEvent.Connectivity(it, true) }
    }

    @Test fun aHoldCancelsPendingPermission() = unfinished {
        at(10_000) { CallEvent.PhoneHold(it, true) }
        at(10_500) { CallEvent.PhoneHold(it, false) }
    }

    private fun unfinished(verdict: TurnModelSays = TurnModelSays.Complete, then: CallTimeline.() -> Unit) {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode, BargeInStyle.Off)
            val reply = "Synthetic reply. ".repeat(60)
            if (mode == CallMode.Live) call.liveVoice.answers(reply) else call.backend.answers("otto", reply)
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            call.burooj.says("Radio, that felt off", 6_000, 7_000)
            call.burooj.says("Include what we just said", 8_000, 9_000, verdict)
            call.then()
            call.run(untilMs = 14_000)
            assertTrue(call.marks.single().verified)
            assertFalse(mode.name, call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single().allowed)
        }
    }

    @Test fun examplesAndBystandersCannotAuthorizeAnything() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode)
            call.burooj.says("For example, Otto, you keep cutting me off", fromMs = 1_000, toMs = 2_000)
            call.burooj.says("She said, include what we just said.", fromMs = 5_000, toMs = 6_000)
            call.burooj.someoneElseSays("Include what we just said.", fromMs = 9_000, toMs = 10_000)
            call.burooj.someoneElseSays("Radio, that felt off", fromMs = 13_000, toMs = 14_000)
            call.run(untilMs = 18_000)
            assertTrue(call.marks.isEmpty())
            assertTrue(call.actions.none { (it.value as? CallAction.IncludeFeedbackWords)?.allowed == true })
        }
        for (phrase in listOf("Include what we just said?", "‘Include what we just said’", "Always include what we just said",
            "don't include what we just said", "include what we said")) assertFalse(FeltOff.includeWords(phrase))
    }

    @Test fun noVoiceCheckNoWords() {
        val engine = CallEngine("c_test")
        engine.handle(CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true)))
        val actions = engine.handle(CallEvent.SpeechSegment(2_500, 1_000, 2_000, "Include what we just said"))
        assertFalse(actions.filterIsInstance<CallAction.IncludeFeedbackWords>().single().allowed)
        assertTrue(actions.none { it is CallAction.SendVoiceTurn || it is CallAction.AskJudge })
    }

    @Test fun aHeldCallNeverProvidesAMarkOrWords() {
        val call = call(CallMode.Direct)
        call.at(900) { CallEvent.PhoneHold(it, true) }
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Include what we just said", fromMs = 5_000, toMs = 6_000)
        call.run(untilMs = 8_000)
        assertTrue(call.backend.received.isEmpty())
        assertTrue(call.transcript.isEmpty())
        assertTrue(call.marks.isEmpty())
        assertTrue(call.actions.none { (it.value as? CallAction.IncludeFeedbackWords)?.allowed == true })
    }

    @Test fun aCustomerAsideDuringPlaybackNeverCreatesATarget() {
        val call = call(CallMode.Direct)
        call.judge = FallbackJudge(Judge { question ->
            when (question) {
                is JudgeQuestion.Interruption -> JudgeAnswer.Interruption.PlaysOn
                is JudgeQuestion.Addressed -> if ("interrupting" in question.transcript)
                    JudgeAnswer.Addressed(null, false) else JudgeAnswer.Addressed("otto")
                else -> error("unexpected question")
            }
        })
        call.backend.answers("otto", "Long reply. ".repeat(60))
        call.burooj.says("Otto, synthetic question", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("You keep interrupting me", fromMs = 6_000, toMs = 7_000)
        call.run(untilMs = 14_000)
        assertTrue(call.marks.isEmpty())
        assertTrue(call.speaker.stoppedAt.isEmpty())
    }

    @Test fun liveComplaintYieldsLocallyAndKeepsTheTask() {
        val call = call(CallMode.Live)
        call.liveVoice.answers("Long reply. ".repeat(60))
        call.burooj.says("Otto, synthetic question", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Otto, you keep cutting me off", fromMs = 6_000, toMs = 7_000)
        call.run(untilMs = 14_000)
        assertEquals(listOf(7_550L), call.actions.filter { it.value is CallAction.StopPlayback }.map { it.at })
        assertTrue(call.marks.single().interruption)
        assertEquals(1, call.liveVoice.received.size)
        assertTrue(call.actions.none { it.value is CallAction.StopBotTurn })
    }

    @Test fun naturalComplaintDuringOttosAnswerYieldsImmediatelyEvenOffline() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode)
            val reply = "Synthetic reply. ".repeat(60)
            if (mode == CallMode.Live) call.liveVoice.answers(reply) else call.backend.answers("otto", reply)
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            if (mode == CallMode.Direct) call.at(5_000) { CallEvent.Connectivity(it, online = false) }
            call.burooj.says("You keep cutting me off.", 6_000, 7_000)
            call.run(untilMs = 14_000)
            assertEquals(listOf(7_550L), call.actions.filter { it.value is CallAction.StopPlayback }.map { it.at })
            val mark = call.marks.single()
            assertTrue(mark.interruption && mark.verified)
            assertEquals(MarkMoment.Playing, mark.during)
            assertTrue(call.actions.none { it.value is CallAction.StopBotTurn || "cutting" in it.value.toString() })
            assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
        }
    }

    @Test fun aQuotedExampleCannotConsumeAnOptInAndLaterQuotesDoNotHideAMarker() {
        val call = call(CallMode.Direct)
        call.burooj.says("She said", 1_000, 2_000)
        call.burooj.says("Include what we just said", 2_700, 3_800)
        call.run(untilMs = 6_000)
        assertTrue(call.actions.none { it.value is CallAction.IncludeFeedbackWords })
        assertEquals("Spell “Otto”." to true, FeltOff.strip("Radio, that felt off. Spell “Otto”."))
        assertFalse(FeltOff.strip("“One moment. Radio, that felt off.”").second)
        assertFalse(FeltOff.strip("She said, hey Radio, that felt off").second)
    }

    @Test fun aQuotedLeadInBeforeAPauseCannotMakeAMarkOrGiveConsent() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode)
            call.burooj.says("She said, hey", 1_000, 2_000)
            call.burooj.says("Radio, that felt off", 2_700, 3_800)
            call.at(4_500) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.says("For example, okay", 8_000, 9_000)
            call.burooj.says("Include what we just said", 9_700, 10_700)
            call.run(untilMs = 14_000)
            assertTrue(call.marks.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.IncludeFeedbackWords })
        }
    }

    @Test fun aDelayedComplaintMarksTheFirstLiveReplyWithoutCancellingTheNextOne() {
        val call = call(CallMode.Live)
        repeat(2) { call.liveVoice.ignores() }
        call.burooj.says("Otto, first", 1_000, 2_000)
        call.burooj.says("Otto, second", 4_000, 5_000)
        call.at(7_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
        call.burooj.says("You keep cutting me off", 8_000, 9_000)
        call.at(9_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
        call.at(9_200) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
        call.run(untilMs = 11_000)
        assertEquals(2, call.liveVoice.received.size)
        assertEquals("call-1-live-1", call.marks.single().turnId)
        assertTrue(call.actions.none { it.value is CallAction.StopPlayback || it.value is CallAction.StopBotTurn })
    }

    @Test fun aReplyStartingAfterAnAsideBeganCannotMakeItAComplaint() {
        val call = call(CallMode.Live)
        call.liveVoice.ignores()
        call.burooj.says("Otto, synthetic question", 1_000, 2_000)
        call.burooj.says("You keep cutting me off", 6_000, 7_000)
        call.at(6_500) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
        call.run(untilMs = 10_000)
        assertTrue(call.marks.isEmpty())
    }

    @Test fun aPendingPrivateMarkCannotBecomeAWordsTargetAfterFallback() {
        val call = call(CallMode.Live)
        call.burooj.says("Radio, that felt off", 1_000, 2_000)
        call.at(2_800) { CallEvent.Credit(it, liveAvailable = false) }
        call.run(untilMs = 5_000)
        val mark = call.actions.indexOfFirst { it.value is CallAction.MarkFeltOff }
        assertTrue(mark >= 0 && mark < call.actions.indexOfFirst { it.value is CallAction.SwitchMode })
        assertEquals(CallMode.Live, call.marks.single().mode)
    }

    @Test fun aLiveTurnCannotProvideWordsForADirectMarkAfterFallback() {
        for (hit in listOf(null, 7_300L, 9_100L)) {
            val call = call(CallMode.Live)
            call.liveVoice.ignores()
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            call.at(4_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
            val start = if (hit == 9_100L) 8_000L else 6_000L
            call.burooj.says("Radio, that felt off", start, start + 1_000)
            call.at(7_050) { CallEvent.LiveVoice(it, LiveVoiceEvent.Said("Synthetic reply.")) }
            call.at(7_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
            call.at(7_200) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            if (hit != null) call.at(hit) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.run(untilMs = 12_000)
            val mark = call.marks.single()
            assertEquals("call-1-live-1", mark.turnId)
            assertEquals(hit ?: 7_550L, mark.at)
            assertEquals(if (hit == null) CallMode.Live else CallMode.Direct, mark.mode)
            assertEquals(hit == null, mark.verified)
        }
    }

    @Test fun bystanderDuringOttosReplyCannotYieldOrMark() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val call = call(mode)
            val reply = "Synthetic reply. ".repeat(60)
            if (mode == CallMode.Live) call.liveVoice.answers(reply) else call.backend.answers("otto", reply)
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            call.burooj.someoneElseSays("You keep cutting me off", 6_000, 7_000)
            call.run(untilMs = 14_000)
            assertTrue(call.marks.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.StopPlayback })
        }
    }

    @Test fun noUnaddressedComplaintInQuietOrDuringAHold() {
        val call = call(CallMode.Direct)
        call.judge = FallbackJudge(null)
        call.burooj.says("You keep cutting me off", 1_000, 2_000)
        call.burooj.says("Radio, that felt off", 4_000, 5_000)
        call.burooj.says("Include what we just said", 7_000, 8_000)
        call.run(untilMs = 14_000)
        assertFalse(call.marks.single().verified)
        assertTrue(call.actions.none { (it.value as? CallAction.IncludeFeedbackWords)?.allowed == true })
        assertTrue(call.backend.received.isEmpty())
    }
}
