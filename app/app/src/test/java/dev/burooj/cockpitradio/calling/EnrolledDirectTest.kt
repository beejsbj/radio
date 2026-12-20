package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.*
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.voice.VoiceEngine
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
    private fun marked(at: Long): FeltOffMark {
        event(CallEvent.Tick(at))
        return actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark
    }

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
        val mark = marked(7_501)
        assertTrue(!mark.verified && "customer" !in mark.toString())
        assertTrue(actions.none { it is CallAction.AppendTranscript })
        say(8000, "Otto, make it fifteen")
        answer(8700, "otto")
        assertEquals(listOf("Otto, make it fifteen"), sent())
    }

    @Test fun claimingAnotherTurnInvalidatesTheEarlierMarkEvenForTheSameBot() {
        start()
        say(1_000, "Otto, first request")
        assertEquals(listOf("Otto, first request"), sent())
        say(2_000, "Radio, that felt off")
        val mark = marked(4_501)
        assertTrue(mark.verified)
        val feel = CallFeedback("synthetic", VoiceEngine.Kokoro, 1_797_800_000_000L)
        val record = feel.marker(mark)
        fun target() = FeedbackWords(feel) { CallMode.Direct }.apply { marked(record, mark.saidAt, mark.verified) }
        fun screen() = actions.filterIsInstance<CallAction.AppendTranscript>().map { it.line }
        val original = screen()
        say(5_000, "second request")
        answer(5_700)
        say(6_500, "Otto")
        assertEquals(listOf("Otto, first request", "second request"), sent())
        assertEquals(null, screen().last().turnId)
        say(10_000, "Include what we just said")
        assertTrue(actions.none { it is CallAction.IncludeFeedbackWords })
        event(CallEvent.Tick(12_501))
        val control = actions.filterIsInstance<CallAction.IncludeFeedbackWords>().single()
        assertTrue(control.allowed)
        assertTrue(target().request(control, 12_501, "otto", original) != null)
        assertEquals(null, target().request(control, 12_501, "otto", screen()))
        assertTrue(record.transcript.isEmpty())
    }

    @Test fun staleFlagsAndEndCannotPlaceTheFirstLine() {
        start(saved = settings.copy(admission = Admission.Fast, withoutJudge = WithoutJudge.NameWhileBusy))
        say(1000, "a customer is here")
        event(CallEvent.EndRequested(2000))
        assertTrue(sent().isEmpty())
    }

    @Test fun onlyAuthorizedUnansweredLiveLinesTransferOnceAndDirectMarksHaveNoWords() {
        start(CallMode.Live)
        say(1000, "Otto, list the jobs")
        answer(1700, "otto")
        say(2500, "a customer is here")
        answer(3200)
        say(4000, "read the first one")
        answer(4700, fallback = null)
        assertEquals(3, actions.filterIsInstance<CallAction.SendToLiveVoice>().size)
        say(5500, "private detail")
        event(CallEvent.LiveVoice(6200, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        event(CallEvent.Credit(6300, liveAvailable = false))
        answer(6500)
        say(8000, "Radio, that felt off")
        val placed = listOf("Otto, list the jobs", "read the first one")
        assertEquals(placed, sent())
        val mark = marked(10_501)
        assertTrue((placed + listOf("a customer is here", "private detail")).none { it in mark.toString() })
        val screen = actions.filterIsInstance<CallAction.AppendTranscript>().map { it.line }
        assertEquals(placed, screen.filter { it.turnId != null }.map { it.text })
        assertEquals(3, actions.filterIsInstance<CallAction.AppendTranscript>().size)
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

    @Test fun duckAndDecideWarnsAboutAnAsideDuringPlayback() {
        val help = FeelPage.sections.flatMap { it.switches }.single { it.key == "barge_in" }.help
        assertTrue("an aside can cut" in help)
    }

    @Test fun talkingHelpExplainsThePrintAndTheCostOfAWait() {
        fun help(key: String) = FeelPage.sections.flatMap { it.switches }.single { it.key == key }.help
        listOf("Direct", "voice print", "4 s per judge check", "10 s", "repeat").forEach { assertTrue(it, it in help("hands_free")) }
        listOf("never hands off", "automatic switch to Direct", "unanswered requests can go to the bot", "repeat unplaced requests")
            .forEach { assertTrue(it, it in help("mode")) }
    }
}
