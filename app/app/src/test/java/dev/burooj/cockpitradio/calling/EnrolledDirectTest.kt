package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.*
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The real app's launch boundary. No provider, audio, credential or clock. */
class EnrolledDirectTest {
    private val engine = CallEngine("synthetic")
    private val settings = FeelSettings().callSettings()
    private val actions = mutableListOf<CallAction>()
    private fun event(e: CallEvent) = engine.handle(e).also { actions += it }

    private fun start(mode: CallMode = CallMode.Direct, saved: CallSettings = settings) {
        event(CallRuntime.callStarted(0, CallBot("otto", "Otto"), mode, saved, ownVoice = true, startedLocked = true))
    }

    private fun say(at: Long, text: String) {
        event(CallEvent.SpeechStarted(at))
        event(CallEvent.SpeechSegment(at + 600, at, at + 500, text, OwnVoice.Burooj))
        event(CallEvent.TurnModelVerdict(at + 600, at + 500, complete = true))
    }

    private fun answer(at: Long, id: String? = null, fallback: Fallback? = Fallback.NoJudge) {
        val ask = actions.filterIsInstance<CallAction.AskJudge>().last()
        event(CallEvent.JudgeAnswered(at, ask.questionId, JudgeAnswer.Addressed(id, fallback = fallback)))
    }

    private fun sent() = actions.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text }
    private fun marked() = actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark.transcript.map { it.text }

    @Test fun mixedHoldsRequireANamedRestatementEvenAfterASettingsRefresh() {
        start()
        say(1000, "a customer is here")
        answer(1700)
        event(CallEvent.SettingsChanged(1900, settings.copy(admission = Admission.Fast, withoutJudge = WithoutJudge.Open)))
        say(2200, "make it fifteen")
        answer(2900)
        say(3500, "Otto")
        say(5000, "Radio, that felt off")
        assertTrue(actions.any { it is CallAction.PlayCue && it.cue == Cue.RepeatRequest })
        assertTrue(marked().isEmpty())
        assertTrue(actions.none { it is CallAction.AppendTranscript })
        say(7000, "Otto, make it fifteen")
        answer(7700, "otto")
        assertEquals(listOf("Otto, make it fifteen"), sent())
    }

    @Test fun staleFlagsAndEndCannotPlaceTheFirstLine() {
        start(saved = settings.copy(admission = Admission.Fast, withoutJudge = WithoutJudge.NameWhileBusy))
        say(1000, "a customer is here")
        event(CallEvent.EndRequested(2000))
        assertTrue(sent().isEmpty())
    }

    @Test fun onlyAuthorizedUnansweredLiveLinesTransferOnceAndRemainInDirectMarks() {
        start(CallMode.Live)
        say(1000, "Otto, list the jobs")
        answer(1700, "otto")
        say(2500, "a customer is here")
        answer(3200)
        say(3400, "which is first?")
        answer(4100, fallback = null)
        say(4200, "read the first one")
        answer(4900, fallback = null)
        val live = actions.filterIsInstance<CallAction.SendToLiveVoice>()
        assertEquals(4, live.size)
        assertTrue("Want me to pass" in live.last().route.question.orEmpty())
        say(5500, "private detail")
        event(CallEvent.LiveVoice(6200, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        event(CallEvent.Credit(6300, liveAvailable = false))
        answer(6500)
        say(8000, "Radio, that felt off")
        val placed = listOf("Otto, list the jobs", "which is first?")
        assertEquals(placed, sent())
        assertEquals(placed, marked())
        assertEquals(4, actions.filterIsInstance<CallAction.AppendTranscript>().size)
    }

    @Test fun enrolledLiveWithoutAJudgeNeedsTheNamedRequestEvenAfterAPrompt() {
        start(CallMode.Live)
        say(1_000, "Otto, add that to my list")
        answer(1_700, "otto")
        val prompt = actions.filterIsInstance<CallAction.SendToLiveVoice>().single()
        assertTrue(prompt.route.question.orEmpty().contains("Want me to pass that to Otto?"))
        event(CallEvent.LiveVoice(2_000, LiveVoiceEvent.Speaking(true)))
        event(CallEvent.LiveVoice(2_100, LiveVoiceEvent.Said("Want me to pass that to Otto?")))
        event(CallEvent.LiveVoice(4_000, LiveVoiceEvent.Speaking(false)))
        say(5_000, "yes")
        answer(5_700)
        assertTrue(actions.none { it is CallAction.StartHandOff })
        assertTrue(actions.filterIsInstance<CallAction.SendToLiveVoice>().last().note.orEmpty().contains("passed nothing"))
        say(7_000, "Otto, add milk to my list")
        answer(7_700, "otto")
        assertEquals("Otto, add milk to my list", actions.filterIsInstance<CallAction.StartHandOff>().single().text)
        assertTrue(sent().isEmpty())
    }

    @Test fun aRemovedLiveTargetNeverFallsBackToAnotherBot() {
        start(CallMode.Live)
        val otto = CallBot("otto", "Otto")
        event(CallEvent.Roster(100, listOf(otto, CallBot("rose", "Rose"))))
        say(1000, "Rose, list the jobs")
        answer(1700, "rose")
        assertEquals(1, actions.filterIsInstance<CallAction.SendToLiveVoice>().size)
        event(CallEvent.Roster(1800, listOf(otto)))
        event(CallEvent.Credit(1900, liveAvailable = false))
        assertTrue(sent().isEmpty())
        assertTrue(actions.any { it is CallAction.PlayCue && it.cue == Cue.RepeatRequest })
    }

    @Test fun talkingHelpExplainsThePrintAndTheCostOfAWait() {
        fun help(key: String) = FeelPage.sections.flatMap { it.switches }.single { it.key == key }.help
        listOf("Direct", "voice print", "4 s per judge check", "10 s", "repeat").forEach { assertTrue(it, it in help("hands_free")) }
        listOf("never hands off", "automatic switch to Direct can be silent", "unanswered requests can go to the bot", "repeat unplaced requests")
            .forEach { assertTrue(it, it in help("mode")) }
    }
}
