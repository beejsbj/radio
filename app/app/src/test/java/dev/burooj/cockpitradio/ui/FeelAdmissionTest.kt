package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.Admission
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.WithoutJudge
import dev.burooj.cockpitradio.calling.CallRuntime
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.feel.ModeChoice
import dev.burooj.cockpitradio.feel.feelSettingsForFeedback
import dev.burooj.cockpitradio.settings.RadioSettings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Synthetic calls through the saved Feel settings, runtime start event and real engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeelAdmissionTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("admission-test", Context.MODE_PRIVATE)
    private val radio = RadioSettings(context.getSharedPreferences("test-cues", Context.MODE_PRIVATE))
    private val otto = CallBot("otto", "Otto", "")
    private val engine = CallEngine("admission")
    private val line = "read the list"

    private fun show() {
        val store = FeelStore(prefs)
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings, store::update, onBack = {})
        }
    }

    private fun choose(label: String) {
        compose.onNodeWithText(label).performScrollTo().performClick()
        compose.waitForIdle()
        val saved = FeelStore(prefs).current
        val wire = feelSettingsForFeedback(saved.callSettings(), saved.voiceEngine)
        when (label) {
            "Wait for the judge" -> assertEquals("isolated", wire["admission"])
            "Send at once" -> assertEquals("fast", wire["admission"])
            "Send without asking" -> assertEquals("open", wire["without_judge"])
            "Ask while busy" -> assertEquals("name_while_busy", wire["without_judge"])
            "Always ask" -> assertEquals("name_only", wire["without_judge"])
        }
    }

    @Test fun explainsFastInLiveAndAuto() {
        show()
        choose("Send at once")
        for (mode in listOf("Live", "Auto")) {
            choose(mode)
            compose.onNodeWithText("Live waits up to 4 s for the judge", substring = true).assertExists()
            compose.onNodeWithText("Live can send unnamed lines without asking", substring = true).assertExists()
            compose.onNodeWithText("Unanswered Live turns can go to the bot on fallback", substring = true).assertExists()
            if (mode == "Live") {
                compose.onNodeWithText("Always ask").assertDoesNotExist()
                compose.onNodeWithText("Ask while busy").assertDoesNotExist()
                compose.onNodeWithText("Send at once").assertDoesNotExist()
            } else {
                compose.onNodeWithText("Auto can start in Direct and use Send at once", substring = true).assertExists()
            }
            val saved = FeelStore(prefs).current
            assertEquals(mode, saved.mode.name)
            assertEquals(Admission.Fast, saved.admission)
        }
    }

    @Test fun fastWarnsAboutTheFirstLineBeforeSelection() {
        show()
        compose.onNodeWithText("Send at once · The first unnamed line can start work before the judge replies, " +
            "even if the judge is off.", substring = true).assertExists()
        compose.onNodeWithText("Take-back can’t undo completed actions", substring = true).assertExists()
    }

    @Test fun fastExplainsWhenARejectionCanNoLongerStopWork() {
        show()
        compose.onNodeWithText("Send at once").assertIsEnabled()
        compose.onNodeWithText("After a 4 s timeout or End, a late rejection won’t stop it", substring = true).assertExists()
        compose.onNodeWithText("A rejection in time asks the bot to stop", substring = true).assertExists()
        choose("Send at once")
        compose.onNodeWithText("After a 4 s timeout or End, a late rejection won’t stop it", substring = true).assertExists()
    }

    @Test fun liveWarnsAboutTheFirstMissEvenWithStrictDirectSaved() {
        show()
        choose("Always ask")
        for (mode in listOf("Live", "Auto")) {
            choose(mode)
            val saved = FeelStore(prefs).current
            assertEquals(Admission.Isolated, saved.admission)
            assertEquals(WithoutJudge.NameOnly, saved.withoutJudge)
            compose.onNodeWithText("Even with Always ask saved for Direct, the first unnamed line can reach Live " +
                "on timeout or connection failure", substring = true).assertExists()
            compose.onNodeWithText("Unanswered Live turns can go to the bot on fallback", substring = true).assertExists()
        }
    }

    @Test fun firstWaitWarningAlsoCoversAnExplicitLiveRefusal() {
        show()
        for (mode in listOf("Direct", "Auto", "Live")) {
            choose(mode)
            compose.onNodeWithText("Send without asking or Ask while busy when idle", substring = true).assertExists()
            compose.onNodeWithText("the first unnamed line can go through", substring = true).assertExists()
            compose.onNodeWithText("timeout or End while waiting", substring = true).assertExists()
            compose.onNodeWithText("even after fallback. Work can outlive the call", substring = true).assertExists()
        }
    }

    @Test fun alwaysAskDistinguishesOneHoldFromSeveral() {
        show()
        choose("Always ask")
        compose.onNodeWithText("within 10 seconds to send one held request", substring = true).assertExists()
        compose.onNodeWithText("If several are waiting, repeat the whole request with the name", substring = true).assertExists()
    }

    @Test fun liveRefusalNeverStartsTheSavedFastPolicy() = runTest {
        show()
        choose("Send at once")
        choose("Live")
        val saved = FeelStore(prefs).current
        assertEquals(ModeChoice.Live, saved.mode)
        val settings = CallRuntime.startingSettings(saved.callSettings(), radio)
        engine.handle(CallRuntime.callStarted(0, otto, CallMode.Live, settings, ownVoice = true, startedLocked = true))
        val switch = engine.handle(CallEvent.LiveVoice(1, LiveVoiceEvent.Refused(LiveRefusal.Key)))
        assertTrue(CallAction.SwitchMode(CallMode.Direct) in switch)
        val first = say(1000)
        assertTrue(first.sent().isEmpty())
        val rejected = first.answered(2200, Judge { JudgeAnswer.Addressed(null, toABot = false) })
        assertTrue(rejected.none { it is CallAction.SendVoiceTurn || it is CallAction.TakeBackTurn })
        assertEquals(Admission.Fast, FeelStore(prefs).current.admission)
    }

    @Test fun autoStartingDirectCanStillUseVisibleFast() {
        show()
        choose("Send at once")
        choose("Auto")
        val saved = FeelStore(prefs).current
        assertEquals(ModeChoice.Auto, saved.mode)
        val settings = CallRuntime.startingSettings(saved.callSettings(), radio)
        engine.handle(CallRuntime.callStarted(0, otto, CallMode.Direct, settings, ownVoice = true, startedLocked = true))
        assertEquals(listOf(line), say(1000).sent())
        compose.onNodeWithText("Auto can start in Direct and use Send at once", substring = true).assertExists()
    }

    @Test fun fallbackAndHistoryCostsAreVisibleBeforeChoosingFast() {
        show()
        compose.onNodeWithText("Accepted lines can stay in Radio history after take-back", substring = true).assertExists()
        choose("Live")
        compose.onNodeWithText("even if Live is refused", substring = true).assertExists()
        compose.onNodeWithText("keeps your judge-off choice", substring = true).assertExists()
    }

    @Test fun savedStrictAppliesToNewDirectLinesAfterAutoFallsBack() = runTest {
        show()
        choose("Always ask")
        choose("Live")
        choose("Auto")
        val saved = FeelStore(prefs).current
        assertEquals(ModeChoice.Auto, saved.mode)
        assertEquals(WithoutJudge.NameOnly, saved.withoutJudge)
        radio.setCuesEnabled(true)
        val settings = CallRuntime.startingSettings(saved.callSettings(), radio)
        engine.handle(CallRuntime.callStarted(0, otto, CallMode.Live, settings, ownVoice = true, startedLocked = true))
        val off = FallbackJudge(null)
        val live = say(1000).answered(2200, off)
        assertEquals(listOf(line), live.filterIsInstance<CallAction.SendToLiveVoice>().map { it.text })
        assertTrue(CallAction.PlayCue(Cue.WhoFor) !in live)
        engine.handle(CallEvent.LiveVoice(2500, LiveVoiceEvent.Said("Done.")))
        val switch = engine.handle(CallEvent.Credit(3000, liveAvailable = false))
        assertTrue(CallAction.SwitchMode(CallMode.Direct) in switch)
        assertTrue(switch.sent().isEmpty())
        val first = say(4000, "read the next item")
        assertTrue(first.sent().isEmpty())
        val held = first.answered(5200, off)
        assertTrue(held.sent().isEmpty())
        assertTrue(CallAction.PlayCue(Cue.WhoFor) in held)
        assertEquals(listOf("read the next item"), say(6000, "for Otto").sent())
    }

    @Test fun busyChoiceDoesNotAskForANameDuringLivePlayback() = runTest {
        show()
        choose("Ask while busy")
        choose("Auto")
        radio.setCuesEnabled(true)
        val settings = CallRuntime.startingSettings(FeelStore(prefs).current.callSettings(), radio)
        engine.handle(CallRuntime.callStarted(0, otto, CallMode.Live, settings, ownVoice = true, startedLocked = true))
        val off = FallbackJudge(null)
        val first = say(1000).answered(2200, off)
        assertEquals(listOf(line), first.filterIsInstance<CallAction.SendToLiveVoice>().map { it.text })
        val next = say(3000, "next item")
        engine.handle(CallEvent.LiveVoice(4100, LiveVoiceEvent.Speaking(true)))
        engine.handle(CallEvent.LiveVoice(4150, LiveVoiceEvent.Said("Here is the list.")))
        val duringReply = next.answered(4250, off)
        assertTrue(CallAction.PlayCue(Cue.WhoFor) !in duringReply)
        assertEquals(listOf("next item"), duringReply.filterIsInstance<CallAction.SendToLiveVoice>().map { it.text })
    }

    private fun start() {
        val saved = FeelStore(prefs).current
        assertEquals(ModeChoice.Direct, saved.mode)
        radio.setCuesEnabled(true)
        val settings = CallRuntime.startingSettings(saved.callSettings(), radio)
        engine.handle(CallRuntime.callStarted(0, otto, CallMode.Direct, settings, ownVoice = true, startedLocked = true))
    }

    private fun say(at: Long, words: String = line, voice: OwnVoice = OwnVoice.Burooj) = listOf(
        CallEvent.SpeechStarted(at),
        CallEvent.TurnModelVerdict(at + 900, pausedAt = at + 500, complete = true),
        CallEvent.SpeechSegment(at + 1050, at, at + 500, words, voice),
    ).flatMap(engine::handle)

    private fun List<CallAction>.sent() = filterIsInstance<CallAction.SendVoiceTurn>().map { it.text }
    private suspend fun List<CallAction>.answered(at: Long, judge: Judge): List<CallAction> {
        val ask = filterIsInstance<CallAction.AskJudge>().single()
        return engine.handle(CallEvent.JudgeAnswered(at, ask.questionId, judge.answer(ask.question)))
    }

    @Test fun fastSendsBeforeTheVerdict() {
        show()
        choose("Send at once")
        compose.onNodeWithText("Always ask").assertIsNotEnabled()
        compose.onNodeWithText("Ask while busy").assertIsNotEnabled()
        start()
        assertEquals(listOf(line), say(1000).sent())
    }

    @Test fun waitingKeepsAnAsideFromTheBot() = runTest {
        show()
        choose("Send at once")
        choose("Wait for the judge")
        start()
        val first = say(1000)
        assertTrue(first.sent().isEmpty())
        assertTrue(first.answered(3000, Judge { JudgeAnswer.Addressed(null, toABot = false) }).sent().isEmpty())
        assertTrue(engine.status.gateClosed)
    }

    @Test fun openSendsEvenWhileBusy() = runTest {
        show()
        choose("Ask while busy")
        choose("Send without asking")
        start()
        val off = FallbackJudge(null)
        val first = say(1000)
        assertEquals(listOf(line), first.answered(2200, off).sent())
        val next = say(4000)
        assertEquals(listOf(line), next.answered(5200, off).sent())
    }

    @Test fun busyAsksOnlyAfterWorkStarts() = runTest {
        show()
        choose("Ask while busy")
        compose.onNodeWithText("Send at once").assertIsNotEnabled()
        start()
        val off = FallbackJudge(null)
        assertEquals(listOf(line), say(1000).answered(2200, off).sent())
        val next = say(4000)
        assertTrue(next.sent().isEmpty())
        val held = next.answered(5200, off)
        assertTrue(held.sent().isEmpty())
        assertTrue(CallAction.PlayCue(Cue.WhoFor) in held)
    }

    @Test fun strictHoldsUntilMyExplicitNameEvenOnALockedStart() = runTest {
        show()
        choose("Always ask")
        compose.onNodeWithText("Send at once").assertIsNotEnabled()
        start()
        val first = say(1000)
        assertTrue(first.sent().isEmpty())
        val held = first.answered(2200, FallbackJudge(null))
        assertTrue(held.sent().isEmpty())
        assertTrue(CallAction.PlayCue(Cue.WhoFor) in held)
        for ((i, voice) in listOf(OwnVoice.SomeoneElse, OwnVoice.Unjudged).withIndex()) {
            val stranger = say(3000L + i * 2000, "Otto", voice)
            assertTrue(stranger.none { it is CallAction.AskJudge || it is CallAction.SendVoiceTurn })
        }
        assertEquals(listOf(line), say(8000, "for Otto").sent())
        assertTrue(engine.handle(CallEvent.Tick(13000)).sent().isEmpty())
        val card = engine.handle(CallEvent.Run(14000, RunEvent.ApprovalRequested("otto", "a1", "add an item")))
        assertTrue(card.filterIsInstance<CallAction.Speak>().single().text.endsWith("on the phone."))
        assertTrue(say(16000, "yes").none { it is CallAction.AnswerApproval })
    }

    @Test fun savedStrictHoldsOnFirstFailureAndExpires() = runTest {
        prefs.edit().putString("without_judge", "NameOnly").apply()
        start()
        val first = say(1000)
        assertTrue(first.sent().isEmpty())
        val held = first.answered(2200, FallbackJudge(Judge { error("offline") }))
        assertTrue(held.sent().isEmpty())
        assertTrue(CallAction.PlayCue(Cue.WhoFor) in held)
        engine.handle(CallEvent.Tick(12201))
        assertTrue(line !in say(13000, "Otto").sent())
    }

    @Test fun incompatibleSavedChoicesKeepTheNameRequirement() {
        prefs.edit().putString("admission", "Fast").putString("without_judge", "NameOnly").apply()
        val saved = FeelStore(prefs).current
        val settings = saved.callSettings()
        assertEquals(Admission.Isolated, settings.admission)
        assertEquals(WithoutJudge.NameOnly, settings.withoutJudge)
        val feedback = feelSettingsForFeedback(settings, saved.voiceEngine)
        assertEquals("isolated", feedback["admission"])
        assertEquals("name_only", feedback["without_judge"])
    }
}
