package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A missing result must neither authorise a replacement nor silence Otto for the call. */
class CorrectionRecoveryTest {
    private enum class Gap { Restart, NoStart, Unknown, NoAnswer, NoCompletion }

    @Test fun aQuestionCannotReleaseAnUnknownStop() = recover(Gap.Unknown, question = true)
    @Test fun backendRestart() = recover(Gap.Restart)
    @Test fun missingStart() = recover(Gap.NoStart)
    @Test fun unknownStop() = recover(Gap.Unknown)
    @Test fun unansweredStop() = recover(Gap.NoAnswer)
    @Test fun signalWithoutCompletion() = recover(Gap.NoCompletion)

    @Test fun anUnheardWarningCannotReleaseTheHold() = recover(Gap.Unknown, cut = true)
    @Test fun aLateStartStillStopsOnlyTheOldJob() = recover(Gap.NoStart, late = true)

    @Test fun newApprovalAfterReset() = freshApproval(80)
    @Test fun newApprovalBeforeItsStart() = freshApproval(4_000)
    @Test fun lockedResetStillCannotApprove() = freshApproval(4_000, locked = true)

    @Test fun aCardAlreadyWaitingAtResetCannotBecomeTheFreshTimersCard() {
        for (fallback in listOf(false, true)) freshApproval(4_000, reverse = true, fallback = fallback)
    }

    @Test fun aLateApprovalNeedsMoreThanTheOnlyStartAfterReset() {
        for (fallback in listOf(false, true)) for (legacy in listOf(false, true)) {
            freshApproval(10_000, reverse = true, fallback = fallback, delayed = true, legacy = legacy)
        }
    }

    private enum class OldStart { Missing, Identified, DisputeDuringReading, DisputeDuringJudgment }

    @Test fun theOldStartBeforeTheTimerCardCannotExemptItsAnswerFromOwnershipChecks() {
        for (fallback in listOf(false, true)) for (old in OldStart.values()) {
            if (old != OldStart.Missing) freshApproval(80, fallback = fallback, old = old)
        }
    }

