package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.BargeInStyle
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.feel.FeelChoice
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.feel.ModeChoice
import dev.burooj.cockpitradio.feel.FeelSlider
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.feel.feelSettingsForFeedback
import dev.burooj.cockpitradio.voice.VoiceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-214: the Feel page holds the switches that exist today (talking, end of turn, the pause, the
 * voice engine), keeps a change for the next call, and the tap after a call says how it felt.
 * Drawn by Compose under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class FeelScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun store(): FeelStore = FeelStore(
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("feel-test", Context.MODE_PRIVATE),
    )

    @Test
    fun `the two notes are explained beside the optional cues switch`() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("feel-cues", Context.MODE_PRIVATE)
        val settings = RadioSettings(prefs)
        compose.setContent { CuesSwitch(settings) }
        assertFalse(settings.cuesEnabled.value)
        compose.onNodeWithText(
            "Two falling notes mean a request may have gone through. Check before repeating.", substring = true,
        ).assertExists()
        compose.onNodeWithText("Spoken cues").performClick()
        compose.waitForIdle()
        assertTrue(RadioSettings(prefs).cuesEnabled.value)
    }

    @Test
    fun `a call starts hands-free, with the turn model and the default voice engine`() {
        val settings = store().current
        assertEquals(FeelSettings(), settings)
        assertEquals(CallSettings(handsFree = true), settings.callSettings())
        assertEquals(VoiceEngine.Default, settings.voiceEngine)
    }

    @Test
    fun `a change is kept for the next call, across a restart of the app`() {
        store().update { it.copy(handsFree = false, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800, voiceEngine = VoiceEngine.Supertonic) }

        val reopened = store().current

        assertEquals(FeelSettings(false, EndOfTurnMethod.Pause, 1_800, VoiceEngine.Supertonic), reopened)
        assertEquals(CallSettings(handsFree = false, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800), reopened.callSettings())
    }

    @Test
    fun `live mode is off until chosen, and the choice is kept`() {
        // T-225: direct by default, so no call is live (and paid) until Burooj picks it.
        assertEquals(ModeChoice.Direct, store().current.mode)
        assertEquals("mode", FeelPage.sections.single { it.title == "Voice" }.switches.first().key)

        store().update { it.copy(mode = ModeChoice.Auto) }

        assertEquals(ModeChoice.Auto, store().current.mode)
    }

    @Test
    fun `every switch on the page writes what it shows`() {
        var settings = FeelSettings()
        for (switch in FeelPage.sections.flatMap { it.switches }) {
            when (switch) {
                is FeelChoice<*> -> roundTrip(switch, settings).also { settings = it }
                is FeelSlider -> {
                    settings = switch.write(settings, 2_000)
                    assertEquals(switch.key, 2_000L, switch.read(settings))
                }
            }
        }
    }

    private fun <T> roundTrip(choice: FeelChoice<T>, start: FeelSettings): FeelSettings {
        var settings = start
        for ((value, _) in choice.options) {
            settings = choice.write(settings, value)
            assertEquals(choice.key, value, choice.read(settings))
        }
        return settings
    }

    @Test
    fun `the page draws the switches that exist today, and tapping one keeps it`() {
        val store = store()
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings = settings, onChange = store::update, onBack = {})
        }

        compose.onNodeWithText("Talking").assertExists()
        compose.onNodeWithText("End of turn").assertExists()
        compose.onNodeWithText("Voice engine").assertExists()
        compose.onNodeWithText("Kokoro 82M").assertExists()
        compose.onNodeWithText("How long a silence ends the turn.").assertDoesNotExist()

        compose.onNodeWithText("Supertonic 3").performScrollTo().performClick()
        compose.onNodeWithText("Push-to-talk").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(VoiceEngine.Supertonic, store.current.voiceEngine)
        assertFalse(store.current.handsFree)
        compose.onNodeWithText("End of turn").assertDoesNotExist()
    }

    @Test
    fun `the pause slider shows only when a hands-free turn ends on a pause`() {
        val store = store()
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings = settings, onChange = store::update, onBack = {})
        }

        // The "Pause" option of "End of turn"; the slider titled "Pause" then appears beside it.
        compose.onNodeWithText("Pause").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(EndOfTurnMethod.Pause, store.current.endOfTurn)
        compose.onNodeWithText("How long a silence ends the turn.").assertExists()
        compose.onNodeWithText("1.2 s").assertExists()
    }

    // T-296 (Opus's review of #26): the slider rewired in T-292 had no test of its own.
    @Test
    fun `dragging the pause slider keeps one change, on its 100 ms steps, when the drag ends`() {
        val store = store()
        store.update { it.copy(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_200) }
        var changes = 0
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings = settings, onChange = { changes++; store.update(it) }, onBack = {})
        }
        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performScrollTo()

        // From the middle to near the end. (A gesture on a slider's very edge pixel, inside the card's clip, doesn't
        // land under Robolectric: a harness artifact, found in T-296; a finger is never that exact.)
        slider.performTouchInput { swipe(center, centerRight - Offset(4f, 0f)) }
        compose.waitForIdle()
        assertEquals("one drag is one change", 1, changes)
        val kept = store.current.pauseMs
        assertTrue("the drag moved the pause up from 1.2 s: $kept", kept > 2_500L)
        assertEquals("kept on a 100 ms step: $kept", 0L, kept % 100)
        compose.onNodeWithText(String.format(java.util.Locale.ROOT, "%.1f s", kept / 1000f)).assertExists()

        // TalkBack's adjust (and any value between steps) keeps the nearest step.
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(1_840f) }
        compose.waitForIdle()
        assertEquals(1_800L, store.current.pauseMs)
        compose.onNodeWithText("1.8 s").assertExists()
    }

    // T-217: speaking over a reply has its switch, hands-free only, and a call starts with it.
    @Test
    fun `the barge-in switch is kept, and a call runs with it`() {
        store().update { it.copy(bargeIn = BargeInStyle.Off) }

        val reopened = store().current

        assertEquals(BargeInStyle.Off, reopened.bargeIn)
        assertEquals(BargeInStyle.Off, reopened.callSettings().bargeIn)
        assertEquals("on by default", BargeInStyle.DuckThenJudge, FeelSettings().callSettings().bargeIn)
        val switch = FeelPage.sections.flatMap { it.switches }.single { it.key == "barge_in" }
        assertTrue(switch.shown(FeelSettings(handsFree = true)))
        assertFalse("push-to-talk's Talk press cuts a reply as before", switch.shown(FeelSettings(handsFree = false)))
    }

    @Test
    fun `tapping felt off after a call says so`() {
        val felt = mutableListOf<Boolean>()
        var opened = false
        compose.setContent { FeltPrompt("Otto", onFelt = { felt += it }, onDismiss = {}, onOpenFeel = { opened = true }) }

        compose.onNodeWithText("How did the call with Otto feel?").assertExists()
        compose.onNodeWithText("Felt off").performClick()
        compose.onNodeWithText("Feel settings").performClick()

        assertEquals(listOf(false), felt)
        assertTrue(opened)
    }

    @Test
    fun `the settings a record carries name the engine and how turns end`() {
        val wire = feelSettingsForFeedback(CallSettings(handsFree = true, endOfTurn = EndOfTurnMethod.TurnModel), VoiceEngine.Kokoro)
        assertEquals(
            listOf("hands_free", "end_of_turn", "pause_ms", "turn_model_max_pause_ms", "hold_on_max_ms", "voice_engine", "barge_in"),
            wire.keys.toList(),
        )
        assertEquals("T-217", "duck_then_judge", wire["barge_in"])
        assertEquals("turn_model", wire["end_of_turn"])
        assertEquals("kokoro", wire["voice_engine"])
    }

    @Test fun oneTapKeepsAPositiveExample() {
        val felt = mutableListOf<Boolean>()
        compose.setContent { FeltPrompt("Otto", onFelt = { felt += it }, onDismiss = {}, onOpenFeel = {}) }
        compose.onNodeWithText("Felt good").performClick()
        assertEquals(listOf(true), felt)
    }

    @Test fun receiptIsVisibleOnFeel() {
        compose.setContent { FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {}, deliveryStatus = "Mark pending.") }
        compose.onNodeWithText("Mark pending.").assertExists()
    }
}
