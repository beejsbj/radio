package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A question can share words with a running job. Even a new send can interrupt that job. */
class AmbiguousCorrectionTest {
    private val email = "Otto, email Alex the report"
    private val timer = "Otto, set a timer"
    private val invoice = "Otto, email Sam the invoice"

    @Test fun aQuestionAfterIMean() = ask("Otto, I mean what time is it?")
    @Test fun aSharedActionWithoutAChange() = ask("Otto, I mean email Alex about lunch")
    @Test fun aSpokenQuestionWithoutPunctuation() = ask("Otto, no, when is the report due")
    @Test fun aQuestionAboutTheReport() = ask("Otto, no, when is the report due?")
    @Test fun aQuestionAboutTheEmail() = ask("Otto, actually what time was the email sent?")
    @Test fun aBareCancellationNamesNeitherJob() = ask("Otto, scratch that", timer)
    @Test fun insteadAloneDoesNotSelectTheNewestJob() = ask("Otto, actually, send it to Lee instead", timer)
    @Test fun eitherEmailCouldBeTheTarget() = ask("Otto, actually, email Lee instead", invoice)
    @Test fun onlyTheEmailMatches() = ask("Otto, actually, email Lee the report instead", timer, stopEmail = true)

    @Test fun recipientAloneCannotSelectAnEmail() = ask("Otto, actually, set the timer for Alex instead")
    @Test fun aSharedVerbCannotSelectATimer() = ask("Otto, actually, set a reminder for Alex", first = timer)
    @Test fun aSharedVerbCannotSelectATimerInstead() = ask("Otto, actually, set a reminder instead", first = timer)

    private fun ask(words: String, second: String? = null, stopEmail: Boolean = false, first: String = email) {
        val otto = CallBot("otto", "Otto")
        val jobs = listOfNotNull(first, second)
        val call = CallTimeline(CallEngine("unclear")).apply {
            judge = FallbackJudge(null)
            judgeLatencyMs = 100
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true),
                listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true) }
            ticks(untilMs = 40_000)
            for (job in jobs) backend.works("otto", job, effectAfterMs = 24_000)
            burooj.says(first, 1_000, 1_800)
            if (second != null) burooj.says(second, 3_500, 4_300)
            burooj.says(words, 7_000, 7_900)
        }.run(untilMs = 40_000)

        assertEquals(if (stopEmail) listOf("unclear-turn-1") else emptyList(), call.backend.stopped.map { it.second })
        assertEquals(jobs, call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertEquals(jobs, call.backend.received.map { it.text })
        assertEquals(jobs.filterNot { stopEmail && it == email }.associateWith { 1 }, call.backend.effects)
        assertTrue(call.backend.cardAnswers.isEmpty())
        // Neither job speaks before its effect. A silent drop or a HeardYou cue cannot pass.
        if (!stopEmail) assertTrue("No audible clarification for $words", call.events.any {
            it.at in 7_900L until 24_000L && (
                (it is CallEvent.Playback && it.state == PlaybackState.Started) ||
                (it is CallEvent.CueSounding && it.sounding && it.phrase in listOf(Cue.WhoFor.phrase(), Cue.RepeatRequest.phrase()))
            )
        })
    }
}