    private fun freshApproval(
        startDelay: Long, locked: Boolean = false, reverse: Boolean = false, fallback: Boolean = false,
        delayed: Boolean = false, legacy: Boolean = false, old: OldStart = OldStart.Missing,
    ) {
        val otto = CallBot("otto", "Otto")
        val first = "Otto, email Sam the report"
        val fresh = "Otto, set a timer"
        val call = CallTimeline(CallEngine("reset")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            speaker.msPerChar = 25
            val mode = if (fallback) CallMode.Live else CallMode.Direct
            at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = locked, protectDirect = true) }
            if (fallback) at(100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
            ticks(untilMs = 85_000)
            // Keep the speaker free of a stop notice in the mid-reading case.
            backend.stopAnswerLost = old == OldStart.DisputeDuringReading
            backend.works("otto", "email", asks = "send to Sam", startAfterMs = 500_000,
                finishesAnyway = backend.stopAnswerLost, cardAfterMs = if (delayed) 56_000 else 500, legacyCard = legacy)
            backend.works("otto", "timer", asks = "set a timer", startAfterMs = startDelay)
            burooj.says(first, 1_000, 1_800)
            burooj.says("Otto, actually, email Alex instead", 6_000, 6_800)
            burooj.says("Otto, I checked, start fresh", 50_000, 50_800)
            at(52_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "other", "unidentified", turnId = "other")) }
            burooj.says(fresh, 55_000, 55_800)
            if (old != OldStart.Missing) {
                // The timer starts at 56.43 s and its approval arrives at 56.85 s.
                at(56_550) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "reset-turn-1")) }
                if (old != OldStart.Identified) {
                    judgeLatencyFor = { if (it is JudgeQuestion.YesOrNo) 3_000L else null }
                    val dispute = if (old == OldStart.DisputeDuringReading) 57_500L else 72_000L
                    at(dispute) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_2", "reset-turn-1")) }
                }
            }
            if (reverse) {
                at(58_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "reset-turn-2")) }
                at(64_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "reset-turn-1")) }
            }
            // Only the incorrect start is visible when the delayed card arrives
            // at 58.35 s. This yes must not approve the old email.
            if (delayed) burooj.says("yes", 62_000, 62_600)
            burooj.says("yes", 70_000, 70_600)
        }.run(untilMs = 85_000)
        assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
        val spoken = call.speaker.spoken.filter { it.at > 6_000 }
        assertTrue(spoken.none { "send to Sam" in it.text || "unidentified" in it.text })
        val reading = spoken.filter { "set a timer" in it.text }
        assertEquals(1, reading.size)
        assertTrue(reading.single().at >= call.backend.received.last().at + startDelay)
        val approval = CallAction.AnswerApproval("otto", "a_t_2", true)
        if (old != OldStart.Missing) {
            val sent = call.backend.received.last().at
            assertTrue(sent + startDelay < 56_550 && sent + 500 > 56_550)
        }
        if (old == OldStart.DisputeDuringReading) {
            val prompt = reading.single()
            assertTrue(prompt.at < 57_500 && prompt.at + prompt.text.length * call.speaker.msPerChar > 57_500)
        }
        if (old == OldStart.DisputeDuringJudgment) {
            val judge = call.actions.single { (it.value as? CallAction.AskJudge)?.question is JudgeQuestion.YesOrNo }
            assertTrue(judge.at < 72_000 && judge.at + 3_000 > 72_000)
        }
        val allowed = !locked && (old == OldStart.Missing || old == OldStart.Identified)
        assertEquals(if (allowed) listOf(approval) else emptyList(), call.backend.cardAnswers)
        assertEquals(if (allowed) mapOf("timer" to 1) else emptyMap(), call.backend.effects)
        assertEquals(if (old == OldStart.Missing) emptyList() else listOf("reset-turn-1"),
            call.backend.stopped.map { it.second })
    }

    private enum class ResetStart { Correct, TimerAsEmail, EmailAsTimer }

    @Test fun aLateStopAfterResetMustNotCancelTheNewTimer() {
        for (fallback in listOf(false, true)) for (timeout in listOf(false, true)) for (start in ResetStart.values()) {
            val otto = CallBot("otto", "Otto")
            val first = "Otto, email Sam the report"
            val fresh = "Otto, set a timer"
            val sendAt = if (timeout) 195_000L else 55_000L
            val call = CallTimeline(CallEngine("reset")).apply {
                judge = FallbackJudge(null)
                judgeLatencyMs = 100
                burooj.handsFree = true
                burooj.checksVoice = true
                speaker.msPerChar = 25
                val mode = if (fallback) CallMode.Live else CallMode.Direct
                at(0) { CallEvent.CallStarted(it, otto, mode, CallSettings(handsFree = true),
                    listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
                if (fallback) at(100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Refused(LiveRefusal.Network)) }
                ticks(untilMs = sendAt + 30_000)
                val delay = if (start == ResetStart.EmailAsTimer) 1_000L else 15_000L
                backend.works("otto", "email", startAfterMs = 500_000, effectAfterMs = sendAt + delay, reply = "Email sent.")
                backend.works("otto", "timer", startAfterMs = 4_000, reply = "Timer started.")
                burooj.says(first, 1_000, 1_800)
                burooj.says("Otto, actually, email Alex instead", 6_000, 6_800)
                burooj.says("Otto, I checked, start fresh", 50_000, 50_800)
                burooj.says(fresh, sendAt, sendAt + 800)
                at(sendAt + 3_000) {
                    val id = if (start == ResetStart.TimerAsEmail) "t_2" else "t_1"
                    val client = if (start == ResetStart.EmailAsTimer) "reset-turn-2" else "reset-turn-1"
                    CallEvent.Run(it, RunEvent.TurnStarted("otto", id, client))
                }
                if (start == ResetStart.EmailAsTimer) {
                    // The email's clientless finish beats the real timer start.
                    at(sendAt + 9_000) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "reset-turn-1")) }
                    at(sendAt + 12_000) {
                        CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_2", "reset-turn-2", "success"))
                    }
                }
            }.run(untilMs = sendAt + 30_000)
            assertEquals(fallback, call.actions.any { it.value == CallAction.SwitchMode(CallMode.Direct) })
            assertEquals(timeout, call.actions.any { it.value == CallAction.NoAnswer(otto, "reset-turn-1") && it.at < sendAt })
            assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
            assertTrue(call.speaker.spoken.none { "Email sent." in it.text })
            assertTrue(call.transcript.none { "Email sent." in it.text })
            if (start == ResetStart.EmailAsTimer) {
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(mapOf("email" to 1, "timer" to 1), call.backend.effects)
                assertEquals("reset-turn-2", call.transcript.single { it.text == "Timer started." }.turnId)
                assertTrue(call.speaker.spoken.single { it.text == "Timer started." }.at >= sendAt + 12_000)
            } else if (start == ResetStart.TimerAsEmail) {
                assertTrue(call.backend.stopped.isEmpty())
                assertEquals(mapOf("email" to 1, "timer" to 1), call.backend.effects)
                assertTrue(call.speaker.spoken.none { it.text == "Timer started." })
            } else {
                val identified = call.backend.received.last().at + 4_000
                assertEquals(listOf(identified to "reset-turn-1"), call.backend.stopped)
                assertEquals(mapOf("timer" to 1), call.backend.effects)
                assertEquals(1, call.speaker.spoken.count { it.text == "Timer started." })
            }
        }
    }

    private fun recover(gap: Gap, cut: Boolean = false, late: Boolean = false, question: Boolean = false) {
        val otto = CallBot("otto", "Otto")
        val first = "Otto, email Sam the report"
        val change = "Otto, actually, email Alex instead"
        val fresh = "Otto, what time is it"
        val call = CallTimeline(CallEngine("recover")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            speaker.msPerChar = 25
            if (cut) speaker.fails(ScriptedSpeaker.Failure.CutOff) { "start fresh" in it }
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
            ticks(untilMs = 75_000)
            // The email goes through. Its completion (and in one case its start) never arrives in this call.
            backend.works("otto", "email Sam", finishesAnyway = true, streamLagMs = 500_000,
                startAfterMs = if (gap == Gap.NoStart) 500_000 else 80)
            backend.stopUnavailable = gap == Gap.Unknown
            backend.stopAnswerLost = gap == Gap.NoAnswer
            backend.works("otto", "clock", reply = "Three o'clock.", effectAfterMs = 500)
            burooj.says(first, 1_000, 1_800)
            burooj.says(change, 4_000, 4_800)
            if (gap == Gap.Restart) at(10_000) { CallEvent.Run(it, RunEvent.BackendRestarted("otto")) }
            // A new address alone cannot end the wait before the warning.
            if (gap != Gap.Restart) burooj.says("Otto, what day is it", 24_000, 24_800)
            at(44_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "late", "send to Sam", turnId = "t_1")) }
            burooj.says("yes", 46_000, 46_600)
            burooj.says("try again", 49_500, 50_200)
            burooj.says("the other one", 53_000, 53_700)
            burooj.says("Otto, try again", 56_500, 57_200)
            if (late) at(67_300) { CallEvent.Run(it, RunEvent.TurnStarted("otto", "t_1", "recover-turn-1")) }
            burooj.says(first, 59_000, 59_800)
            // On the cut path, overlap the first warning instead of waiting for it to be heard.
            if (cut) burooj.says("Otto, I checked, start fresh", 35_700, 36_500)
            else if (question) burooj.says("Otto, I checked, start fresh?", 62_000, 62_800)
            else burooj.says("Otto, I checked, start fresh", 62_000, 62_800)
            burooj.says(fresh, 67_000, 67_800)
            // A clientless end cannot distinguish a mislabelled email start
            // from the clock. The addressed replay must recover the clock.
            if (gap == Gap.NoStart && !late) at(72_000) {
                CallEvent.Run(it, RunEvent.TurnCompleted("otto", "t_2", "recover-turn-2", "success"))
            }
        }.run(untilMs = 75_000)

        if (cut || question) {
            assertEquals(listOf(first), call.backend.received.map { it.text })
            assertEquals(mapOf("email Sam" to 1), call.backend.effects)
            assertTrue(call.backend.cardAnswers.isEmpty())
            if (cut) assertTrue(call.speaker.spoken.count { "start fresh" in it.text } >= 2)
            if (question) assertTrue(call.speaker.spoken.none { "Name me with a new request" in it.text })
            return
        }
        val stop = if (late) listOf(TurnStopOutcome.AlreadyFinished) else when (gap) {
            Gap.NoStart, Gap.NoAnswer -> emptyList()
            Gap.Unknown -> listOf(TurnStopOutcome.Unknown)
            else -> listOf(TurnStopOutcome.Stopping)
        }
        assertEquals(stop, call.events.filterIsInstance<CallEvent.TurnStopped>().map { it.outcome })
        assertEquals(if (gap == Gap.NoStart && !late) emptyList() else listOf("recover-turn-1"), call.backend.stopped.map { it.second })
        assertEquals(listOf(first, fresh), call.backend.received.map { it.text })
        assertEquals(listOf(first, fresh), call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(mapOf("email Sam" to 1, "clock" to 1), call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertTrue(call.speaker.spoken.none { "send to Sam" in it.text })
        val clock = call.speaker.spoken.single { it.text == "Three o'clock." }
        if (gap == Gap.NoStart && !late) assertTrue(clock.at >= 72_000)
        // The named retry after the warning gets feedback, without sending the request.
        assertTrue(call.speaker.spoken.any { it.at in 57_200L..59_000L && it.text == "Still waiting. I didn't send that." })
        // The recovery warning played out before the next speech, even though no result arrived.
        val warning = call.actions.mapNotNull { it.value as? CallAction.Speak }
            .single { "I can't confirm that stop" in it.text && "start fresh" in it.text }
        assertTrue(call.events.filterIsInstance<CallEvent.Playback>().any {
            it.utteranceId == warning.utteranceId && it.at in 35_000L..44_000L && it.state == PlaybackState.Finished
        })
    }
}
