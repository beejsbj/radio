package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-314. A duck is not permission to join separate thoughts into one claimable request. */
class PlayingMixedClaimTimelineTest {
    @Test fun `the second transcript arrived before the interruption verdict`() = play(3_700)
    @Test fun `the second thought was still being spoken at the interruption verdict`() = play(2_150)
    @Test fun `the same conversation with the interruption settled before the second thought`() = play(100)

    private fun play(interruptionMs: Long) {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val first = "Otto, check the morning pickup"
        val detail = "Otto, explain the route"
        val reply = "Start by the station and head for the park. Follow the river around the bend. " +
            "The last stretch takes you along the waterfront to the hotel."
        val customer = "please cancel the blue order"
        val amendment = "actually check the evening instead"
        val fresh = "Otto, check the evening schedule"
        val call = CallTimeline(CallEngine("playing")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 100
            judgeLatencyFor = { if (it is JudgeQuestion.Interruption) interruptionMs else null }
            burooj.handsFree = true
            burooj.checksVoice = true
            val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
                roster = listOf(otto), ownVoice = true, startedLocked = true) }
            ticks(untilMs = 40_000)
            backend.answers("otto", "Pickup at nine.", afterMs = 21_000)
            backend.answers("otto", reply, afterMs = 1_200)
            backend.answers("otto", "Pickup at six.")
            backend.tools["blue order"] = "cancel"
            backend.tools["evening"] = "lookup"
            burooj.says(first, 1_000, 1_800)
            burooj.says(detail, 3_500, 4_300)
            // Reply starts at 6.47 s. The caller finishes two complete thoughts 2.3 s apart.
            // Both are the enrolled voice. The first transcript arrives at 8.75 s, the second at 11.85 s.
            burooj.says(customer, 7_000, 8_200, TurnModelSays.Complete)
            burooj.says(amendment, 10_500, 11_300, TurnModelSays.Complete)
            burooj.says("Otto", 14_600, 15_250)
            at(17_000) { CallEvent.Connectivity(it, online = false) }
            at(17_500) { CallEvent.Connectivity(it, online = true) }
            burooj.says("Radio, that felt off", 19_000, 20_000)
            burooj.says(fresh, 28_000, 29_000)
        }
        call.run(untilMs = 26_000)
        assertEquals(7_000L to true, call.speaker.volume.first())
        assertEquals(listOf(8_750L + interruptionMs), call.speaker.stoppedAt)
        val addressed = call.actions.mapNotNull { ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Addressed)?.transcript }
        val diagnostic = "delay=$interruptionMs addressing=$addressed effects=${call.backend.toolCalls}"
        assertEquals(diagnostic, listOf(first, detail), call.backend.received.map { it.text })
        assertTrue(diagnostic, call.backend.toolCalls.isEmpty() && call.backend.stopped.isEmpty())
        assertTrue("separate thoughts went through one addressing decision: $addressed",
            addressed.none { customer in it && amendment in it })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue(listOf(first, detail, customer, amendment).none { it in mark.toString() })
        assertTrue(call.transcript.any { it.text == first })
        assertTrue(call.transcript.none { customer in it.text || amendment in it.text })

        call.run(untilMs = 40_000)
        assertEquals(listOf(first, detail, fresh), call.backend.received.map { it.text })
        assertEquals(listOf("lookup" to fresh), call.backend.toolCalls.map { it.second to it.third })
        assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.stopped.isEmpty())
        assertTrue(call.actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line?.text }
            .none { customer in it || amendment in it })
        assertEquals(1, call.speaker.spoken.count { it.text == "Pickup at nine." })
        assertEquals(1, call.speaker.spoken.count { it.text == "Pickup at six." })
    }

    private val otto = CallBot("otto", "Otto")
    private fun enrolled(delay: Long, locked: Boolean = true, style: BargeInStyle = BargeInStyle.DuckThenJudge) = CallTimeline(CallEngine("negation")).apply {
        judge = FallbackJudge(chain = null)
        judgeLatencyMs = 100
        judgeLatencyFor = { if (it is JudgeQuestion.Interruption) delay else null }
        burooj.handsFree = true
        burooj.checksVoice = true
        val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly, bargeIn = style)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, listOf(otto), ownVoice = true, startedLocked = locked) }
        ticks(untilMs = 35_000)
    }

    @Test fun noWaitOverApprovalStopsTheOriginalBeforeReplacement() {
        checkApproval(listOf("Otto, wait, email Alex instead" to "email Alex instead"))
        checkApproval(listOf(
            "Otto, no wait" to null, "Otto, no wait, yes" to null,
            "Otto, no wait, email Alex instead" to "email Alex instead",
            "No wait, Otto, email Alex instead" to "Otto, email Alex instead",
        ))
    }

    @Test fun aConflictingDocumentCannotRetireTheReportsApproval() = checkApproval(listOf(
        "Otto, wait, email Alex the invoice instead" to null,
        "Otto, wait, send the email with the invoice instead" to null,
        "Otto, actually, send it to Alex with the invoice instead" to null,
    ), clarify = true)

    @Test fun changingTheReportsRecipientRetiresJustThatApproval() = checkApproval(listOf(
        "Otto, wait, email Alex the report instead" to "email Alex the report instead",
    ))

    @Test fun waitNoCannotTradeAnEmailForAnUnrelatedTaxi() = checkApproval(listOf(
        "Otto, wait no, book a taxi" to null, "Wait no, Otto, book a taxi" to null,
    ), clarify = true)

    @Test fun waitNoKeepsTheNegationInAnEmailChange() = checkApproval(listOf(
        "Otto, wait no more email" to "no more email",
    ))

    @Test fun waitNoAloneCannotAnswerAnApproval() = checkApproval(listOf(
        "Otto, no wait, yes, thank you" to null, "Otto, wait no" to null, "Otto, wait no, yes" to null,
    ))

    @Test fun curlyApostrophesKeepTheWholeReplacementOverApproval() = checkApproval(listOf(
        "Otto, never mind that, email Alex, I don’t want Sam" to "email Alex, I don’t want Sam",
        "Otto, never mind that, don’t use Sam’s address" to "don’t use Sam’s address",
    ))

    @Test fun neverMindThatOverApprovalChangesTheJob() = checkApproval(listOf(
        "Otto, never mind that, email Alex instead" to "email Alex instead",
        "Never mind that, Otto, email Alex instead" to "Otto, email Alex instead",
        "Otto never mind that email Alex instead" to "email Alex instead",
    ))

    @Test fun cancelOverApprovalNeedsNoReplacement() = checkApproval(listOf(
        "Otto, never mind that" to null, "Otto, no wait, cancel" to null,
        "Otto, wait no, don't" to null,
    ), cancel = true)

    @Test fun aPoliteCancellationOverApprovalStartsNoNewWork() = checkApproval(listOf(
        "Scratch that, Otto" to null, "Otto, cancel that, thanks" to null,
        "Never mind that, Otto" to null, "Otto, forget it, never mind" to null,
    ), cancel = true)

    @Test fun cancellingPolitelyOverApproval() = checkApproval(listOf(
        "Otto, cancel that, thank you" to null, "Otto, forget it, no worries" to null,
        "Otto, scratch that, thank you, Otto" to null,
    ), cancel = true)

    @Test fun cancellingPolitelyAfterAPauseOverApproval() = checkApproval(listOf(
        "Otto, wait no, cancel that, thanks" to null,
        "Otto, no wait, cancel, thank you" to null,
    ), cancel = true)

    @Test fun aPoliteReplacementOverApprovalKeepsItsWords() = checkApproval(listOf(
        "Otto, never mind that, email Alex instead, thank you" to "email Alex instead, thank you",
        "Otto, never mind that, email Alex instead, thanks" to "email Alex instead, thanks",
    ))

    @Test fun playbackStopDoesNotCancelTheJob() = checkApproval(listOf(
        "Otto, stop" to null, "Otto, never mind" to null, "Otto, stop it" to null,
        "Otto, no wait, stop" to null, "Otto, no wait, stop, thank you" to null,
        "No wait, Otto, stop talking" to null, "Otto, wait no, stop it please" to null,
    ))

    private val fresh = "Otto, tell me the departure time"

    private fun CallTimeline.checkDispatch(expected: List<String>) {
        assertEquals(expected, actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(expected, backend.received.map { it.text })
    }

    private fun checkApproval(cases: List<Pair<String, String?>>, cancel: Boolean = false, clarify: Boolean = false) {
        for ((spoken, expected) in cases) {
            val change = expected != null
            val call = enrolled(100, locked = false).apply {
                backend.works("otto", "original", asks = "email Sam the report")
                backend.works("otto", "fresh", effectAfterMs = 1_000)
                burooj.says("Otto, email Sam the report", 1_000, 1_800)
                burooj.says(spoken, 3_600, 4_450)
                if (change) {
                    burooj.says("yes", 19_000, 19_800)
                    burooj.says("Otto", 25_000, 25_800)
                    burooj.says(fresh, 31_000, 31_800)
                }
            }.run(untilMs = 18_000)
            assertEquals(listOf(5_100L), call.speaker.stoppedAt)
            if (clarify) assertTrue(spoken, call.speaker.spoken.any { "Say which request" in it.text })
            assertTrue(call.backend.cardAnswers.isEmpty())
            call.checkDispatch(listOf("Otto, email Sam the report"))
            if (expected != null) assertEquals(spoken, listOf("Otto, email Sam the report", expected),
                call.transcript.filter { it.speaker == Speaker.Burooj }.map { it.text })
            assertEquals(spoken, if (change || cancel) listOf(5_200L to "negation-turn-1") else emptyList(), call.backend.stopped)
            assertTrue(spoken, call.backend.effects.isEmpty())
            if (change) {
                // Neither a stale answer nor a bare name can send the change.
                call.run(untilMs = 30_000)
                call.checkDispatch(listOf("Otto, email Sam the report"))
                assertTrue(call.backend.cardAnswers.isEmpty() && call.backend.effects.isEmpty())
                call.run(untilMs = 35_000)
                call.checkDispatch(listOf("Otto, email Sam the report", fresh))
                assertTrue(call.backend.received.last().at > 31_800L)
                assertTrue(call.backend.cardAnswers.isEmpty())
                assertEquals(mapOf("fresh" to 1), call.backend.effects)
            }
        }
    }

    @Test fun noWaitNamesTheOlderJobEvenWhenBothRequestsNameOtto() {
        val call = enrolled(100, locked = false).apply {
            backend.works("otto", "email", startAfterMs = 7_500, effectAfterMs = 25_000)
            backend.works("otto", "timer", asks = "set a timer")
            backend.works("otto", "replacement", effectAfterMs = 1_000)
            burooj.says("Otto, email Sam the report", 1_000, 1_800)
            burooj.says("Otto, set a timer", 3_000, 3_800)
            burooj.says("No wait, Otto, email Alex instead", 5_600, 6_450)
        }.run(untilMs = 13_000)
        assertEquals(listOf(7_100L), call.speaker.stoppedAt)
        assertEquals(listOf(9_850L to "negation-turn-1"), call.backend.stopped)
        call.run(untilMs = 32_000)
        call.checkDispatch(listOf("Otto, email Sam the report", "Otto, set a timer"))
        assertEquals("Otto, email Alex instead", call.transcript.last { it.speaker == Speaker.Burooj }.text)
        assertTrue(call.backend.effects.isEmpty())
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun stopAtOnceKeepsTheVerifiedContinuation() = split(100, pause = 450, style = BargeInStyle.StopAtOnce)
    @Test fun aDuckedReplyKeepsTheSameContinuation() = split(100, pause = 450)
    @Test fun stopAtOnceRejectsAnotherVoice() = split(100, pause = 450, style = BargeInStyle.StopAtOnce, other = true)
    @Test fun noWaitBeforeTheSecondStretchStarts() = split(100)
    @Test fun noWaitDuringTheSecondStretch() = split(800)
    @Test fun noWaitAfterTheSecondTranscript() = split(3_700)
    @Test fun waitNoBeforeTheSecondStretchStarts() = split(100, marker = "wait no")
    @Test fun waitNoAfterTheSecondTranscript() = split(3_700, marker = "wait no")
    @Test fun aBareNoWaitCannotCorrectAnUnrelatedJob() = split(100, words = "Otto, set a timer", change = false)
    @Test fun aLaterRequestCannotInheritNoWait() {
        // Without “instead”, only the short gap can carry the earlier “no wait”.
        split(3_700, pause = 750, words = "Otto, email Alex", change = false, clarify = true)
        split(3_700, pause = 2_500, words = "Otto, email Alex", change = false)
        // The same long gap expires the marker, but “instead” makes its own change.
        split(3_700, pause = 2_500, words = "Otto, email Alex instead", change = true)
    }

    private fun split(
        delay: Long, pause: Long = 750, words: String = "Otto, email Alex instead", change: Boolean = true,
        marker: String = "no wait", style: BargeInStyle = BargeInStyle.DuckThenJudge, other: Boolean = false,
        clarify: Boolean = false,
    ) {
        val call = enrolled(delay, style = style).apply {
            backend.works("otto", "original", effectAfterMs = 13_000)
            backend.answers("otto", "The early train follows the river. The second train goes by the old station and the park.")
            backend.works("otto", "next", effectAfterMs = 1_000)
            burooj.says("Otto, email Sam the report", 1_000, 1_800)
            burooj.says("Otto, explain the options", 3_500, 4_300)
            burooj.says(marker, 7_000, 7_500)
            if (other) burooj.someoneElseSays(words, 7_500 + pause, 8_300 + pause)
            else burooj.says(words, 7_500 + pause, 8_300 + pause)
            if (change) burooj.says(fresh, 26_000, 26_800)
        }.run(untilMs = 25_000)
        val initial = listOf("Otto, email Sam the report", "Otto, explain the options")
        assertEquals(1, call.speaker.stoppedAt.size)
        if (pause == 450L) assertEquals(listOf(if (style == BargeInStyle.StopAtOnce) 8_050L else 8_150L), call.speaker.stoppedAt)
        if (other) {
            call.checkDispatch(initial)
            assertTrue(call.transcript.none { it.text == words })
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("original" to 1), call.backend.effects)
            return
        }
        if (clarify) {
            call.checkDispatch(initial)
            assertTrue(call.backend.stopped.isEmpty())
            assertEquals(mapOf("original" to 1), call.backend.effects)
            assertTrue(call.speaker.spoken.any { "Say which request" in it.text })
            return
        }
        assertEquals(words, call.transcript.last { it.speaker == Speaker.Burooj }.text)
        call.checkDispatch(if (change) initial else initial + words)
        assertEquals(if (change) emptyMap() else mapOf("original" to 1, "next" to 1), call.backend.effects)
        assertEquals(if (change) listOf("negation-turn-1") else emptyList(), call.backend.stopped.map { it.second })
        if (change) {
            call.run(untilMs = 32_000)
            call.checkDispatch(initial + fresh)
            assertTrue(call.backend.received.last().at > 26_800L)
            assertEquals(mapOf("next" to 1), call.backend.effects)
        }
    }

    @Test fun namedStopKeepsTheNegationAndTargetsOnlyTheOriginalJob() {
        val call = enrolled(3_700).apply {
            backend.works("otto", "morning", reply = "Morning booked.", effectAfterMs = 25_000)
            backend.answers("otto", "The early train follows the river. The second train goes by the old station and the park.")
            burooj.says("Otto, book the morning train", 1_000, 1_800)
            burooj.says("Otto, explain the options", 3_500, 4_300)
            burooj.says("Otto, stop, don't", 7_000, 7_500)
            burooj.says("book the morning train, use the evening instead", 8_200, 9_100, TurnModelSays.Incomplete)
            burooj.says("send now", 9_800, 10_300, TurnModelSays.Incomplete)
        }
        call.run(untilMs = 32_000)
        assertEquals(listOf(CallAction.StopBotTurn(otto, "t_1")), call.actions.mapNotNull { it.value as? CallAction.StopBotTurn })
        call.checkDispatch(listOf("Otto, book the morning train", "Otto, explain the options"))
        assertEquals("don't book the morning train, use the evening instead",
            call.transcript.last { it.speaker == Speaker.Burooj }.text)
        assertTrue(call.backend.effects.isEmpty())
    }
}
