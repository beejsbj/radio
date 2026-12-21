package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-367 #13. An interruption can end with a command or with those very words as dictation. */
class InterruptionTailPrivacyTest {
    private val first = "Otto, read the weekly forecast"
    private val tail = "what about Friday, send now"
    private val room = "check the blue timetable"
    private val fresh = "Otto, $room"

    private fun call(
        words: String = tail,
        next: String? = room,
        hit: Long? = null,
        delay: Long = 1_500,
        pause: TurnModelSays = TurnModelSays.Incomplete,
        other: Boolean = false,
        echo: Boolean = false,
        twoBots: Boolean = false,
        extraBot: String? = null,
        cues: Boolean = true,
        opening: String = "Otto, stop, ",
        enrolled: Boolean = true,
    ) = CallTimeline(CallEngine("stop-tail")).apply {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Interruption) delay else null }
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, cues = cues)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
            roster = listOfNotNull(otto, if (twoBots) CallBot("rose", "Rose", voice = "synthetic") else null,
                extraBot?.let { CallBot("other", it, voice = "synthetic") }),
            ownVoice = enrolled, startedLocked = enrolled, protectDirect = enrolled) }
        ticks(untilMs = 25_000)
        val reply = "Monday should be calm with a few light showers. Tuesday and Wednesday will be warmer, " +
            "with a light breeze in the evening and clear skies overnight."
        backend.answers("otto", if (echo) "The button says Send now. $reply" else reply)
        backend.tools["blue timetable"] = "lookup"
        burooj.says(first, 1_000, 2_000)
        burooj.says("$opening$words", 6_000, 7_200, pause)
        if (hit != null) at(hit) { CallEvent.KeywordHit(it, Keyword.SendNow) }
        if (next != null) {
            if (other) burooj.someoneElseSays(next, 8_200, 10_000)
            else burooj.says(next, 8_200, 10_000)
        }
    }

    private fun CallTimeline.checkPrivate(cues: Boolean = true) {
        burooj.says("Otto", 14_500, 15_100)
        at(16_500) { CallEvent.Connectivity(it, online = false) }
        at(17_000) { CallEvent.Connectivity(it, online = true) }
        burooj.says(fresh, 19_000, 20_000)
        at(23_000) { CallEvent.EndRequested(it) }
        run(untilMs = 18_000)
        assertEquals(6_000L to true, speaker.volume.first())
        assertEquals(1, speaker.stoppedAt.size)
        assertTrue("An aside ran the lookup", backend.toolCalls.isEmpty())
        assertEquals(listOf(first), backend.received.map { it.text })
        assertEquals(listOf(first), actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line }
            .filter { it.speaker == Speaker.Burooj }.map { it.text })
        assertTrue(actions.none { room in it.value.toString() })
        assertEquals(if (cues) 1 else 0, actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        run(untilMs = 25_000)
        assertEquals(listOf(first, fresh), backend.received.map { it.text })
        assertEquals(listOf("lookup" to fresh), backend.toolCalls.map { it.second to it.third })
        assertTrue(backend.stopped.isEmpty() && backend.cardAnswers.isEmpty())
    }

    // The first segment arrives at 7.75 s. The button falls on either side of the same
    // local interruption verdict at 7.85 s, while a newer stretch is still in flight.
    private fun pressed(atMs: Long, words: String, continuation: String, other: Boolean = false) =
        call(words = words, next = null, delay = 100).apply {
            if (other) burooj.someoneElseSays(continuation, 7_800, 10_000)
            else burooj.says(continuation, 7_800, 10_000)
            at(atMs) { CallEvent.TalkPressed(it) }
        }

    @Test fun aPressCannotJoinTwoAddressesIntoADifferentBotsName() {
        for (press in listOf(7_825L, 7_875L)) {
            val call = call(words = "note the tag: Coach", next = null, delay = 100, extraBot = "Coach Otto").apply {
                burooj.says("Otto, $room.", 7_800, 10_000)
                at(press) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf("otto" to first), call.backend.received.map { it.botId to it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun pressingAfterABareStopLeavesTheNextRequestToItsOwnPauseAndRecipient() {
        val next = "Rose, $room."
        for (delivery in listOf(7_770L, 7_825L, 7_875L)) for (delay in listOf(100L, 3_500L)) {
            for (pause in listOf(TurnModelSays.Complete, TurnModelSays.Incomplete)) {
                val call = call(words = "Otto, stop", next = null, opening = "", delay = delay, twoBots = true).apply {
                    burooj.says(next, 7_800, 10_000, pause)
                    at(delivery) { CallEvent.TalkPressed(it, pressedAt = 7_770) }
                }.run(untilMs = if (pause == TurnModelSays.Complete) 9_990 else 11_800)
                assertTrue(call.backend.toolCalls.isEmpty())
                call.run(untilMs = 16_000)
                assertEquals("delivery $delivery, delay $delay, pause $pause",
                    listOf("otto" to first, "rose" to next), call.backend.received.map { it.botId to it.text })
                assertEquals(listOf(next), call.backend.toolCalls.map { it.third })
                assertTrue(call.actions.none { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
            }
        }
    }

    @Test fun aPressKeepsACompletedPauseSeparateButCannotSplitAnUnfinishedRequest() {
        val draft = "Otto, read the sample draft"
        for (delivery in listOf(7_825L, 7_875L, 9_800L)) for (next in listOf(room, "and Saturday", "Rose, $room")) {
            for (pause in listOf(TurnModelSays.Complete, TurnModelSays.Incomplete)) {
                val call = call(words = draft, next = null, opening = "", delay = 100, twoBots = true, pause = pause).apply {
                    burooj.says(next, 7_800, 10_000)
                    at(delivery) { CallEvent.TalkPressed(it, pressedAt = 7_770) }
                }.run(untilMs = 15_000)
                val complete = pause == TurnModelSays.Complete
                val expected = if (complete) listOf("otto" to first, "otto" to draft) else listOf("otto" to first)
                val rose = complete && next.startsWith("Rose")
                assertEquals("delivery $delivery, next $next, pause $pause",
                    if (rose) expected + ("rose" to next) else expected,
                    call.backend.received.map { it.botId to it.text })
                assertEquals(if (rose) listOf(next) else emptyList(), call.backend.toolCalls.map { it.third })
                if (!complete) assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
            }
        }
    }

    @Test fun anOlderPressCannotAuthorizeWordsAlreadyTranscribedAfterIt() {
        for (next in listOf(room, "and Saturday")) {
            val call = call(words = "Otto, read the sample draft", next = null, opening = "", delay = 100).apply {
                burooj.says(next, 7_800, 10_000, TurnModelSays.Incomplete)
                at(10_650) { CallEvent.TalkPressed(it, pressedAt = 7_770) }
            }.run(untilMs = 15_000)
            assertTrue(call.backend.received.none { next in it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
        }
    }

    @Test fun aQueuedPressEndsBeforeSpeechThatStartedAfterThePhysicalTap() {
        val draft = "read the sample draft"
        val call = call(words = draft, next = null, opening = "Otto, ", delay = 100, pause = TurnModelSays.Complete).apply {
            burooj.says(room, 7_800, 10_000)
            at(7_825) { CallEvent.TalkPressed(it, pressedAt = 7_770) }
        }.run(untilMs = 15_000)
        assertEquals(listOf(first, "Otto, $draft"), call.backend.received.map { it.text })
        assertTrue(call.backend.toolCalls.isEmpty())
        // A separate stretch is judged for its own recipient. No bot, transcript
        // or feedback action can get it from the press on the earlier request.
        val uses = call.actions.map { it.value }.filter { room in it.toString() }
        assertEquals(listOf(room), uses.map { ((it as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript })
    }

    @Test fun theSecondBotsNameCannotClaimTheFirstRequestOnATap() {
        val draft = "Otto, read the sample draft."
        val next = "Rose, $room."
        for (delay in listOf(100L, 3_500L)) {
            val call = call(words = draft, next = null, opening = "", delay = delay, twoBots = true).apply {
                burooj.says(next, 7_800, 10_000)
                at(7_825) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf("otto" to first, "otto" to draft, "rose" to next),
                call.backend.received.map { it.botId to it.text })
            assertEquals(listOf(next), call.backend.toolCalls.map { it.third })
        }
    }

    @Test fun pressingDuringAnAsideCannotLendTheOriginalAddressToTheRoom() {
        for (draft in listOf("Otto, read the sample draft.", "Otto, read the sample draft")) {
            val asides = listOf("Sam, $room.", "Sam $room", room, "Sam, $room. Otto, keep reading.",
                "Only for Saturday. Sam, $room.", "Only for Saturday, Sam, $room.",
                "only for Saturday and Sam $room", "only for tomorrow Sam $room", "and Saturday Sam $room",
                "only for Saturday hey Sam $room", "only for Saturday - hey Sam $room",
                "unless Sam $room", "only for Sam", "only for Sunday “Sam $room”")
            for (aside in asides) {
                for (press in listOf(7_825L, 7_875L)) {
                    val call = call(words = draft, next = null, opening = "", delay = 100, cues = false).apply {
                        burooj.says(aside, 7_800, 10_000)
                        at(press) { CallEvent.TalkPressed(it) }
                        burooj.says("Otto", 13_800, 14_300)
                    }.run(untilMs = 18_000)
                    assertEquals(listOf(first), call.backend.received.map { it.text })
                    assertTrue(call.backend.toolCalls.isEmpty())
                    assertTrue(call.actions.none { room in it.value.toString() })
                }
            }
        }
    }

    @Test fun aSingleDescriptionStillGoesToTheNamedBot() {
        val request = "Otto, check when my sister Rose, who works nights, can collect the draft."
        val call = call(words = request, next = null, opening = "", delay = 100, twoBots = true,
            pause = TurnModelSays.Complete).run(untilMs = 15_000)
        assertEquals(listOf("otto" to first, "otto" to request), call.backend.received.map { it.botId to it.text })
    }

    @Test fun aNameAfterARelationshipRequiresARepeatWhenTheTwoReadingsDisagree() {
        for ((left, right) in listOf(
            "Otto, check when my sister" to "Rose, who works nights, can collect the draft.",
            "Otto, review the message from a friend of mine," to "Rose, before noon.",
            "Otto, describe the bot named" to "Rose, please.",
        )) for (press in listOf(7_825L, 7_875L)) {
            val call = call(words = left, next = null, opening = "", delay = 100, twoBots = true).apply {
                burooj.says(right, 7_800, 10_000)
                at(press) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf("otto" to first), call.backend.received.map { it.botId to it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun aSecondAddressWithoutAClearBoundaryCannotClaimEitherPart() {
        for ((left, right) in listOf(
            "Otto, show me the sample draft my sister wrote yesterday" to "Rose, $room.",
            "Otto, find my sister" to "Rose, $room.",
            "Otto, check the address from a friend of mine" to "Rose, $room.",
            "Otto, read the note for my sister" to "Rose, phone me.",
            "Otto, tell me which number was called" to "Rose, read my letter.",
            "Otto, read the sample draft" to "Rose, $room.",
            "Otto, read the sample draft," to "Rose, $room.",
            "Otto, read the sample draft." to "Only for tomorrow. Rose, $room.",
            "Otto, read the sample draft" to "Only for tomorrow. Rose, $room.",
        )) for (press in listOf(7_825L, 7_875L)) {
            val call = call(words = left, next = null, opening = "", delay = 100, twoBots = true).apply {
                burooj.says(right, 7_800, 10_000)
                at(press) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf("otto" to first), call.backend.received.map { it.botId to it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun quotedSpeechAcrossTheTapNeverAddressesTheBotInsideIt() {
        for ((left, right) in listOf(
            "Otto, transcribe this: “" to "Rose, $room.”",
            "Otto, write for Rose: \"" to "Rose, $room.\"",
            "Otto, read this: «He said ‘" to "Rose, $room.’»",
            "Otto, read the label: “" to "Rose, $room",
        )) for (press in listOf(7_825L, 7_875L)) {
            val call = call(words = left, next = null, opening = "", delay = 100, twoBots = true).apply {
                burooj.says(right, 7_800, 10_000)
                at(press) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf("otto" to first, "otto" to "$left $right"),
                call.backend.received.map { it.botId to it.text })
        }
    }

    @Test fun aQuoteClosingBeforeAnotherRequestCannotBeSplitAtThePause() {
        val call = call(words = "Otto, take this note: “", next = null, opening = "", delay = 100, twoBots = true).apply {
            burooj.says("Rose, hurry.” Rose, $room.", 7_800, 10_000)
            at(7_875) { CallEvent.TalkPressed(it) }
        }.run(untilMs = 15_000)
        assertEquals(listOf(first), call.backend.received.map { it.text })
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
    }

    @Test fun noSecondRequestIsInventedForAnAmbiguousAddressOrPossibleCommand() {
        for (second in listOf("Rose", "Rose, $room")) {
            val draft = if (second == "Rose") "read the draft" else "read the draft, send now"
            val call = call(words = draft, next = null, opening = "Otto, ", delay = 100, twoBots = true).apply {
                burooj.says(second, 7_800, 10_000)
                at(7_825) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 15_000)
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun aNewStretchCannotTakeThePreviousConfirmedCommandAsDictation() {
        for ((keyword, label) in listOf(Keyword.SendNow to "send now", Keyword.HoldOn to "hold on")) {
            val call = call(words = room, next = null, delay = 1_200, cues = false).apply {
                at(7_800) { CallEvent.SpeechStarted(it) }
                at(9_400) { CallEvent.TurnModelVerdict(it, pausedAt = 9_000, complete = false) }
                at(9_430) { CallEvent.SpeechSegment(it, 7_800, 9_000, "only for Sunday, $label", OwnVoice.Burooj) }
                burooj.says("use the draft version", 9_460, 10_800)
                at(9_500) { CallEvent.KeywordHit(it, keyword) }
            }.run(untilMs = 11_200)
            assertEquals(listOf(8_950L), call.speaker.stoppedAt)
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            call.run(untilMs = 16_000)
            val expected = "$room only for Sunday use the draft version"
            assertEquals(listOf(first, expected), call.backend.received.map { it.text })
            assertEquals(listOf(expected), call.backend.toolCalls.map { it.third })
        }
    }

    private fun acrossCut(command: Keyword, transcriptAt: Long, to: Long = 9_000) =
        call(words = room, next = null, delay = 1_200, cues = false).apply {
            val words = "only for Sunday, " + if (command == Keyword.HoldOn) "hold on" else "send now"
            at(7_800) { CallEvent.SpeechStarted(it) }
            at(to + 400) { CallEvent.TurnModelVerdict(it, pausedAt = to, complete = true) }
            at(transcriptAt) { CallEvent.SpeechSegment(it, 7_800, to, words, OwnVoice.Burooj) }
            at(9_500) { CallEvent.KeywordHit(it, command) }
            at(14_000) { CallEvent.TalkPressed(it) }
        }

    @Test fun aMatchingHoldKeepsTheLookupBackOnEitherSideOfTheSpeechEndpoint() {
        for ((to, transcriptAt) in listOf(8_800L to 9_450L, 8_800L to 9_550L, 9_520L to 10_070L)) {
            val call = acrossCut(Keyword.HoldOn, transcriptAt, to = to).run(untilMs = 13_900)
            assertEquals(listOf(8_950L), call.speaker.stoppedAt)
            assertTrue("Ran before the tap after transcript at $transcriptAt", call.backend.toolCalls.isEmpty())
            assertEquals(listOf(first), call.backend.received.map { it.text })
            call.run(untilMs = 17_000)
            assertEquals(listOf(first, "$room only for Sunday"), call.backend.received.map { it.text })
            assertEquals(listOf("$room only for Sunday"), call.backend.toolCalls.map { it.third })
        }
    }

    @Test fun holdOnAcrossTheCutKeepsTheWholeLookupBackInEitherOrder() {
        for (transcriptAt in listOf(9_450L, 9_550L)) {
            val call = acrossCut(Keyword.HoldOn, transcriptAt).run(untilMs = 13_900)
            assertEquals(listOf(8_950L), call.speaker.stoppedAt)
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            call.run(untilMs = 17_000)
            assertEquals(listOf(first, "$room only for Sunday"), call.backend.received.map { it.text })
            assertEquals(listOf("$room only for Sunday"), call.backend.toolCalls.map { it.third })
        }
    }

    @Test fun sendNowAcrossTheCutSendsTheCompleteLookupOnceInEitherOrder() {
        for (transcriptAt in listOf(9_450L, 9_550L)) {
            val call = acrossCut(Keyword.SendNow, transcriptAt).run(untilMs = 10_400)
            assertEquals(listOf(8_950L), call.speaker.stoppedAt)
            assertEquals(listOf(first, "$room only for Sunday"), call.backend.received.map { it.text })
            assertEquals(listOf("$room only for Sunday"), call.backend.toolCalls.map { it.third })
        }
    }

    @Test fun anEarlierStretchEndingBeforeTheCutCannotAcquireTheReplysHit() {
        for (transcriptAt in listOf(9_450L, 9_550L)) {
            val call = acrossCut(Keyword.SendNow, transcriptAt, to = 8_800).run(untilMs = 13_900)
            assertEquals(listOf(first, "$room only for Sunday, send now"), call.backend.received.map { it.text })
        }
    }

    @Test fun pressingDuringAQualifierSendsTheCompleteRequestOnceForEitherVerdictOrder() {
        for (at in listOf(7_825L, 7_875L)) {
            val call = pressed(at, room, "only for Saturday").run(untilMs = 9_900)
            assertTrue("A partial request ran at $at", call.backend.toolCalls.isEmpty())
            call.run(untilMs = 11_000)
            assertEquals(listOf(first, "$room only for Saturday"), call.backend.received.map { it.text })
            assertEquals(listOf("lookup" to "$room only for Saturday"),
                call.backend.toolCalls.map { it.second to it.third })
        }
    }

    @Test fun aPeriodInTheTranscriptDoesNotEndAnUnfinishedLookupAtTheTap() {
        for (at in listOf(7_825L, 7_875L)) {
            for (mark in listOf(".", "?", "!")) {
                val call = pressed(at, "$room$mark", "only for Saturday").run(untilMs = 9_900)
                assertTrue(call.backend.toolCalls.isEmpty())
                call.run(untilMs = 15_000)
                val text = "$room$mark only for Saturday"
                assertEquals(listOf("otto" to first, "otto" to text), call.backend.received.map { it.botId to it.text })
                assertEquals(listOf("lookup" to text), call.backend.toolCalls.map { it.second to it.third })
            }
        }
    }

    @Test fun directWithoutAVoicePrintKeepsAnExactDayRestrictionOnTheCurrentBot() {
        for (mark in listOf("", ".")) {
            val call = call(words = "$room$mark", next = null, opening = "stop, ", delay = 100,
                twoBots = true, enrolled = false).apply {
                burooj.says("only for Saturday", 8_200, 10_000)
                at(8_400) { CallEvent.TalkPressed(it) }
            }.run(untilMs = 9_900)
            assertEquals(listOf(7_850L), call.speaker.stoppedAt)
            assertTrue(call.backend.toolCalls.isEmpty())
            call.run(untilMs = 15_000)
            val text = "$room$mark only for Saturday"
            assertEquals(listOf("otto" to first, "otto" to text), call.backend.received.map { it.botId to it.text })
            assertEquals(listOf("lookup" to text), call.backend.toolCalls.map { it.second to it.third })
        }
    }

    @Test fun aQueuedTapCannotRunALookupWhenTheRestrictionMayHaveBegunBeforeIt() {
        for (at in listOf(7_845L, 7_875L, 10_650L)) {
            val call = call(words = room, next = null, delay = 100).apply {
                // The recognizer observes a new stretch after the physical press.
                // Nothing proves that it also began after the press.
                burooj.says("only for Saturday", 7_840, 10_000, TurnModelSays.Incomplete)
                at(at) { CallEvent.TalkPressed(it, pressedAt = 7_825) }
            }.run(untilMs = 9_900)
            assertTrue("Unqualified lookup at $at", call.backend.toolCalls.isEmpty())
            call.run(untilMs = 15_000)
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun pressingBeforeTheCutCannotRunALookupAheadOfItsQualifier() {
        val call = pressed(7_825, "$room, send now", "only for Saturday").run(untilMs = 9_900)
        assertEquals(listOf(7_850L), call.speaker.stoppedAt)
        assertTrue("Lookup before the qualifier finished: ${call.backend.toolCalls}", call.backend.toolCalls.isEmpty())
        call.run(untilMs = 15_000)
        assertEquals(listOf(first), call.backend.received.map { it.text })
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
    }

    @Test fun pressingBeforeTheCutCannotLeaveAnAsideForABareName() =
        pressed(7_825, tail, room).checkPrivate()

    @Test fun pressingAfterTheCutAlreadyProtectsTheAside() =
        pressed(7_875, tail, room).checkPrivate()

    @Test fun aDifferentSpeakerCannotCancelOrExtendTheCallersPressedTurn() {
        val call = pressed(7_825, tail, room, other = true).run(untilMs = 15_000)
        assertEquals(listOf(first, tail), call.backend.received.map { it.text })
        assertTrue(call.backend.toolCalls.isEmpty() && call.actions.none { room in it.value.toString() })
    }

    @Test fun missingHitCannotExtendTheNameToAnAside() = call().checkPrivate()

    @Test fun namedInterruptionWithoutStopCannotLendItsNameToAnAside() =
        call(opening = "Otto, ").checkPrivate()

    @Test fun namedInterruptionKeepsQuotedWordsAndTheirBoundary() {
        val literal = "read the label “send now”."
        call(opening = "Otto, ", words = literal, hit = 7_650, delay = 3_500).checkPrivate()
        val single = call(opening = "Otto, ", words = literal, next = null, hit = 7_950, delay = 100)
            .run(untilMs = 15_000)
        assertEquals(listOf(first, "Otto, $literal"), single.backend.received.map { it.text })
        assertTrue(single.backend.received.last().at >= 10_200)
    }

    @Test fun namedInterruptionStillAcceptsAContinuationButNotAQuotedAddress() {
        val request = call(opening = "Otto, ", words = "what about Friday", next = "and Saturday")
            .run(untilMs = 15_000)
        assertEquals(listOf(first, "Otto, what about Friday and Saturday"), request.backend.received.map { it.text })
        val quote = call(opening = "", words = "He said “Otto, send now”.", next = null).run(untilMs = 15_000)
        assertEquals(listOf(first), quote.backend.received.map { it.text })
    }

    @Test fun aHitOverPlaybackDoesNotResolveWhoSaidTheCommand() = call(hit = 7_950).checkPrivate()

    @Test fun botEchoAndALateVerdictCannotReleaseEitherFragment() =
        call(hit = 7_650, delay = 3_500, echo = true).checkPrivate()

    @Test fun aHitJustAfterTheCutWhileNewSpeechIsStartingCannotEraseTheBoundary() =
        call(hit = 8_300, delay = 100, cues = false).checkPrivate(cues = false)

    @Test fun aSingleLiteralInstructionKeepsItsLastWordsAndItsNormalPause() {
        val literal = "tell Otto not to send now"
        for (delay in listOf(100L, 1_500L)) {
            val call = call(words = literal, next = null, hit = 7_950, delay = delay).run(untilMs = 15_000)
            assertEquals(listOf(first, literal), call.backend.received.map { it.text })
            assertTrue(call.backend.received.last().at >= 10_200)
        }
    }

    @Test fun aCompletedBoundaryOrAnotherSpeakerLeavesTheOlderWordsAlone() {
        for (call in listOf(call(pause = TurnModelSays.Complete), call(other = true))) {
            call.run(untilMs = 15_000)
            assertEquals(listOf(first, tail), call.backend.received.map { it.text })
            assertTrue(call.backend.toolCalls.isEmpty() && call.transcript.none { room in it.text })
            assertTrue(call.actions.none { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        }
    }

    @Test fun ordinaryContinuationsAndStandaloneCommandsStillWork() {
        val question = "what about Friday"
        for (next in listOf("and Saturday", "send now")) {
            val call = call(words = question, next = next).run(untilMs = 15_000)
            val request = if (next == "send now") question else "$question $next"
            assertEquals(listOf(first, request), call.backend.received.map { it.text })
        }
    }
}
