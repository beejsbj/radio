package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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

/** Synthetic Direct calls through the saved Feel settings, runtime start event and real engine. */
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
            compose.onNodeWithText("Live always waits for the judge", substring = true).assertExists()
            compose.onNodeWithText("including in Live", substring = true).assertExists()
            val saved = FeelStore(prefs).current
            assertEquals(mode, saved.mode.name)
            assertEquals(Admission.Fast, saved.admission)
        }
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
