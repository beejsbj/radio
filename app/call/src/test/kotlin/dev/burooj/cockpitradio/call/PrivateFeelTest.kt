package dev.burooj.cockpitradio.call

import org.junit.Assert.*
import org.junit.Test

class PrivateFeelTest {
    private val modes = listOf(CallMode.Direct, CallMode.Live)
    private val otto = CallBot("otto", "Otto", "af_heart")
    private fun call(mode: CallMode, bargeIn: BargeInStyle = BargeInStyle.DuckThenJudge) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(Judge { JudgeAnswer.Addressed(toABot = true, botId = "otto") })
        burooj.handsFree = true
        burooj.checksVoice = true
        at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true, bargeIn = bargeIn), ownVoice = true, protectDirect = true) }
        ticks(untilMs = 25_000)
    }

    private val CallTimeline.sent get() = backend.received.map { it.text } + liveVoice.received.map { it.second }
    private val CallTimeline.marks get() = actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }

    private fun answering(
        mode: CallMode, bargeIn: BargeInStyle = BargeInStyle.DuckThenJudge, reply: String = "Synthetic reply. ".repeat(60),
    ) = call(mode, bargeIn).apply {
        if (mode == CallMode.Live) liveVoice.answers(reply) else backend.answers("otto", reply)
        burooj.says("Otto, synthetic question", 1_000, 2_000)
    }

    @Test fun marksStayPrivateUnlessWordsAreRequestedSeparately() {
        for (mode in modes) for (include in listOf(false, true)) {
            val call = answering(mode, reply = "Synthetic reply.")
            call.burooj.says("Radio, that felt off", 8_000, 9_000)
            if (include) call.burooj.says("Include what we just said.", 11_000, 12_000)
            call.run(untilMs = 20_000)
            val mark = call.marks.single()
            assertEquals(mode, mark.mode)
            assertTrue(mark.verified && mark.turnId != null)
            assertFalse(mark.toString().contains("synthetic", ignoreCase = true))
            assertEquals(listOf("Otto, synthetic question", "Synthetic reply."), call.transcript.filter { it.turnId == mark.turnId }.map { it.text })
            assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
            assertEquals(if (include) listOf(true) else emptyList(), call.actions.mapNotNull { (it.value as? CallAction.IncludeFeedbackWords)?.allowed })
        }
    }

    @Test fun liveMarkBeforePlaybackDrainsOnlyRequestsThePlayingTurnOnOptIn() {
        for (include in listOf(false, true)) for (split in listOf(false, true)) {
            val call = if (split) call(CallMode.Live, BargeInStyle.Off) else call(CallMode.Live)
            call.liveVoice.ignores()
            call.burooj.says("Otto, synthetic question", 1_000, 2_000)
            call.at(3_700) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
            if (split) call.burooj.says("Radio", 6_000, 7_000)
            call.burooj.says(if (split) "that felt off" else "Radio, that felt off", 8_000, 9_000)
            if (include) call.burooj.says("Include what we just said", 12_000, 13_000)
            call.run(untilMs = 16_000)
            val mark = call.marks.single()
            assertEquals(if (split) 6_000L else 8_000L, mark.saidAt)
            assertEquals(9_550L, mark.at)
            assertTrue(mark.verified)
            assertEquals(MarkMoment.Playing, mark.during)
            assertEquals("call-1-live-1", mark.turnId)
            val requests = call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }
            if (include) assertEquals(CallAction.IncludeFeedbackWords(true, mark.turnId, 12_000), requests.single())
            else assertTrue(requests.isEmpty())
        }
    }

    @Test fun transcriptBeforeSpotterUsesHitOnce() {
        for (hit in listOf(null, 2_650L, 3_250L, 4_000L)) {
            val call = call(CallMode.Direct)
            call.burooj.says("Radio, that felt off", 1_000, 2_000)
            if (hit != null) call.burooj.says("Otto, add bread", 2_600, if (hit == 4_000L) 3_300L else 3_600L)
            call.at(hit ?: 2_650L) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.run(untilMs = 7_000)
            assertEquals(if (hit == null) 2_650L else 2_550L, call.marks.single().at)
            assertEquals(hit == null, call.marks.single().spotted)
            if (hit != null) assertTrue(call.backend.received.single().text.endsWith("add bread"))
        }
    }

    @Test fun onlyTheCallersAttributionCanPutTheShortcutBackInTheTurn() {
        val question = "Is my train on time?"
        val examples = listOf("is the example she gave me", "she said.", "were the words she used")
        for (mode in modes) for (hit in listOf(null, 2_200L, 2_650L)) for (split in listOf(false, true))
            for (other in listOf(false, true)) for (next in examples + listOf(question, null)) {
                val call = call(mode)
                if (split) call.burooj.says("Radio,", 100, 700, TurnModelSays.Incomplete)
                call.burooj.says(if (split) "that felt off" else "Radio, that felt off", 1_000, 2_000)
                if (hit != null) call.at(hit) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
                if (other) call.burooj.someoneElseSays("okay", 2_600, 3_250)
                if (next != null) call.burooj.says(next, if (other) 3_900 else 2_700, if (other) 4_800 else 3_800)
                call.run(untilMs = 9_000)
                val marked = next == null || next == question
                val at = if (other && hit == 2_650L) 2_550L else hit ?: 2_550L
                assertEquals(if (marked) listOf(at) else emptyList(), call.marks.map { it.at })
                assertEquals(if (marked) listOfNotNull(next) else listOf("Radio, that felt off $next"), call.sent)
            }
    }

    @Test fun aVerifiedExampleSurvivesAPauseOrAnEarlierRepeatRequest() {
        for (mode in modes) for (repeat in listOf(false, true)) for (split in listOf(false, true)) {
            val call = call(mode)
            val lead = "Can you repeat that?"
            if (repeat) call.burooj.says(lead, 1_000, 2_000, TurnModelSays.Incomplete)
            call.burooj.says("Radio, that felt off", 2_700, 3_800)
            val attribution = if (repeat) "were the words she used" else "is the example she gave me"
            if (split) {
                call.burooj.says(attribution.substringBefore(" the ") + " the", 4_500, 5_100, TurnModelSays.Incomplete)
                call.burooj.says(attribution.substringAfter(" the "), 5_800, 6_900)
            } else call.burooj.says(attribution, 4_500, 5_500)
            call.run(untilMs = 11_000)
            assertTrue(call.marks.isEmpty())
            val expected = "Radio, that felt off $attribution"
            assertEquals(if (repeat) "$lead $expected" else expected, call.sent.joinToString(" "))
        }
    }

    @Test fun aCompletedRequestNeverMakesTheNextComplaintAnExample() {
        for (split in listOf(false, true)) {
            val call = call(CallMode.Direct, BargeInStyle.Off)
            call.backend.answers("otto", "Synthetic reply. ".repeat(60), afterMs = 300)
            if (split) call.burooj.says("Otto, read me", 1_000, 2_000, TurnModelSays.Incomplete)
            call.burooj.says(if (split) "the forecast." else "Otto, read me the forecast.", 2_700, 3_700)
            call.burooj.says("Otto, you keep cutting me off", 5_500, 6_500)
            call.run(untilMs = 10_000)
            assertEquals(listOf(7_050L), call.speaker.stoppedAt)
            assertEquals(7_050L, call.marks.single().at)
        }
    }

    @Test fun anOverlappingHitCannotAuthorizeTheEarlierExchange() {
        for (hit in listOf(8_850L, 9_000L, 9_001L)) {
            val call = answering(CallMode.Direct, BargeInStyle.Off)
            call.burooj.says("Radio, that felt off", 6_000, 7_000)
            call.at(7_500) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.says("rodeo that felt off", 7_600, 8_350)
            call.at(hit) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.says("Include what we just said", 11_000, 12_000)
            call.run(untilMs = 15_000)
            assertEquals(if (hit > 9_000) 2 else 1, call.marks.size)
            assertFalse(call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single().allowed)
        }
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

    @Test fun complaintPreservesPendingRequestsWithoutClaimingAsides() {
        for (addressed in listOf(false, true)) {
            val call = call(CallMode.Direct)
            val earlier = "Read the next item"
            call.judgeLatencyMs = 2_500
            call.judge = FallbackJudge(Judge { JudgeAnswer.Addressed(if (addressed) "otto" else null, addressed) })
            call.backend.answers("otto", "Synthetic reply.")
            call.burooj.says(earlier, 1_000, 2_000)
            call.burooj.says("Otto, you keep cutting me off", 3_000, 3_700)
            if (!addressed) call.burooj.says("Otto", 6_000, 6_500)
            call.run(untilMs = 18_000)
            val mark = call.marks.single()
            assertTrue(mark.interruption && !mark.verified)
            assertTrue(call.events.filterIsInstance<CallEvent.JudgeAnswered>().first().at > mark.at)
            assertEquals(if (addressed) 1 else 0, call.backend.received.count { it.text == earlier })
            assertTrue(call.actions.none { it.value is CallAction.StopBotTurn })
            if (addressed) {
                val due = mark.at + StopHold.HOLD_MS
                val heard = call.speaker.spoken.single().at
                assertTrue("reply began at $heard, quiet until $due", heard in due..(due + 1_500))
            } else assertTrue(call.speaker.spoken.isEmpty())
        }
    }

    @Test fun aSilentFinishDuringComplaintQuietWarnsOnTheRowWithoutSpeaking() {
        val call = call(CallMode.Direct)
        call.judgeLatencyMs = 2_500
        call.backend.answers("otto", "")
        call.burooj.says("Read the next item", 1_000, 2_000)
        call.burooj.says("Otto, you keep cutting me off", 3_000, 3_700)
        call.run(untilMs = 18_000)
        val mark = call.marks.single()
        assertTrue(call.backend.received.single().at > mark.at)
        val warning = call.actions.single { it.value is CallAction.CheckBeforeRepeating }
        assertTrue(warning.at in mark.at until mark.at + StopHold.HOLD_MS)
        assertTrue(call.actions.none { (it.value as? CallAction.PlayCue)?.cue == Cue.DeliveryUncertain })
    }

    @Test fun complaintCutsAnOlderWarningThatTheWorkerCouldStillBePreparing() {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "")
        call.burooj.says("Otto, read the next item", 1_000, 2_000)
        call.burooj.says("Otto, you keep cutting me off", 4_200, 4_900)
        call.run(untilMs = 10_000)
        val warning = call.actions.single { (it.value as? CallAction.PlayCue)?.cue == Cue.DeliveryUncertain }
        val stop = call.actions.single { it.value == CallAction.StopCues }
        assertTrue(warning.at < stop.at)
        assertEquals(call.marks.single().at, stop.at)
        assertEquals(1, call.actions.count { it.value is CallAction.CheckBeforeRepeating })
    }

    @Test fun aNewRequestAfterAComplaintCanStillBeAnsweredImmediately() {
        val call = call(CallMode.Direct)
        call.backend.answers("otto", "Synthetic reply.")
        call.burooj.says("Otto, you keep cutting me off", 3_000, 3_700)
        call.burooj.says("Otto, read the next item", 6_000, 7_000)
        call.run(untilMs = 18_000)
        val sent = call.backend.received.single().at
        val heard = call.speaker.spoken.single().at
        assertTrue(heard < call.marks.single().at + StopHold.HOLD_MS)
        assertTrue("sent at $sent, reply began at $heard", heard in (sent + 1_200)..(sent + 2_000))
    }

    @Test fun quotedAndOtherVoiceDoNotMarkEvenWithSpotter() {
        val examples = listOf("Radio, that felt off is the example she gave me.", "Radio, that felt off, she said.",
            "She said, “Radio, that felt off”", "She said, rodeo that felt off", "“rodeo that felt off.”")
        for (example in examples) for (hit in listOf(2_200L, 2_650L)) {
            val call = call(CallMode.Direct)
            call.backend.answers("otto", "Fine.")
            call.burooj.says(example, 1_000, 2_000)
            call.at(hit) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.someoneElseSays("Radio, that felt off", 7_000, 8_000)
            call.burooj.someoneElseSays("Otto, you keep cutting me off", 10_000, 11_000)
            call.run(untilMs = 15_000)
            assertTrue("$example at $hit", call.marks.isEmpty())
        }
    }

    @Test fun separateNearbyMarksAreNotOneTargetAndDuplicateHitsAreNotNewTargets() {
        val call = call(CallMode.Live)
        call.burooj.says("Radio, that felt off", fromMs = 1_000, toMs = 2_000)
        call.at(2_650) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.at(2_660) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.says("Radio, that felt off", fromMs = 3_000, toMs = 4_000)
        call.at(3_850) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.says("Radio, that felt off", 5_000, 6_000)
        call.run(untilMs = 9_000)
        assertEquals(listOf(2_650L, 3_850L, 6_550L), call.marks.map { it.at })
    }

    @Test fun onlyAnImmediateSeparateRequestCanAuthorizeWordsOverPlayback() {
        for (prefix in listOf("Please do not", "Only if I confirm later", null)) duringReply(prefix)
        duringReply("Please do not", withMark = true)
        for (prefix in listOf("Don't", "")) duringReply(prefix, voice = OwnVoice.Unjudged)
        duringReply("Don't", voice = OwnVoice.SomeoneElse)
    }

    private fun duringReply(prefix: String?, withMark: Boolean = false, voice: OwnVoice = OwnVoice.Burooj) {
        for (mode in modes) {
            val call = answering(mode, BargeInStyle.Off)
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

    @Test fun speechResumingBeforeTheTranscriptOverridesEitherVerdict() {
        for (verdict in listOf(TurnModelSays.Complete, TurnModelSays.Incomplete))
            unfinished(verdict) { burooj.says("Only if I confirm later", 9_450, 11_500) }
    }

    @Test fun aLateIncompleteVerdictCannotAuthorizeWords() = unfinished {
        at(10_000) { CallEvent.TurnModelVerdict(it, pausedAt = 9_000, complete = false) }
    }
    @Test fun silenceCannotSubstituteForAMissingVerdict() = unfinished(TurnModelSays.Incomplete) { burooj.turnModelMs = 1_800 }
    @Test fun aConditionAfterAPauseCannotAuthorizeWords() = unfinished { burooj.says("Only after I confirm", 9_700, 11_500) }

    @Test fun reconnectBeforeOrAfterTheTranscriptCannotAuthorizeWords() {
        for ((loss, back) in listOf(9_200L to 9_500L, 10_000L to 10_500L)) unfinished {
            at(loss) { CallEvent.Connectivity(it, false) }
            at(back) { CallEvent.Connectivity(it, true) }
        }
    }

    @Test fun aHoldCancelsPendingPermission() = unfinished {
        at(10_000) { CallEvent.PhoneHold(it, true) }
        at(10_500) { CallEvent.PhoneHold(it, false) }
    }

    private fun unfinished(verdict: TurnModelSays = TurnModelSays.Complete, then: CallTimeline.() -> Unit) {
        for (mode in modes) {
            val call = answering(mode, BargeInStyle.Off)
            call.burooj.says("Radio, that felt off", 6_000, 7_000)
            call.burooj.says("Include what we just said", 8_000, 9_000, verdict)
            call.then()
            call.run(untilMs = 14_000)
            assertTrue(call.marks.single().verified)
            assertFalse(mode.name, call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }.single().allowed)
        }
    }

    @Test fun examplesAndBystandersCannotAuthorizeAnything() {
        for (mode in modes) {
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
        val call = answering(CallMode.Direct)
        call.judge = FallbackJudge(Judge { question ->
            when (question) {
                is JudgeQuestion.Interruption -> JudgeAnswer.Interruption.PlaysOn
                is JudgeQuestion.Addressed -> if ("interrupting" in question.transcript)
                    JudgeAnswer.Addressed(null, false) else JudgeAnswer.Addressed("otto")
                else -> error("unexpected question")
            }
        })
        call.burooj.says("You keep interrupting me", fromMs = 6_000, toMs = 7_000)
        call.run(untilMs = 14_000)
        assertTrue(call.marks.isEmpty())
        assertTrue(call.speaker.stoppedAt.isEmpty())
    }

    @Test fun complaintsYieldImmediatelyEvenOfflineAndOnlyUnquotedOnesMarkTheMoment() {
        val phrases = listOf("Otto, you keep cutting me off!", "You keep cutting me off.", "Radio, that felt off")
        val scenarios = listOf(7_550L, 9_000L, 9_001L).flatMap { listOf(it to null, it to "whole") } +
            listOf("split", "unjudged", "blank", "question", "words").map { 7_550L to it }
        for (mode in modes) for (text in phrases) for ((at, quote) in scenarios) {
            val call = answering(mode)
            if (mode == CallMode.Direct) call.at(5_000) { CallEvent.Connectivity(it, online = false) }
            call.burooj.stretch(text, 6_000, 7_000, voice = OwnVoice.Burooj).forEach { (t, make) ->
                call.at(if (t == 7_550L) at else t, make)
            }
            if (quote == "words") call.burooj.says("were the words she used", 7_700, 9_200)
            if (quote == "whole") call.burooj.says("is the example she gave me", 7_700, 9_200)
            if (quote == "question") call.burooj.says("is the example she gave me. How should I reply?", 7_700, 10_500)
            if (quote in listOf("split", "unjudged", "blank")) {
                val voice = if (quote == "split") OwnVoice.Burooj else OwnVoice.Unjudged
                val fragment = if (quote == "blank") "" else "is the"
                call.burooj.stretch(fragment, 7_700, 8_300, TurnModelSays.Incomplete, voice).forEach { (t, make) -> call.at(t, make) }
                call.burooj.says("example she gave me", 8_950, 10_050)
            }
            call.run(untilMs = 14_000)
            assertEquals(if (quote == null) listOf(at) else emptyList(), call.marks.map { it.at })
            if (text.startsWith("Radio")) continue
            assertEquals(listOf(at), call.actions.filter { it.value is CallAction.StopPlayback }.map { it.at })
            if (mode == CallMode.Direct) assertEquals(listOf(at), call.speaker.stoppedAt)
            assertTrue(call.actions.none { it.value is CallAction.StopBotTurn || "cutting" in it.value.toString() })
            if (quote != null) continue
            val mark = call.marks.single()
            assertTrue(mark.interruption && mark.verified)
            assertEquals(MarkMoment.Playing, mark.during)
            assertEquals(1, call.backend.received.size + call.liveVoice.received.size)
        }
    }

    @Test fun repeatRequestAndQuotationStayDistinctAcrossPauses() {
        val prompt = "Repeat after me:"
        val marker = "Radio, that felt off."
        for (mode in modes) for (lead in listOf(prompt, "Can you repeat that?", "Otto, my line was")) for (parts in 1..3) {
            val call = call(mode)
            if (parts > 1) call.burooj.says(lead, 1_000, 2_000, TurnModelSays.Incomplete)
            if (parts == 3) {
                call.burooj.says("Radio,", 2_700, 3_700, TurnModelSays.Incomplete)
                call.burooj.says("that felt off.", 4_400, 5_400)
            } else call.burooj.says(if (parts == 2) marker else "$lead $marker", 2_700, 3_800)
            call.run(untilMs = 9_000)
            if (lead.endsWith("?")) assertFalse(call.marks.single().verified) else assertTrue(call.marks.isEmpty())
            assertEquals(if (lead.endsWith("?")) lead else "$lead $marker", call.sent.joinToString(" "))
        }
    }

    @Test fun aQuotedLeadInBeforeAPauseCannotMakeAMarkOrGiveConsent() {
        for (example in listOf("Radio, that felt off is the example she gave me.", "Radio, that felt off, she said.")) {
            assertEquals(example to false, FeltOff.strip(example))
            assertEquals(0, FeltOff.splitAt("Radio", example.substringAfter(", ")))
        }
        for (report in listOf("I heard an echo.", "Can you repeat that?", "There was an echo.")) {
            assertEquals(report to true, FeltOff.strip("$report Radio, that felt off."))
            assertFalse(FeltOff.introducesQuote(report))
        }
        assertEquals("Spell “Otto”." to true, FeltOff.strip("Radio, that felt off. Spell “Otto”."))
        for (pause in listOf(",", ".")) assertEquals("can you repeat that?" to true, FeltOff.strip("Radio, that felt off$pause can you repeat that?"))
        for (mode in modes) {
            val call = call(mode)
            call.burooj.says("She said, hey", 1_000, 2_000)
            call.burooj.says("Radio, that felt off", 2_700, 3_800)
            call.at(4_500) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.says("For example, okay", 8_000, 9_000)
            call.burooj.says("Include what we just said", 9_700, 10_700)
            call.burooj.says("She said", 14_000, 15_000)
            call.burooj.says("Include what we just said", 15_700, 16_800)
            call.run(untilMs = 20_000)
            assertTrue(call.marks.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.IncludeFeedbackWords })
        }
    }

    @Test fun neitherAHesitationNorAPauseInsideQuotesEndsTheExample() {
        val leads = listOf("Her exact words were:", "Repeat after me:", "She said to me:", "She said, hey", "She said", "She said…", "She said...", "“One moment.", "‘I’m ready.", "'I'm ready.")
        for (lead in leads) assertFalse(lead, FeltOff.strip("$lead Radio, that felt off").second)
        val unfinished = "My line was"
        for (mode in modes) for (lead in leads + unfinished) for (voice in listOf(OwnVoice.Unjudged, OwnVoice.Burooj)) {
            val call = answering(mode, BargeInStyle.Off)
            call.burooj.says(lead, 6_000, 7_000, if (lead == unfinished || lead.endsWith(":")) TurnModelSays.Incomplete else TurnModelSays.Complete)
            if (lead == unfinished && voice == OwnVoice.Burooj) {
                call.burooj.says("Radio", 7_700, 8_700)
                call.burooj.says("that felt off", 9_400, 10_400)
            } else {
                call.burooj.says("Radio, that felt off", 7_700, 8_700)
                call.burooj.says("Include what we just said", 9_400, 10_400)
            }
            call.burooj.stretch(lead, 13_000, 14_000, voice = voice).forEach { (t, make) -> call.at(t, make) }
            if (voice == OwnVoice.Burooj)
                call.burooj.stretch("", 14_700, 15_100, voice = OwnVoice.Unjudged).forEach { (t, make) -> call.at(t, make) }
            call.burooj.says(if (voice == OwnVoice.Unjudged) "Radio, that felt off" else "Radio, that felt off.”", 15_800, 16_800)
            call.burooj.says("Include what we just said", 17_500, 18_500)
            call.run(untilMs = 22_000)
            assertTrue(call.marks.isEmpty())
            val requests = call.actions.mapNotNull { it.value as? CallAction.IncludeFeedbackWords }
            assertTrue(if (lead == unfinished) requests.none { it.allowed } else requests.isEmpty())
        }
    }

    @Test fun aQuotedSplitMarkerCannotAuthorizeAnImmediateRequest() {
        for (mode in modes) for (quote in listOf("before", "after", null)) {
            val call = answering(mode, BargeInStyle.Off)
            if (quote == "before") call.burooj.says("She said", 6_000, 7_000)
            call.burooj.says("Radio", 7_700, 8_700)
            call.burooj.says("that felt off", 9_400, 10_400)
            if (mode == CallMode.Live) call.at(11_050) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
            call.burooj.says(if (quote == "after") "is the example she gave me" else "Include what we just said", 11_100, 12_100)
            call.run(untilMs = 15_000)
            assertEquals(if (quote == null) 1 else 0, call.marks.size)
            assertEquals(quote == null, call.actions.any { (it.value as? CallAction.IncludeFeedbackWords)?.allowed == true })
        }
    }

    @Test fun localReadingsOwnTheirMarksAndOnlyTheirOwnStops() {
        for (verified in listOf(false, true)) for (words in listOf(
            "Radio, that felt off", "Otto, you keep cutting me off", "You keep cutting me off",
        )) for (late in listOf(false, true)) {
            val call = call(CallMode.Live)
            val job = "Otto, add milk to my list"
            call.liveVoice.answers("Okay.")
            call.liveVoice.answers("Fine.")
            if (verified) call.backend.answers("otto", "Added milk.", afterMs = 5_500)
            else call.backend.fails("otto", afterMs = 5_500)
            call.burooj.says(job, 1_000, 2_000)
            call.burooj.says("Otto, how are you?", 4_000, 5_000)
            // Drive the actual playback boundaries separately from the queue.
            if (late) call.burooj.says("Otto, next", 9_000, 10_000)
            call.at(11_000) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
            call.burooj.says(words, 12_000, 13_000)
            if (late) {
                call.at(13_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
                call.at(13_200) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
            }
            call.run(17_000)
            val reading = call.actions.map { it.value }.filterIsInstance<CallAction.PassContextToLiveVoice>().single { it.spoken }
            assertEquals(verified, reading.pendingResult?.verifiedResult)
            val id = requireNotNull(reading.relayTurnId)
            val mark = call.marks.single()
            assertEquals(id, mark.turnId)
            assertEquals(MarkMoment.Playing, mark.during)
            assertTrue(call.transcript.none { it.speaker == Speaker.Burooj && it.turnId == id })
            assertEquals(listOf(job), call.backend.received.map { it.text })
            assertTrue(call.liveVoice.received.none { it.second == words })
            val stops = call.actions.mapNotNull { it.value as? CallAction.StopPlayback }
            assertEquals(if (late || words.startsWith("Radio")) emptyList() else listOf(CallAction.StopPlayback(id)), stops)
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
        call.run(untilMs = 12_000)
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

    @Test fun onlyTheCallerCanMarkAndAnOrdinaryMarkerPreservesPlayback() {
        for (mode in modes) for (caller in listOf(false, true)) {
            val call = answering(mode)
            if (caller) call.burooj.says("Radio, that felt off", 6_000, 7_000)
            else call.burooj.someoneElseSays("You keep cutting me off", 6_000, 7_000)
            call.run(untilMs = 14_000)
            assertEquals(if (caller) 1 else 0, call.marks.size)
            assertTrue(call.speaker.stoppedAt.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.StopPlayback || it.value is CallAction.StopBotTurn })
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
